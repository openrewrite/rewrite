/*
 * Copyright 2021 the original author or authors.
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
package org.openrewrite.java.isolated;

import com.sun.source.doctree.DocTree;
import com.sun.source.tree.*;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreeScanner;
import com.sun.tools.javac.code.Symbol;
import com.sun.tools.javac.code.Symtab;
import com.sun.tools.javac.code.Type;
import com.sun.tools.javac.code.Types;
import com.sun.tools.javac.comp.Attr;
import com.sun.tools.javac.parser.Tokens;
import com.sun.tools.javac.tree.DCTree;
import com.sun.tools.javac.tree.DocCommentTable;
import com.sun.tools.javac.tree.JCTree;
import com.sun.tools.javac.tree.TreeInfo;
import com.sun.tools.javac.tree.TreeMaker;
import com.sun.tools.javac.util.Context;
import com.sun.tools.javac.util.Name;
import org.jspecify.annotations.Nullable;
import org.openrewrite.java.JavadocParser;
import org.openrewrite.java.marker.JavadocParameterName;
import org.openrewrite.java.marker.Varargs;
import org.openrewrite.java.tree.*;
import org.openrewrite.marker.Markers;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.internal.StringUtils.indexOfNextNonWhitespace;
import static org.openrewrite.java.tree.Space.EMPTY;
import static org.openrewrite.java.tree.Space.format;

/**
 * Parses and attributes the references in a doc comment with javac.
 */
public class ReloadableJava11JavadocVisitor implements JavadocParser.References {
    private final Attr attr;
    private final Symtab syms;
    private final Types types;
    private final DocCommentTable docCommentTable;
    private final JCTree linkTree;

    private final Symbol.@Nullable TypeSymbol symbol;

    @Nullable
    private final Type enclosingClassType;

    private final ReloadableJava11TypeMapping typeMapping;
    private final TreeScanner<J, Space> javaVisitor = new JavaVisitor();

    /**
     * The reference being parsed, and how much of it is already in the tree.
     */
    private String source = "";
    private int cursor = 0;

    public ReloadableJava11JavadocVisitor(Context context, TreePath scope, ReloadableJava11TypeMapping typeMapping, DocCommentTable docCommentTable, JCTree tree) {
        this.attr = Attr.instance(context);
        this.syms = Symtab.instance(context);
        this.types = Types.instance(context);
        this.docCommentTable = docCommentTable;
        this.linkTree = TreeMaker.instance(context).Skip();
        this.typeMapping = typeMapping;

        if (scope.getLeaf() instanceof JCTree.JCCompilationUnit) {
            this.enclosingClassType = tree.type;
            this.symbol = ((JCTree.JCClassDecl) tree).sym;
        } else {
            com.sun.source.tree.Tree classDecl = scope.getLeaf();
            if (classDecl instanceof JCTree.JCClassDecl) {
                this.enclosingClassType = ((JCTree.JCClassDecl) classDecl).type;
                this.symbol = ((JCTree.JCClassDecl) classDecl).sym;
            } else if (classDecl instanceof JCTree.JCNewClass) {
                this.enclosingClassType = ((JCTree.JCNewClass) classDecl).def.type;
                this.symbol = ((JCTree.JCNewClass) classDecl).def.sym;
            } else {
                this.enclosingClassType = null;
                this.symbol = null;
            }
        }
    }

