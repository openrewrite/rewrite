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
package org.openrewrite.kotlin.internal

import org.jetbrains.kotlin.KtRealPsiSourceElement
import org.jetbrains.kotlin.builtins.StandardNames
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.FirPackageDirective
import org.jetbrains.kotlin.fir.declarations.*
import org.jetbrains.kotlin.fir.declarations.impl.FirDefaultPropertySetter
import org.jetbrains.kotlin.fir.declarations.utils.classId
import org.jetbrains.kotlin.fir.declarations.utils.nameOrSpecialName
import org.jetbrains.kotlin.fir.expressions.*
import org.jetbrains.kotlin.fir.expressions.impl.FirElseIfTrueCondition
import org.jetbrains.kotlin.fir.expressions.impl.FirSingleExpressionBlock
import org.jetbrains.kotlin.fir.psi
import org.jetbrains.kotlin.fir.references.FirErrorNamedReference
import org.jetbrains.kotlin.fir.references.FirReference
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference
import org.jetbrains.kotlin.fir.references.resolved
import org.jetbrains.kotlin.fir.resolve.calls.FirSyntheticFunctionSymbol
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.resolve.toSymbol
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.*
import org.jetbrains.kotlin.fir.types.*
import org.jetbrains.kotlin.fir.visitors.FirDefaultVisitor
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.psi
import org.jetbrains.kotlin.psi.*
import org.openrewrite.java.tree.JavaType
import org.openrewrite.kotlin.KotlinTypeMapping
import java.util.IdentityHashMap

class PsiElementAssociations(val typeMapping: KotlinTypeMapping, val file: FirFile) {

    private val elementMap: MutableMap<PsiElement, MutableList<FirInfo>> = HashMap()
    private val typeMap: MutableMap<PsiElement, ConeTypeProjection> = HashMap()
    private val callsByCallee: MutableMap<FirReference, FirFunctionCall> = IdentityHashMap()

