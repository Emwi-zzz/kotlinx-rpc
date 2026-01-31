/*
 * Copyright 2023-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package kotlinx.rpc.codegen.checkers

import kotlinx.rpc.codegen.FirCheckersContext
import kotlinx.rpc.codegen.FirRpcPredicates
import kotlinx.rpc.codegen.checkers.diagnostics.FirRpcDiagnostics
import kotlinx.rpc.codegen.common.RpcClassId
import kotlinx.rpc.codegen.vsApi
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.isEnumClass
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.declarations.FirRegularClass
import org.jetbrains.kotlin.fir.declarations.hasAnnotation
import org.jetbrains.kotlin.fir.declarations.utils.isSuspend
import org.jetbrains.kotlin.fir.extensions.predicateBasedProvider
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjection
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName

object FirRpcServiceDeclarationChecker {
    fun check(
        @Suppress("unused") ctx: FirCheckersContext,
        declaration: FirRegularClass,
        context: CheckerContext,
        reporter: DiagnosticReporter,
    ) {
        if (!context.session.predicateBasedProvider.matches(FirRpcPredicates.rpc, declaration)) {
            return
        }

        if (declaration.typeParameters.isNotEmpty()) {
            reporter.reportOn(
                source = declaration.source,
                factory = FirRpcDiagnostics.TYPE_PARAMETERS_IN_RPC_INTERFACE,
                context = context,
            )
        }

        vsApi {
            declaration
                .declarationsVS(context.session)
                .filterIsInstance<FirNamedFunctionSymbol>()
        }.onEach { function ->
            if (function.typeParameterSymbols.isNotEmpty()) {
                reporter.reportOn(
                    source = function.source,
                    factory = FirRpcDiagnostics.TYPE_PARAMETERS_IN_RPC_FUNCTION,
                    context = context,
                )
            }


            val coneReturnType = vsApi { function.resolvedReturnTypeRef.coneTypeVS }

            val returnType= vsApi { coneReturnType.toClassSymbolVS(context.session) }
                ?: return@onEach

            if (!isSerializable(coneReturnType, context.session)) {
                reporter.reportOn(
                    source = function.source,
                    factory = FirRpcDiagnostics.NO_SERIALIZABLE_RETURN_TYPE,
                    context = context,
                )
            }

            function.valueParameterSymbols.forEach { parameterSymbol ->

                val coneType = parameterSymbol.resolvedReturnType

                if (!isSerializable(coneType, context.session)) {
                    reporter.reportOn(
                        source = parameterSymbol.source,
                        factory = FirRpcDiagnostics.NON_SERIALIZABLE_PARAMETER,
                        context = context,
                    )
                }
            }

            if (returnType.classId != RpcClassId.flow && !function.isSuspend) {
                reporter.reportOn(
                    source = function.source,
                    factory = FirRpcDiagnostics.NON_SUSPENDING_REQUEST_WITHOUT_STREAMING_RETURN_TYPE,
                    context = context,
                )
            }
        }
            .groupBy { it.name }
            .filter { (_, list) -> list.size > 1 }
            .forEach { name, functions ->
                functions.forEach { function ->
                    reporter.reportOn(
                        source = function.source,
                        factory = FirRpcDiagnostics.AD_HOC_POLYMORPHISM_IN_RPC_SERVICE,
                        a = functions.size,
                        b = name,
                        context = context,
                    )
                }
            }
    }

    private fun isSerializable(type: ConeKotlinType, session: FirSession): Boolean {
        val symbol = vsApi { type.toClassSymbolVS(session) } ?: return false

        return vsApi {
            val classId = symbol.classId

            val pkg = classId.packageFqName.asString()
            if (pkg == "kotlin" || pkg == "kotlin.collections") {
                return@vsApi true
            }

            if (symbol.classKind.isEnumClass || symbol.classKind == ClassKind.ENUM_ENTRY) {
                return@vsApi true
            }

            if (classId.asSingleFqName().asString() == "kotlinx.coroutines.flow.Flow") {
                val typeArgument = type.typeArguments.firstOrNull() as? ConeKotlinTypeProjection
                val argumentType = typeArgument?.type

                if (argumentType != null) {
                    return@vsApi isSerializable(argumentType, session)
                }
            }

            val serializableClassId = ClassId(
                FqName("kotlinx.serialization"),
                org.jetbrains.kotlin.name.Name.identifier("Serializable")
            )

            symbol.hasAnnotation(serializableClassId, session)
        }
    }
}