    @Override
    public @Nullable J parse(String reference, Kind kind) {
        source = reference;
        cursor = 0;

        int fragment = reference.indexOf("##");
        if (fragment >= 0) {
            return uriFragment(fragment);
        }

        DCTree.DCReference ref = parseReference(reference, kind);
        if (ref == null) {
            return null;
        }
        if (ref.memberName == null) {
            return ref.qualifierExpression == null ? null : qualifier(ref.qualifierExpression);
        }

        JavaType qualifierType;
        Expression qualifier;
        if (ref.qualifierExpression != null) {
            qualifier = qualifier(ref.qualifierExpression);
            qualifierType = qualifier.getType();
            cursor++; // skip #
        } else {
            qualifierType = typeMapping.type(enclosingClassType);
            if (source.charAt(cursor) == '#') {
                qualifier = enclosingClass(qualifierType);
                cursor++;
            } else {
                qualifier = null;
            }
        }

        J.Identifier name = name(ref.memberName.toString());
        cursor += name.getSimpleName().length();

        if (ref.paramTypes != null) {
            // This attributes the parameter types, which `parameters` then maps.
            JavaType.Method methodRefType = memberType(ref, qualifierType, this::methodReferenceType);
            return new J.MethodInvocation(
                    randomId(),
                    Space.EMPTY,
                    Markers.EMPTY,
                    qualifier == null ? null : JRightPadded.build(qualifier),
                    null,
                    name,
                    parameters(ref.paramTypes),
                    methodRefType
            );
        }

        if (qualifier == null) {
            return name.withType(qualifierType).withFieldType(memberType(ref, qualifierType, this::fieldReferenceType));
        }

        // No parentheses -> try field first (per Javadoc spec), fall back to method. Both are tried on a class before
        // its outer class, since a method hides an outer field of the same name here.
        JavaType memberRefType = memberType(ref, qualifierType, (r, type) -> {
            JavaType.Variable field = fieldReferenceType(r, type);
            return field == null ? methodReferenceType(r, type) : field;
        });
        return new J.MemberReference(
                randomId(),
                Space.EMPTY,
                Markers.EMPTY,
                JRightPadded.build(qualifier),
                JContainer.empty(),
                JLeftPadded.build(name),
                null,
                memberRefType instanceof JavaType.Method ? (JavaType.Method) memberRefType : null,
                memberRefType instanceof JavaType.Variable ? (JavaType.Variable) memberRefType : null
        );
    }

    /**
     * Has javac parse a comment that holds only a link to the reference, since this version has no API to parse a
     * reference by itself.
     */
    private DCTree.@Nullable DCReference parseReference(String reference, Kind kind) {
        String signature = kind == Kind.MEMBER && reference.indexOf('#') < 0 ? "#" + reference : reference;
        docCommentTable.putComment(linkTree, new LinkComment("{@link " + signature + "}"));
        DocTree link = docCommentTable.getCommentTree(linkTree).getFirstSentence().get(0);
        DCTree.DCReference ref = link instanceof DCTree.DCLink ? ((DCTree.DCLink) link).ref : null;
        return ref == null || kind == Kind.TYPE && ref.memberName != null ? null : ref;
    }

    private @Nullable J uriFragment(int start) {
        Expression qualifier;
        if (start == 0) {
            qualifier = enclosingClass(typeMapping.type(enclosingClassType));
        } else {
            DCTree.DCReference ref = parseReference(source.substring(0, start), Kind.TYPE);
            if (ref == null || ref.qualifierExpression == null) {
                return null;
            }
            qualifier = qualifier(ref.qualifierExpression);
        }
        return new J.MemberReference(
                randomId(),
                Space.EMPTY,
                Markers.EMPTY,
                JRightPadded.build(qualifier),
                JContainer.empty(),
                // JavadocJavaPrinter emits the first '#'. Keep the second with the URI fragment.
                JLeftPadded.build(name(source.substring(start + 1))),
                null,
                null,
                null
        );
    }

    private Expression qualifier(JCTree type) {
        attribType(type);
        return (Expression) javaVisitor.scan(type, Space.EMPTY);
    }

    private static J.Identifier enclosingClass(@Nullable JavaType type) {
        return name("").withType(type);
    }

    private static J.Identifier name(String name) {
        return new J.Identifier(randomId(), Space.EMPTY, Markers.EMPTY, emptyList(), name, null, null);
    }