    @OptIn(SymbolInternals::class)
    fun initialize() {
        var depth = 0
        object : FirDefaultVisitor<Unit, MutableMap<PsiElement, MutableList<FirInfo>>>() {
            override fun visitElement(element: FirElement, data: MutableMap<PsiElement, MutableList<FirInfo>>) {
                if (element.source != null && element.source.psi != null) {
                    val psiElement = element.source!!.psi!!
                    val firInfo = FirInfo(element, depth)
                    data.computeIfAbsent(psiElement) { ArrayList() } += firInfo
                }
                if (element is FirFunctionCall) {
                    callsByCallee[element.calleeReference] = element
                }
                depth++
                element.acceptChildren(this, data)
                if (element is FirResolvedTypeRef) {
                    // Do not visit FirUserTypeRef, since it's not mappable to a type.
                    if (element.delegatedTypeRef != null && element.delegatedTypeRef !is FirUserTypeRef) {
                        // not sure why this isn't taken care of by `FirResolvedTypeRefImpl#acceptChildren()`
                        element.delegatedTypeRef?.accept(this, data)
                    }
                }
                depth--
            }

            override fun visitResolvedTypeRef(
                resolvedTypeRef: FirResolvedTypeRef,
                data: MutableMap<PsiElement, MutableList<FirInfo>>
            ) {
                super.visitResolvedTypeRef(resolvedTypeRef, data)
                val psiType = resolvedTypeRef.psi
                if (psiType is KtTypeReference && (psiType.parent as? KtParameter)?.isVarArg == true) {
                    // `vararg x: T` has the type `Array<out T>`, but the source names only `T`
                    val elementType = resolvedTypeRef.coneType.arrayElementType()
                    if (elementType != null) {
                        visitType(elementType, psiType, data)
                        typeMap[psiType] = elementType
                    }
                } else if (resolvedTypeRef.psi is KtTypeReference) {
                    if (resolvedTypeRef.coneType is ConeClassLikeType) {
                        if (resolvedTypeRef.coneType.typeArguments.isNotEmpty() && resolvedTypeRef.psi is KtTypeReference) {
                            visitType(resolvedTypeRef.coneType, resolvedTypeRef.psi as KtTypeReference, data)
                        }
                    } else if (resolvedTypeRef.coneType is ConeTypeParameterType) {
                        visitType(resolvedTypeRef.coneType, resolvedTypeRef.psi as KtTypeReference, data)
                    }
                }
            }

            private fun visitType(firType: ConeTypeProjection, psiType: KtTypeReference,
                                  data: MutableMap<PsiElement, MutableList<FirInfo>>) {
                if (firType is ConeClassLikeType) {
                    mapParents(firType.classId, PsiTreeUtil.findChildOfType(psiType, KtUserType::class.java), data)
                    for (s in firType.attributes) {
                        if (s is CustomAnnotationTypeAttribute && s.annotations.isNotEmpty()) {
                            for (ann in s.annotations) {
                                ann.accept(this, data)
                            }
                        }
                    }
                    val psiTypeArguments = psiType.typeElement!!.typeArgumentsAsTypes
                    if (psiTypeArguments.size != firType.typeArguments.size) {
                        return
                    }

                    for ((index, typeArgument) in firType.typeArguments.withIndex()) {
                        val psiTypeArgument = psiTypeArguments[index] ?: continue
                        visitType(typeArgument, psiTypeArgument, data)
                        when (typeArgument) {
                            // ConeTypeProjection In and Out are generic types defined by keywords.
                            // The bound is set in the map so that the GenericTypeVariable isn't returned by type mapping.
                            is ConeKotlinTypeProjectionIn -> typeMap[psiTypeArgument] = typeArgument.type
                            is ConeKotlinTypeProjectionOut -> typeMap[psiTypeArgument] = typeArgument.type
                            else -> typeMap[psiTypeArgument] = typeArgument
                        }
                    }
                } else {
                    when (firType) {
                        // ConeTypeProjection In and Out are generic types defined by keywords.
                        // The bound is set in the map so that the GenericTypeVariable isn't returned by type mapping.
                        is ConeKotlinTypeProjectionIn -> typeMap[psiType] = firType.type
                        is ConeKotlinTypeProjectionOut -> typeMap[psiType] = firType.type
                        else -> typeMap[psiType] = firType
                    }
                }
            }

            private fun mapParents(firClassId: ClassId, psiType: KtUserType?,
                                   data: MutableMap<PsiElement, MutableList<FirInfo>>) {
                if (firClassId.outerClassId != null && psiType?.qualifier != null) {
                    val fir = firClassId.outerClassId?.toSymbol(typeMapping.firSession)?.fir
                    if (fir is FirClass && fir.nameOrSpecialName.asString() == psiType.qualifier!!.text &&
                        psiType.qualifier!!.referenceExpression != null) {
                        data.computeIfAbsent(psiType.qualifier!!.referenceExpression!!) { ArrayList() } += FirInfo(fir, 0)
                        if (fir.classId.outerClassId != null && psiType.qualifier!!.qualifier != null) {
                            mapParents(fir.classId, psiType.qualifier, data)
                        }
                    }
                }
            }
        }.visitFile(file, elementMap)
    }

    fun type(psiElement: PsiElement?, owner: FirElement?): JavaType? {
        val parent = PsiTreeUtil.findFirstParent(psiElement) { it is KtTypeReference }
        if (psiElement != null && !elementMap.containsKey(psiElement) &&
            typeMap.isNotEmpty() && parent is KtTypeReference && typeMap.containsKey(parent)) {
            return typeMapping.type(typeMap[parent], owner)
        }
        val fir = primary(psiElement)
        if (fir is FirVariable && psiElement is KtSimpleNameExpression &&
            fir.name.asString() != psiElement.getReferencedName()) {
            // `primary` walked up to an enclosing declaration, whose type describes a different name
            return null
        }
        val qualifier = (fir as? FirResolvedQualifier)?.source?.psi
        if (psiElement != null && fir is FirResolvedQualifier && (qualifier is KtDotQualifiedExpression || qualifier is KtNameReferenceExpression)) {
            val symbol = fir.qualifierSymbol
            if (symbol != null && isPackage(psiElement, qualifier, symbol.classId)) {
                return null
            }
            if (symbol is FirRegularClassSymbol) {
                return typeMapping.type(matchClassId(psiElement, symbol.classId), owner)
            }
        }
        val local = referencedLocalVariable(fir)
        if (local != null) {
            return typeMapping.type(local, localVariableOwner(local))
        }
        return if (fir != null) typeMapping.type(fir, owner) else null
    }

