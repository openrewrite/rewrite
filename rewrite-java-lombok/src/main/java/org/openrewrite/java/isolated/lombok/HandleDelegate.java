/*
 * Copyright 2026 the original author or authors.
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
package org.openrewrite.java.isolated.lombok;

import com.sun.tools.javac.code.*;
import com.sun.tools.javac.code.Symbol.MethodSymbol;
import com.sun.tools.javac.code.Symbol.TypeSymbol;
import com.sun.tools.javac.code.Type.ArrayType;
import com.sun.tools.javac.code.Type.CapturedType;
import com.sun.tools.javac.code.Type.ClassType;
import com.sun.tools.javac.code.Type.TypeVar;
import com.sun.tools.javac.code.Type.WildcardType;
import com.sun.tools.javac.comp.Attr;
import com.sun.tools.javac.comp.AttrContext;
import com.sun.tools.javac.comp.Env;
import com.sun.tools.javac.model.JavacTypes;
import com.sun.tools.javac.tree.JCTree;
import com.sun.tools.javac.tree.JCTree.*;
import com.sun.tools.javac.tree.TreeCopier;
import com.sun.tools.javac.tree.TreeMaker;
import com.sun.tools.javac.util.ListBuffer;
import com.sun.tools.javac.util.Name;
import org.jspecify.annotations.Nullable;

import javax.lang.model.element.ElementKind;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.*;
import java.lang.reflect.Method;
import java.util.*;

/**
 * Emulates Lombok's {@code lombok.javac.handlers.HandleDelegate}, which needs types. At parse time it only checks that
 * the annotation is where it may be and leaves the rest to {@link TypedPass}, which runs it once javac has entered the
 * class: it then generates a public method for every public instance method of the delegate's type and its supertypes,
 * or of the {@code types}, other than {@link Object}'s, those of the {@code excludes} and those the class has already,
 * typed as members of the delegate's type, and enters each into the class.
 */
class HandleDelegate extends LombokHandler {
    private static final List<String> METHODS_IN_OBJECT = Collections.unmodifiableList(Arrays.asList(
            "hashCode()",
            "canEqual(java.lang.Object)",
            "equals(java.lang.Object)",
            "wait()",
            "wait(long)",
            "wait(long, int)",
            "notify()",
            "notifyAll()",
            "toString()",
            "getClass()",
            "clone()",
            "finalize()"));

    private static final @Nullable Method UNANNOTATED_TYPE = publicMethod(Type.class, "unannotatedType");
    private static final @Nullable Method IS_LOCAL = publicMethod(Symbol.class, "isDirectlyOrIndirectlyLocal") != null ?
            publicMethod(Symbol.class, "isDirectlyOrIndirectlyLocal") : publicMethod(Symbol.class, "isLocal");

    @Override
    public Collection<String> annotations() {
        return Arrays.asList("lombok.experimental.Delegate", "lombok.Delegate");
    }

    /**
     * Lombok's {@code HandleDelegate.HANDLE_DELEGATE_PRIORITY}, so that it also delegates what other handlers
     * generate.
     */
    private static final String LEGALITY_OF_DELEGATE =
            "@Delegate is legal only on instance fields or no-argument instance methods.";
    private static final String CONCRETE_TYPE_REQUIRED =
            "@Delegate can only use concrete class types, not wildcards, arrays, type variables, or primitives.";

    @Override
    public int priority() {
        return 65536;
    }

    @Override
    public void handle(AnnotationNode annotationNode, LombokContext ctx) {
        // @Getter moves a field's @Delegate to the getter
        AnnotationNode node = GetterMoves.delegateTarget(annotationNode);
        JCTree target = node.getTarget();
        if (target instanceof JCVariableDecl) {
            if (!node.isField()) {
                // javac reports the annotation as not applicable here
                return;
            }
            if ((((JCVariableDecl) target).mods.flags & Flags.STATIC) != 0) {
                ctx.addError(node.getAnnotation(), LEGALITY_OF_DELEGATE);
                return;
            }
        } else if (target instanceof JCMethodDecl) {
            JCMethodDecl method = (JCMethodDecl) target;
            if (!method.params.isEmpty() || (method.mods.flags & Flags.STATIC) != 0) {
                ctx.addError(node.getAnnotation(), LEGALITY_OF_DELEGATE);
                return;
            }
        } else {
            return;
        }
        TypedPass.instance(ctx.getJavacContext()).schedule(this, ctx, node == annotationNode ?
                pass -> delegate(pass, node, ctx) :
                // Lombok comes to a @Delegate moved to a getter where the getter is, after the class's own members
                pass -> pass.schedule(this, ctx, p -> delegate(p, node, ctx)));
    }