    private JContainer<Expression> parameters(List<JCTree> paramTypes) {
        sourceBeforeAsString("(");
        if (paramTypes.isEmpty()) {
            return JContainer.build(
                    Space.EMPTY,
                    singletonList(JRightPadded.build(new J.Empty(randomId(),
                            Space.build(sourceBeforeAsString(")"), emptyList()), Markers.EMPTY))),
                    Markers.EMPTY
            );
        }
        List<JRightPadded<Expression>> parameters = new ArrayList<>(paramTypes.size());
        for (int i = 0; i < paramTypes.size(); i++) {
            JCTree param = paramTypes.get(i);
            Expression paramExpr = (Expression) javaVisitor.scan(param, Space.build(whitespaceBeforeAsString(), emptyList()));
            // javac only records parameter types, so a non-standard parameter name such
            // as `str` in `#bar(String str)` is left in `afterParam`. Keep it out of the
            // whitespace-only Space by recording it on the parameter type expression; the
            // JavadocPrinter re-emits it verbatim.
            String afterParam = i == paramTypes.size() - 1 ?
                    sourceBeforeAsString(")") : sourceBeforeAsString(",");
            int nameStart = 0;
            while (nameStart < afterParam.length() && Character.isWhitespace(afterParam.charAt(nameStart))) {
                nameStart++;
            }
            if (nameStart < afterParam.length()) {
                paramExpr = paramExpr.withMarkers(paramExpr.getMarkers().add(
                        new JavadocParameterName(randomId(), afterParam.substring(nameStart))));
            }
            Space rightFmt = Space.format(afterParam.substring(0, nameStart));
            parameters.add(new JRightPadded<>(paramExpr, rightFmt, Markers.EMPTY));
        }
        return JContainer.build(
                Space.EMPTY,
                parameters,
                Markers.EMPTY
        );
    }

    /**
     * A reference without a class can also name a member of an outer class.
     */
    private <T> @Nullable T memberType(DCTree.DCReference ref, @Nullable JavaType type, BiFunction<DCTree.DCReference, JavaType, @Nullable T> lookup) {
        T member = lookup.apply(ref, type);
        JavaType.FullyQualified outer = ref.qualifierExpression == null ? TypeUtils.asFullyQualified(type) : null;
        while (member == null && outer != null) {
            outer = outer.getOwningClass();
            member = lookup.apply(ref, outer);
        }
        return member;
    }

    private JavaType.@Nullable Method methodReferenceType(DCTree.DCReference ref, @Nullable JavaType type) {
        if (type instanceof JavaType.Parameterized) {
            return methodReferenceType(ref, ((JavaType.Parameterized) type).getType());
        } else if (type instanceof JavaType.Class) {
            JavaType.Class classType = (JavaType.Class) type;

            JavaType.@Nullable Method method = methodReferenceType(ref, classType.getMethods());
            if (method != null) return method;

            // Superclass fields takes presence over interface fields
            method = methodReferenceType(ref, classType.getSupertype());

            if (method == null) {
                for (JavaType.FullyQualified interface_ : classType.getInterfaces()) {
                    method = methodReferenceType(ref, interface_);
                    if (method != null) return method;
                }
            }

            return method;
        } else if (type instanceof JavaType.GenericTypeVariable) {
            JavaType.GenericTypeVariable generic = (JavaType.GenericTypeVariable) type;
            for (JavaType bound : generic.getBounds()) {
                JavaType.Method method = methodReferenceType(ref, bound);
                if (method != null) {
                    return method;
                }
            }
        }
        // a member reference, but not matching anything on type attribution
        return null;
    }

    private JavaType.@Nullable Method methodReferenceType(DCTree.DCReference ref, List<JavaType.Method> methods) {
        nextMethod:
        for (JavaType.Method method : methods) {
            if (ref.memberName.toString().equals(method.getName()) || ref.memberName.toString().equals(method.getConstructorName())) {
                if (ref.paramTypes != null) {
                    List<JavaType> parameterTypes = method.getParameterTypes();
                    if (ref.paramTypes.size() != parameterTypes.size()) {
                        continue;
                    }
                    for (int i = 0; i < ref.paramTypes.size(); i++) {
                        JCTree param = ref.paramTypes.get(i);
                        JavaType testParamType = parameterTypes.get(i);
                        Type paramType = attribType(param);
                        if (paramType == null || !paramTypeMatches(testParamType, paramType)) {
                            continue nextMethod;
                        }
                    }
                }
                return method;
            }
        }
        return null;
    }

