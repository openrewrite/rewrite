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

import org.jetbrains.kotlin.KtFakeSourceElementKind
import org.jetbrains.kotlin.KtPsiSourceElement
import org.jetbrains.kotlin.builtins.PrimitiveType
import org.jetbrains.kotlin.builtins.jvm.JavaToKotlinClassMap
import org.jetbrains.kotlin.codegen.classId
import org.jetbrains.kotlin.codegen.topLevelClassAsmType
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.Visibility
import org.jetbrains.kotlin.fir.*
import org.jetbrains.kotlin.fir.analysis.checkers.modality
import org.jetbrains.kotlin.fir.resolve.getContainingClassSymbol
import org.jetbrains.kotlin.fir.declarations.*
import org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess
import org.jetbrains.kotlin.fir.declarations.impl.FirPrimaryConstructor
import org.jetbrains.kotlin.fir.declarations.utils.isScriptTopLevelDeclaration
import org.jetbrains.kotlin.fir.declarations.utils.isStatic
import org.jetbrains.kotlin.fir.declarations.utils.modality
import org.jetbrains.kotlin.fir.declarations.utils.visibility
import org.jetbrains.kotlin.fir.expressions.*
import org.jetbrains.kotlin.fir.expressions.impl.FirResolvedArgumentList
import org.jetbrains.kotlin.fir.java.declarations.FirJavaClass
import org.jetbrains.kotlin.fir.java.declarations.FirJavaField
import org.jetbrains.kotlin.fir.references.FirErrorNamedReference
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference
import org.jetbrains.kotlin.fir.references.FirSuperReference
import org.jetbrains.kotlin.fir.references.toResolvedBaseSymbol
import org.jetbrains.kotlin.fir.resolve.calls.FirSyntheticFunctionSymbol
import org.jetbrains.kotlin.fir.resolve.providers.firProvider
import org.jetbrains.kotlin.fir.resolve.toRegularClassSymbol
import org.jetbrains.kotlin.fir.resolve.toSymbol
import org.jetbrains.kotlin.fir.symbols.FirBasedSymbol
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.*
import org.jetbrains.kotlin.fir.types.*
import org.jetbrains.kotlin.fir.types.impl.FirImplicitNullableAnyTypeRef
import org.jetbrains.kotlin.fir.types.jvm.FirJavaTypeRef
import org.jetbrains.kotlin.fir.unwrapFakeOverrides
import org.jetbrains.kotlin.load.java.structure.*
import org.jetbrains.kotlin.load.java.structure.impl.classFiles.*
import org.jetbrains.kotlin.load.kotlin.JvmPackagePartSource
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqNameUnsafe
import org.jetbrains.kotlin.name.JvmStandardClassIds
import org.jetbrains.kotlin.name.StandardClassIds
import org.jetbrains.kotlin.name.isOneSegmentFQN
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.resolve.jvm.JvmPrimitiveType
import org.jetbrains.kotlin.types.ConstantValueKind
import org.jetbrains.kotlin.types.Variance
import org.openrewrite.java.JavaTypeMapping
import org.openrewrite.java.internal.JavaReflectionTypeMapping
import org.openrewrite.java.internal.JavaTypeFactory
import org.openrewrite.java.tree.Flag
import org.openrewrite.java.tree.JavaType
import org.openrewrite.java.tree.JavaType.*
import org.openrewrite.java.tree.JavaType.Array
import org.openrewrite.java.tree.TypeUtils
import org.openrewrite.kotlin.internal.JavaThrownExceptions
import org.openrewrite.kotlin.internal.expandedAliasType
import org.openrewrite.kotlin.internal.facadeFqn
import org.openrewrite.kotlin.internal.isFromLibrary
import org.openrewrite.kotlin.internal.namedClassSymbol
import org.openrewrite.kotlin.KotlinTypeSignatureBuilder.Companion.convertClassIdToFqn
import org.openrewrite.kotlin.KotlinTypeSignatureBuilder.Companion.methodName
import org.openrewrite.kotlin.KotlinTypeSignatureBuilder.Companion.variableName
import java.nio.file.Path

@Suppress("DuplicatedCode")
/** The JVM array type each Kotlin array class stands for. */
private val KOTLIN_ARRAY_ERASURES: Map<String, String> =
    PrimitiveType.entries.associate { it.arrayTypeFqName.asString() to JvmPrimitiveType.get(it).javaKeywordName + "[]" } +
        (StandardClassIds.Array.asFqNameString() to "java.lang.Object[]")