    private void delegate(TypedPass pass, AnnotationNode node, LombokContext ctx) throws Exception {
        JCClassDecl typeDecl = node.getType();
        Env<AttrContext> classEnv = pass.classEnv(typeDecl);
        if (classEnv == null || typeDecl.sym == null) {
            return;
        }
        JCAnnotation source = node.getAnnotation();
        JCTree target = node.getTarget();
        Name delegateName;
        boolean isMethod;
        Type delegateType;
        if (target instanceof JCVariableDecl) {
            JCVariableDecl field = (JCVariableDecl) target;
            delegateName = field.name;
            isMethod = false;
            delegateType = field.sym != null ? field.sym.type : field.vartype == null ? null : field.vartype.type;
        } else {
            JCMethodDecl method = (JCMethodDecl) target;
            delegateName = method.name;
            isMethod = true;
            delegateType = method.sym != null ? method.sym.type.getReturnType() :
                    method.restype == null ? null : method.restype.type;
        }

        List<Type> toDelegate = new ArrayList<>();
        List<Type> toExclude = new ArrayList<>();
        List<JCExpression> delegateTypes = ctx.attributeElements(source, "types");
        if (delegateTypes.isEmpty()) {
            if (delegateType != null) {
                toDelegate.add(delegateType);
            }
        } else {
            for (JCExpression dt : delegateTypes) {
                Type t = classLiteralType(pass, dt, classEnv);
                if (t != null) {
                    toDelegate.add(t);
                }
            }
        }
        for (JCExpression et : ctx.attributeElements(source, "excludes")) {
            Type t = classLiteralType(pass, et, classEnv);
            if (t != null) {
                toExclude.add(t);
            }
        }

        javax.lang.model.util.Types jtypes = JavacTypes.instance(pass.getContext());
        List<MethodSig> signaturesToDelegate = new ArrayList<>();
        List<MethodSig> signaturesToExclude = new ArrayList<>();
        Set<String> banList = new HashSet<>(METHODS_IN_OBJECT);
        for (Symbol m : typeDecl.sym.getEnclosedElements()) {
            if (m instanceof MethodSymbol) {
                banList.add(printSig((ExecutableType) m.asType(), m.name, jtypes));
            }
        }

        try {
            for (Type t : toExclude) {
                if (!(t instanceof ClassType)) {
                    ctx.addError(source, CONCRETE_TYPE_REQUIRED);
                    return;
                }
                addMethodBindings(signaturesToExclude, (ClassType) t, jtypes, banList);
            }
            for (MethodSig sig : signaturesToExclude) {
                banList.add(printSig(sig.type, sig.name, jtypes));
            }
            for (Type t : toDelegate) {
                Type unannotated = unannotatedType(t);
                if (!(unannotated instanceof ClassType)) {
                    ctx.addError(source, CONCRETE_TYPE_REQUIRED);
                    return;
                }
                addMethodBindings(signaturesToDelegate, (ClassType) unannotated, jtypes, banList);
            }
        } catch (DelegateRecursion e) {
            ctx.addError(source, e.getMessage());
            return;
        }

        Types types = Types.instance(pass.getContext());
        for (MethodSig sig : signaturesToDelegate) {
            JCMethodDecl method;
            try {
                method = createDelegateMethod(sig, node, ctx, types);
            } catch (TypeNotConvertibleException | CantMakeDelegates e) {
                // Lombok reports an error and leaves this method out
                continue;
            }
            ctx.injectMethod(typeDecl, method, source);
            pass.memberEnter(method, classEnv);
        }
    }

    /**
     * The type {@code X} of a class literal {@code X.class} in an annotation, which javac has attributed when it
     * entered the annotated member, or else attributes now.
     */
    private static @Nullable Type classLiteralType(TypedPass pass, JCExpression literal, Env<AttrContext> classEnv) {
        if (!(literal instanceof JCFieldAccess) || !((JCFieldAccess) literal).name.contentEquals("class")) {
            return null;
        }
        JCExpression selected = ((JCFieldAccess) literal).selected;
        if (selected.type != null) {
            return selected.type;
        }
        JCExpression copy = new TreeCopier<Void>(TreeMaker.instance(pass.getContext())).copy(selected);
        Type type = Attr.instance(pass.getContext()).attribType(copy, classEnv);
        return type == null || type.isErroneous() ? null : type;
    }