    /**
     * @return The type, or {@code null} when javac has no scope to look up names in, as for the second of two sources
     * that declare the same class.
     */
    private @Nullable Type attribType(JCTree type) {
        if (resolveWithoutCompleting(type)) {
            return type.type;
        }
        try {
            return attr.attribType(type, symbol);
        } catch (NullPointerException ignored) {
            return null;
        }
    }

    /**
     * Resolves a {@code pkg.Name} reference to the class symbol its package lists, which needs no class file
     * read, and types the tree with it so the type mapping can serve it from the factory. Every other shape,
     * and a class not accessible from here, is left to attribution. So is a package whose listing fails, as with an
     * unreadable classpath jar.
     */
    private boolean resolveWithoutCompleting(JCTree tree) {
        if (!(tree instanceof JCTree.JCFieldAccess) || symbol == null) {
            return false;
        }
        JCTree.JCFieldAccess select = (JCTree.JCFieldAccess) tree;
        Name packageName = TreeInfo.fullName(select.selected);
        if (packageName == null) {
            return false;
        }
        Symbol.PackageSymbol pkg;
        try {
            pkg = syms.lookupPackage(symbol.packge().modle, packageName);
            pkg.complete();
        } catch (Symbol.CompletionFailure ignored) {
            return false;
        }
        if (!pkg.exists()) {
            return false;
        }
        Symbol.ClassSymbol cls = null;
        for (Symbol member : pkg.members().getSymbolsByName(select.name)) {
            if (member instanceof Symbol.ClassSymbol) {
                cls = (Symbol.ClassSymbol) member;
            }
        }
        if (cls == null) {
            return false;
        }
        Type erasure = cls.erasure(types);
        JavaType.FullyQualified mapped = TypeUtils.asFullyQualified(typeMapping.type(erasure));
        boolean accessible = mapped != null &&
                             (mapped.hasFlags(Flag.Public) || symbol.packge().fullname.equals(packageName));
        if (!accessible) {
            return false;
        }
        select.sym = cls;
        select.type = erasure;
        return true;
    }

    private boolean paramTypeMatches(JavaType parameterType, Type javadocType) {
        return paramTypeMatches(parameterType, typeMapping.type(javadocType));
    }

    // Javadoc type references typically don't have generic type parameters
    private static boolean paramTypeMatches(JavaType parameterType, JavaType mappedJavadocType) {
        if (parameterType instanceof JavaType.Array && mappedJavadocType instanceof JavaType.Array) {
            if (((JavaType.Array) parameterType).getElemType() instanceof JavaType.Primitive) {
                return TypeUtils.isAssignableTo(parameterType, mappedJavadocType);
            }
            return paramTypeMatches(((JavaType.Array) parameterType).getElemType(), ((JavaType.Array) mappedJavadocType).getElemType());
        } else if (parameterType instanceof JavaType.GenericTypeVariable && !((JavaType.GenericTypeVariable) parameterType).getBounds().isEmpty()) {
            return paramTypeMatches(((JavaType.GenericTypeVariable) parameterType).getBounds().get(0), mappedJavadocType);
        } else if (parameterType instanceof JavaType.GenericTypeVariable) {
            return TypeUtils.isObject(mappedJavadocType);
        } else if (parameterType instanceof JavaType.Parameterized && !(mappedJavadocType instanceof JavaType.Parameterized)) {
            return paramTypeMatches(((JavaType.Parameterized) parameterType).getType(), mappedJavadocType);
        }
        return TypeUtils.isAssignableTo(parameterType, mappedJavadocType);
    }