    private fun isPackage(psi: PsiElement, qualifier: PsiElement, classId: ClassId): Boolean {
        val packageDepth = classId.packageFqName.pathSegments().size
        val fullyQualified = segmentCount(qualifier) == packageDepth + classId.relativeClassName.pathSegments().size
        val parent = psi.parent
        val throughPsi = if (parent is KtDotQualifiedExpression && parent.selectorExpression == psi) parent else psi
        return packageDepth > 0 && fullyQualified && segmentCount(throughPsi) <= packageDepth
    }

    private fun segmentCount(psi: PsiElement): Int = withoutTypeArguments(psi).split('.').size

    private fun matchClassId(name: PsiElement, classId: ClassId): ClassId {
        // `Outer.Nested<Int>` nests the name in a call carrying the type arguments
        val psi = (name.parent as? KtCallExpression)?.takeIf { it.calleeExpression == name } ?: name
        if (psi.parent is KtDotQualifiedExpression) {
            val parent: KtDotQualifiedExpression = psi.parent as KtDotQualifiedExpression
            if (classId.packageFqName.isRoot && psi !is KtDotQualifiedExpression && psi == parent.receiverExpression) {
                // Match the current PSI to the ClassId if the PSI is the outermost class of a dot qualified expression.
                // For a multi-nested class like A.B.A.C, the PSI#parent field will have the same result (A.B) for both the LHS A and B.
                // To match the PSI to the ClassId the outermost class `A` should use the current PSI rather than the parent field `A.B`.
                return matchClassId0(psi, classId)
            }
        }
        return matchClassId0(psi.parent, classId)
    }

    private fun matchClassId0(psi: PsiElement, classId: ClassId): ClassId {
        // A reference to a (possibly nested) type can be written several ways, and each must resolve to
        // its own class id rather than collapsing to the outer class id via the `outerClassId` walk below:
        //   - fully qualified:               `foo.bar.A.B`     -> matches the fully-qualified name
        //   - relative to an imported outer: `A.B`             -> matches the package-relative name
        //   - through an import alias:        `Alias.B`         -> same nesting depth and same leaf name
        //   - relative to an imported nested: `B.A` for `A.B.A` -> a trailing run of the nested names
        // The two multi-segment fallbacks require at least two segments so a single receiver name (e.g.
        // the outer `A` of `A.B.A.C`, whose leaf coincidentally repeats deeper) is not matched too deep.
        val text = withoutTypeArguments(psi)
        if (text == classId.asFqNameString() || text == classId.relativeClassName.asString()) {
            return classId
        }
        val segments = text.split('.')
        val relSegments = classId.relativeClassName.pathSegments().map { it.asString() }
        if (segments.size >= 2 && segments.size == relSegments.size && segments.last() == relSegments.last()) {
            return classId
        }
        if (segments.size in 2..relSegments.size &&
            relSegments.subList(relSegments.size - segments.size, relSegments.size) == segments) {
            return classId
        }

        if (classId.outerClassId != null) {
            return matchClassId0(psi, classId.outerClassId!!)
        }

        return classId
    }

    private fun withoutTypeArguments(psi: PsiElement): String = when (psi) {
        is KtDotQualifiedExpression -> withoutTypeArguments(psi.receiverExpression) + "." +
                (psi.selectorExpression?.let { withoutTypeArguments(it) } ?: "")
        is KtCallExpression -> psi.calleeExpression?.text ?: psi.text
        else -> psi.text
    }