    private static void checkConflictOfTypeVarNames(MethodSig sig, AnnotationNode node) throws CantMakeDelegates {
        if (sig.elem.getTypeParameters().isEmpty()) {
            return;
        }
        Set<String> usedInOurType = new HashSet<>();
        List<JCTree> enclosing = new ArrayList<>(node.getAncestors());
        enclosing.add(node.getTarget());
        for (JCTree t : enclosing) {
            if (t instanceof JCClassDecl) {
                for (JCTypeParameter param : ((JCClassDecl) t).typarams) {
                    if (param.name != null) {
                        usedInOurType.add(param.name.toString());
                    }
                }
            }
        }
        Set<String> usedInMethodSig = new HashSet<>();
        for (Symbol.TypeVariableSymbol param : sig.elem.getTypeParameters()) {
            usedInMethodSig.add(param.getSimpleName().toString());
        }
        usedInMethodSig.retainAll(usedInOurType);
        if (usedInMethodSig.isEmpty()) {
            return;
        }
        Set<String> names = new HashSet<>();
        findTypeVariables(sig.elem.asType(), names, Collections.newSetFromMap(new IdentityHashMap<>()));
        names.removeAll(usedInMethodSig);
        if (!names.isEmpty()) {
            throw new CantMakeDelegates();
        }
    }

    /**
     * Lombok's {@code FindTypeVarScanner}, which collects the names of the type variables a type uses.
     */
    private static void findTypeVariables(@Nullable TypeMirror type, Set<String> names, Set<TypeMirror> seen) {
        if (type == null || !seen.add(type)) {
            return;
        }
        switch (type.getKind()) {
            case ARRAY:
                findTypeVariables(((javax.lang.model.type.ArrayType) type).getComponentType(), names, seen);
                break;
            case DECLARED:
                for (TypeMirror arg : ((DeclaredType) type).getTypeArguments()) {
                    findTypeVariables(arg, names, seen);
                }
                break;
            case TYPEVAR:
                TypeSymbol tsym = ((Type) type).tsym;
                if (tsym != null && tsym.name != null) {
                    names.add(tsym.name.toString());
                }
                findTypeVariables(((TypeVariable) type).getLowerBound(), names, seen);
                findTypeVariables(((TypeVariable) type).getUpperBound(), names, seen);
                break;
            case WILDCARD:
                findTypeVariables(((javax.lang.model.type.WildcardType) type).getSuperBound(), names, seen);
                findTypeVariables(((javax.lang.model.type.WildcardType) type).getExtendsBound(), names, seen);
                break;
            case EXECUTABLE:
                ExecutableType ex = (ExecutableType) type;
                findTypeVariables(ex.getReturnType(), names, seen);
                for (TypeMirror t : ex.getParameterTypes()) {
                    findTypeVariables(t, names, seen);
                }
                for (TypeMirror t : ex.getThrownTypes()) {
                    findTypeVariables(t, names, seen);
                }
                for (TypeMirror t : ex.getTypeVariables()) {
                    findTypeVariables(t, names, seen);
                }
                break;
            default:
                break;
        }
    }