    private JavaType.@Nullable Variable fieldReferenceType(DCTree.DCReference ref, @Nullable JavaType type) {
        if (type instanceof JavaType.Parameterized) {
            return fieldReferenceType(ref, ((JavaType.Parameterized) type).getType());
        }
        JavaType.Class classType = TypeUtils.asClass(type);
        if (classType == null) {
            return null;
        }

        for (JavaType.Variable member : classType.getMembers()) {
            if (member.getName().equals(ref.memberName.toString())) {
                return member;
            }
        }

        // Superclass fields takes presence over interface fields
        JavaType.@Nullable Variable refType = fieldReferenceType(ref, classType.getSupertype());

        if (refType == null) {
            for (JavaType.FullyQualified interface_ : classType.getInterfaces()) {
                refType = fieldReferenceType(ref, interface_);
                if (refType != null) {
                    return refType;
                }
            }
        }

        return refType;
    }

    private String sourceBeforeAsString(String delim) {
        if (cursor >= source.length()) {
            return "";
        }

        int endIndex = source.indexOf(delim, cursor);
        if (endIndex < 0) {
            throw new IllegalStateException("Expected to be able to find " + delim);
        }
        String prefix = source.substring(cursor, endIndex);
        cursor = endIndex + delim.length();
        return prefix;
    }

    private String whitespaceBeforeAsString() {
        int start = cursor;
        while (cursor < source.length() && Character.isWhitespace(source.charAt(cursor))) {
            cursor++;
        }
        return source.substring(start, cursor);
    }

    private static class LinkComment implements Tokens.Comment {
        private final String text;

        private LinkComment(String text) {
            this.text = text;
        }

        @Override
        public String getText() {
            return text;
        }

        @Override
        public int getSourcePos(int index) {
            return index;
        }

        @Override
        public CommentStyle getStyle() {
            return CommentStyle.JAVADOC;
        }

        @Override
        public boolean isDeprecated() {
            return false;
        }
    }

    class JavaVisitor extends TreeScanner<J, Space> {

        @Override
        public J visitMemberSelect(MemberSelectTree node, Space fmt) {
            JCTree.JCFieldAccess fieldAccess = (JCTree.JCFieldAccess) node;
            Expression selected = (Expression) scan(fieldAccess.selected, Space.EMPTY);
            // Capture whitespace before the dot - this goes in JLeftPadded.before
            String whitespaceBeforeDot = sourceBeforeAsString(".");
            // Capture whitespace after the dot - this goes in Identifier.prefix
            String whitespaceAfterDot = whitespaceBeforeAsString();
            cursor += fieldAccess.name.toString().length();
            return new J.FieldAccess(randomId(), fmt, Markers.EMPTY,
                    selected,
                    new JLeftPadded<>(
                            Space.build(whitespaceBeforeDot, emptyList()),
                            new J.Identifier(randomId(),
                                    Space.build(whitespaceAfterDot, emptyList()),
                                    Markers.EMPTY,
                                    emptyList(),
                                    fieldAccess.name.toString(), null, null),
                            Markers.EMPTY),
                    typeMapping.type(node));
        }

        @Override
        public J visitIdentifier(IdentifierTree node, Space fmt) {
            String name = node.getName().toString();
            cursor += name.length();
            JavaType type = typeMapping.type(node);
            return new J.Identifier(randomId(), fmt, Markers.EMPTY, emptyList(), name, type, null);
        }

        @Override
        public J visitPrimitiveType(PrimitiveTypeTree node, Space fmt) {
            JCTree.JCPrimitiveTypeTree primitiveType = (JCTree.JCPrimitiveTypeTree) node;
            String name = primitiveType.toString();
            cursor += name.length();
            return new J.Identifier(randomId(), fmt, Markers.EMPTY, emptyList(), name, typeMapping.primitive(primitiveType.typetag), null);
        }