    fun primary(psiElement: PsiElement?) =
        fir(psiElement) { it.source is KtRealPsiSourceElement }

    fun methodDeclarationType(psi: PsiElement): JavaType.Method? {
        return when (val fir = primary(psi)) {
            is FirEnumEntry -> typeMapping.methodDeclarationType(fir)
            is FirFunction -> typeMapping.methodDeclarationType(fir, null)
            is FirAnonymousFunctionExpression -> typeMapping.methodDeclarationType(fir.anonymousFunction, null)
            else -> {
                null
            }
        }
    }

    @OptIn(SymbolInternals::class)
    fun methodInvocationType(psi: PsiElement): JavaType.Method? {
        return when (psi) {
            is KtDestructuringDeclarationEntry -> {
                val fir = fir(psi) { it is FirComponentCall }
                when (fir) {
                    is FirFunctionCall -> typeMapping.methodInvocationType(fir)
                    else -> {
                        null
                    }
                }
            }
            else -> {
                when (val fir = primary(psi)) {
                    is FirResolvedNamedReference -> {
                        // In `a[i] = v` or `a[i] += v`, the primary FIR of `a[i]` is the `set` or `get`
                        // reference, not its call.
                        callsByCallee[fir]?.let { return typeMapping.methodInvocationType(it) }
                        when (val sym = fir.resolvedSymbol) {
                            is FirFunctionSymbol<*> -> typeMapping.methodDeclarationType(sym.fir, null)
                            else -> {
                                null
                            }
                        }
                    }

                    is FirFunctionCall -> {
                        typeMapping.methodInvocationType(fir)
                    }

                    is FirSafeCallExpression -> {
                        when (val selector = fir.selector) {
                            is FirFunctionCall -> typeMapping.methodInvocationType(selector)
                            else -> {
                                null
                            }
                        }
                    }

                    else -> {
                        if (psi is KtCallExpression) resolvedAwayCallType(psi) else null
                    }
                }
            }
        }
    }

    @OptIn(SymbolInternals::class)
    private fun resolvedAwayCallType(psi: KtCallExpression): JavaType.Method? {
        // Since Kotlin 2.3 `suspend { }` resolves to a suspending lambda, leaving no FIR for the call itself
        val name = (psi.calleeExpression as? KtNameReferenceExpression)?.getReferencedName()
        if (elementMap.containsKey(psi) || name != "suspend" ||
            psi.valueArgumentList != null || psi.lambdaArguments.size != 1) {
            return null
        }
        val symbol = typeMapping.firSession.symbolProvider
            .getTopLevelFunctionSymbols(StandardNames.BUILT_INS_PACKAGE_FQ_NAME, Name.identifier(name))
            .firstOrNull() ?: return null
        return typeMapping.methodDeclarationType(symbol.fir, null)
    }

    fun primitiveType(psi: PsiElement): JavaType.Primitive {
        return when (val fir = primary(psi)) {
            is FirLiteralExpression -> {
                typeMapping.primitive(fir)
            }
            else -> JavaType.Primitive.None
        }
    }

    @OptIn(SymbolInternals::class)
    fun variableType(psi: PsiElement, parent: FirElement?): JavaType.Variable? {
        return when (val fir = primary(psi)) {
            is FirVariable -> typeMapping.variableType(fir, parent)
            is FirResolvedNamedReference -> {
                when (val sym = fir.resolvedSymbol) {
                    is FirVariableSymbol<*> -> typeMapping.variableType(sym.fir, null)
                    else -> null
                }
            }
            is FirErrorNamedReference, is FirPackageDirective -> null
            else -> null
        }
    }

    @OptIn(SymbolInternals::class)
    private fun referencedLocalVariable(fir: FirElement?): FirVariable? {
        val reference = (if (fir is FirPropertyAccessExpression) fir.calleeReference else fir) as? FirResolvedNamedReference
        val variable = (reference?.resolvedSymbol as? FirVariableSymbol<*>)?.fir
        return if (variable is FirValueParameter || variable is FirProperty && variable.isLocal) variable else null
    }