    private static JCMethodDecl createDelegateMethod(MethodSig sig, AnnotationNode node, LombokContext ctx,
                                                     Types types) throws TypeNotConvertibleException, CantMakeDelegates {
        checkConflictOfTypeVarNames(sig, node);
        JCAnnotation source = node.getAnnotation();
        TreeMaker m = ctx.maker(source);

        com.sun.tools.javac.util.List<JCAnnotation> annotations = sig.isDeprecated ?
                com.sun.tools.javac.util.List.of(m.Annotation(ctx.javaLangType(source, "Deprecated"),
                        com.sun.tools.javac.util.List.<JCExpression>nil())) :
                com.sun.tools.javac.util.List.<JCAnnotation>nil();
        JCModifiers mods = m.Modifiers(Flags.PUBLIC, annotations);
        JCExpression returnType = typeToTree(m, ctx, (Type) sig.type.getReturnType(), false, true, false);

        ListBuffer<JCTypeParameter> typeParams = new ListBuffer<>();
        for (TypeVariable param : sig.type.getTypeVariables()) {
            TypeVar tv = (TypeVar) param;
            ListBuffer<JCExpression> bounds = new ListBuffer<>();
            for (Type bound : types.getBounds(tv)) {
                bounds.append(typeToTree(m, ctx, bound, false, true, false));
            }
            typeParams.append(m.TypeParameter(tv.tsym.name, bounds.toList()));
        }

        ListBuffer<JCExpression> thrown = new ListBuffer<>();
        for (TypeMirror ex : sig.type.getThrownTypes()) {
            thrown.append(typeToTree(m, ctx, (Type) ex, false, true, false));
        }

        ListBuffer<JCVariableDecl> params = new ListBuffer<>();
        List<? extends VariableElement> paramElements = sig.elem.getParameters();
        boolean varargs = sig.elem.isVarArgs();
        int idx = 0;
        List<? extends TypeMirror> paramTypes = sig.type.getParameterTypes();
        for (TypeMirror param : paramTypes) {
            // Lombok's addFinalIfNeeded: final, as its default format preferences ask
            JCModifiers paramMods = m.Modifiers(Flags.PARAMETER | Flags.FINAL);
            Name name = idx < paramElements.size() ? (Name) paramElements.get(idx).getSimpleName() :
                    ctx.toName("arg" + idx);
            idx++;
            if (varargs && idx == paramTypes.size()) {
                paramMods.flags |= Flags.VARARGS;
            }
            params.append(m.VarDef(paramMods, name, typeToTree(m, ctx, (Type) param, false, true, false), null));
        }

        JCMethodDecl method = m.MethodDef(mods, sig.name, returnType, typeParams.toList(), params.toList(),
                thrown.toList(), ctx.stubBody(source), null);
        return ctx.generated(method, source);
    }

    private static void addMethodBindings(List<MethodSig> signatures, ClassType ct, javax.lang.model.util.Types types,
                                          Set<String> banList) throws DelegateRecursion {
        TypeSymbol tsym = ct.asElement();
        if (tsym == null) {
            return;
        }
        for (Symbol member : tsym.getEnclosedElements()) {
            for (Attribute.Compound am : member.getAnnotationMirrors()) {
                String name = null;
                try {
                    name = am.type.tsym.flatName().toString();
                } catch (Exception ignore) {
                    // as Lombok
                }
                if ("lombok.Delegate".equals(name) || "lombok.experimental.Delegate".equals(name)) {
                    throw new DelegateRecursion(member, tsym);
                }
            }
            if (member.getKind() != ElementKind.METHOD || member.isStatic() || member.isConstructor()) {
                continue;
            }
            if (!member.getModifiers().contains(Modifier.PUBLIC)) {
                continue;
            }
            ExecutableType methodType = (ExecutableType) types.asMemberOf(ct, member);
            String sig = printSig(methodType, member.name, types);
            if (!banList.add(sig)) {
                continue;
            }
            boolean isDeprecated = (member.flags() & Flags.DEPRECATED) != 0;
            signatures.add(new MethodSig(member.name, methodType, isDeprecated, (MethodSymbol) member));
        }
        for (TypeMirror type : types.directSupertypes(ct)) {
            if (type instanceof ClassType) {
                addMethodBindings(signatures, (ClassType) type, types, banList);
            }
        }
    }

    private static String printSig(ExecutableType method, Name name, javax.lang.model.util.Types types) {
        StringBuilder sb = new StringBuilder();
        sb.append(name.toString()).append('(');
        boolean first = true;
        for (TypeMirror param : method.getParameterTypes()) {
            if (!first) {
                sb.append(", ");
            }
            first = false;
            sb.append(types.erasure(param).toString());
        }
        return sb.append(')').toString();
    }

    // ------------------------------------------------------------------------------------------------------------
    // Lombok's JavacResolution.typeToJCTree
    // ------------------------------------------------------------------------------------------------------------

    private static JCExpression typeToTree(TreeMaker m, LombokContext ctx, Type type, boolean allowCompound,
                                           boolean allowVoid, boolean allowCapture) throws TypeNotConvertibleException {
        int dims = 0;
        Type type0 = type;
        while (type0 instanceof ArrayType) {
            dims++;
            type0 = ((ArrayType) type0).elemtype;
        }
        JCExpression result = typeToTree0(m, ctx, type0, allowCompound, allowVoid, allowCapture);
        while (dims > 0) {
            result = m.TypeArray(result);
            dims--;
        }
        return result;
    }