class KotlinTypeMapping @JvmOverloads constructor(
    val firSession: FirSession,
    private val firFile: FirFile,
    private val typeFactory: JavaTypeFactory,
    /** The path of the input each file the compiler read came from, which the factory is told of a class's file by. */
    private val sourcePaths: Map<KtFile, Path> = emptyMap()
) : JavaTypeMapping<Any> {

    private val signatureBuilder: KotlinTypeSignatureBuilder = KotlinTypeSignatureBuilder(firSession, firFile)

    // Used to map the small fixed set of well-known Java FQNs that Kotlin
    // builtins remap to (kotlin.String -> java.lang.String, etc.) and the
    // synthetic java.lang.String parameter for generated methods. Routes
    // through the factory's computeClass so each remapped type is fully
    // attributed and identity-stable.
    private val reflectionTypeMapping = JavaReflectionTypeMapping(typeFactory)

    override fun type(type: Any?): JavaType {
        if (type == null || type is FirErrorTypeRef || type is FirExpression && type.resolvedType is ConeErrorType || type is FirResolvedQualifier && type.classId == null) {
            return Unknown.getInstance()
        }

        val signature = signatureBuilder.signature(type)
        return type(type, firFile, signature) ?: Unknown.getInstance()
    }

    fun type(type: Any?, parent: Any?): JavaType? {
        if (type == null || type is FirErrorTypeRef || type is FirExpression && type.resolvedType is ConeErrorType || type is FirResolvedQualifier && type.classId == null) {
            return Unknown.getInstance()
        }
        val signature = signatureBuilder.signature(type, parent)
        return type(type, parent, signature)
    }

    @OptIn(SymbolInternals::class)
    fun type(classId: ClassId?, parent: Any?): JavaType? {
        if (classId == null) {
            return Unknown.getInstance()
        }
        val fir = classId.toSymbol(firSession)?.fir
        val signature = signatureBuilder.signature(fir, parent)
        return type(fir, parent, signature)
    }

    @OptIn(SymbolInternals::class)
    fun type(type: Any?, parent: Any?, signature: String): JavaType? {
        return when (type) {
            is ConeClassLikeType, is FirClass, is FirResolvedQualifier -> {
                // Kotlin primitives compile to JVM primitives (for non-nullable uses) or
                // to boxed classes (for nullable uses / generic arguments). The parser
                // surfaces the JVM primitive form so dedup/recipes match what the Java
                // parser would produce. Class-definition contexts (where methods are being
                // declared on kotlin.Int itself) still resolve through `classType()` —
                // they don't reach `type()` for the declaring class.
                val nonNullable = when (type) {
                    is ConeClassLikeType -> !type.isMarkedNullable
                    else -> true
                }
                if (nonNullable) {
                    val primitive = kotlinPrimitiveFromFqn(signature)
                    if (primitive != null) {
                        return primitive
                    }
                }
                classType(type, parent, signature)
            }

            is ConeFlexibleType -> {
                type(type.lowerBound, signature)
            }

            is ConeIntegerLiteralType -> {
                type(type.getApproximatedType(), parent, signature)
            }

            is ConeTypeProjection -> {
                coneTypeProjectionType(type, signature)
            }

            is FirAnonymousFunctionExpression -> {
                type(type.anonymousFunction, parent, signature)
            }

            is FirBlock -> {
                // There is an issue in the KotlinTreeParserVisitor, PsiElementVisitor,
                // or no FIR element associated to the Kt that requested a type.
                // Example: AssignmentOperationTest#augmentedAssignmentAnnotation
                Unknown.getInstance()
            }

            is FirErrorNamedReference -> {
                Unknown.getInstance()
            }

            is FirSuperReference -> {
                type(type.superTypeRef, signature)
            }

            is FirFile -> {
                fileType(type, signature)
            }

            is FirFunction -> {
                methodDeclarationType(type, parent, signature)
            }

            is FirFunctionCall -> {
                methodInvocationType(type, signature)
            }

            is FirImport -> {
                resolveImport(type, signature)
            }

            is FirJavaTypeRef -> {
                type(type.type, parent, signature)
            }

            is FirOuterClassTypeParameterRef -> {
                type(type.symbol.fir, parent, signature)
            }

            is FirPackageDirective -> {
                packageDirective(signature)
            }

            is FirPropertyAccessExpression -> {
                type(type.calleeReference, signature)
            }

            is FirResolvedNamedReference -> {
                resolvedNameReferenceType(type, parent, signature)
            }

            is FirResolvedTypeRef -> {
                type(type.coneType, parent, signature)
            }

            is FirSafeCallExpression -> {
                type(type.selector, parent, signature)
            }

            is FirTypeParameter -> {
                typeParameterType(type, signature)
            }

            is FirVariable -> {
                variableType(type, parent, signature)
            }

            is FirVariableAssignment -> {
                type(type.lValue.resolvedType, parent, signature)
            }

            is FirExpression -> {
                type(type.resolvedType, parent, signature)
            }

            is JavaElement -> {
                javaElement(type, signature)
            }

            else -> {
                Unknown.getInstance()
            }
        }
    }

    /**
     * The class named by an import such as `import a.b.Outer.Nested`, which resolves
     * with `Outer` as its parent class just like an import of a member of `Outer` does.
     */
    fun nestedClassImportId(import: FirImport): ClassId? {
        if (import.isAllUnder) {
            return null
        }
        val parent = (import as? FirResolvedImport)?.resolvedParentClassId ?: return null
        val name = import.importedName ?: return null
        return parent.createNestedClassId(name).takeIf { it.toSymbol(firSession) is FirClassSymbol<*> }
    }

    @OptIn(SymbolInternals::class)
    private fun resolveImport(type: FirImport, signature: String): JavaType? {
        if (type.importedFqName == null || type.importedFqName!!.isOneSegmentFQN()) {
            return null
        }
        nestedClassImportId(type)?.let { return type(it, null) }

        // If the top-level symbol is not resolvable, synthesize a canonical
        // Class for the import's signature and populate its owningClass from
        // the resolved parent classId when available. Identity is stable via
        // the factory cache.
        return type.importedFqName!!.topLevelClassAsmType().classId.toSymbol(firSession)
            ?.let { type(it.fir, signature) }
            ?: typeFactory.computeClass(signature, Flag.Public.getBitMask(), FullyQualified.Kind.Class) { stub ->
                val owningClass = (type as? FirResolvedImport)?.resolvedParentClassId?.toSymbol(firSession)
                    ?.let { it as? FirRegularClassSymbol }
                    ?.let { TypeUtils.asFullyQualified(type(it.fir, signature)) }
                stub.unsafeSet(
                    null as MutableList<JavaType>?,
                    null,
                    owningClass,
                    null as MutableList<FullyQualified>?,
                    null as MutableList<FullyQualified>?,
                    null as MutableList<Variable>?,
                    null as MutableList<Method>?)
            }
    }

    private fun packageDirective(signature: String): JavaType? {
        // The `package com.foo` declaration names a package, not a class.
        return Unknown.getInstance()
    }

    /** The path of the input whose file declares [declaration], or null for one the compiler read from a library. */
    private fun sourcePath(declaration: FirDeclaration): Path? =
        ((declaration.source as? KtPsiSourceElement)?.psi?.containingFile as? KtFile)?.let { sourcePaths[it] }

    @OptIn(DirectDeclarationsAccess::class)
    private fun fileType(file: FirFile, signature: String): JavaType {
        // The file's JVM facade class (e.g. FooKt) is synthesized at codegen
        // and has no FirClass. Its methods are the top-level functions of the
        // file, or of every part of a `@file:JvmMultifileClass`. Populate them
        // into a canonical Class so MethodMatcher and FQN-based lookups work.
        return typeFactory.computeClass(signature, Flag.Public.getBitMask(), FullyQualified.Kind.Class, sourcePath(file)) { stub ->
            val session = file.moduleData.session
            val parts = if (file.annotations.getAnnotationByClassId(JvmStandardClassIds.JVM_MULTIFILE_CLASS_ID, session) != null) {
                session.firProvider.getFirFilesByPackage(file.packageFqName).filter { it.facadeFqn == signature }
            } else {
                listOf(file)
            }
            val functions = buildList {
                parts
                    .flatMap { it.declarations }
                    .forEach {
                        when (it) {
                            is FirNamedFunction -> add(it)
                            is FirScript -> it.declarations.filterIsInstance<FirNamedFunction>().forEach(::add)
                            else -> {}
                        }
                    }
            }
            stub.unsafeSet(null, null, null, null, null, null,
                functions.map { methodDeclarationType(it, null) })
        }
    }

    private fun coneTypeProjectionType(type: ConeTypeProjection, signature: String): JavaType {
        val name: String = when (type) {
            is ConeKotlinTypeProjectionIn, is ConeKotlinTypeProjectionOut, is ConeStarProjection, is ConeCapturedType -> {
                "?"
            }

            is ConeIntersectionType -> {
                ""
            }

            is ConeTypeVariableType -> {
                // Inference type variable — use the constructor's debug name (typically
                // the original type parameter's identifier) rather than the verbose
                // `TypeVariable(...)` form from `toString()`.
                type.typeConstructor.name.asString()
            }

            else -> {
                type.toString()
            }
        }
        return typeFactory.computeGenericTypeVariable(signature, name, JavaType.GenericTypeVariable.Variance.INVARIANT) { gtv ->
        var variance: GenericTypeVariable.Variance = JavaType.GenericTypeVariable.Variance.INVARIANT
        var bounds: MutableList<JavaType>? = null
        if (type is ConeKotlinTypeProjectionIn) {
            variance = GenericTypeVariable.Variance.CONTRAVARIANT
            val bound = type(type.type)
            // Match the Java parser: for `? super Object`, drop the `java.lang.Object`
            // bound so the wildcard surfaces as `Generic{? super }` (bound elided, variance
            // preserved). Without this, Kotlin-produced wildcards carry an explicit Object
            // bound and never dedup against the Java parser's elided form.
            if (bound !is FullyQualified || bound.fullyQualifiedName != "java.lang.Object") {
                bounds = ArrayList(1)
                bounds.add(bound)
            }
        } else if (type is ConeKotlinTypeProjectionOut) {
            variance = GenericTypeVariable.Variance.COVARIANT
            val bound = type(type.type)
            if (bound !is FullyQualified || bound.fullyQualifiedName != "java.lang.Object") {
                bounds = ArrayList(1)
                bounds.add(bound)
            }
        } else if (type is ConeTypeParameterType) {
            val classifierSymbol: FirClassifierSymbol<*>? = type.lookupTag.toSymbol(firSession)
            if (classifierSymbol is FirTypeParameterSymbol) {
                // Java-origin type parameters (e.g. java.util.Optional<T>) have their
                // kotlin.Any bound stripped (matching Java's unbounded `<T>`). Kotlin-source
                // `<T : Any>` keeps an explicit bound, remapped to java.lang.Object.
                val paramFromJava = classifierSymbol.containingDeclarationSymbol.origin is FirDeclarationOrigin.Java
                for (bound: FirResolvedTypeRef in classifierSymbol.resolvedBounds) {
                    if (bound !is FirImplicitNullableAnyTypeRef) {
                        var mapped = type(bound)
                        val fq = TypeUtils.asFullyQualified(mapped)
                        val originalWasKotlinAny = fq != null && "kotlin.Any" == fq.fullyQualifiedName
                        if (originalWasKotlinAny) {
                            if (paramFromJava) {
                                continue
                            }
                            mapped = remapKotlinBuiltin(fq)
                        } else if (fq != null) {
                            mapped = remapKotlinBuiltin(fq)
                        }
                        // When the original bound was `java.lang.Object` (not `kotlin.Any`),
                        // strip it to match the Java parser's unbounded `<T>` form. This
                        // handles Java-origin type parameters whose containing declaration's
                        // `origin` may surface as `Library` rather than `Java` (e.g. JDK
                        // classes loaded via Kotlin's classfile loader). Kotlin-source
                        // `<T : Any>` explicitly names `kotlin.Any` and is kept (remapped
                        // to `java.lang.Object`) to preserve the author's intent.
                        if (!originalWasKotlinAny) {
                            val mappedFq = TypeUtils.asFullyQualified(mapped)
                            if (mappedFq != null && "java.lang.Object" == mappedFq.fullyQualifiedName) {
                                continue
                            }
                        }
                        if (bounds == null) {
                            bounds = ArrayList()
                        }
                        bounds.add(mapped)
                    }
                }
                variance = when {
                    classifierSymbol.variance == Variance.INVARIANT -> {
                        if (bounds == null) GenericTypeVariable.Variance.INVARIANT else GenericTypeVariable.Variance.COVARIANT
                    }

                    classifierSymbol.variance == Variance.IN_VARIANCE && bounds != null -> {
                        GenericTypeVariable.Variance.CONTRAVARIANT
                    }

                    classifierSymbol.variance == Variance.OUT_VARIANCE && bounds != null -> {
                        GenericTypeVariable.Variance.COVARIANT
                    }

                    else -> GenericTypeVariable.Variance.INVARIANT
                }
            }
        } else if (type is ConeIntersectionType) {
            bounds = ArrayList(type.intersectedTypes.size)
            for (t: ConeTypeProjection in type.intersectedTypes) {
                bounds.add(type(t))
            }
        }
        gtv.unsafeSet(name, variance, bounds)
        }
    }

    @OptIn(SymbolInternals::class, DirectDeclarationsAccess::class, LookupTagInternals::class)
    private fun classType(type: Any, parent: Any?, signature: String): FullyQualified {
        val fqn = signatureBuilder.classSignature(type)
        var params: List<*>? = null
        val knownClass: FirClass? = when (type) {
            is FirClass -> type
            is FirResolvedQualifier -> {
                type.expandedAliasType(firSession)?.let { return classType(it, parent, signature) }
                if (type.typeArguments.isNotEmpty()) {
                    params = type.typeArguments
                }
                (type.namedClassSymbol(firSession) ?: return Unknown.getInstance()).fir
            }

            is ConeErrorType -> return Unknown.getInstance()
            is ConeClassLikeType -> {
                if (type.typeArguments.isNotEmpty()) {
                    params = type.typeArguments.toList()
                }
                when (val symbol = type.lookupTag.boundSymbol()) {
                    is FirTypeAliasSymbol ->
                        return classType(symbol.resolvedExpandedTypeRef.coneType, parent, signature)
                    is FirClassSymbol<*> -> symbol.fir
                    else -> null
                }
            }

            else -> throw UnsupportedOperationException("Unexpected classType: ${type.javaClass}")
        }
        // A tag the compiler never bound came out of binary metadata, so a class with no FirClass is a library's
        val clazz: Class = typeFactory.computeClass(
            fqn,
            knownClass?.let { classFlags(it) } ?: 0,
            knownClass?.let { mapKind(it.classKind) } ?: FullyQualified.Kind.Class,
            knownClass?.let { sourcePath(it) }
        ) { c ->
                val firClass = knownClass ?: run {
                    val loaded = (type as ConeClassLikeType).loadedClass() ?: return@computeClass
                    // Set before the members, which may lead back to this class and read its kind.
                    c.unsafeSet(classFlags(loaded), mapKind(loaded.classKind), fqn,
                        null, null, null, null, null, null, null)
                    loaded
                }
                var interfaces: MutableList<FullyQualified>? = null
                val superclassCandidates = ArrayList<Pair<FirTypeRef, FullyQualified>>(1)
                for (t in firClass.superTypeRefs) {
                    val superType = TypeUtils.asFullyQualified(type(t)) ?: continue
                    when (superType.kind) {
                        FullyQualified.Kind.Interface -> {
                            if (interfaces == null) {
                                interfaces = ArrayList()
                            }
                            interfaces.add(remapKotlinBuiltin(superType))
                        }

                        FullyQualified.Kind.Class -> if ("java.lang.Object" != signature) {
                            superclassCandidates.add(t to remapKotlinBuiltin(superType))
                        }

                        else -> {}
                    }
                }
                var supertype: FullyQualified? = null
                for ((ref, candidate) in superclassCandidates) {
                    // A stub of kind Class may stand for an interface, so the compiler decides. A class it
                    // cannot load could be either, and is left out.
                    val kind = if (superclassCandidates.size == 1 && !candidate.isBareStub()) ClassKind.CLASS
                    else (ref.coneType as? ConeClassLikeType)?.loadedClass()?.classKind
                    when (kind) {
                        ClassKind.CLASS -> supertype = candidate
                        ClassKind.INTERFACE -> {
                            if (interfaces == null) {
                                interfaces = ArrayList()
                            }
                            interfaces.add(candidate)
                        }

                        else -> {}
                    }
                }
                var declaringType: FullyQualified? = null
                if (!firClass.isLocal && firClass.symbol.classId.isNestedClass) {
                    val parentSymbol = firClass.symbol.classId.outerClassId!!.toSymbol(firSession)
                    if (parentSymbol != null) {
                        declaringType = TypeUtils.asFullyQualified(type(parentSymbol.fir))
                    }
                } else if (firClass.symbol.classId.isNestedClass) {
                    declaringType = TypeUtils.asFullyQualified(type(parent))
                }
                val properties: MutableList<FirProperty> = ArrayList(firClass.declarations.size)
                val javaFields: MutableList<FirJavaField> = ArrayList(firClass.declarations.size)
                val functions: MutableList<FirFunction> = ArrayList(firClass.declarations.size)
                val enumEntries: MutableList<FirEnumEntry> = ArrayList(firClass.declarations.size)
                for (declaration: FirDeclaration in firClass.declarations) {
                    if (declaration is FirProperty) {
                        if (declaration.source == null || declaration.source!!.kind !is KtFakeSourceElementKind) {
                            properties.add(declaration)
                        }
                    } else if (declaration is FirJavaField) {
                        javaFields.add(declaration)
                    } else if (declaration is FirNamedFunction) {
                        functions.add(declaration as FirFunction)
                    } else if (declaration is FirConstructor) {
                        if (firClass.classKind != ClassKind.ANNOTATION_CLASS) {
                            functions.add(declaration as FirFunction)
                        }
                    } else if (declaration is FirEnumEntry) {
                        enumEntries.add(declaration)
                    } else if (declaration is FirAnonymousInitializer) {
                        // TODO
                    } else if (declaration is FirField) {
                        // TODO
                    } else if (declaration !is FirRegularClass && declaration !is FirTypeAlias) {
                        throw UnsupportedOperationException("Unsupported FirDeclaration: ${declaration.javaClass.name}")
                    }
                }

                var fields: MutableList<Variable>? = null
                if (enumEntries.isNotEmpty()) {
                    fields = ArrayList(properties.size + enumEntries.size)
                    for (enumEntry: FirEnumEntry in enumEntries) {
                        fields.add(variableType(enumEntry, firClass))
                    }
                }
                if (properties.isNotEmpty()) {
                    if (fields == null) {
                        fields = ArrayList(properties.size)
                    }
                    for (property: FirProperty in properties) {
                        fields.add(variableType(property, firClass))
                    }
                }
                if (javaFields.isNotEmpty()) {
                    if (fields == null) {
                        fields = ArrayList(javaFields.size)
                    }
                    for (field: FirJavaField in javaFields) {
                        fields.add(variableType(field, firClass))
                    }
                }
                var methods: MutableList<Method>? = null
                if (functions.isNotEmpty()) {
                    methods = ArrayList(functions.size)
                    for (function: FirFunction in functions) {
                        val mt = methodDeclarationType(function, firClass)
                        methods.add(mt)
                    }
                }
                var typeParameters: MutableList<JavaType>? = null
                if (firClass.typeParameters.isNotEmpty()) {
                    typeParameters = ArrayList(firClass.typeParameters.size)
                    for (tParam in firClass.typeParameters) {
                        typeParameters.add(type(tParam))
                    }
                }
                c.unsafeSet(typeParameters,
                    supertype,
                    declaringType,
                    listAnnotations(firClass.annotations),
                    interfaces,
                    fields,
                    methods
                )
        }

        // The signature for a ConeClassLikeType may be aliases without type parameters.
        val typeArguments = params ?: knownClass?.typeParameters?.takeIf { it.isNotEmpty() }
        if (typeArguments != null && signature.contains("<")) {
            return typeFactory.computeParameterized(signature) { pt ->
                // Seed the Parameterized with its raw class before recursive lookups so
                // recursive resolution during typeParameter resolution observes a usable
                // base type rather than the all-null stub.
                pt.unsafeSet(clazz, null as List<JavaType>?)
                val typeParameters: MutableList<JavaType> = ArrayList(typeArguments.size)
                for (tp in typeArguments) {
                    typeParameters.add(type(tp))
                }
                pt.unsafeSet(clazz, typeParameters)
            }
        }
        return clazz
    }

    private fun classFlags(firClass: FirClass): Long {
        var flags = mapToFlagsBitmap(firClass.visibility, firClass.modality(), firClass.isStatic)
        when (firClass.classKind) {
            ClassKind.INTERFACE, ClassKind.ANNOTATION_CLASS -> {
                flags = flags or (1L shl 9)  // Interface
                flags = flags or (1L shl 10) // Abstract
                flags = flags and (1L shl 4).inv() // not Final
            }
            ClassKind.ENUM_CLASS -> {
                flags = flags or (1L shl 14) // Enum
            }
            else -> {}
        }
        if (firClass.symbol.classId.isNestedClass &&
            (firClass.classKind == ClassKind.INTERFACE || firClass.classKind == ClassKind.ANNOTATION_CLASS)) {
            flags = flags or (1L shl 3) // Static
        }
        return flags
    }

    // Null for a tag the compiler never resolved, which came out of binary metadata. That stores types
    // alias-expanded, so only a bound tag can name a typealias.
    @OptIn(LookupTagInternals::class)
    private fun ConeClassLikeLookupTag.boundSymbol(): FirClassLikeSymbol<*>? = when (this) {
        is ConeClassLikeLookupTagWithFixedSymbol -> symbol
        is ConeClassLikeLookupTagImpl -> boundSymbol?.takeIf { it.first === firSession }?.second
        else -> null
    }

    private fun FullyQualified.isBareStub(): Boolean =
        supertype == null && interfaces.isEmpty() && members.isEmpty() && methods.isEmpty()

    @OptIn(SymbolInternals::class)
    private fun ConeClassLikeType.loadedClass(): FirClass? = when (val symbol = toSymbol(firSession)) {
        is FirClassSymbol<*> -> symbol.fir
        is FirTypeAliasSymbol -> symbol.resolvedExpandedTypeRef.coneType.toRegularClassSymbol(firSession)?.fir
        else -> null
    }

    @OptIn(SymbolInternals::class, DirectDeclarationsAccess::class)
    fun methodDeclarationType(enumEntry: FirEnumEntry): Method? {
        val type = when (val fir = enumEntry.symbol.getContainingClassSymbol()?.fir) {
            is FirClass -> {
                when (val primary = fir.declarations.firstOrNull { it is FirPrimaryConstructor }) {
                    is FirPrimaryConstructor -> type(primary as FirFunction)
                    else -> null
                }
            }
            else -> null
        }
        return when (type) {
            is Method -> type
            else -> null
        }
    }

    fun methodDeclarationType(function: FirFunction, parent: Any?): Method {
        val signature = signatureBuilder.methodSignature(function, parent)
        return methodDeclarationType(function, parent, signature)
    }

    @OptIn(SymbolInternals::class)
    private fun methodDeclarationType(fir: FirFunction, parent: Any?, signature: String): Method {
        // A fake override's type is its declaration's, as in methodInvocationType.
        val function = fir.unwrapFakeOverrides()
        val paramNamesArr: kotlin.Array<String>? = if (function.valueParameters.isNotEmpty()) {
            kotlin.Array(function.valueParameters.size) { function.valueParameters[it].name.asString() }
        } else null
        var methodFlags = mapToFlagsBitmap(function.visibility, function.modality, function.isStatic || isFileFacadeMember(function.symbol))
        if (function.symbol is FirConstructorSymbol) {
            methodFlags = methodFlags and (1L shl 4).inv()
        }
        val parentClass = if (parent is FirRegularClass) parent else null
        val isPrivate = methodFlags and (1L shl 1) != 0L
        if (parentClass != null &&
            parentClass.classKind == ClassKind.INTERFACE &&
            !function.isStatic &&
            !isPrivate &&
            function.symbol !is FirConstructorSymbol) {
            methodFlags = methodFlags or (1L shl 10) // Abstract
            if (function.modality != Modality.ABSTRACT) {
                methodFlags = methodFlags or (1L shl 43) // Default
            }
        }
        val name = if (function.symbol is FirConstructorSymbol) "<constructor>" else methodName(function)
        val finalParamNames = paramNamesArr
        return typeFactory.methodFor(signature, {
            Method(
                    null, methodFlags, null, name,
                    null, finalParamNames, null, null, null, null, null)
        }) { method ->
            var parentType: JavaType? = when {
                function.symbol is FirConstructorSymbol -> type(function.returnTypeRef)
                function.dispatchReceiverType is ConeClassLikeType ->
                    asDeclaringType(function.dispatchReceiverType as ConeClassLikeType)
                function.dispatchReceiverType != null -> type(function.dispatchReceiverType!!)
                function.symbol.getOwnerLookupTag()?.toRegularClassSymbol(firSession)?.fir != null -> {
                    val fir = function.symbol.getOwnerLookupTag()!!.toRegularClassSymbol(firSession)!!.fir
                    TypeUtils.asFullyQualified(classType(fir, firFile, signatureBuilder.signature(fir)))
                }

                parent is FirRegularClass || parent != null -> type(parent)
                else -> type(firFile)
            }
            if (parentType is Method) {
                parentType = parentType.declaringType
            }
            if (parentType is Parameterized) {
                parentType = parentType.type
            }
            val resolvedDeclaringType = TypeUtils.asFullyQualified(parentType)
            // Only remap kotlin.* builtins to JVM FQNs for methods declared on Java-origin
            // classes (third-party Java libraries loaded as FirJavaClass). The Kotlin compiler's
            // FIR renders a Java method's `String` parameter as `kotlin.String` even though the
            // bytecode signature is `java.lang.String`; remapping puts the parser's output back
            // in line with the JVM signature so MethodMatcher patterns written against Java
            // FQNs match. Kotlin-declared methods are left alone — `kotlin.Any` there is the
            // author's intent, and Kotlin-aware matching belongs in KotlinTypeUtils.
            // Caller-supplied `parent` is the primary signal (covers the class-walk path); when
            // it isn't a FirJavaClass we fall back to the symbol's owning class. PsiElement-
            // Associations routes static method invocations through here with `parent` set to
            // the Enhancement-origin FIR wrapper rather than the FirJavaClass, so the fallback
            // is what catches that shape.
            val javaOwner = parent as? FirJavaClass
                ?: function.symbol.getOwnerLookupTag()?.toRegularClassSymbol(firSession)?.fir as? FirJavaClass
            val javaOrigin = javaOwner != null
            var returnType = if (javaOrigin) remapKotlinBuiltin(type(function.returnTypeRef)) else type(function.returnTypeRef)
            if (function.symbol is FirConstructorSymbol && returnType is Parameterized) {
                returnType = returnType.type
            }
            val parameterTypes: MutableList<JavaType>? = when {
                function.receiverParameter != null || function.valueParameters.isNotEmpty() -> {
                    ArrayList(function.valueParameters.size + (if (function.receiverParameter != null) 1 else 0))
                }

                else -> null
            }
            if (function.receiverParameter != null) {
                val rt = type(function.receiverParameter!!.typeRef)
                parameterTypes!!.add(if (javaOrigin) remapKotlinBuiltin(rt)!! else rt)
            }
            if (function.valueParameters.isNotEmpty()) {
                for (p in function.valueParameters) {
                    val t = type(p.returnTypeRef, function)
                    if (t != null) {
                        parameterTypes!!.add(if (javaOrigin) remapKotlinBuiltin(t)!! else t)
                    }
                }
            }
            val thrownExceptions = if (javaOrigin) {
                javaThrownExceptions(method, resolvedDeclaringType, javaOwner, name, parameterTypes)
            } else {
                throwsAnnotationExceptions(function.annotations)
            }
            method.unsafeSet(resolvedDeclaringType,
                returnType,
                parameterTypes, thrownExceptions, listAnnotations(function.annotations)
            )
        }
    }

    private fun methodDeclarationType(
        javaMethod: JavaMethod,
        declaringType: FullyQualified?
    ): Method? {
        val signature = signatureBuilder.javaMethodSignature(javaMethod)
        return methodDeclarationType(javaMethod, declaringType, signature)
    }

    private fun methodDeclarationType(
        javaMethod: JavaMethod,
        declaringType: FullyQualified?,
        signature: String
    ): Method? {
        // Resolve declaring type before computing so we don't strand a stub in the cache
        // when the resolution fails.
        val resolvedDeclaringType = declaringType ?: TypeUtils.asFullyQualified(type(javaMethod.containingClass))
        if (resolvedDeclaringType == null) {
            return null
        }
        val paramNamesArr: kotlin.Array<String>? = if (javaMethod.valueParameters.isNotEmpty()) {
            kotlin.Array(javaMethod.valueParameters.size) { i -> "arg$i" }
        } else null
        var defaultValues: MutableList<String>? = null
        if (javaMethod.annotationParameterDefaultValue != null) {
            if (javaMethod.annotationParameterDefaultValue!!.name != null) {
                defaultValues = ArrayList()
                defaultValues.add(javaMethod.annotationParameterDefaultValue!!.name!!.asString())
            }
        }
        var methodFlags = if (javaMethod is BinaryJavaMethod) {
            javaMethod.access.toLong()
        } else {
            convertToFlagsBitMap(
                javaMethod.visibility,
                javaMethod.isStatic,
                javaMethod.isFinal,
                javaMethod.isAbstract
            )
        }
        if (methodFlags and (1L shl 7) != 0L) {
            methodFlags = methodFlags and (1L shl 7).inv()
            methodFlags = methodFlags or (1L shl 34) // Varargs
        }
        val isPrivate = methodFlags and (1L shl 1) != 0L
        if (javaMethod.containingClass.isInterface && !javaMethod.isStatic && !isPrivate) {
            methodFlags = methodFlags or (1L shl 10) // Abstract
            if (!javaMethod.isAbstract) {
                methodFlags = methodFlags or (1L shl 43) // Default
            }
        }
        for (ann in javaMethod.annotations) {
            val classId = ann.classId
            if (classId != null && "java.lang.invoke.MethodHandle.PolymorphicSignature" == classId.asSingleFqName().asString()) {
                methodFlags = methodFlags or (1L shl 46) // SignaturePolymorphic
                break
            }
        }
        val finalParamNames = paramNamesArr
        val finalDefaultValues = defaultValues
        val finalMethodFlags = methodFlags
        return typeFactory.methodFor(signature, {
            Method(
                    null, finalMethodFlags, null, javaMethod.name.asString(),
                    null, finalParamNames, null, null, null, finalDefaultValues, null)
        }) { method ->
            val returnType = type(javaMethod.returnType)
            var parameterTypes: MutableList<JavaType>? = null
            if (javaMethod.valueParameters.isNotEmpty()) {
                parameterTypes = ArrayList(javaMethod.valueParameters.size)
                for (parameterSymbol: JavaValueParameter in javaMethod.valueParameters) {
                    val javaType = type(parameterSymbol.type)
                    parameterTypes.add(javaType)
                }
            }
            val exceptionTypes = javaThrownExceptions(
                method, resolvedDeclaringType, javaMethod.containingClass, javaMethod.name.asString(), parameterTypes
            )
            method.unsafeSet(resolvedDeclaringType,
                returnType,
                parameterTypes, exceptionTypes, listAnnotations(javaMethod.annotations)
            )
        }
    }

    fun methodInvocationType(fir: FirFunctionCall): Method? {
        if (fir.resolvedType is ConeErrorType) {
            return null
        }
        val signature = signatureBuilder.methodCallSignature(fir)
        return methodInvocationType(fir, signature)
    }

    @OptIn(SymbolInternals::class)
    fun methodInvocationType(function: FirFunctionCall, signature: String): Method? {
        // An error type satisfies any receiver type, so FIR binds `unknown.set(0, 'c')` and
        // `with(unknown) { set(0, 'c') }` to the `StringBuilder.set` extension.
        // javac leaves calls on an unresolved receiver unattributed.
        if (function.extensionReceiver?.resolvedType is ConeErrorType ||
            function.dispatchReceiver?.resolvedType is ConeErrorType) {
            return null
        }
        val sym = function.calleeReference.toResolvedBaseSymbol() ?: return null
        if (sym !is FirCallableSymbol<*>) {
            throw UnsupportedOperationException("Unsupported method symbol: ${sym.javaClass.name}")
        }
        // A member reached through a subtype resolves to a fake override whose dispatch receiver is the
        // subtype. The declaring class, flags, descriptor and `throws` clause belong to the declaration
        // it stands in for, as they do in Java.
        val declaration = sym.unwrapFakeOverrides()
        val receiver = if (sym is FirFunctionSymbol<*>) sym.receiverParameterSymbol else null
        val totalParams = if (sym is FirFunctionSymbol<*>) {
            sym.valueParameterSymbols.size + (if (receiver != null) 1 else 0)
        } else 0
        val paramNamesArr: kotlin.Array<String>? = if (totalParams > 0) {
            val arr = kotlin.Array(totalParams) { "" }
            var idx = 0
            if (receiver != null) {
                arr[idx++] = '$' + "this" + '$'
            }
            if (function.arguments.isNotEmpty() && sym is FirFunctionSymbol<*>) {
                for (p in sym.valueParameterSymbols) {
                    arr[idx++] = p.name.asString()
                }
            }
            // Trim if not all slots were filled (when arguments empty but valueParameters present)
            if (idx < totalParams) arr.copyOf(idx).requireNoNulls() else arr
        } else null
        var invocationFlags = when (declaration) {
            is FirConstructorSymbol -> mapToFlagsBitmap(declaration.visibility, declaration.modality, declaration.isStatic)
            is FirNamedFunctionSymbol -> mapToFlagsBitmap(declaration.visibility, declaration.modality, declaration.isStatic || isFileFacadeMember(declaration))
            else -> {
                throw UnsupportedOperationException("Unsupported method symbol: ${declaration.javaClass.name}")
            }
        }
        if (declaration is FirNamedFunctionSymbol) {
            val invocationContainer = declaration.containingClassLookupTag()?.toRegularClassSymbol(firSession)?.fir
            if (invocationContainer != null &&
                invocationContainer.classKind == ClassKind.INTERFACE &&
                !declaration.isStatic) {
                invocationFlags = invocationFlags or (1L shl 10) // Abstract
                if (declaration.modality != Modality.ABSTRACT) {
                    invocationFlags = invocationFlags or (1L shl 43) // Default
                }
            }
        }
        val name = when {
            sym is FirConstructorSymbol ||
                    sym is FirSyntheticFunctionSymbol && sym.origin == FirDeclarationOrigin.SamConstructor -> "<constructor>"

            else -> (sym as FirNamedFunctionSymbol).name.asString()
        }
        val finalParamNames = paramNamesArr
        val finalInvocationFlags = invocationFlags
        return typeFactory.methodFor(signature, {
            Method(
                    null, finalInvocationFlags, null, name,
                    null, finalParamNames, null, null, null, null, null)
        }) { method ->
            var paramTypes: MutableList<JavaType>? = if (paramNamesArr != null) ArrayList(paramNamesArr.size) else null
            var declaringType: FullyQualified? = null
            if (declaration is FirNamedFunctionSymbol) {
                if (declaration.dispatchReceiverType is ConeClassLikeType) {
                    declaringType = asDeclaringType(declaration.dispatchReceiverType as ConeClassLikeType)
                } else if (declaration.containingClassLookupTag() != null &&
                    declaration.containingClassLookupTag()!!.toRegularClassSymbol(firSession)?.fir != null
                ) {
                    declaringType = TypeUtils.asFullyQualified(
                        type(
                            declaration.containingClassLookupTag()!!.toRegularClassSymbol(firSession)!!.fir
                        )
                    )
                } else if (declaration.isFromLibrary) {
                    val source = declaration.fir.containerSource
                    if (source is JvmPackagePartSource) {
                        declaringType = libraryFacadeType(source)
                    } else if (!declaration.fir.origin.generated &&
                        !declaration.fir.origin.fromSupertypes &&
                        !declaration.fir.origin.fromSource
                    ) {
                        // No real declaring class — `kotlin.Library` was just a placeholder
                        // string, not an actual class.
                        declaringType = Unknown.getInstance()
                    }
                } else if (declaration.origin == FirDeclarationOrigin.SamConstructor) {
                    declaringType = when(val type = type(function.resolvedType)) {
                        is Class -> type
                        is Parameterized -> type.type
                        else -> Unknown.getInstance()
                    }
                } else {
                    declaringType = TypeUtils.asFullyQualified(type(declaration.getContainingFile()))
                }
            } else {
                declaringType = TypeUtils.asFullyQualified(type(function.resolvedType))
            }
            if (declaringType == null) {
                declaringType = TypeUtils.asFullyQualified(type(firFile))
            }
            // See methodDeclarationType: only remap for Java-origin methods so Kotlin-declared
            // signatures (e.g. `kotlin.io.ConsoleKt.println(kotlin.Any)`) are preserved.
            // The discriminator is the containing class FIR — Java-origin classes (third-party
            // Java libraries on the classpath) are loaded as FirJavaClass even when the
            // synthesized member FIR is FirConstructorImpl with an Enhancement origin.
            val javaOwner = declaration.containingClassLookupTag()?.toRegularClassSymbol(firSession)?.fir as? FirJavaClass
            val javaOrigin = javaOwner != null
            val returnType = if (javaOrigin) remapKotlinBuiltin(type(function.resolvedType)) else type(function.resolvedType)

            if (function.toResolvedCallableSymbol()?.receiverParameterSymbol != null) {
                if (paramTypes == null) paramTypes = ArrayList()
                val rt = type(function.toResolvedCallableSymbol()?.receiverParameterSymbol!!.fir.typeRef)
                paramTypes.add(if (javaOrigin) remapKotlinBuiltin(rt)!! else rt)
            }
            val paramToArg: Map<String, FirExpression>? =
                (function.argumentList as? FirResolvedArgumentList)?.mapping
                    ?.entries?.associate { (arg, param) -> param.name.asString() to arg }

            val callee = function.toResolvedCallableSymbol()?.fir as FirFunction
            val valueParams = callee.valueParameters
            val calleeParamTypes = ArrayList<JavaType>(valueParams.size)
            for (p in valueParams) {
                if (paramTypes == null) {
                    paramTypes = ArrayList()
                }
                val t = type(p.returnTypeRef)
                calleeParamTypes.add(t)
                if (t is GenericTypeVariable) {
                    val arg = paramToArg?.get(p.name.asString())
                    if (arg != null) {
                        val argType = type(arg.resolvedType, function)!!
                        paramTypes.add(if (javaOrigin) remapKotlinBuiltin(argType)!! else argType)
                    } else {
                        paramTypes.add(t)
                    }
                } else {
                    paramTypes.add(if (javaOrigin) remapKotlinBuiltin(t)!! else t)
                }
            }
            val thrownExceptions = if (javaOrigin) {
                // A `throws` lookup keys off the descriptor, so it takes the parameter types as declared,
                // before the substitution a fake override applies to them.
                val declaredParamTypes = if (declaration === sym) calleeParamTypes
                    else (declaration.fir as FirFunction).valueParameters.map { type(it.returnTypeRef) }
                javaThrownExceptions(method, declaringType, javaOwner, name, declaredParamTypes)
            } else {
                throwsAnnotationExceptions(callee.annotations)
            }
            method.unsafeSet(declaringType,
                returnType,
                paramTypes, thrownExceptions, listAnnotations(function.annotations)
            )
        }
    }

    /**
     * Kotlin builtins like kotlin.Any, kotlin.Annotation, kotlin.String, kotlin.Int, etc.
     * compile to specific JVM types (java.lang.Object, java.lang.annotation.Annotation, etc.).
     * The Java parser produces the JVM FQNs directly, so when Kotlin's FIR resolves a type to
     * a Kotlin builtin, we remap it to its JVM equivalent so cross-parser dedup can match them.
     */
    /**
     * Synthesize the enum `static T[] values()` method that the Java compiler generates
     * for every enum class. The Kotlin parser only sees source-declared methods, so
     * cross-parser dedup of enum types needs these added back.
     */
    private fun enumValuesMethod(declaringType: Class): Method {
        // ACC_PUBLIC | ACC_STATIC (matches the Java parser's output)
        val flags = 1L or (1L shl 3)
        val method = Method(
            null, flags, null, "values", null,
            null as MutableList<String>?,
            null as MutableList<JavaType>?,
            null as MutableList<JavaType>?,
            null as MutableList<FullyQualified>?,
            null as MutableList<String>?,
            null as MutableList<String>?
        )
        val array = Array(null, null, null)
        array.unsafeSet(declaringType, null)
        method.unsafeSet(
            declaringType, array as JavaType,
            null as MutableList<JavaType>?,
            null as MutableList<JavaType>?,
            null as MutableList<FullyQualified>?
        )
        return method
    }

    /**
     * Synthesize the enum `static T valueOf(String)` method that the Java compiler
     * generates for every enum class.
     */
    private fun enumValueOfMethod(declaringType: Class): Method {
        // ACC_PUBLIC | ACC_STATIC
        val flags = 1L or (1L shl 3)
        val method = Method(
            null, flags, null, "valueOf", null,
            mutableListOf("name"),
            null as MutableList<JavaType>?,
            null as MutableList<JavaType>?,
            null as MutableList<FullyQualified>?,
            null as MutableList<String>?,
            null as MutableList<String>?
        )
        val stringType: JavaType = reflectionTypeMapping.type(String::class.java)
        val params: MutableList<JavaType> = mutableListOf(stringType)
        method.unsafeSet(
            declaringType, declaringType as JavaType, params,
            null as MutableList<JavaType>?,
            null as MutableList<FullyQualified>?
        )
        return method
    }

    /**
     * Resolve a Kotlin cone type to its declaring-class form (always {@link FullyQualified}),
     * bypassing the primitive remap that {@link #type(Any?, Any?, String)} normally applies
     * to non-nullable kotlin primitives. Method declaring types are class instances even
     * when the receiver value is a JVM primitive — `kotlin.Char.toInt()` is a method on
     * the kotlin.Char class, not on the JVM `char` primitive.
     */
    private fun asDeclaringType(coneType: ConeClassLikeType): FullyQualified? {
        val signature = signatureBuilder.signature(coneType)
        return TypeUtils.asFullyQualified(classType(coneType, firFile, signature))
    }

    private fun kotlinPrimitiveFromFqn(fqn: String): Primitive? {
        return when (fqn) {
            "kotlin.Int" -> Primitive.Int
            "kotlin.Long" -> Primitive.Long
            "kotlin.Short" -> Primitive.Short
            "kotlin.Byte" -> Primitive.Byte
            "kotlin.Float" -> Primitive.Float
            "kotlin.Double" -> Primitive.Double
            "kotlin.Boolean" -> Primitive.Boolean
            "kotlin.Char" -> Primitive.Char
            "kotlin.Unit" -> Primitive.Void
            else -> null
        }
    }

    /**
     * Construct a JVM-style fully-qualified name for a binary Java class, where nested
     * classes are separated by `$` from their containing class. Kotlin's
     * `BinaryJavaClass.fqName` uses `.` throughout, which conflicts with the Java parser's
     * output and prevents nested classes (e.g. `java.util.Map$Entry`) from dedup-matching.
     */
    private fun toJvmFqn(type: BinaryJavaClass): String {
        val outer = type.outerClass
        if (outer != null) {
            return toJvmFqn(outer as BinaryJavaClass) + "$" + type.name.asString()
        }
        return type.fqName.asString()
    }

    /**
     * Convenience overload: apply [remapKotlinBuiltin] to any [JavaType], returning the
     * input unchanged when it is not a [FullyQualified]. Callers use this on method
     * parameter, receiver, return, and field types so Kotlin builtins (kotlin.String /
     * kotlin.Throwable / ...) surface as the JVM FQN the Java parser would produce.
     */
    private fun remapKotlinBuiltin(t: JavaType?): JavaType? {
        if (t == null) return null
        val fq = TypeUtils.asFullyQualified(t)
        return if (fq != null) remapKotlinBuiltin(fq) else t
    }

    private fun remapKotlinBuiltin(fq: FullyQualified): FullyQualified {
        // For a Parameterized (e.g. kotlin.Enum<Foo>) remap the underlying raw type but
        // keep the parameterization so we don't lose type argument information.
        if (fq is Parameterized) {
            val inner = fq.type
            val remappedInner = remapKotlinBuiltin(inner)
            if (remappedInner === inner) {
                return fq
            }
            val pt = Parameterized(null, null, null)
            pt.unsafeSet(remappedInner, fq.typeParameters)
            return pt
        }
        val javaFqn = when (fq.fullyQualifiedName) {
            "kotlin.Any" -> "java.lang.Object"
            "kotlin.Annotation" -> "java.lang.annotation.Annotation"
            "kotlin.Throwable" -> "java.lang.Throwable"
            "kotlin.Comparable" -> "java.lang.Comparable"
            "kotlin.CharSequence" -> "java.lang.CharSequence"
            "kotlin.Number" -> "java.lang.Number"
            "kotlin.String" -> "java.lang.String"
            "kotlin.Enum" -> "java.lang.Enum"
            // Kotlin translates meta-annotations read from Java class files into its own
            // kotlin.annotation.* equivalents. Remap to the Java names so cross-parser
            // dedup collapses them to a single instance.
            "kotlin.annotation.Retention" -> "java.lang.annotation.Retention"
            "kotlin.annotation.MustBeDocumented" -> "java.lang.annotation.Documented"
            "kotlin.annotation.Target" -> "java.lang.annotation.Target"
            "kotlin.annotation.Repeatable" -> "java.lang.annotation.Repeatable"
            else -> return fq
        }
        // Resolve via reflection so the remapped Java type goes through computeClass
        // (full body) rather than seeding a ShallowClass under the FQN. All of the
        // remap targets are bootstrap-loadable java.lang(.annotation) classes.
        val javaType = reflectionTypeMapping.type(java.lang.Class.forName(javaFqn))
        return when (javaType) {
            is Parameterized -> javaType.type
            is FullyQualified -> javaType
            // Shouldn't be reachable for the well-known remap targets above;
            // leaving the original Kotlin type unrewritten is the safe default.
            else -> fq
        }
    }

    /** The `throws` clause of a Java method or constructor, keyed by the erasure of [parameterTypes]. */
    private fun javaThrownExceptions(
        method: Method,
        declaringType: FullyQualified?,
        declaringClass: Any?,
        name: String,
        parameterTypes: List<JavaType>?
    ): MutableList<JavaType>? {
        val erased = parameterTypes?.map { erasedParameterName(it) } ?: emptyList()
        if (erased.any { it == null }) {
            return null
        }
        val listed = declaredMethod(declaringType, name, erased)
        // The class walk that builds the declaring type can list this method's own unfinished stub.
        if (listed != null && listed !== method) {
            return listed.thrownExceptions.toMutableList().ifEmpty { null }
        }
        val bytecodeName = if (name == "<constructor>") "<init>" else name
        val declared = when (declaringClass) {
            is JavaClass -> JavaThrownExceptions.of(declaringClass, bytecodeName, erased)
            is FirClass -> JavaThrownExceptions.of(declaringClass, bytecodeName, erased)
            else -> null
        } ?: return null
        var types: MutableList<JavaType>? = null
        for (internalName in declared) {
            val exception = type(ClassId.fromString(internalName.replace('$', '.')).constructClassLikeType())
            if (exception is Class) {
                if (types == null) {
                    types = ArrayList(declared.size)
                }
                types.add(exception)
            }
        }
        return types
    }

    private fun declaredMethod(declaringType: FullyQualified?, name: String, erased: List<String?>): Method? {
        val clazz = (declaringType as? Parameterized)?.type ?: declaringType as? Class ?: return null
        var match: Method? = null
        for (method in clazz.methods) {
            if (method.name == name && method.parameterTypes.size == erased.size &&
                method.parameterTypes.map { erasedParameterName(it) } == erased) {
                if (match != null) {
                    return null
                }
                match = method
            }
        }
        return match
    }

    /**
     * The JVM name a parameter type erases to, so that it lines up with the method descriptor a
     * `throws` lookup is keyed by. Null where the type carries too little to match on.
     */
    private fun erasedParameterName(type: JavaType?): String? = when (type) {
        is Primitive -> if (type == Primitive.None || type == Primitive.Null) null else type.keyword
        is Array -> erasedParameterName(type.elemType)?.plus("[]")
        is Parameterized -> if (type.type.fullyQualifiedName == "kotlin.Array") {
            // FIR renders a Java array parameter, a vararg's included, as `kotlin.Array<T>`.
            erasedParameterName(type.typeParameters.firstOrNull())?.plus("[]")
        } else {
            erasedParameterName(type.type)
        }

        is GenericTypeVariable -> type.bounds.firstOrNull()
            ?.let { erasedParameterName(it) } ?: "java.lang.Object"

        is FullyQualified -> {
            // FIR renders a Java parameter in Kotlin's vocabulary (`java.util.List` as
            // `kotlin.collections.MutableList`), while the descriptor holds the JVM name.
            val fqn = type.fullyQualifiedName
            KOTLIN_ARRAY_ERASURES[fqn] ?: run {
                val javaFqn = JavaToKotlinClassMap.mapKotlinToJava(FqNameUnsafe(fqn))
                    ?.asSingleFqName()?.asString() ?: fqn
                JavaThrownExceptions.normalize(javaFqn)
            }
        }

        else -> null
    }

    /**
     * The exceptions a Kotlin function lists in `@Throws`, which is what puts a `throws` clause on
     * the method it compiles to. A function without the annotation compiles to none.
     */
    private fun throwsAnnotationExceptions(annotations: List<FirAnnotation>): MutableList<JavaType>? {
        for (annotation in annotations) {
            if ("kotlin.jvm.Throws" != convertClassIdToFqn(annotation.annotationTypeRef.coneType.classId)) {
                continue
            }
            val types: MutableList<JavaType> = ArrayList(1)
            for (argument in annotation.argumentMapping.mapping.values) {
                collectClassReferences(argument, types)
            }
            return types.ifEmpty { null }
        }
        return null
    }

    /** The `Foo::class` references reachable from an annotation argument, however it is wrapped. */
    private fun collectClassReferences(expression: FirExpression, into: MutableList<JavaType>) {
        when (expression) {
            is FirGetClassCall -> {
                val referenced = type(expression.argument)
                if (referenced is FullyQualified) {
                    into.add(remapKotlinBuiltin(referenced))
                }
            }

            is FirVarargArgumentsExpression -> expression.arguments.forEach { collectClassReferences(it, into) }
            is FirCall -> expression.arguments.forEach { collectClassReferences(it, into) }
            else -> {}
        }
    }

    @OptIn(SymbolInternals::class)
    private fun resolvedNameReferenceType(type: FirResolvedNamedReference, parent: Any?, signature: String): JavaType? {
        return when (val sym = type.resolvedSymbol) {
            is FirBackingFieldSymbol -> type(sym.fir, parent, signature)
            is FirConstructorSymbol -> type(sym.fir, parent, signature)
            is FirEnumEntrySymbol -> type(sym.fir, parent, signature)
            is FirFieldSymbol -> type(sym.fir, parent, signature)
            is FirNamedFunctionSymbol -> type(sym.fir, parent, signature)
            is FirPropertySymbol -> type(sym.fir, parent, signature)
            is FirValueParameterSymbol -> type(sym.fir, parent, signature)
            else -> {
                null
            }
        }
    }

    private fun typeParameterType(type: FirTypeParameter, signature: String): JavaType {
        val name = type.name.asString()
        return typeFactory.computeGenericTypeVariable(signature, name, GenericTypeVariable.Variance.INVARIANT) { gtv ->
            var bounds: MutableList<JavaType>? = null
            var variance: GenericTypeVariable.Variance = GenericTypeVariable.Variance.INVARIANT
            val containerFromJava = type.containingDeclarationSymbol.origin is FirDeclarationOrigin.Java
            if (!(type.bounds.size == 1 && type.bounds[0] is FirImplicitNullableAnyTypeRef)) {
                bounds = ArrayList(type.bounds.size)
                for (bound: FirTypeRef in type.bounds) {
                    var boundType = type(bound)
                    val fq = TypeUtils.asFullyQualified(boundType)
                    val originalWasKotlinAny = fq != null && "kotlin.Any" == fq.fullyQualifiedName
                    if (originalWasKotlinAny) {
                        if (containerFromJava) {
                            continue
                        }
                        boundType = remapKotlinBuiltin(fq)
                    } else if (fq != null) {
                        boundType = remapKotlinBuiltin(fq)
                    }
                    if (!originalWasKotlinAny) {
                        val mappedFq = TypeUtils.asFullyQualified(boundType)
                        if (mappedFq != null && "java.lang.Object" == mappedFq.fullyQualifiedName) {
                            continue
                        }
                    }
                    bounds.add(boundType)
                }
                if (bounds.isEmpty()) {
                    bounds = null
                } else if (type.variance == Variance.IN_VARIANCE) {
                    variance = GenericTypeVariable.Variance.CONTRAVARIANT
                } else {
                    variance = GenericTypeVariable.Variance.COVARIANT
                }
            }
            gtv.unsafeSet(name, variance, bounds)
        }
    }

    fun variableType(variable: FirVariable, parent: Any?): Variable {
        val signature = signatureBuilder.variableSignature(variable, parent)
        return variableType(variable, parent, signature)
    }

    @OptIn(SymbolInternals::class)
    fun variableType(variable: FirVariable, parent: Any?, signature: String): Variable {
        var variableFlags = mapToFlagsBitmap(variable.visibility, variable.modality, variable.isStatic || isFileFacadeMember(variable.symbol))
        if (variable is FirEnumEntry) {
            variableFlags = variableFlags or (1L shl 14) // Enum
        }
        val resolvedName = variableName(variable.name.asString())
        return typeFactory.variableFor(signature) {
            val vt = Variable(null, variableFlags, resolvedName, null, null, null)
            val annotations = listAnnotations(variable.annotations)
            var declaringType: JavaType? = null
            when {
                variable.symbol.dispatchReceiverType != null -> {
                    declaringType = type(variable.symbol.dispatchReceiverType)
                }

                variable.symbol.getContainingClassSymbol() != null -> {
                    if (variable.symbol.getContainingClassSymbol() !is FirAnonymousObjectSymbol) {
                        declaringType = type(variable.symbol.getContainingClassSymbol()!!.fir)
                    }
                }

                isFileFacadeMember(variable.symbol) -> {
                    val source = variable.containerSource
                    declaringType = if (source is JvmPackagePartSource) {
                        libraryFacadeType(source)
                    } else {
                        TypeUtils.asFullyQualified(type(variable.symbol.getContainingFile() ?: firFile))
                    }
                }

                initializerScope(parent) != null -> {
                    declaringType = initializerType(initializerScope(parent)!!)
                }

                parent is FirClass -> {
                    declaringType = type(parent)
                }

                parent is FirFunction -> {
                    declaringType = methodDeclarationType(parent, null)
                }

                else -> declaringType = TypeUtils.asFullyQualified(type(firFile))
            }

            if (declaringType is Parameterized) {
                declaringType = declaringType.type
            }

            // See methodDeclarationType: only remap for Java-origin variables (e.g. fields read
            // from a Java class file) so Kotlin properties keep their author-intended types.
            val typeRef = if (variable is FirJavaField) {
                remapKotlinBuiltin(type(variable.returnTypeRef))
            } else {
                type(variable.returnTypeRef)
            }
            vt.unsafeSet(declaringType!!, typeRef, annotations)
            vt
        }
    }

    @OptIn(SymbolInternals::class)
    private fun javaElement(type: JavaElement, signature: String): JavaType? {
        return when (type) {
            is JavaArrayType -> javaArrayType(type, signature)
            is JavaPrimitiveType -> javaPrimitiveType(type)
            is JavaClassifierType -> javaClassType(type, signature)
            is BinaryJavaAnnotation -> type(type.classId.constructClassLikeType(), firFile, signature)
            is BinaryJavaClass -> javaClassType(type, signature)
            is BinaryJavaTypeParameter -> javaTypeParameter(type, signature)
            is JavaWildcardType -> javaWildCardType(type, signature)
            else -> null
        }
    }

    private fun javaArrayType(type: JavaArrayType, signature: String): JavaType {
        return typeFactory.arrayFor(signature) {
            val arrayType = Array(null, null, null)
            val classType = type(type.componentType)
            arrayType.unsafeSet(classType, null)
            arrayType
        }
    }

    private fun javaClassType(type: JavaClassifier, signature: String): JavaType {
        if (type !is BinaryJavaClass) {
            throw UnsupportedOperationException("Unsupported JavaClassifier: ${type.javaClass.name}")
        }
        val fqn = toJvmFqn(type)
        var flags = type.access.toLong()
        if (type.isInterface || type.isAnnotationType) {
            flags = flags or (1L shl 9)  // Interface
            flags = flags or (1L shl 10) // Abstract
            flags = flags and (1L shl 4).inv() // not Final
        }
        if (type.isEnum) {
            flags = flags or (1L shl 14) // Enum
        }
        if (fqn.contains('$') && (type.isInterface || type.isAnnotationType)) {
            flags = flags or (1L shl 3) // Static
        }
        val kind = when {
            type.isAnnotationType -> FullyQualified.Kind.Annotation
            type.isEnum -> FullyQualified.Kind.Enum
            type.isInterface -> FullyQualified.Kind.Interface
            type.isRecord -> FullyQualified.Kind.Record
            else -> FullyQualified.Kind.Class
        }
        val clazz: Class = typeFactory.computeClass(fqn, flags, kind) { c ->
            var supertype: FullyQualified? = null
            var interfaces: MutableList<FullyQualified>? = null
            for (classifierSupertype: JavaClassifierType in type.supertypes) {
                if (classifierSupertype.classifier is JavaClass) {
                    if ((classifierSupertype.classifier as JavaClass?)!!.isInterface) {
                        if (interfaces == null) {
                            interfaces = ArrayList()
                        }
                        interfaces.add(type(classifierSupertype) as FullyQualified)
                    } else if ("java.lang.Object" != fqn) {
                        supertype = type(classifierSupertype) as FullyQualified
                    }
                }
            }
            var owner: FullyQualified? = null
            if (type.outerClass != null) {
                owner = TypeUtils.asFullyQualified(type(type.outerClass))
            }
            var fields: MutableList<Variable>? = null
            if (type.fields.isNotEmpty()) {
                fields = ArrayList(type.fields.size)
                for (field: JavaField in type.fields) {
                    if (fqn == "java.lang.String" && field.name.asString() == "serialPersistentFields") {
                        continue
                    }
                    fields.add(javaVariableType(field, c))
                }
            }
            var methods: MutableList<Method>? = null
            if (type.methods.isNotEmpty()) {
                methods = ArrayList(type.methods.size)
                for (method: JavaMethod in type.methods) {
                    val mt = methodDeclarationType(method, c)
                    if (mt != null) {
                        methods.add(mt)
                    }
                }
            }
            if (type.constructors.isNotEmpty()) {
                for (method: JavaConstructor in type.constructors) {
                    if (method is BinaryJavaConstructor) {
                        if (methods == null) {
                            methods = ArrayList()
                        }
                        if (method.access.toLong() and ((1 shl 12).toLong() or (1L shl 31) or (1L shl 37) or (1 shl 29).toLong()) == 0L) {
                            val ms = javaConstructorType(method, c)
                            if (ms != null) {
                                methods.add(ms)
                            }
                        }
                    }
                }
            }
            if (type.isEnum) {
                if (methods == null) {
                    methods = ArrayList()
                }
                methods.add(enumValuesMethod(c))
                methods.add(enumValueOfMethod(c))
            }
            var typeParameters: MutableList<JavaType>? = null
            if (type.typeParameters.isNotEmpty()) {
                typeParameters = ArrayList(type.typeParameters.size)
                for (typeArgument: JavaTypeParameter in type.typeParameters) {
                    typeParameters.add(type(typeArgument))
                }
            }
            c.unsafeSet(typeParameters,
                supertype,
                owner,
                listAnnotations(type.annotations),
                interfaces,
                fields,
                methods
            )
        }
        if (type.typeParameters.isNotEmpty()) {
            return typeFactory.computeParameterized(signature) { pt ->
                // Seed the Parameterized with its raw class before recursive lookups so
                // typeParameter resolution observes a usable base type rather than the
                // all-null stub. Without this, cycles through members that reference
                // this same class resolve through a partially-initialized cache entry.
                pt.unsafeSet(clazz, null as List<JavaType>?)
                val typeParameters: MutableList<JavaType> = ArrayList(type.typeParameters.size)
                for (typeArgument: JavaTypeParameter in type.typeParameters) {
                    typeParameters.add(type(typeArgument))
                }
                pt.unsafeSet(clazz, typeParameters)
            }
        }
        return clazz
    }

    private fun javaClassType(type: JavaClassifierType, signature: String): JavaType? {
        // When the classifier is a type parameter (e.g. the `S` return type on a method
        // declared with `<S extends BaseStream<T, S>>`), resolving it gives a
        // GenericTypeVariable rather than a FullyQualified. A JavaClassifierType whose
        // classifier is a type parameter can never be parameterized in its own right
        // (type parameters don't take type arguments), so return the GTV directly —
        // otherwise we fall through to a null FullyQualified and the enclosing
        // `type()` returns Unknown, which breaks F-bounded generic resolution.
        if (type.classifier is JavaTypeParameter && type.typeArguments.isEmpty()) {
            return type(type.classifier!!)
        }
        var clazz : FullyQualified? = if (type.classifier != null) {
            TypeUtils.asFullyQualified(type(type.classifier!!))
        } else {
            // No classifier symbol — the JavaClassifierType is unresolved.
            // Synthesize a canonical Class for the FQN we do have so the
            // enclosing Parameterized has a stable raw class.
            typeFactory.computeClass(type.classifierQualifiedName, Flag.Public.getBitMask(), FullyQualified.Kind.Class) {
                // Classifier unresolved — body is not enumerable.
            }
        }

        if (type.typeArguments.isNotEmpty()) {
            if (clazz is Parameterized) {
                clazz = clazz.type
            }
            val rawClass = clazz
            return typeFactory.computeParameterized(signature) { pt ->
                // Seed the Parameterized with its raw class before recursive lookups so
                // typeArgument resolution observes a usable base type rather than `Unknown`.
                pt.unsafeSet(rawClass, null as List<JavaType>?)
                val typeParameters: MutableList<JavaType> = ArrayList(type.typeArguments.size)
                for (typeArgument: org.jetbrains.kotlin.load.java.structure.JavaType? in type.typeArguments) {
                    typeParameters.add(type(typeArgument))
                }
                pt.unsafeSet(rawClass, typeParameters)
            }
        }
        if (clazz is Parameterized) {
            clazz = clazz.type
        }
        return clazz
    }

    private fun javaConstructorType(
        constructor: JavaConstructor,
        declaringType: FullyQualified?
    ): Method? {
        val signature = signatureBuilder.javaConstructorSignature(constructor)
        // Resolve declaring type before computing so we don't strand a stub in the cache
        // when the resolution fails.
        var resolvedDeclaringType: FullyQualified? = declaringType
            ?: TypeUtils.asFullyQualified(type(constructor.containingClass))
        if (resolvedDeclaringType == null) {
            return null
        }
        // The Java parser uses the raw Class (not its Parameterized form) as both the
        // declaringType and returnType of a constructor.
        if (resolvedDeclaringType is Parameterized) {
            resolvedDeclaringType = resolvedDeclaringType.type
        }
        val finalDeclaringType: FullyQualified = resolvedDeclaringType
        val paramNamesArr: kotlin.Array<String>? = if (constructor.valueParameters.isNotEmpty()) {
            kotlin.Array(constructor.valueParameters.size) { i -> "arg$i" }
        } else null
        var constructorFlags = if (constructor is BinaryJavaConstructor) {
            constructor.access.toLong()
        } else {
            convertToFlagsBitMap(
                constructor.visibility,
                constructor.isStatic,
                constructor.isFinal,
                constructor.isAbstract
            )
        }
        if (constructorFlags and (1L shl 7) != 0L) {
            constructorFlags = constructorFlags and (1L shl 7).inv()
            constructorFlags = constructorFlags or (1L shl 34)
        }
        constructorFlags = constructorFlags and (1L shl 4).inv()
        val finalParamNames = paramNamesArr
        val finalConstructorFlags = constructorFlags
        return typeFactory.methodFor(signature, {
            Method(
                    null, finalConstructorFlags, null, "<constructor>",
                    null, finalParamNames, null, null, null, null, null)
        }) { method ->
            var parameterTypes: MutableList<JavaType>? = null
            if (constructor.valueParameters.isNotEmpty()) {
                parameterTypes = ArrayList(constructor.valueParameters.size)
                for (parameterSymbol: JavaValueParameter in constructor.valueParameters) {
                    val javaType = type(parameterSymbol.type)
                    parameterTypes.add(javaType)
                }
            }
            val exceptionTypes =
                javaThrownExceptions(
                    method, finalDeclaringType, constructor.containingClass, "<constructor>", parameterTypes
                )
            method.unsafeSet(finalDeclaringType,
                finalDeclaringType,
                parameterTypes, exceptionTypes, listAnnotations(constructor.annotations)
            )
        }
    }

    private fun javaPrimitiveType(type: JavaPrimitiveType): JavaType {
        return when (type.type) {
            PrimitiveType.BOOLEAN -> Primitive.Boolean
            PrimitiveType.BYTE -> Primitive.Byte
            PrimitiveType.CHAR -> Primitive.Char
            PrimitiveType.DOUBLE -> Primitive.Double
            PrimitiveType.FLOAT -> Primitive.Float
            PrimitiveType.INT -> Primitive.Int
            PrimitiveType.LONG -> Primitive.Long
            PrimitiveType.SHORT -> Primitive.Short
            null -> Primitive.Void
        }
    }

    private fun javaTypeParameter(type: JavaTypeParameter, signature: String): JavaType {
        val name = type.name.asString()
        return typeFactory.computeGenericTypeVariable(signature, name, GenericTypeVariable.Variance.INVARIANT) { gtv ->
            var bounds: List<JavaType>? = null
            if (type.upperBounds.size == 1) {
                val mappedBound = type(type.upperBounds.toTypedArray()[0])
                if (mappedBound !is FullyQualified ||
                    ("java.lang.Object" != mappedBound.fullyQualifiedName && "kotlin.Any" != mappedBound.fullyQualifiedName)) {
                    bounds = listOf(mappedBound)
                }
            } else {
                bounds = ArrayList(type.upperBounds.size)
                for (bound: org.jetbrains.kotlin.load.java.structure.JavaType in type.upperBounds) {
                    bounds.add(type(bound))
                }
            }
            gtv.unsafeSet(name,
                if (bounds == null) GenericTypeVariable.Variance.INVARIANT else GenericTypeVariable.Variance.COVARIANT,
                bounds
            )
        }
    }

    private fun javaWildCardType(type: JavaWildcardType, signature: String): JavaType {
        val name = "?"
        return typeFactory.computeGenericTypeVariable(signature, name, GenericTypeVariable.Variance.INVARIANT) { gtv ->
            var variance = GenericTypeVariable.Variance.INVARIANT
            var bounds: MutableList<JavaType>? = null
            if (type.bound != null) {
                variance = if (type.isExtends) {
                    GenericTypeVariable.Variance.COVARIANT
                } else {
                    GenericTypeVariable.Variance.CONTRAVARIANT
                }
                val bound = type(type.bound)
                if (bound !is FullyQualified || bound.fullyQualifiedName != "java.lang.Object") {
                    bounds = ArrayList(1)
                    bounds.add(bound)
                }
            }
            gtv.unsafeSet(name, variance, bounds)
        }
    }

    private fun javaVariableType(javaField: JavaField, owner: JavaType?): Variable {
        val signature = signatureBuilder.javaVariableSignature(javaField)
        val varFlags = convertToFlagsBitMap(javaField.visibility, javaField.isStatic, javaField.isFinal, javaField.isAbstract)
        val resolvedName = variableName(javaField.name.asString())
        return typeFactory.variableFor(signature) {
            val variable = Variable(null, varFlags, resolvedName, null, null, null)
            var resolvedOwner: JavaType? = owner
            if (owner == null) {
                resolvedOwner = TypeUtils.asFullyQualified(type(javaField.containingClass))
                assert(resolvedOwner != null)
            }
            variable.unsafeSet(resolvedOwner!!, type(javaField.type), listAnnotations(javaField.annotations))
            variable
        }
    }

    private fun listAnnotations(firAnnotations: List<FirAnnotation>): MutableList<FullyQualified>? {
        var annotations: MutableList<FullyQualified>? = null
        for (firAnnotation in firAnnotations) {
            // A plain FirAnnotation was read from a class file, so it survived compilation.
            if (firAnnotation is FirAnnotationCall && isSourceRetention(firAnnotation)) {
                continue
            }
            val fq = TypeUtils.asFullyQualified(type(firAnnotation))
            if (fq != null) {
                if (annotations == null) {
                    annotations = ArrayList()
                }
                annotations.add(remapKotlinBuiltin(fq))
            }
        }
        return annotations
    }

    private fun listAnnotations(javaAnnotations: Collection<JavaAnnotation>): List<FullyQualified>? {
        var annotations: MutableList<FullyQualified>? = null
        for (javaAnnotation: JavaAnnotation in javaAnnotations) {
            val fq = TypeUtils.asFullyQualified(type(javaAnnotation))
            if (fq != null) {
                if (annotations == null) {
                    annotations = ArrayList()
                }
                annotations.add(remapKotlinBuiltin(fq))
            }
        }
        return annotations
    }

    @OptIn(SymbolInternals::class)
    private fun isSourceRetention(annotation: FirAnnotationCall): Boolean {
        // An annotation whose class cannot be resolved is left out too.
        val fir = annotation.annotationTypeRef.toRegularClassSymbol(firSession)?.fir ?: return true
        for (ann in fir.annotations) {
            if ("kotlin.annotation.Retention" == convertClassIdToFqn(ann.annotationTypeRef.coneType.classId)) {
                for (v in ann.argumentMapping.mapping.values) {
                    if (v is FirQualifiedAccessExpression && v.calleeReference is FirResolvedNamedReference && (v.calleeReference as FirResolvedNamedReference).name.asString() == "SOURCE") {
                        return true
                    }
                }
            }
        }
        return false
    }

    private fun mapKind(kind: ClassKind): FullyQualified.Kind {
        return when (kind) {
            ClassKind.INTERFACE -> FullyQualified.Kind.Interface
            ClassKind.ENUM_CLASS -> FullyQualified.Kind.Enum
            // ClassKind.ENUM_ENTRY is compiled to a class.
            ClassKind.ENUM_ENTRY -> FullyQualified.Kind.Class
            ClassKind.ANNOTATION_CLASS -> FullyQualified.Kind.Annotation
            else -> FullyQualified.Kind.Class
        }
    }

    private fun initializerType(scope: FirDeclaration): Method =
        typeFactory.methodFor(signatureBuilder.initializerSignature(scope), {
            Method(null, 0, null, "", null, null as kotlin.Array<String>?, null, null, null, null, null)
        }) { method ->
            var declaringType = type(initializerContainer(scope) ?: firFile)
            if (declaringType is Parameterized) {
                declaringType = declaringType.type
            }
            method.unsafeSet(TypeUtils.asFullyQualified(declaringType), Primitive.Void, null as List<JavaType>?, null, null)
        }

    /**
     * A [JvmPackagePartSource] carries only the JVM facade class name, with no FIR class to route through.
     * The synthesized class lets MethodMatcher and FQN lookups work, though its members can't be enumerated.
     */
    private fun libraryFacadeType(source: JvmPackagePartSource): FullyQualified =
        typeFactory.computeClass(source.facadeFqn, Flag.Public.getBitMask(), FullyQualified.Kind.Class) {}

    private fun mapToFlagsBitmap(visibility: Visibility, modality: Modality?, isStatic: Boolean): Long {
        var bitMask: Long = 0
        when (visibility.name.lowercase()) {
            "public" -> bitMask += 1L
            "private", "private_to_this" -> bitMask += 1L shl 1
            "protected", "protected_and_package" -> bitMask += 1L shl 2
            "protected_static" -> {
                bitMask += 1L shl 2
                bitMask += 1L shl 3 // static
            }
            "internal", "package", "local" -> {}
            else -> throw UnsupportedOperationException("Unsupported visibility: ${visibility.name.lowercase()}")
        }
        if (modality != null) {
            bitMask += when (modality.name.lowercase()) {
                "final" -> 1L shl 4
                "abstract" -> 1L shl 10
                "sealed" -> 1L shl 62
                "open" -> 0
                else -> throw UnsupportedOperationException("Unsupported modality: ${modality.name.lowercase()}")
            }
        }
        if (isStatic) {
            bitMask += 1L shl 3
        }
        return bitMask
    }

    private fun convertToFlagsBitMap(
        visibility: Visibility,
        isStatic: Boolean,
        isFinal: Boolean,
        isAbstract: Boolean
    ): Long {
        var bitMask: Long = 0
        when (visibility.name) {
            "public" -> bitMask += 1L
            "private" -> bitMask += 1L shl 1
            "protected" -> bitMask += 1L shl 2
            "internal" -> {}
            else -> {}
        }
        if (isStatic) {
            bitMask += 1L shl 3
        }
        if (isFinal) {
            bitMask += 1L shl 4
        }
        if (isAbstract) {
            bitMask += 1L shl 10
        }
        return bitMask
    }

    fun primitive(type: FirElement): Primitive {
        return when (type) {
            is FirLiteralExpression -> {
                // An unsigned kind takes the next wider signed primitive, which holds its whole
                // range. A ULong above Long.MAX_VALUE keeps its bits, as Java's 0xFFFFFFFFFFFFFFFFL is -1.
                when (type.kind) {
                    ConstantValueKind.Boolean -> Primitive.Boolean
                    ConstantValueKind.Byte -> Primitive.Byte
                    ConstantValueKind.Char -> Primitive.Char
                    ConstantValueKind.Double -> Primitive.Double
                    ConstantValueKind.Float -> Primitive.Float
                    ConstantValueKind.Int, ConstantValueKind.IntegerLiteral, ConstantValueKind.UnsignedShort -> Primitive.Int

                    ConstantValueKind.Long, ConstantValueKind.UnsignedInt, ConstantValueKind.UnsignedIntegerLiteral,
                    ConstantValueKind.UnsignedLong -> Primitive.Long
                    ConstantValueKind.Null -> Primitive.Null
                    ConstantValueKind.Short, ConstantValueKind.UnsignedByte -> Primitive.Short
                    ConstantValueKind.String -> Primitive.String
                    ConstantValueKind.Error -> Primitive.None
                }
            }

            else -> {
                Primitive.None
            }
        }
    }
}