    private fun localVariableOwner(variable: FirVariable): FirElement? =
        variable.source?.psi?.let { localVariableOwner(it) }

    /**
     * The parser types a local's declaration with this owner too, so a use gets the same variable type.
     * An init block or property stands for the nameless method that owns its locals, see [initializerScope].
     * The parser never makes an enum entry an owner, though `KtEnumEntry` is a `KtClass`.
     */
    fun localVariableOwner(declaration: PsiElement): FirElement? {
        val owner = PsiTreeUtil.findFirstParent(declaration, true) {
            it is KtNamedFunction || it is KtSecondaryConstructor || it is KtPropertyAccessor ||
                    it is KtClassInitializer ||
                    it is KtProperty && !it.isLocal && it.initializes(declaration) ||
                    it is KtFile || it is KtClass && it !is KtEnumEntry
        }
        return owner?.let { primary(it) }
    }

    private fun KtProperty.initializes(declaration: PsiElement): Boolean =
        PsiTreeUtil.isAncestor(initializer, declaration, true) ||
                PsiTreeUtil.isAncestor(delegateExpression, declaration, true)

    fun fir(psi: PsiElement?, filter: (FirElement) -> Boolean) : FirElement? {
        var p = psi
        while (p != null && !elementMap.containsKey(p)) {
            p = p.parent
        }

        if (p == null || p is KtPackageDirective || psi is KtAnnotationUseSiteTarget) {
            return null
        }

        val allFirInfos = elementMap[p]!!
        val directFirInfos = allFirInfos.filter { filter.invoke(it.fir) }
        return if (directFirInfos.isNotEmpty())
            // It might be more reliable to have explicit mappings in case something changes.
            when {
                directFirInfos.size == 1 -> directFirInfos[0].fir
                else -> {
                    when (p) {
                        is KtConstantExpression -> {
                            directFirInfos.firstOrNull { it.fir is FirLiteralExpression }?.fir
                        }
                        is KtImportDirective -> {
                            directFirInfos.firstOrNull { it.fir is FirImport }?.fir
                        }
                        is KtNamedFunction -> {
                            val found = directFirInfos.firstOrNull { it.fir is FirFunction }?.fir
//                            if (found == null) {
//                                // Review how to expose unmatched types without causing an error.
//                            }
                            found
                        }
                        is KtNameReferenceExpression, is KtTypeReference -> {
                            val found = directFirInfos.firstOrNull { it.fir is FirResolvedTypeRef || it.fir is FirResolvedNamedReference }?.fir
//                            if (found == null) {
//                                // Review how to expose unmatched types without causing an error.
//                            }
                            found
                        }
                        is KtPropertyAccessor -> {
                            val found = directFirInfos.firstOrNull { it.fir is FirDefaultPropertySetter }?.fir
//                            if (found == null) {
//                                // Review how to expose unmatched types without causing an error.
//                            }
                            found
                        }
                        else -> {
                            directFirInfos[0].fir
                        }
                    }
                }
            }
        else if (allFirInfos.isNotEmpty()) {
            when {
                allFirInfos.size == 1 -> allFirInfos[0].fir
                // There isn't a RealPsiElement associated to the KT, so, we find the associated FIR element.
                p is KtArrayAccessExpression -> allFirInfos.firstOrNull { it.fir is FirResolvedNamedReference && (it.fir.name.asString() == "get" || it.fir.name.asString() == "set") }?.fir
                p is KtPrefixExpression -> allFirInfos.firstOrNull { it.fir is FirVariableAssignment }?.fir
                p is KtPostfixExpression -> allFirInfos.firstOrNull { it.fir is FirResolvedTypeRef || it.fir is FirFunctionCall }?.fir
                p is KtTypeReference -> allFirInfos.firstOrNull { it.fir is FirResolvedTypeRef }?.fir
                p is KtWhenConditionInRange || p is KtBinaryExpression -> allFirInfos.firstOrNull { it.fir is FirFunctionCall }?.fir
                // In K2, FIR elements for identifiers in desugared expressions (unary, augmented assignments,
                // named arguments) may only have KtFakePsiSourceElement, so fall back to these types
                p is KtNameReferenceExpression -> allFirInfos.firstOrNull { it.fir is FirPropertyAccessExpression }?.fir
                    ?: allFirInfos.firstOrNull { it.fir is FirResolvedNamedReference }?.fir
                    ?: allFirInfos.firstOrNull { it.fir is FirClass }?.fir
                else -> {
                    throw IllegalStateException("Unable to determine the FIR element associated to the PSI." + if (psi == null) "null element" else "original PSI: ${psi.javaClass.name}, mapped PSI: ${p.javaClass.name}")
                }
            }
        }
        else
            null
    }