    private static JCExpression javaLangObject(TreeMaker m, LombokContext ctx) {
        return m.Select(m.Select(m.Ident(ctx.toName("java")), ctx.toName("lang")), ctx.toName("Object"));
    }

    private static JCExpression typeToTree0(TreeMaker m, LombokContext ctx, Type type, boolean allowCompound,
                                            boolean allowVoid, boolean allowCapture) throws TypeNotConvertibleException {
        if (type.hasTag(TypeTag.BOT)) {
            return javaLangObject(m, ctx);
        }
        if (type.hasTag(TypeTag.VOID)) {
            return allowVoid ? primitive(m, type.getKind()) : javaLangObject(m, ctx);
        }
        if (type.isPrimitive()) {
            return primitive(m, type.getKind());
        }
        if (type.isErroneous()) {
            throw new TypeNotConvertibleException("Type cannot be resolved");
        }

        TypeSymbol symbol = type.asElement();
        com.sun.tools.javac.util.List<Type> generics = type.getTypeArguments();
        JCExpression replacement = null;
        if (symbol == null) {
            throw new TypeNotConvertibleException("Null or compound type");
        }

        if (symbol.name.length() == 0) {
            // an anonymous class
            if (type instanceof ClassType) {
                Type winner = null;
                int winLevel = 0;
                List<Type> candidates = new ArrayList<>();
                Type supertype = ((ClassType) type).supertype_field;
                if (supertype != null) {
                    candidates.add(supertype);
                }
                if (((ClassType) type).interfaces_field != null) {
                    candidates.addAll(((ClassType) type).interfaces_field);
                }
                for (Type t : candidates) {
                    int level;
                    if (t instanceof ArrayType) {
                        level = 100;
                    } else if (t instanceof TypeVar) {
                        level = 20;
                    } else if (t instanceof WildcardType) {
                        level = 15;
                    } else if (t.isInterface()) {
                        level = 10;
                    } else if ("java.lang.Object".equals(t.tsym.toString())) {
                        level = 1;
                    } else if (t instanceof ClassType) {
                        level = 50;
                    } else {
                        level = 5;
                    }
                    if (winLevel > level) {
                        continue;
                    }
                    if (winLevel < level) {
                        winner = t;
                        winLevel = level;
                        continue;
                    }
                    if (winner != null && winner.tsym.getQualifiedName().toString()
                                                  .compareTo(t.tsym.getQualifiedName().toString()) > 0) {
                        winner = t;
                    }
                }
                if (winner == null) {
                    return javaLangObject(m, ctx);
                }
                return typeToTree(m, ctx, winner, allowCompound, allowVoid, allowCapture);
            }
            throw new TypeNotConvertibleException("Anonymous inner class");
        }

        if (type instanceof WildcardType || type instanceof CapturedType) {
            Type lower;
            Type upper;
            if (type instanceof WildcardType) {
                upper = ((WildcardType) type).getExtendsBound();
                lower = ((WildcardType) type).getSuperBound();
            } else {
                lower = type.getLowerBound();
                upper = type.getUpperBound();
                if (allowCapture) {
                    BoundKind bk = ((CapturedType) type).wildcard.kind;
                    if (bk == BoundKind.UNBOUND) {
                        return m.Wildcard(m.TypeBoundKind(BoundKind.UNBOUND), null);
                    } else if (bk == BoundKind.EXTENDS) {
                        lower = null;
                        upper = ((CapturedType) type).wildcard.type;
                    } else if (bk == BoundKind.SUPER) {
                        lower = ((CapturedType) type).wildcard.type;
                        upper = null;
                    }
                }
            }
            if (allowCompound) {
                if (lower == null || lower.hasTag(TypeTag.BOT)) {
                    if (upper == null || "java.lang.Object".equals(upper.toString())) {
                        return m.Wildcard(m.TypeBoundKind(BoundKind.UNBOUND), null);
                    }
                    if (upper.getTypeArguments().contains(type)) {
                        return m.Wildcard(m.TypeBoundKind(BoundKind.UNBOUND), null);
                    }
                    JCExpression bound = typeToTree(m, ctx, upper, false, false, true);
                    if (bound instanceof JCWildcard) {
                        return m.Wildcard(m.TypeBoundKind(BoundKind.UNBOUND), null);
                    }
                    return m.Wildcard(m.TypeBoundKind(BoundKind.EXTENDS), bound);
                } else {
                    JCExpression bound = typeToTree(m, ctx, lower, false, false, true);
                    if (bound instanceof JCWildcard) {
                        return m.Wildcard(m.TypeBoundKind(BoundKind.UNBOUND), null);
                    }
                    return m.Wildcard(m.TypeBoundKind(BoundKind.SUPER), bound);
                }
            }
            if (upper != null) {
                if (upper.getTypeArguments().contains(type)) {
                    return m.Wildcard(m.TypeBoundKind(BoundKind.UNBOUND), null);
                }
                return typeToTree(m, ctx, upper, allowCompound, allowVoid, true);
            }
            return javaLangObject(m, ctx);
        }

        String qName;
        if (isLocal(symbol)) {
            qName = symbol.getSimpleName().toString();
        } else if (symbol.type != null && symbol.type.getEnclosingType() != null &&
                   symbol.type.getEnclosingType().hasTag(TypeTag.CLASS)) {
            replacement = typeToTree0(m, ctx, type.getEnclosingType(), false, false, false);
            qName = symbol.getSimpleName().toString();
        } else {
            qName = symbol.getQualifiedName().toString();
        }
        if (qName.isEmpty()) {
            throw new TypeNotConvertibleException("unknown type");
        }
        if (qName.startsWith("<")) {
            throw new TypeNotConvertibleException(qName);
        }
        String[] baseNames = qName.split("\\.");
        int i = 0;
        if (replacement == null) {
            replacement = m.Ident(ctx.toName(baseNames[0]));
            i = 1;
        }
        for (; i < baseNames.length; i++) {
            replacement = m.Select(replacement, ctx.toName(baseNames[i]));
        }
        if (generics != null && !generics.isEmpty()) {
            ListBuffer<JCExpression> args = new ListBuffer<>();
            for (Type t : generics) {
                args.append(typeToTree(m, ctx, t, true, false, true));
            }
            return m.TypeApply(replacement, args.toList());
        }
        return replacement;
    }