/**
 * Top-level functions and properties compile to static members of the file's JVM facade class.
 */
@OptIn(SymbolInternals::class)
internal fun isFileFacadeMember(symbol: FirCallableSymbol<*>): Boolean =
    (symbol is FirNamedFunctionSymbol && symbol.origin != FirDeclarationOrigin.SamConstructor || symbol is FirPropertySymbol) &&
            !symbol.isLocal &&
            symbol.dispatchReceiverType == null &&
            symbol.containingClassLookupTag() == null &&
            symbol.fir.isScriptTopLevelDeclaration != true

/**
 * An init block or a property initializer has no method of its own, so its locals are owned by a nameless `void()`
 * method of the class, as the Java parsers do for a local of an initializer block. Owning them by the class would make
 * them indistinguishable from the class's fields.
 */
internal fun initializerScope(parent: Any?): FirDeclaration? =
    parent as? FirAnonymousInitializer ?: parent as? FirProperty

/**
 * The class declaring an init block or property, or null for a top-level property.
 */
@OptIn(SymbolInternals::class)
internal fun initializerContainer(scope: FirDeclaration): FirClass? = when (scope) {
    is FirAnonymousInitializer -> (scope.containingDeclarationSymbol as? FirClassSymbol<*>)?.fir
    is FirProperty -> scope.symbol.getContainingClassSymbol()?.fir as? FirClass
    else -> null
}

internal fun FirBasedSymbol<*>.getContainingFile() =
    when (this) {
        is FirCallableSymbol<*> -> moduleData.session.firProvider.getFirCallableContainerFile(this)
        is FirClassLikeSymbol<*> -> moduleData.session.firProvider.getFirClassifierContainerFileIfAny(this)
        else -> null
    }