    enum class ExpressionType {
        CONSTRUCTOR,
        METHOD_INVOCATION,
        QUALIFIER
    }

    fun getCallType(psi: KtExpression): ExpressionType? {
        val fir = primary(psi) ?: return null
        return when (fir) {
            is FirResolvedQualifier -> ExpressionType.QUALIFIER
            is FirCollectionLiteral -> ExpressionType.METHOD_INVOCATION
            is FirFunctionCall -> {
                if (fir.calleeReference is FirErrorNamedReference)
                    return null

                val sym = fir.calleeReference.resolved?.resolvedSymbol
                when {
                    sym is FirConstructorSymbol ||
                            sym is FirSyntheticFunctionSymbol && sym.origin == FirDeclarationOrigin.SamConstructor -> ExpressionType.CONSTRUCTOR
                    sym is FirNamedFunctionSymbol -> ExpressionType.METHOD_INVOCATION
                    else -> throw UnsupportedOperationException("Unsupported resolved symbol: ${fir.calleeReference.resolved?.resolvedSymbol?.javaClass}")
                }
            }
            is FirPropertyAccessExpression -> {
                // `X<T>.m()` is not valid Kotlin, so FIR resolves the qualifier as a property access; the
                // type arguments still describe the parameterized type the author wrote.
                if (psi is KtCallExpression && psi.valueArgumentList == null && psi.lambdaArguments.isEmpty() && psi.typeArgumentList != null)
                    ExpressionType.QUALIFIER
                else if (fir.source?.psi !== psi)
                    null
                else
                    throw UnsupportedOperationException("Unsupported call type: ${fir.javaClass}")
            }
            is FirSafeCallExpression -> {
                val selector = fir.selector
                when (selector) {
                    is FirFunctionCall -> when (selector.calleeReference.resolved?.resolvedSymbol) {
                        is FirConstructorSymbol -> ExpressionType.CONSTRUCTOR
                        is FirNamedFunctionSymbol -> ExpressionType.METHOD_INVOCATION
                        else -> null
                    }

                    else -> null
                }
            }
            else -> {
                // `primary` walked up to an enclosing element, so the compiler resolved this call away
                if (fir.source?.psi !== psi) null
                else throw UnsupportedOperationException("Unsupported call type: ${fir.javaClass}")
            }
        }
    }

    private fun PsiElement.customToString(): String {
        return "PSI ${this.textRange} $this"
    }

    override fun toString(): String {
        val sb = StringBuilder()
        elementMap.forEach{ (psi, firs) ->
            sb.append(psi.customToString()).append("\n")
            firs.forEach{ fir ->
                sb.append("  - $fir\n")
            }
            sb.append("\n")
        }
        return sb.toString()
    }

    private class FirInfo(
        val fir: FirElement,
        val depth: Int,
    ) {
        override fun toString(): String {
            val s = PsiTreePrinter.printFirElement(fir)
            return "FIR($depth, $s)"
        }
    }

    companion object {
        fun printElement(firElement: FirElement) : String {
            if (firElement is FirSingleExpressionBlock) {
                return PsiTreePrinter.firElementToString(firElement.statement) ?: ""
            } else  if (firElement is FirElseIfTrueCondition) {
                return "true"
            }

            return ""
        }
    }
}