    private static JCExpression primitive(TreeMaker m, TypeKind kind) throws TypeNotConvertibleException {
        switch (kind) {
            case BYTE:
                return m.TypeIdent(TypeTag.BYTE);
            case CHAR:
                return m.TypeIdent(TypeTag.CHAR);
            case SHORT:
                return m.TypeIdent(TypeTag.SHORT);
            case INT:
                return m.TypeIdent(TypeTag.INT);
            case LONG:
                return m.TypeIdent(TypeTag.LONG);
            case FLOAT:
                return m.TypeIdent(TypeTag.FLOAT);
            case DOUBLE:
                return m.TypeIdent(TypeTag.DOUBLE);
            case BOOLEAN:
                return m.TypeIdent(TypeTag.BOOLEAN);
            case VOID:
                return m.TypeIdent(TypeTag.VOID);
            default:
                throw new TypeNotConvertibleException("Nulltype");
        }
    }

    private static boolean isLocal(TypeSymbol symbol) {
        if (IS_LOCAL == null) {
            return false;
        }
        try {
            return (Boolean) IS_LOCAL.invoke(symbol);
        } catch (Exception e) {
            return false;
        }
    }

    private static Type unannotatedType(Type t) {
        if (UNANNOTATED_TYPE == null) {
            return t;
        }
        try {
            return (Type) UNANNOTATED_TYPE.invoke(t);
        } catch (Exception e) {
            return t;
        }
    }

    private static @Nullable Method publicMethod(Class<?> type, String name) {
        try {
            return type.getMethod(name);
        } catch (Exception e) {
            return null;
        }
    }

    private static final class MethodSig {
        final Name name;
        final ExecutableType type;
        final boolean isDeprecated;
        final MethodSymbol elem;

        MethodSig(Name name, ExecutableType type, boolean isDeprecated, MethodSymbol elem) {
            this.name = name;
            this.type = type;
            this.isDeprecated = isDeprecated;
            this.elem = elem;
        }
    }

    private static final class DelegateRecursion extends Exception {
        DelegateRecursion(Symbol member, TypeSymbol owner) {
            super("@Delegate does not support recursion (delegating to a type that itself has @Delegate members). " +
                    "Member \"" + member.name + "\" is @Delegate in type \"" + owner.name + "\"");
        }
    }

    private static final class CantMakeDelegates extends Exception {
    }

    private static final class TypeNotConvertibleException extends Exception {
        TypeNotConvertibleException(String message) {
            super(message);
        }
    }
}