        @Override
        public J visitArrayType(ArrayTypeTree node, Space fmt) {
            TypeTree elemType = (TypeTree) scan(node.getType(), Space.EMPTY);

            int saveCursor = cursor;
            Space before = whitespace();
            JLeftPadded<Space> dimension;
            if (source.startsWith("[", cursor)) {
                cursor++;
                dimension = JLeftPadded.build(Space.build(sourceBeforeAsString("]"), emptyList())).withBefore(before);
            } else if (source.startsWith("...", cursor)) {
                // Varargs (e.g. `Object...`) is array-typed; model it as a J.ArrayType and record
                // the `...` syntax with a marker so it round-trips and is structurally discoverable.
                cursor += 3;
                return new J.ArrayType(
                        randomId(),
                        fmt,
                        Markers.EMPTY.add(new Varargs(randomId())),
                        elemType,
                        null,
                        JLeftPadded.build(Space.EMPTY).withBefore(before),
                        typeMapping.type(node)
                );
            } else {
                cursor = saveCursor;
                return elemType.withPrefix(fmt);
            }

            return new J.ArrayType(
                    randomId(),
                    fmt,
                    Markers.EMPTY,
                    elemType,
                    null,
                    dimension,
                    typeMapping.type(node)
            );
        }

        private Space whitespace() {
            int nextNonWhitespace = indexOfNextNonWhitespace(cursor, source);
            if (nextNonWhitespace == cursor) {
                return EMPTY;
            }
            Space space = format(source, cursor, nextNonWhitespace);
            cursor = nextNonWhitespace;
            return space;
        }

        @Override
        public J visitParameterizedType(ParameterizedTypeTree node, Space fmt) {
            NameTree id = (NameTree) javaVisitor.scan(node.getType(), Space.EMPTY);
            List<JRightPadded<Expression>> expressions = new ArrayList<>(node.getTypeArguments().size());
            String spaceBeforeTypeParams = whitespaceBeforeAsString();
            cursor += 1; // skip '<', JavaDocVisitor does not interpret List <Integer> as Parameterized.
            int argsSize = node.getTypeArguments().size();
            for (int i = 0; i < argsSize; i++) {
                Space space = Space.build(whitespaceBeforeAsString(), emptyList());
                JRightPadded<Expression> expression = JRightPadded.build((Expression) javaVisitor.scan(node.getTypeArguments().get(i), space));
                Space after;
                if (i == argsSize - 1) {
                    after = Space.build(sourceBeforeAsString(">"), emptyList());
                } else {
                    after = Space.build(sourceBeforeAsString(","), emptyList());
                }
                expression = expression.withAfter(after);
                expressions.add(expression);
            }
            JContainer<Expression> typeArgs = JContainer.build(expressions)
                    .withBefore(Space.build(spaceBeforeTypeParams, emptyList()));
            return new J.ParameterizedType(randomId(), fmt, Markers.EMPTY, id, typeArgs, typeMapping.type(node));
        }

        @Override
        public J visitWildcard(WildcardTree node, Space fmt) {
            cursor++; // skip '?'

            JCTree.JCWildcard wildcard = (JCTree.JCWildcard) node;
            JLeftPadded<J.Wildcard.Bound> bound = null;

            if (wildcard.kind.kind != null) {
                switch (wildcard.kind.kind) {
                    case EXTENDS:
                        bound = JLeftPadded.build(J.Wildcard.Bound.Extends).withBefore(whitespace());
                        cursor += "extends".length();
                        break;
                    case SUPER:
                        bound = JLeftPadded.build(J.Wildcard.Bound.Super).withBefore(whitespace());
                        cursor += "super".length();
                        break;
                }
            }

            NameTree boundedType = null;
            if (wildcard.inner != null) {
                boundedType = (NameTree) scan(wildcard.inner, whitespace());
            }

            return new J.Wildcard(randomId(), fmt, Markers.EMPTY, bound, boundedType);
        }
    }
}
