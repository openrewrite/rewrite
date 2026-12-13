/*
 * Copyright 2023 the original author or authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.kotlin

import org.jetbrains.kotlin.builtins.PrimitiveType
import org.jetbrains.kotlin.fir.*
import org.jetbrains.kotlin.fir.declarations.*
import org.jetbrains.kotlin.fir.declarations.utils.classId
import org.jetbrains.kotlin.fir.expressions.*
import org.jetbrains.kotlin.fir.expressions.impl.FirResolvedArgumentList
import org.jetbrains.kotlin.fir.references.FirErrorNamedReference
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference
import org.jetbrains.kotlin.fir.references.FirSuperReference
import org.jetbrains.kotlin.fir.references.toResolvedBaseSymbol
import org.jetbrains.kotlin.fir.resolve.calls.FirSyntheticFunctionSymbol
import org.jetbrains.kotlin.fir.resolve.inference.ConeTypeParameterBasedTypeVariable
import org.jetbrains.kotlin.fir.resolve.toRegularClassSymbol
import org.jetbrains.kotlin.fir.resolve.toSymbol
import org.jetbrains.kotlin.fir.symbols.ConeTypeParameterLookupTagImpl
import org.jetbrains.kotlin.fir.symbols.FirBasedSymbol
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.*
import org.jetbrains.kotlin.fir.types.*
import org.jetbrains.kotlin.fir.types.impl.FirImplicitNullableAnyTypeRef
import org.jetbrains.kotlin.fir.types.jvm.FirJavaTypeRef
import org.jetbrains.kotlin.fir.unwrapFakeOverrides
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid
import org.jetbrains.kotlin.load.java.JvmAbi
import org.jetbrains.kotlin.load.java.structure.*
import org.jetbrains.kotlin.load.java.structure.impl.classFiles.BinaryJavaAnnotation
import org.jetbrains.kotlin.load.java.structure.impl.classFiles.BinaryJavaClass
import org.jetbrains.kotlin.load.java.structure.impl.classFiles.BinaryJavaTypeParameter
import org.jetbrains.kotlin.load.kotlin.JvmPackagePartSource
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.types.Variance
import org.openrewrite.java.JavaTypeSignatureBuilder
import org.openrewrite.java.tree.JavaType
import org.openrewrite.kotlin.internal.expandedAliasType
import org.openrewrite.kotlin.internal.facadeFqn
import org.openrewrite.kotlin.internal.isFromLibrary
import org.openrewrite.kotlin.internal.jvmName
import org.openrewrite.kotlin.internal.namedClassSymbol
import java.util.*

@Suppress("DuplicatedCode")
class KotlinTypeSignatureBuilder(private val firSession: FirSession, private val firFile: FirFile) :
    JavaTypeSignatureBuilder {
    private var typeVariableNameStack: MutableSet<String>? = null

    override fun signature(type: Any?): String {
        return signature(type, firFile)
    }

    @OptIn(SymbolInternals::class)
    fun signature(type: Any?, parent: Any?): String {
        return when (type) {
            is ConeClassLikeType -> {
                if (type.typeArguments.isNotEmpty()) parameterizedSignature(type) else classSignature(type)
            }

            is ConeFlexibleType -> {
                signature(type.lowerBound)
            }

            is ConeTypeProjection -> {
                coneTypeProjectionSignature(type)
            }

            is ConeTypeParameterBasedTypeVariable -> {
                signature(type.typeParameterSymbol.fir)
            }

            is FirAnonymousFunctionExpression -> {
                signature(type.anonymousFunction)
            }

            is FirBlock -> {
                // AssignmentOperationTest#augmentedAssignmentAnnotation
                // There is an issue in the KotlinTreeParserVisitor, PsiElementVisitor,
                // or no FIR element associated to the Kt that requested a type.
                // Example: AssignmentOperationTest#augmentedAssignmentAnnotation
                "{undefined}"
            }

            is FirAnonymousObject -> {
                if (type.typeParameters.isNotEmpty()) anonymousParameterizedSignature(type) else anonymousClassSignature(type)
            }

            is FirClass -> {
                if (type.typeParameters.isNotEmpty()) parameterizedSignature(type) else classSignature(type)
            }

            is FirErrorNamedReference -> {
                type.name.asString()
            }

            is FirFile -> {
                fileSignature(type)
            }

            is FirFunction -> {
                methodSignature(type, parent)
            }

            is FirFunctionCall -> {
                methodCallSignature(type)
            }

            is FirJavaTypeRef -> {
                signature(type.type, parent)
            }

            is FirOuterClassTypeParameterRef -> {
                signature(type.symbol.fir)
            }

            is FirPackageDirective -> {
                type.packageFqName.asString()
            }

            is FirPropertyAccessExpression -> {
                signature(type.calleeReference)
            }

            is FirResolvedNamedReference -> {
                resolvedNameReferenceSignature(type, parent)
            }

            is FirResolvedTypeRef -> {
                signature(type.coneType)
            }

            is FirResolvedQualifier -> {
                val aliased = type.expandedAliasType(firSession)
                when {
                    aliased != null -> signature(aliased)
                    type.typeArguments.isNotEmpty() -> parameterizedSignature(type)
                    else -> classSignature(type)
                }
            }

            is FirStringConcatenationCall -> {
                signature(type.resolvedType)
            }

            is FirSuperReference -> {
                signature(type.superTypeRef)
            }

            is FirTypeParameter -> {
                typeParameterSignature(type)
            }

            is FirTypeProjection -> {
                typeProjectionSignature(type)
            }

            is FirSafeCallExpression -> {
                signature(type.selector)
            }

            is FirVariable -> {
                variableSignature(type, parent)
            }

            is FirVariableAssignment -> {
                signature(type.lValue.resolvedType, parent)
            }

            is FirExpression -> {
                signature(type.resolvedType)
            }

            is JavaElement -> {
                javaElement(type)
            }

            is FirResolvedImport -> {
                resolveImport(type)
            }

            is FqName -> {
                type.asString()
            }

            else -> "{undefined}"
        }
    }

    private fun anonymousClassSignature(type: FirAnonymousObject): String {
        val sig = StringBuilder(type.symbol.classId.asFqNameString())
        for (supertype in type.superTypeRefs) {
            sig.append(signature(supertype))
        }
        return sig.toString()
    }

    private fun anonymousParameterizedSignature(type: FirAnonymousObject): String {
        val sig = StringBuilder(classSignature(type))
        val joiner = StringJoiner(", ", "<", ">")
        for (tp in type.typeParameters) {
            joiner.add(signature(tp, type))
        }
        return sig.append(joiner).toString()
    }

    override fun arraySignature(type: Any): String {
        throw UnsupportedOperationException("This should never happen.")
    }

    override fun classSignature(type: Any): String {
        return when (type) {
            is ConeClassLikeType -> convertClassIdToFqn(type.classId)
            is ConeFlexibleType -> convertClassIdToFqn(type.lowerBound.classId)
            is ConeTypeParameterType -> signature(type)
            is FirClass -> convertClassIdToFqn(type.classId)
            is FirFile -> fileSignature(type)
            is FirResolvedTypeRef -> classSignature(type.coneType)
            is FirResolvedQualifier -> convertClassIdToFqn(type.namedClassSymbol(firSession)?.classId ?: type.classId)
            else -> {
                throw UnsupportedOperationException("Unsupported class type: ${type.javaClass.name}")
            }
        }
    }

    // Kotlin 2.5 exposes the symbol only on the implementation of the lookup tag.
    private fun typeParameterSymbolOf(tag: ConeTypeParameterLookupTag) =
        (tag as ConeTypeParameterLookupTagImpl).typeParameterSymbol

    @OptIn(SymbolInternals::class)
    private fun coneTypeProjectionSignature(type: ConeTypeProjection): String {
        return when (type) {
            is ConeKotlinTypeProjectionIn -> "Generic{? super ${signature(type.type)}}"
            is ConeKotlinTypeProjectionOut -> "Generic{? extends ${signature(type.type)}}"
            is ConeStarProjection -> "Generic{?}"
            is ConeTypeParameterType -> {
                signature(typeParameterSymbolOf(type.lookupTag).fir)
            }

            is ConeDefinitelyNotNullType -> {
                if (type.typeArguments.isNotEmpty()) {
                    throw UnsupportedOperationException("Unsupported ConeDefinitelyNotNullType with type arguments: ${type.javaClass.name}")
                }
                signature(type.original)
            }

            is ConeCapturedType -> {
                if (type.typeArguments.isNotEmpty()) {
                    throw UnsupportedOperationException("Unsupported ConeCapturedType with type arguments: ${type.javaClass.name}")
                }
                "Generic{?}"
            }

            is ConeIntersectionType -> {
                val sig = StringBuilder()
                sig.append("Generic{")
                val boundSigs = StringJoiner(" & ")
                for (coneKotlinType in type.intersectedTypes) {
                    boundSigs.add(signature(coneKotlinType))
                }
                sig.append(boundSigs)
                sig.append("}")
                sig.toString()
            }

            is ConeTypeVariableType -> {
                // Inference type variable. Surfaces in scenarios like a callable
                // reference to a generic method whose type argument hasn't been
                // fixed yet (e.g. `buildList { forEach(::add) }`). Recover the
                // original type parameter when available; fall back to a wildcard.
                val original = type.typeConstructor.originalTypeParameter
                if (original is ConeTypeParameterLookupTag) {
                    signature(typeParameterSymbolOf(original).fir)
                } else {
                    "Generic{?}"
                }
            }

            is ConeIntegerLiteralType -> {
                // An operator on an integer literal keeps this type until an expected type fixes it as Int or
                // Long, and an unresolved surrounding call never supplies one.
                signature(type.getApproximatedType())
            }

            else -> throw UnsupportedOperationException("Unsupported ConeTypeProjection ${type.javaClass.name}")
        }
    }

    override fun genericSignature(type: Any): String {
        throw UnsupportedOperationException("Call type specific generic signature methods.")
    }

    override fun parameterizedSignature(type: Any): String {
        return when (type) {
            is ConeClassLikeType -> parameterizedSignature(type)
            is FirRegularClass -> parameterizedSignature(type)
            is FirResolvedQualifier -> parameterizedSignature(type)
            else -> {
                throw UnsupportedOperationException("Unsupported parameterized FirClass type: ${type.javaClass.name}")
            }
        }
    }

    private fun parameterizedSignature(type: FirRegularClass): String {
        val s = StringBuilder(classSignature(type))
        val joiner = StringJoiner(", ", "<", ">")
        for (tp in type.typeParameters) {
            joiner.add(signature(tp, type))
        }
        return s.append(joiner).toString()
    }

    private fun parameterizedSignature(type: ConeClassLikeType): String {
        val s = StringBuilder(classSignature(type))
        val joiner = StringJoiner(", ", "<", ">")
        for (tp in type.typeArguments) {
            joiner.add(signature(tp, type.toFirResolvedTypeRef()))
        }
        return s.append(joiner).toString()
    }

    @OptIn(SymbolInternals::class)
    fun parameterizedSignature(type: FirResolvedQualifier): String {
        val s = StringBuilder(classSignature(type))
        val joiner = StringJoiner(", ", "<", ">")
        for (tp in type.typeArguments) {
            joiner.add(signature(tp, type.qualifierSymbol?.fir))
        }
        return s.append(joiner).toString()
    }

    override fun primitiveSignature(type: Any): String {
        throw UnsupportedOperationException("Call primitive instead")
    }

    @OptIn(SymbolInternals::class)
    fun methodSignature(
        fir: FirFunction,
        parent: Any?
    ): String {
        val function = fir.unwrapFakeOverrides()
        val clazz = when {
            function.symbol is FirConstructorSymbol -> classSignature(function.returnTypeRef)
            function.dispatchReceiverType != null -> classSignature(function.dispatchReceiverType!!)
            function.symbol.getOwnerLookupTag() != null && function.symbol.getOwnerLookupTag()!!
                .toRegularClassSymbol(firSession)?.fir != null -> {
                classSignature(function.symbol.getOwnerLookupTag()!!.toRegularClassSymbol(firSession)!!.fir)
            }

            parent is FirClass -> classSignature(parent)
            else -> fileSignature(firFile)
        }
        val sig = StringBuilder(clazz)
        when {
            function.symbol is FirConstructorSymbol -> sig.append("{name=<constructor>,return=${signature(function.returnTypeRef)}")
            else -> sig.append("{name=${methodName(function)},return=${signature(function.returnTypeRef)}")
        }
        sig.append(",parameters=${methodArgumentSignature(function)}}")
        return sig.toString()
    }

    private fun methodArgumentSignature(function: FirFunction): String {
        val genericArgumentTypes = StringJoiner(",", "[", "]")
        if (function.receiverParameter != null) {
            genericArgumentTypes.add(signature(function.receiverParameter!!.typeRef))
        }
        for (p in function.valueParameters) {
            genericArgumentTypes.add(signature(p.returnTypeRef, function))
        }
        return genericArgumentTypes.toString()
    }

    @OptIn(SymbolInternals::class)
    fun methodCallSignature(function: FirFunctionCall): String {
        val sym = function.calleeReference.toResolvedBaseSymbol() ?: return "{undefined}"
        var declaringSig: String? = null
        if (function.calleeReference is FirResolvedNamedReference &&
            (function.calleeReference as FirResolvedNamedReference).resolvedSymbol is FirNamedFunctionSymbol
        ) {
            val resolvedSymbol =
                ((function.calleeReference as FirResolvedNamedReference).resolvedSymbol as FirNamedFunctionSymbol)
                    .unwrapFakeOverrides()
            if (resolvedSymbol.dispatchReceiverType is ConeClassLikeType) {
                declaringSig = signature(resolvedSymbol.dispatchReceiverType)
            } else if (resolvedSymbol.containingClassLookupTag() != null &&
                resolvedSymbol.containingClassLookupTag()!!.toRegularClassSymbol(firSession)?.fir != null
            ) {
                declaringSig = signature(resolvedSymbol.containingClassLookupTag()!!.toRegularClassSymbol(firSession)!!.fir)
            } else if (resolvedSymbol.isFromLibrary) {
                val source = resolvedSymbol.fir.containerSource
                if (source is JvmPackagePartSource) {
                    declaringSig = source.facadeFqn
                } else if (!resolvedSymbol.fir.origin.generated &&
                    !resolvedSymbol.fir.origin.fromSupertypes &&
                    !resolvedSymbol.fir.origin.fromSource
                ) {
                    declaringSig = "kotlin.Library"
                }
            } else {
                declaringSig = signature(resolvedSymbol.getContainingFile())
            }
        } else if (sym is FirFunctionSymbol<*>) {
            declaringSig = signature(function.resolvedType)
        }
        if (declaringSig == null) {
            declaringSig = signature(firFile)
        }

        val sig = StringBuilder(declaringSig)
        when {
            sym is FirConstructorSymbol ||
                    sym is FirSyntheticFunctionSymbol && sym.origin == FirDeclarationOrigin.SamConstructor -> sig.append("{name=<constructor>,return=${signature(function.resolvedType)}")
            sym is FirNamedFunctionSymbol -> {
                sig.append("{name=${sym.name.asString()}")
                sig.append(",return=${signature(function.resolvedType)}")
            }

            else -> throw UnsupportedOperationException("Unsupported function calleeReference: ${function.calleeReference.name}")
        }

        sig.append(",parameters=${methodCallArgumentSignature(function)}}")
        return sig.toString()
    }

    @OptIn(SymbolInternals::class)
    private fun methodCallArgumentSignature(function: FirFunctionCall): String {
        val genericArgumentTypes = StringJoiner(",", "[", "]")
        if (function.toResolvedCallableSymbol()?.receiverParameterSymbol != null) {
            genericArgumentTypes.add(signature(function.toResolvedCallableSymbol()?.receiverParameterSymbol!!.fir.typeRef))
        }
        // Build a mapping from parameter name to its corresponding argument expression
        val paramToArg: Map<String, FirExpression>? =
            (function.argumentList as? FirResolvedArgumentList)?.mapping
                ?.entries?.associate { (arg, param) -> param.name.asString() to arg }

        val valueParams = (function.toResolvedCallableSymbol()?.fir as FirFunction).valueParameters
        for ((_, p) in valueParams.withIndex()) {
            val sig = signature(p.returnTypeRef, function)
            if (sig.startsWith("Generic{")) {
                val arg = paramToArg?.get(p.name.asString())
                if (arg != null) {
                    genericArgumentTypes.add(signature(arg.resolvedType, function))
                } else {
                    // No argument provided (defaulted); keep the generic type
                    genericArgumentTypes.add(sig)
                }
            } else {
                genericArgumentTypes.add(sig)
            }
        }
        return genericArgumentTypes.toString()
    }

    private fun resolveImport(type: FirResolvedImport): String {
        return signature(type.importedFqName) + (if (type.isAllUnder) ".*" else "")
    }

    @OptIn(SymbolInternals::class)
    private fun resolvedNameReferenceSignature(type: FirResolvedNamedReference, parent: Any?): String {
        return when (val sym = type.resolvedSymbol) {
            is FirBackingFieldSymbol -> signature(sym.fir, parent)
            is FirConstructorSymbol -> signature(sym.fir, parent)
            is FirEnumEntrySymbol -> signature(sym.fir, parent)
            is FirFieldSymbol -> signature(sym.fir, parent)
            is FirNamedFunctionSymbol -> signature(sym.fir, parent)
            is FirPropertySymbol -> signature(sym.fir, parent)
            is FirValueParameterSymbol -> signature(sym.fir, parent)
            else -> {
                throw UnsupportedOperationException("Unsupported FirResolvedNamedReference type: ${type.javaClass.name}")
            }
        }
    }

    private fun typeParameterSignature(type: FirTypeParameter): String {
        val name = type.name.asString() + shadowedOwnerSuffix(type)
        if (typeVariableNameStack == null) {
            typeVariableNameStack = HashSet()
        }
        if (!typeVariableNameStack!!.add(name)) {
            return "Generic{$name}"
        }
        val s = StringBuilder("Generic{").append(name)
        val boundSigs = StringJoiner(" & ")
        for (bound in type.bounds) {
            if (bound !is FirImplicitNullableAnyTypeRef) {
                boundSigs.add(signature(bound))
            }
        }
        val boundSigStr = boundSigs.toString()
        if (boundSigStr.isNotEmpty()) {
            s.append(" extends ").append(boundSigStr)
        }
        typeVariableNameStack!!.remove(name)
        return s.append("}").toString()
    }

    /**
     * Type variables are cached by signature, so a type variable that shadows a same-named one from an enclosing
     * declaration names its owner to avoid becoming the same [JavaType.GenericTypeVariable]. FIR lists the type
     * parameters an inner or local class captures from its enclosing declarations as [FirOuterClassTypeParameterRef]s.
     * A function or property of this file is checked against the declarations it is nested in, up to the nearest class.
     * One from another file is checked against the type parameters of its class, which also names the owner of a
     * static Java method's type parameter, though a static method can't see its class's type parameters.
     */
    @OptIn(SymbolInternals::class)
    private fun shadowedOwnerSuffix(typeParameter: FirTypeParameter): String {
        val (inScope, ownerName) = when (val owner = typeParameter.containingDeclarationSymbol) {
            is FirRegularClassSymbol -> owner.fir.typeParameters.filterIsInstance<FirOuterClassTypeParameterRef>() to
                    convertClassIdToFqn(owner.classId)

            is FirCallableSymbol<*> -> {
                if (enclosingDeclarations.containsKey(owner)) {
                    return if (enclosingDeclarationsDeclare(owner, typeParameter.name)) "@" + localOwnerName(owner) else ""
                }
                val containingClass = owner.containingClassLookupTag() ?: return ""
                (containingClass.toRegularClassSymbol(firSession)?.fir?.typeParameters ?: return "") to
                        convertClassIdToFqn(containingClass.classId) + "#" + owner.name.asString()
            }

            else -> return ""
        }
        return if (inScope.any { it.symbol.name == typeParameter.name }) "@$ownerName" else ""
    }

    /** The declaration each function, class and property of this file is nested in, which FIR doesn't link. */
    private val enclosingDeclarations: Map<FirBasedSymbol<*>, FirDeclaration> by lazy {
        val enclosing = IdentityHashMap<FirBasedSymbol<*>, FirDeclaration>()
        firFile.accept(object : FirVisitorVoid() {
            private val scopes = ArrayDeque<FirDeclaration>()

            override fun visitElement(element: FirElement) {
                if (element is FirFunction || element is FirClass || element is FirProperty) {
                    val declaration = element as FirDeclaration
                    scopes.lastOrNull()?.let { enclosing[declaration.symbol] = it }
                    scopes.addLast(declaration)
                    element.acceptChildren(this)
                    scopes.removeLast()
                } else {
                    element.acceptChildren(this)
                }
            }
        })
        enclosing
    }

    /** A class sees no type parameters beyond its own and those FIR lists as captured, so the search stops there. */
    private fun enclosingDeclarationsDeclare(symbol: FirBasedSymbol<*>, name: Name): Boolean {
        var declaration = enclosingDeclarations[symbol]
        while (declaration != null) {
            val typeParameters = (declaration as? FirTypeParameterRefsOwner)?.typeParameters ?: emptyList()
            if (typeParameters.any { it.symbol.name == name }) {
                return true
            }
            if (declaration is FirRegularClass) {
                return false
            }
            declaration = enclosingDeclarations[declaration.symbol]
        }
        return false
    }

    /** The enclosing class or file, followed by the names of the functions the owner is nested in. */
    private fun localOwnerName(owner: FirCallableSymbol<*>): String {
        val functions = ArrayDeque(listOf(owner.name.asString()))
        var declaration = enclosingDeclarations[owner]
        while (declaration != null && declaration !is FirClass) {
            if (declaration is FirNamedFunction) {
                functions.addFirst(declaration.name.asString())
            }
            declaration = enclosingDeclarations[declaration.symbol]
        }
        val container = if (declaration is FirClass) convertClassIdToFqn(declaration.classId) else fileSignature(firFile)
        return container + "#" + functions.joinToString("#")
    }

    private fun typeProjectionSignature(type: FirTypeProjection): String {
        return when (type) {
            is FirTypeProjectionWithVariance -> {
                when (type.variance) {
                    Variance.INVARIANT -> signature(type.typeRef)
                    Variance.IN_VARIANCE -> {
                        "Generic{? super " + signature(type.typeRef)
                    }

                    Variance.OUT_VARIANCE -> {
                        "Generic{? extends " + signature(type.typeRef)
                    }
                }
            }
            is FirStarProjection -> {
                "Generic{?}"
            }

            else -> throw UnsupportedOperationException("Unsupported FirTypeProjection: ${type.javaClass.name}")
        }
    }

    fun variableSignature(property: FirVariable, parent: Any?): String {
        val sig = StringBuilder()
        val owner = when {
            property.dispatchReceiverType is ConeClassLikeType && property.dispatchReceiverType!!.toRegularClassSymbol(
                firSession
            ) != null -> {
                convertClassIdToFqn(property.dispatchReceiverType!!.toRegularClassSymbol(firSession)!!.classId)
            }

            property.symbol.callableId?.classId != null -> {
                var oSig = convertClassIdToFqn(property.symbol.callableId?.classId)
                if (oSig.contains("<")) {
                    oSig = oSig.substring(0, oSig.indexOf('<'))
                }
                oSig
            }

            isFileFacadeMember(property.symbol) -> when (val source = property.containerSource) {
                is JvmPackagePartSource -> source.facadeFqn
                else -> fileSignature(property.symbol.getContainingFile() ?: firFile)
            }

            initializerScope(parent) != null -> {
                // All initializer locals of a class share one owner, so where they are declared tells them apart.
                return initializerSignature(initializerScope(parent)!!) +
                        "{name=${variableName(property.name.asString())}" +
                        ",type=${signature(property.returnTypeRef)},pos=${property.source?.startOffset}}"
            }

            parent is FirFunction -> methodSignature(parent, null)
            parent is FirFile -> fileSignature(parent)
            parent is FirClass -> classSignature(parent)
            else -> fileSignature(firFile)
        }
        sig.append(owner)
        sig.append("{name=${variableName(property.name.asString())}")
        sig.append(",type=${signature(property.returnTypeRef)}}")
        return sig.toString()
    }

    fun initializerSignature(scope: FirDeclaration): String {
        val container = when (val c = initializerContainer(scope)) {
            null -> fileSignature(firFile)
            is FirAnonymousObject -> signature(c)
            else -> classSignature(c)
        }
        return "$container{name=,return=void,parameters=[]}"
    }

    @OptIn(SymbolInternals::class)
    private fun javaElement(type: JavaElement): String {
        return when (type) {
            is JavaArrayType -> javaArraySignature(type)
            is JavaPrimitiveType -> javaPrimitiveSignature(type)
            // A raw JavaClassifierType (one without explicit type arguments) refers
            // to the classifier as a raw type. Use the classifier's non-parameterized
            // FQN so this is a distinct cache key from the BinaryJavaClass's own raw
            // Parameterized form (which uses the `Foo<Generic{T}>` signature). Without
            // this, a raw reference to a generic class collides on the type cache with
            // the class's raw Parameterized and surfaces as Parameterized — which
            // diverges from the Java parser's handling of raw references.
            is JavaClassifierType -> if (type.typeArguments.isNotEmpty()) {
                javaParameterizedSignature(type)
            } else when (val classifier = type.classifier) {
                is JavaClass -> javaClassSignature(classifier)
                else -> signature(classifier)
            }

            is BinaryJavaAnnotation -> convertClassIdToFqn(type.classId)
            is BinaryJavaClass -> if (type.typeParameters.isNotEmpty()) javaParameterizedSignature(type) else javaClassSignature(
                type
            )

            is BinaryJavaTypeParameter -> javaTypeParameterSignature(type)
            is JavaWildcardType -> javaWildCardSignature(type)
            is JavaValueParameter -> signature(type.type)
            else -> throw UnsupportedOperationException("Unsupported JavaElement: ${type.javaClass.name}")
        }
    }

    private fun javaArraySignature(type: JavaArrayType): String {
        return "${signature(type.componentType)}[]"
    }

    private fun javaClassSignature(type: BinaryJavaClass): String {
        // Walk outerClass to produce the JVM-style `Outer$Inner` FQN. Without this,
        // nested `BinaryJavaClass` entries would surface as `Outer.Inner` — not
        // matching the `$`-separated form the Java parser (and `toJvmFqn`) uses,
        // which blocks cross-parser cache coherence for nested classes.
        val outer = type.outerClass
        if (outer != null) {
            return $$"$${javaClassSignature(outer)}$$${type.name.asString()}"
        }
        return type.fqName.asString()
    }

    private fun javaClassSignature(type: JavaClass): String {
        if (type.fqName == null) {
            return "{undefined}"
        }
        return when {
            type.outerClass != null -> $$"$${javaClassSignature(type.outerClass!!)}$$${type.name}"
            else -> type.fqName!!.asString()
        }
    }

    fun javaConstructorSignature(method: JavaConstructor): String {
        val sig = StringBuilder(javaClassSignature(method.containingClass))
        sig.append("{name=<constructor>,return=${signature(method.containingClass)}")
        sig.append(",parameters=${javaMethodArgumentSignature(method.valueParameters)}}")
        return sig.toString()
    }

    fun javaMethodSignature(method: JavaMethod): String {
        val sig = StringBuilder(javaClassSignature(method.containingClass))
        sig.append("{name${method.name.asString()}")
        sig.append(",return=${signature(method.returnType)}")
        sig.append(",parameters=${javaMethodArgumentSignature(method.valueParameters)}}")
        return sig.toString()
    }

    private fun javaMethodArgumentSignature(valueParameters: List<JavaValueParameter>): String {
        val genericArgumentTypes = StringJoiner(",", "[", "]")
        for (valueParameter in valueParameters) {
            genericArgumentTypes.add(signature(valueParameter))
        }
        return genericArgumentTypes.toString()
    }

    private fun javaParameterizedSignature(type: BinaryJavaClass): String {
        val sig = StringBuilder(javaClassSignature(type))
        val joiner = StringJoiner(", ", "<", ">")
        for (tp in type.typeParameters) {
            joiner.add(signature(tp, type))
        }
        return sig.append(joiner).toString()
    }

    private fun javaParameterizedSignature(type: JavaClassifierType): String {
        // Use the classifier's own FQN rendering (which produces `$`-separated form
        // for nested classes via `javaClassSignature(JavaClass)`) so instantiated
        // signatures stay consistent with the BinaryJavaClass's raw Parameterized
        // signature. Falling back to `classifierQualifiedName` yields dotted form,
        // which would produce `Outer.Inner<T>` instead of `Outer$Inner<T>` and
        // diverge from the JVM-style FQN used elsewhere.
        val sig = StringBuilder(when (val classifier = type.classifier) {
            is JavaClass -> javaClassSignature(classifier)
            else -> type.classifierQualifiedName
        })
        val joiner = StringJoiner(", ", "<", ">")
        for (tp in type.typeArguments) {
            joiner.add(signature(tp, type))
        }
        return sig.append(joiner).toString()
    }

    private fun javaPrimitiveSignature(type: JavaPrimitiveType): String {
        // Use the primitive keyword (e.g. "int", "boolean") rather than the boxed FQN —
        // the type cache is keyed by signature, and JavaType.Primitive.Int.className is
        // "java.lang.Integer", which collides with the java.lang.Integer class entry
        // (written by javaClassType) and causes the cache to hand back the boxed Class
        // when asked for the primitive.
        return when (type.type) {
            PrimitiveType.BOOLEAN -> JavaType.Primitive.Boolean.keyword
            PrimitiveType.BYTE -> JavaType.Primitive.Byte.keyword
            PrimitiveType.CHAR -> JavaType.Primitive.Char.keyword
            PrimitiveType.DOUBLE -> JavaType.Primitive.Double.keyword
            PrimitiveType.FLOAT -> JavaType.Primitive.Float.keyword
            PrimitiveType.INT -> JavaType.Primitive.Int.keyword
            PrimitiveType.LONG -> JavaType.Primitive.Long.keyword
            PrimitiveType.SHORT -> JavaType.Primitive.Short.keyword
            null -> JavaType.Primitive.Void.keyword
        }
    }

    private fun javaTypeParameterSignature(type: BinaryJavaTypeParameter): String {
        val name = type.name.asString()
        if (typeVariableNameStack == null) {
            typeVariableNameStack = HashSet()
        }
        if (!typeVariableNameStack!!.add(name)) {
            return "Generic{$name}"
        }
        val sig = StringBuilder("Generic{").append(name)
        for (b in type.upperBounds) {
            if (b.classifierQualifiedName != "java.lang.Object") {
                sig.append(signature(b))
            }
        }
        typeVariableNameStack!!.remove(name)
        return sig.append("}").toString()
    }

    private fun javaWildCardSignature(type: JavaWildcardType): String {
        val sig = StringBuilder("Generic{?")
        if (type.bound != null) {
            if (type.isExtends) {
                sig.append(" extends ")
            } else {
                sig.append(" super ")
            }
            sig.append(signature(type.bound))
        }
        return sig.append("}").toString()
    }

    fun javaVariableSignature(javaField: JavaField): String {
        val sig = StringBuilder(signature(javaField.containingClass))
        var owner = signature(javaField.containingClass)
        if (owner.contains("<")) {
            owner = owner.substring(0, owner.indexOf('<'))
        }
        sig.append(owner)
        sig.append("{name=${variableName(javaField.name.asString())}")
        sig.append(",type=${signature(javaField.type)}}")
        return sig.toString()
    }

    companion object {
        fun convertClassIdToFqn(classId: ClassId?): String {
            return convertKotlinFqToJavaFq(classId.toString())
        }

        fun fileSignature(file: FirFile): String = file.facadeFqn

        fun convertKotlinFqToJavaFq(kotlinFqn: String): String {
            val cleanedFqn = kotlinFqn
                .replace(".", "$")
                .replace("/", ".")
                .replace("?", "")
            return if (cleanedFqn.startsWith(".")) cleanedFqn.substring(1) else cleanedFqn
        }

        fun methodName(function: FirFunction): String {
            return when (function) {
                is FirPropertyAccessor -> function.jvmName
                    ?: function.propertySymbol.name.asString().let {
                        if (function.isGetter) JvmAbi.getterName(it) else JvmAbi.setterName(it)
                    }
                else -> function.symbol.name.asString()
            }
        }

        fun variableName(name: String): String {
            return when (name) {
                "<unused var>" -> "_"
                else -> name
            }
        }
    }
}
