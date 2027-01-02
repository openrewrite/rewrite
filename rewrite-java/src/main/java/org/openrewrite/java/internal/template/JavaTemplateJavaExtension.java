/*
 * Copyright 2022 the original author or authors.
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
package org.openrewrite.java.internal.template;

import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.Tree;
import org.openrewrite.TreeVisitor;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.JavaTemplate;
import org.openrewrite.java.JavaVisitor;
import org.openrewrite.java.QualifyHiddenTypeReferences;
import org.openrewrite.java.internal.LineStart;
import org.openrewrite.java.marker.Varargs;
import org.openrewrite.java.service.SourceFileStatementService;
import org.openrewrite.java.trait.Scope;
import org.openrewrite.java.tree.*;
import org.openrewrite.marker.Markers;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.Predicate;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toList;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.java.tree.Space.Location.*;

/**
 * Not so much an extension as the FOUNDATION of templating for the Java family of languages. Nevertheless, the
 * base class gives us an opportunity to extract this long block of code from {@link JavaTemplate} itself and
 * make it a bit more readable.
 */
public class JavaTemplateJavaExtension extends JavaTemplateLanguageExtension {
    private static final J.Block EMPTY_BLOCK = new J.Block(randomId(), Space.EMPTY,
            Markers.EMPTY, new JRightPadded<>(false, Space.EMPTY, Markers.EMPTY),
            emptyList(), Space.format(" "));

    private final boolean autoFormat;

    public JavaTemplateJavaExtension(JavaTemplateParser templateParser, Substitutions substitutions,
                                     String substitutedTemplate, JavaCoordinates coordinates,
                                     boolean autoFormat) {
        super(templateParser, substitutions, substitutedTemplate, coordinates);
        this.autoFormat = autoFormat;
    }

    @Override
    public TreeVisitor<? extends J, Integer> getMixin() {
        return new JavaVisitor<Integer>() {
            @Override
            public <J2 extends J> J2 autoFormat(J2 j, @Nullable J stopAfter, Integer p, Cursor parent) {
                if (!autoFormat) {
                    return j;
                }
                return substitutions.restoreExpressionTrivia(super.autoFormat(j, stopAfter, p, parent), parent);
            }

            @Override
            public @Nullable J visit(@Nullable Tree tree, Integer p) {
                J j = super.visit(tree, p);
                if (j != null && j != tree && mode == JavaCoordinates.Mode.REPLACEMENT &&
                    tree instanceof Expression && ((J) tree).isScope(insertionPoint) &&
                    j.getPrefix().isEmpty() && followsKeyword((J) tree) && startsWithWord(j)) {
                    return j.withPrefix(Space.SINGLE_SPACE);
                }
                return j;
            }

            private boolean startsWithWord(J j) {
                String source = j.print(getCursor());
                return !source.isEmpty() && Character.isJavaIdentifierPart(source.charAt(0));
            }

            /**
             * Whether nothing separates an expression from a keyword, as in {@code return!a} or {@code return(a)+b}.
             * The code that replaces it can start with a word, which would join the keyword.
             */
            private boolean followsKeyword(J expression) {
                J child = expression;
                Cursor cursor = getCursor().getValue() instanceof J ? getCursor() : getCursor().getParentTreeCursor();
                for (; child.getPrefix().isEmpty(); cursor = cursor.getParentTreeCursor()) {
                    Object parent = cursor.getValue();
                    if (parent instanceof J.Return || parent instanceof J.Throw || parent instanceof J.Yield ||
                        parent instanceof J.If.Else) {
                        return true;
                    }
                    if (parent instanceof J.Assert) {
                        return ((J.Assert) parent).getCondition().isScope(child);
                    }
                    if (parent instanceof J.DoWhileLoop) {
                        return ((J.DoWhileLoop) parent).getBody().isScope(child);
                    }
                    if (parent instanceof J.Case) {
                        Expression guard = ((J.Case) parent).getGuard();
                        return guard != null && guard.isScope(child) ||
                               ((J.Case) parent).getCaseLabels().stream().findFirst().filter(child::isScope).isPresent();
                    }
                    Expression first = firstOperand(parent);
                    if (first == null || !first.isScope(child)) {
                        return false;
                    }
                    child = (J) parent;
                }
                return false;
            }

            private @Nullable Expression firstOperand(Object tree) {
                if (tree instanceof J.Binary) {
                    return ((J.Binary) tree).getLeft();
                }
                if (tree instanceof J.Ternary) {
                    return ((J.Ternary) tree).getCondition();
                }
                if (tree instanceof J.InstanceOf) {
                    return ((J.InstanceOf) tree).getExpression();
                }
                if (tree instanceof J.MethodInvocation) {
                    return ((J.MethodInvocation) tree).getSelect();
                }
                if (tree instanceof J.FieldAccess) {
                    return ((J.FieldAccess) tree).getTarget();
                }
                if (tree instanceof J.ArrayAccess) {
                    return ((J.ArrayAccess) tree).getIndexed();
                }
                return tree instanceof J.MemberReference ? ((J.MemberReference) tree).getContaining() : null;
            }

            /**
             * Code that replaces code which started its line, or that changes part of a line that a declaration or
             * statement starts, keeps the indentation and comments the line started with, rather than the
             * indentation that a file formatted from scratch would give it. Blank lines above it keep their bytes, and
             * the lines it nests are formatted as usual.
             */
            private <J2 extends J> J2 keepLineStart(J2 formatted, Space original) {
                return formatted.withPrefix(LineStart.keep(formatted.getPrefix(), original, original));
            }

            /**
             * A declaration, or code in place of one, also keeps the indentation of the line that holds its
             * modifiers and name, below any annotations the template added or replaced.
             */
            private <J2 extends J> J2 keepDeclarationLines(J2 formatted, J original, Space prefix) {
                return LineStart.keepDeclarationLine(keepLineStart(formatted, prefix), original, prefix);
            }

            @Override
            public J visitAnnotation(J.Annotation annotation, Integer p) {
                if (loc == ANNOTATION_PREFIX && mode == JavaCoordinates.Mode.REPLACEMENT &&
                    isScope(annotation)) {
                    List<J.Annotation> gen = unsubstitute(templateParser.parseAnnotations(getCursor(), substitutedTemplate));
                    if (gen.isEmpty()) {
                        throw new IllegalStateException("Unable to parse annotation from template: \n" +
                                                        substitutedTemplate +
                                                        "\nUse JavaTemplate.Builder.doBeforeParseTemplate() to see what stub is being generated and include it in any bug report.");
                    }
                    return gen.get(0).withPrefix(annotation.getPrefix());
                } else if (loc == ANNOTATION_ARGUMENTS && mode == JavaCoordinates.Mode.REPLACEMENT &&
                           isScope(annotation)) {
                    List<J.Annotation> gen = unsubstitute(templateParser.parseAnnotations(getCursor(), "@Example(" + substitutedTemplate + ")"));
                    if (gen.isEmpty()) {
                        throw new IllegalStateException("Unable to parse annotation arguments from template: \n" +
                                                        substitutedTemplate +
                                                        "\nUse JavaTemplate.Builder.doBeforeParseTemplate() to see what stub is being generated and include it in any bug report.");
                    }
                    return annotation.withArguments(gen.get(0).getArguments());
                }

                return super.visitAnnotation(annotation, p);
            }

            @Override
            public @Nullable J preVisit(J tree, Integer p) {
                if (loc == STATEMENT_PREFIX && mode != JavaCoordinates.Mode.REPLACEMENT && tree instanceof JavaSourceFile) {
                    J spliced = insertIntoSourceFile((JavaSourceFile) tree, p);
                    if (spliced != null) {
                        stopAfterPreVisit();
                        return spliced;
                    }
                }
                return super.preVisit(tree, p);
            }

            /**
             * A Groovy script has no block around its top-level statements, so the list the new statement joins can
             * only be reached on the source file itself.
             */
            private @Nullable J insertIntoSourceFile(JavaSourceFile cu, Integer p) {
                SourceFileStatementService statements = cu.service(SourceFileStatementService.class);
                List<Statement> spliced = spliceIntoStatements(statements.getStatements(cu), p);
                return spliced == null ? null : statements.withStatements(cu, spliced);
            }

            private @Nullable List<Statement> spliceIntoStatements(List<Statement> statements, Integer p) {
                if (statements.stream().noneMatch(this::isScope)) {
                    return null;
                }
                return ListUtils.flatMap(statements, statement -> {
                    if (!isScope(statement)) {
                        return statement;
                    }
                    return spliceAround(statement, unsubstituteStatements(templateParser.parseBlockStatements(
                            new Cursor(getCursor(), insertionPoint), Statement.class, substitutedTemplate,
                            substitutions.getTypeVariables(), loc, mode)), p);
                });
            }

            /**
             * Position generated statements around the one the coordinate anchors on. An anchor that does not begin
             * its own line leads a script: it has no line break to hand over, and the block it may nominally sit in
             * is not an indentation level, so its neighbours are placed rather than formatted.
             */
            private List<Statement> spliceAround(Statement anchor, List<Statement> gen, Integer p) {
                if (gen.isEmpty() && mode != JavaCoordinates.Mode.REPLACEMENT && !substitutedTemplate.trim().isEmpty()) {
                    throw new IllegalArgumentException("Expected a template that would generate at least one " +
                                                       "statement to insert " + (mode == JavaCoordinates.Mode.BEFORE ? "before" : "after") + " a statement, but generated none. " +
                                                       "Template:\n" + substitutedTemplate + "\nSubstitutions:\n" + substitutions +
                                                       "\nStatement:\n" + anchor);
                }
                boolean anchorBeginsLine = anchor.getPrefix().getWhitespace().contains("\n");
                Cursor parent = getCursor();
                for (int i = 0; i < gen.size(); i++) {
                    Statement s = gen.get(i);
                    if (anchorBeginsLine && i == 0 && mode == JavaCoordinates.Mode.REPLACEMENT) {
                        Space prefix = firstPrefix(anchor);
                        gen.set(i, keepDeclarationLines(autoFormat(s.withPrefix(prefix), p, parent), anchor, prefix));
                    } else if (anchorBeginsLine) {
                        gen.set(i, autoFormat(i == 0 ? s.withPrefix(firstPrefix(anchor)) : s, p, parent));
                    } else {
                        gen.set(i, autoFormat(s, p, parent).withPrefix(leadingPrefix(anchor, i)));
                    }
                }
                switch (mode) {
                    case BEFORE:
                        return ListUtils.concat(gen, anchorBeginsLine ? anchor :
                                (Statement) anchor.withPrefix(Space.format("\n")));
                    case AFTER:
                        return ListUtils.concat(anchor, gen);
                    default:
                        return gen;
                }
            }

            /**
             * The prefix for the first generated statement. When the anchor stays in the tree (BEFORE, AFTER) any
             * blank-line separator above it belongs to the anchor and the new statement joins on a single break at
             * the same indent. When the anchor is removed (REPLACEMENT) the new statement takes its position, so
             * it also takes its whitespace — comments are dropped since replacement removes what they annotated,
             * unless the anchor is passed back in as a parameter.
             */
            private Space firstPrefix(Statement anchor) {
                if (mode == JavaCoordinates.Mode.REPLACEMENT) {
                    return replacedPrefix(anchor);
                }
                String whitespace = anchor.getPrefix().getWhitespace();
                return Space.format("\n" + whitespace.substring(whitespace.lastIndexOf('\n') + 1));
            }

            private Space leadingPrefix(Statement anchor, int i) {
                if (i > 0 || mode == JavaCoordinates.Mode.AFTER) {
                    return Space.format("\n");
                }
                // Displacing the leading statement takes over its comments too, so a license header stays on top
                return mode == JavaCoordinates.Mode.BEFORE ? anchor.getPrefix() : replacedPrefix(anchor);
            }

            private Space replacedPrefix(Statement anchor) {
                return substitutions.isParameter(anchor) ? anchor.getPrefix() :
                        anchor.getPrefix().withComments(emptyList());
            }

            @Override
            public J visitBlock(J.Block block, Integer p) {
                switch (loc) {
                    case BLOCK_END: {
                        if (isScope(block)) {
                            List<Statement> gen = unsubstituteStatements(templateParser.parseBlockStatements(
                                    new Cursor(getCursor().getParentOrThrow(), insertionPoint), Statement.class,
                                    substitutedTemplate, substitutions.getTypeVariables(), loc, mode));

                            if (coordinates.getComparator() != null) {
                                J.Block b = block;
                                for (Statement g : gen) {
                                    b = b.withStatements(
                                            ListUtils.insertInOrder(
                                                    block.getStatements(),
                                                    autoFormat(g, p, getCursor()),
                                                    getComparatorOrThrow()
                                            )
                                    );
                                }
                                return b;
                            }

                            return block.withStatements(
                                    ListUtils.concatAll(
                                            block.getStatements(),
                                            ListUtils.map(gen, (i, s) -> autoFormat(s, p, getCursor()))
                                    )
                            );
                        }
                        break;
                    }
                    case STATEMENT_PREFIX: {
                        List<Statement> spliced = spliceIntoStatements(block.getStatements(), p);
                        if (spliced != null) {
                            return block.withStatements(spliced);
                        }
                        break;
                    }
                }
                return super.visitBlock(block, p);
            }

            @Override
            public J visitClassDeclaration(J.ClassDeclaration classDecl, Integer p) {
                if (isScope(classDecl)) {
                    switch (loc) {
                        case ANNOTATIONS: {
                            List<J.Annotation> gen = unsubstitute(templateParser.parseAnnotations(getCursor(), substitutedTemplate));
                            J.ClassDeclaration c = classDecl;
                            if (mode == JavaCoordinates.Mode.REPLACEMENT) {
                                c = c.withLeadingAnnotations(gen);
                                if (c.getTypeParameters() != null) {
                                    c = c.withTypeParameters(ListUtils.map(c.getTypeParameters(), tp -> tp.withAnnotations(emptyList())));
                                }
                                c = c.withModifiers(ListUtils.map(c.getModifiers(), m -> m.withAnnotations(emptyList())));
                                c = c.getPadding().withKind(c.getPadding().getKind().withAnnotations(emptyList()));
                            } else {
                                for (J.Annotation a : gen) {
                                    c = c.withLeadingAnnotations(ListUtils.insertInOrder(c.getLeadingAnnotations(), a,
                                            getComparatorOrThrow()));
                                }
                            }
                            c = autoFormat(c, c.getName(), p, getCursor().getParentOrThrow());
                            return keepDeclarationLines(c, classDecl, classDecl.getPrefix());
                        }
                        case EXTENDS: {
                            TypeTree anExtends = unsubstitute(templateParser.parseExtends(getCursor(), substitutedTemplate));
                            J.ClassDeclaration c = classDecl.withExtends(anExtends);

                            //noinspection ConstantConditions
                            return c.getPadding().withExtends(c.getPadding().getExtends().withBefore(Space.format(" ")));
                        }
                        case IMPLEMENTS: {
                            List<TypeTree> implementings = unsubstitute(templateParser.parseImplements(getCursor(), substitutedTemplate));
                            List<JavaType.FullyQualified> implementsTypes = implementings.stream()
                                    .map(TypedTree::getType)
                                    .map(TypeUtils::asFullyQualified)
                                    .filter(Objects::nonNull)
                                    .collect(toList());
                            J.ClassDeclaration c = classDecl;

                            if (mode == JavaCoordinates.Mode.REPLACEMENT) {
                                c = c.withImplements(implementings);
                                //noinspection ConstantConditions
                                c = c.getPadding().withImplements(c.getPadding().getImplements().withBefore(Space.EMPTY));
                            } else {
                                c = c.withImplements(ListUtils.concatAll(c.getImplements(), implementings));
                            }
                            JavaType.Parameterized parameterized = TypeUtils.asParameterized(c.getType());
                            JavaType.Class classType = TypeUtils.asClass(parameterized == null ? c.getType() : parameterized.getType());
                            if (classType != null) {
                                classType = classType.withInterfaces(ListUtils.concatAll(classType.getInterfaces(), implementsTypes));
                                c = c.withType(parameterized == null ? classType : parameterized.withType(classType));
                            }

                            //noinspection ConstantConditions
                            return keepLineStart(autoFormat(c, c.getImplements().get(c.getImplements().size() - 1), p,
                                    getCursor().getParentOrThrow()), classDecl.getPrefix());
                        }
                        case TYPE_PARAMETERS: {
                            List<J.TypeParameter> typeParameters = unsubstitute(templateParser.parseTypeParameters(getCursor(), substitutedTemplate));
                            J.ClassDeclaration c = classDecl.withTypeParameters(typeParameters);
                            JavaType.Parameterized parameterized = TypeUtils.asParameterized(c.getType());
                            JavaType.Class classType = TypeUtils.asClass(parameterized == null ? c.getType() : parameterized.getType());
                            // A type parameter's name is untyped, so its variable is built from its bounds, without
                            // an Object bound as the parser leaves that out
                            List<JavaType> typeVariables = typeParameters.stream()
                                    .filter(tp -> tp.getName() instanceof J.Identifier)
                                    .map(tp -> {
                                        List<JavaType> bounds = tp.getBounds() == null ? emptyList() :
                                                tp.getBounds().stream().map(TypedTree::getType)
                                                        .filter(b -> b != null && !TypeUtils.isObject(b))
                                                        .collect(toList());
                                        return new JavaType.GenericTypeVariable(null,
                                                ((J.Identifier) tp.getName()).getSimpleName(), bounds.isEmpty() ?
                                                JavaType.GenericTypeVariable.Variance.INVARIANT :
                                                JavaType.GenericTypeVariable.Variance.COVARIANT, bounds);
                                    })
                                    .collect(toList());
                            if (classType != null && typeVariables.size() == typeParameters.size()) {
                                // a generic class is typed with its type variables as its own type arguments
                                classType = classType.withTypeParameters(typeVariables);
                                JavaType.FullyQualified type = typeVariables.isEmpty() ? classType :
                                        new JavaType.Parameterized(null, classType, typeVariables);
                                c = c.withType(type).withName(c.getName().withType(type));
                            }
                            return c;
                        }
                    }
                }
                return super.visitClassDeclaration(classDecl, p);
            }

            @Override
            public J visitExpression(Expression expression, Integer p) {
                if ((loc == EXPRESSION_PREFIX ||
                     loc == STATEMENT_PREFIX && expression instanceof Statement) &&
                    isScope(expression)) {
                    return keepLineStart(autoFormat(unsubstitute(templateParser.parseExpression(
                                    getCursor(),
                                    substitutedTemplate,
                                    substitutions.getTypeVariables(),
                                    loc))
                            .withPrefix(expression.getPrefix()), p), expression.getPrefix());
                }
                return expression;
            }

            @Override
            public J visitFieldAccess(J.FieldAccess fa, Integer p) {
                if (loc == FIELD_ACCESS_PREFIX && isScope(fa)) {
                    return keepLineStart(autoFormat(unsubstitute(templateParser.parseExpression(
                                    getCursor(),
                                    substitutedTemplate,
                                    substitutions.getTypeVariables(),
                                    loc))
                            .withPrefix(fa.getPrefix()), p), fa.getPrefix());
                } else if (loc == STATEMENT_PREFIX && isScope(fa)) {
                    // NOTE: while `J.FieldAccess` inherits from `Statement` they can only ever be used as expressions
                    return keepLineStart(autoFormat(unsubstitute(templateParser.parseExpression(
                                    getCursor(),
                                    substitutedTemplate,
                                    substitutions.getTypeVariables(),
                                    loc))
                            .withPrefix(fa.getPrefix()), p), fa.getPrefix());
                }
                return super.visitFieldAccess(fa, p);
            }

            @Override
            public J visitIf(J.If iff, Integer p) {
                if (loc == ELSE_PREFIX && isScope(iff)) {
                    List<Statement> gen = unsubstituteStatements(templateParser.parseBlockStatements(
                            new Cursor(getCursor().getParentOrThrow(), insertionPoint), Statement.class,
                            substitutedTemplate, substitutions.getTypeVariables(), loc, mode));
                    if (gen.size() != 1) {
                        throw new IllegalArgumentException("Expected a template that would generate exactly one " +
                                                           "statement to become an else branch, but generated " + gen.size() +
                                                           ". Template:\n" + substitutedTemplate);
                    }
                    Statement branch = gen.get(0);
                    J.If.Else existing = iff.getElsePart();
                    if (existing != null) {
                        // Keep the chain: what this `if` used to fall through to now hangs off the new branch
                        if (!(branch instanceof J.If)) {
                            throw new IllegalArgumentException("Adding an else branch to an `if` that already has " +
                                                               "one requires a template that produces an `if`, so that " +
                                                               "the existing branch has somewhere to hang. Template:\n" + substitutedTemplate);
                        }
                        branch = ((J.If) branch).withElsePart(existing);
                    }
                    J.If.Else elsePart = new J.If.Else(randomId(), Space.SINGLE_SPACE, Markers.EMPTY,
                            JRightPadded.build(branch.withPrefix(Space.SINGLE_SPACE)));
                    return keepLineStart(autoFormat(iff.withElsePart(elsePart), p, getCursor().getParentOrThrow()),
                            iff.getPrefix());
                }
                return super.visitIf(iff, p);
            }

            @Override
            public J visitIdentifier(J.Identifier ident, Integer p) {
                // ONLY for backwards compatibility, otherwise the same as expression replacement
                if (loc == IDENTIFIER_PREFIX && isScope(ident)) {
                    return keepLineStart(autoFormat(unsubstitute(templateParser.parseExpression(
                                    getCursor(),
                                    substitutedTemplate,
                                    substitutions.getTypeVariables(),
                                    loc))
                            .withPrefix(ident.getPrefix()), p), ident.getPrefix());
                }
                return super.visitIdentifier(ident, p);
            }

            @Override
            public J visitLambda(J.Lambda lambda, Integer p) {
                if (loc == LAMBDA_PARAMETERS_PREFIX && isScope(lambda.getParameters())) {
                    return lambda.withParameters(unsubstitute(templateParser.parseLambdaParameters(getCursor(), substitutedTemplate)));
                }
                if (loc == STATEMENT_PREFIX && isScope(lambda)) {
                    return maybeReplaceStatement(lambda, J.class, 0);
                }
                // Recurse into the lambda's body so that templates targeting an expression or
                // statement inside the body (e.g. `lambda.getBody().getCoordinates().replace()`)
                // can find their scope. Without this, the visitor stops at the lambda and the
                // apply call silently returns the input unchanged.
                return super.visitLambda(lambda, p);
            }

            @Override
            public J visitMethodDeclaration(J.MethodDeclaration method, Integer p) {
                if (isScope(method)) {
                    switch (loc) {
                        case ANNOTATIONS: {
                            List<J.Annotation> gen = unsubstitute(templateParser.parseAnnotations(getCursor(), substitutedTemplate));
                            J.MethodDeclaration m = method;
                            if (mode == JavaCoordinates.Mode.REPLACEMENT) {
                                m = method.withLeadingAnnotations(gen);
                                if (m.getTypeParameters() != null) {
                                    m = m.withTypeParameters(ListUtils.map(m.getTypeParameters(), tp -> tp.withAnnotations(emptyList())));
                                }
                                if (m.getReturnTypeExpression() instanceof J.AnnotatedType) {
                                    m = m.withReturnTypeExpression(((J.AnnotatedType) m.getReturnTypeExpression()).getTypeExpression());
                                }
                                m = m.withModifiers(ListUtils.map(m.getModifiers(), m2 -> m2.withAnnotations(emptyList())));
                                m = m.getAnnotations().withName(m.getAnnotations().getName().withAnnotations(emptyList()));
                            } else {
                                for (J.Annotation a : gen) {
                                    m = m.withLeadingAnnotations(ListUtils.insertInOrder(m.getLeadingAnnotations(), a,
                                            getComparatorOrThrow()));
                                }
                            }
                            m = autoFormat(m, m.getName(), p, getCursor().getParentOrThrow());
                            return keepDeclarationLines(m, method, method.getPrefix());
                        }
                        case BLOCK_PREFIX: {
                            List<Statement> gen = unsubstituteStatements(templateParser.parseBlockStatements(getCursor(), Statement.class,
                                    substitutedTemplate, substitutions.getTypeVariables(), loc, mode));
                            J.Block body = method.getBody();
                            if (body == null) {
                                body = EMPTY_BLOCK;
                            }
                            body = body.withStatements(gen);
                            return method.withBody(autoFormat(body, p, getCursor()));
                        }
                        case METHOD_DECLARATION_PARAMETERS: {
                            List<Statement> parameters = unsubstitute(templateParser.parseParameters(getCursor(), substitutedTemplate));

                            // Update the J.MethodDeclaration's type information to reflect its new parameter list
                            JavaType.Method type = method.getMethodType();
                            if (type != null) {
                                List<String> paramNames = new ArrayList<>(parameters.size());
                                List<JavaType> paramTypes = new ArrayList<>(parameters.size());
                                for (Statement parameter : parameters) {
                                    if (!(parameter instanceof J.VariableDeclarations)) {
                                        throw new IllegalArgumentException(
                                                "Only variable declarations may be part of a method declaration's parameter " +
                                                "list:" + parameter.print(getCursor()));
                                    }
                                    J.VariableDeclarations decl = (J.VariableDeclarations) parameter;
                                    if (decl.getVariables().size() != 1) {
                                        throw new IllegalArgumentException(
                                                "Multi-variable declarations may not be used in a method declaration's " +
                                                "parameter list: " + parameter.print(getCursor()));
                                    }
                                    J.VariableDeclarations.NamedVariable namedVariable = decl.getVariables().get(0);
                                    paramNames.add(namedVariable.getSimpleName());
                                    // Make a best-effort attempt to update the type information
                                    if (namedVariable.getType() == null && decl.getTypeExpression() instanceof J.Identifier) {
                                        // null if the type of the argument is a generic type parameter
                                        // Try to find an appropriate type from the method itself
                                        J.Identifier declTypeIdent = (J.Identifier) decl.getTypeExpression();
                                        String typeParameterName = declTypeIdent.getSimpleName();
                                        List<J.TypeParameter> typeParameters = (method.getTypeParameters() == null) ? emptyList() : method.getTypeParameters();
                                        for (J.TypeParameter typeParameter : typeParameters) {
                                            J.Identifier typeParamIdent = (J.Identifier) typeParameter.getName();
                                            if (typeParamIdent.getSimpleName().equals(typeParameterName)) {
                                                List<TypeTree> bounds = typeParameter.getBounds();
                                                JavaType.FullyQualified bound;
                                                if (bounds == null || bounds.isEmpty()) {
                                                    bound = JavaType.ShallowClass.build("java.lang.Object");
                                                } else {
                                                    bound = (JavaType.FullyQualified) bounds.get(0);
                                                }

                                                JavaType.GenericTypeVariable genericType = new JavaType.GenericTypeVariable(
                                                        null, typeParamIdent.getSimpleName(),
                                                        JavaType.GenericTypeVariable.Variance.COVARIANT,
                                                        singletonList(bound));

                                                paramTypes.add(genericType);
                                            }
                                        }
                                    } else {
                                        paramTypes.add(namedVariable.getType());
                                    }
                                }

                                Statement last = parameters.isEmpty() ? null : parameters.get(parameters.size() - 1);
                                Set<Flag> flags = EnumSet.noneOf(Flag.class);
                                flags.addAll(type.getFlags());
                                if (last instanceof J.VariableDeclarations && isVarargs((J.VariableDeclarations) last)) {
                                    flags.add(Flag.Varargs);
                                } else {
                                    flags.remove(Flag.Varargs);
                                }
                                type = type.withParameterNames(paramNames).withParameterTypes(paramTypes).withFlags(flags);
                                // the template's stub method owns the parsed parameters until they are given this one
                                JavaType.Method owner = type;
                                parameters = ListUtils.map(parameters, parameter -> {
                                    J.VariableDeclarations decl = (J.VariableDeclarations) parameter;
                                    return decl.withVariables(ListUtils.map(decl.getVariables(), v -> {
                                        JavaType.Variable owned = v.getVariableType() == null ? null : v.getVariableType().withOwner(owner);
                                        return owned == null ? v : v.withVariableType(owned).withName(v.getName().withFieldType(owned));
                                    }));
                                });
                            }

                            J.MethodDeclaration m = method.withParameters(parameters).withMethodType(type).withName(method.getName().withType(type));
                            // without a method type the parameters still belong to the template's stub
                            return type == null ? m : retypeParameterReads(m, new Cursor(getCursor().getParentOrThrow(), m));
                        }
                        case THROWS: {
                            J.MethodDeclaration m = method.withThrows(unsubstitute(templateParser.parseThrows(getCursor(), substitutedTemplate)));

                            // Update method type information to reflect the new checked exceptions
                            JavaType.Method type = m.getMethodType();
                            if (type != null) {
                                List<JavaType> newThrows = new ArrayList<>();
                                List<NameTree> throws_ = (m.getThrows() == null) ? emptyList() : m.getThrows();
                                for (NameTree t : throws_) {
                                    J.Identifier exceptionIdent = (J.Identifier) t;
                                    newThrows.add(exceptionIdent.getType());
                                }
                                type = type.withThrownExceptions(newThrows);
                            }

                            //noinspection ConstantConditions
                            return m.getPadding().withThrows(m.getPadding().getThrows().withBefore(Space.format(" ")))
                                    .withMethodType(type).withName(method.getName().withType(type));
                        }
                        case TYPE_PARAMETERS: {
                            List<J.TypeParameter> typeParameters = unsubstitute(templateParser.parseTypeParameters(getCursor(), substitutedTemplate));
                            J.MethodDeclaration m = method.withTypeParameters(typeParameters);
                            if (m.getName().getType() != null) {
                                m = m.withName(method.getName().withType(m.getMethodType()));
                            }
                            return keepLineStart(autoFormat(m, typeParameters.get(typeParameters.size() - 1), p,
                                    getCursor().getParentOrThrow()), method.getPrefix());
                        }
                    }
                }
                return super.visitMethodDeclaration(method, p);
            }

            @Override
            public J visitMethodInvocation(J.MethodInvocation method, Integer integer) {
                if (getCursor().firstEnclosing(Javadoc.DocComment.class) != null) {
                    // We don't have support for changing method references in Javadoc comments (yet), so it's safer not to attempt any changes
                    if (isScope(method)) {
                        // Record the deliberate skip, so it isn't reported as a scope that could never be matched
                        substituted = true;
                    }
                    return method;
                }
                if ((loc == METHOD_INVOCATION_ARGUMENTS || loc == METHOD_INVOCATION_NAME) && isScope(method)) {
                    J.MethodInvocation m;
                    if (loc == METHOD_INVOCATION_ARGUMENTS) {
                        m = unsubstitute(templateParser.parseMethodArguments(getCursor(), substitutedTemplate, substitutions.getTypeVariables(), loc));
                        m = autoFormat(m, 0);
                        m = method.withArguments(m.getArguments()).withMethodType(m.getMethodType());
                    } else {
                        m = unsubstitute(templateParser.parseMethod(getCursor(), substitutedTemplate, substitutions.getTypeVariables(), loc));
                        m = autoFormat(m, 0);
                        m = method.withName(m.getName()).withArguments(m.getArguments()).withMethodType(m.getMethodType());
                    }

                    // This will only happen if the template encountered non-fatal errors during parsing
                    // Make a best-effort attempt to recover by patching together a new Method type from the old one
                    // There are many ways this type could be not quite right, but leaving the type alone is likely to cause MethodMatcher false-positives
                    // The call takes a listed overload of the template's name instead, if one takes the new arguments
                    JavaType.Method mt = method.getMethodType();
                    JavaType.Method overload = null;
                    if (m.getMethodType() == null && mt != null) {
                        overload = overloadTaking(mt, m.getSimpleName(), m.getArguments());
                    }
                    if (overload != null) {
                        m = m.withMethodType(overload);
                    } else if (m.getMethodType() == null && mt != null) {
                        List<JavaType> argTypes = m.getArguments().stream()
                                .map(Expression::getType)
                                .map(it -> {
                                    // Invoking a method with a string literal still means the invocation has the class type
                                    if (it == JavaType.Primitive.String) {
                                        return JavaType.ShallowClass.build("java.lang.String");
                                    }
                                    return it;
                                })
                                .collect(toList());
                        mt = mt.withParameterTypes(argTypes);
                        if (mt.hasFlags(Flag.Varargs)) {
                            // the patched method takes a parameter per argument
                            Set<Flag> flags = EnumSet.copyOf(mt.getFlags());
                            flags.remove(Flag.Varargs);
                            mt = mt.withFlags(flags);
                        }
                        m = m.withMethodType(mt);
                    }
                    if (m.getName().getType() != null) {
                        m = m.withName(m.getName().withType(m.getType()));
                    }
                    return m;
                }
                Object parentValue = getCursor().getParentTreeCursor().getValue();
                if (loc == STATEMENT_PREFIX && isScope(method) &&
                    (parentValue instanceof J.Return ||
                     parentValue instanceof J.Assignment ||
                     parentValue instanceof J.AssignmentOperation ||
                     parentValue instanceof J.TypeCast)) {
                    // Method invocation is used as an expression (e.g., inside return, assignment, type cast),
                    // not as a standalone statement in a block. Parse as expression replacement.
                    return keepLineStart(autoFormat(unsubstitute(templateParser.parseExpression(
                                    getCursor(),
                                    substitutedTemplate,
                                    substitutions.getTypeVariables(),
                                    loc))
                            .withPrefix(method.getPrefix()), integer), method.getPrefix());
                }
                if (isScope(method)) {
                    return maybeReplaceStatement(method, J.class, 0);
                }
                // Descend, so that a coordinate on something nested in the arguments is still reachable
                return super.visitMethodInvocation(method, integer);
            }

            @Override
            public J visitNewClass(J.NewClass newClass, Integer p) {
                if (isScope(newClass)) {
                    Object parentValue = getCursor().getParentTreeCursor().getValue();
                    if (loc == STATEMENT_PREFIX &&
                        (parentValue instanceof J.Return ||
                         parentValue instanceof J.Assignment ||
                         parentValue instanceof J.AssignmentOperation ||
                         parentValue instanceof J.TypeCast)) {
                        return keepLineStart(autoFormat(unsubstitute(templateParser.parseExpression(
                                        getCursor(),
                                        substitutedTemplate,
                                        substitutions.getTypeVariables(),
                                        loc))
                                .withPrefix(newClass.getPrefix()), p), newClass.getPrefix());
                    }
                    // allow a `J.NewClass` to also be replaced by an expression
                    return maybeReplaceStatement(newClass, J.class, p);
                }
                return super.visitNewClass(newClass, p);
            }

            @Override
            public J visitPackage(J.Package pkg, Integer integer) {
                if (loc == PACKAGE_PREFIX && isScope(pkg)) {
                    return pkg.withExpression(unsubstitute(templateParser.parsePackage(getCursor(), substitutedTemplate)));
                }
                return super.visitPackage(pkg, integer);
            }

            @Override
            public J visitStatement(Statement statement, Integer p) {
                return maybeReplaceStatement(statement, Statement.class, p);
            }

            private <J3 extends J> J3 maybeReplaceStatement(Statement statement, Class<J3> expected, Integer p) {
                if (loc == STATEMENT_PREFIX && isScope(statement)) {
                    if (mode == JavaCoordinates.Mode.REPLACEMENT) {
                        List<J3> gen = unsubstitute(templateParser.parseBlockStatements(getCursor(),
                                expected, substitutedTemplate, substitutions.getTypeVariables(), loc, mode));
                        J3 replacement;
                        if (gen.size() == 1) {
                            replacement = gen.get(0);
                        } else if (gen.size() == 2 && gen.get(0) instanceof J.Empty) {
                            // for some languages with optional semicolons, templates may generate a statement
                            // and an empty, e.g. for a statement replacement in Groovy for the last statement
                            // of a method that has an implicit return
                            replacement = gen.get(1);
                        } else if (gen.size() == 2 && gen.get(1) instanceof J.Empty) {
                            replacement = gen.get(0);
                        } else {
                            throw new IllegalArgumentException("Expected a template that would generate exactly one " +
                                                               "statement to replace one statement, but generated " + gen.size() +
                                                               ". Template:\n" + substitutedTemplate + "\nSubstitutions:\n" + substitutions +
                                                               "\nStatement:\n" + statement);
                        }
                        if (getCursor().getParentTreeCursor().getValue() instanceof J.Block) {
                            //noinspection unchecked
                            replacement = (J3) substitutions.toStatement(replacement);
                        }
                        return keepDeclarationLines(autoFormat(replacement.withPrefix(statement.getPrefix()), p),
                                statement, statement.getPrefix());
                    }
                    throw new IllegalArgumentException("Cannot insert a new statement before an existing statement and return both to a visit method that returns one statement.");
                }
                //noinspection unchecked
                return (J3) super.visitStatement(statement, p);
            }

            @Override
            public J visitVariableDeclarations(J.VariableDeclarations multiVariable, Integer p) {
                if (isScope(multiVariable)) {
                    if (loc == ANNOTATIONS) {
                        J.VariableDeclarations v = multiVariable;
                        final List<J.Annotation> gen = unsubstitute(templateParser.parseAnnotations(getCursor(), substitutedTemplate));
                        if (mode == JavaCoordinates.Mode.REPLACEMENT) {
                            v = v.withLeadingAnnotations(gen);
                            if (v.getTypeExpression() instanceof J.AnnotatedType) {
                                v = v.withTypeExpression(((J.AnnotatedType) v.getTypeExpression()).getTypeExpression());
                            }
                            v = v.withModifiers(ListUtils.map(v.getModifiers(), m -> m.withAnnotations(emptyList())));
                        } else {
                            for (J.Annotation a : gen) {
                                v = v.withLeadingAnnotations(ListUtils.insertInOrder(v.getLeadingAnnotations(), a,
                                        getComparatorOrThrow()));
                            }
                        }
                        v = autoFormat(v, v.getTypeExpression(), p, getCursor().getParentOrThrow());
                        return keepDeclarationLines(v, multiVariable, multiVariable.getPrefix());
                    }
                }
                return super.visitVariableDeclarations(multiVariable, p);
            }

            private boolean isScope(J test) {
                return !substituted && test.isScope(insertionPoint);
            }

            /**
             * Where the template's code goes, a type that it names may be hidden. The code still has its placeholders
             * here, so names that the parameters bring stay as their author wrote them.
             */
            private <J2 extends J> J2 qualifyHiddenTypes(J2 j) {
                //noinspection unchecked
                return (J2) new QualifyHiddenTypeReferences<Integer>().visitNonNull(j, 0, getCursor());
            }

            private <J2 extends J> List<J2> qualifyHiddenTypes(List<J2> js) {
                return ListUtils.map(js, this::qualifyHiddenTypes);
            }

            private <J2 extends J> @Nullable J2 unsubstitute(J2 j) {
                try {
                    return substitutions.unsubstitute(substitutions.resolveTypeVariables(qualifyHiddenTypes(j)));
                } finally {
                    substituted = true;
                }
            }

            private <J2 extends J> List<J2> unsubstituteStatements(List<J2> js) {
                try {
                    return substitutions.unsubstituteStatements(substitutions.resolveTypeVariables(qualifyHiddenTypes(js)));
                } finally {
                    substituted = true;
                }
            }

            private <J2 extends J> List<J2> unsubstitute(List<J2> js) {
                try {
                    return substitutions.unsubstitute(substitutions.resolveTypeVariables(qualifyHiddenTypes(js)));
                } finally {
                    substituted = true;
                }
            }
        };
    }

    private static boolean varargsTakes(JavaType.Method method, List<@Nullable JavaType> argumentTypes) {
        List<JavaType> parameters = method.getParameterTypes();
        JavaType.Array varargs = parameters.isEmpty() ? null : TypeUtils.asArray(parameters.get(parameters.size() - 1));
        if (!method.hasFlags(Flag.Varargs) || varargs == null || argumentTypes.size() < parameters.size() - 1) {
            return false;
        }
        for (int i = 0; i < argumentTypes.size(); i++) {
            JavaType parameter = i < parameters.size() - 1 ? parameters.get(i) : varargs.getElemType();
            if (!TypeUtils.isAssignableTo(parameter, argumentTypes.get(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * The method of {@code name} that {@code method}'s declaring type lists and that takes the arguments, or
     * {@code method} itself when it has that name. As in javac, one that takes them by fixed arity without boxing
     * comes first, then one that boxes or unboxes them, then one that takes varargs.
     * A listed overload lacks what javac substitutes for a type variable. So when the declaring type or an overload
     * names one, the result is null unless {@code method} has the name and takes the arguments by varargs, as in
     * #9825.
     */
    private static JavaType.@Nullable Method overloadTaking(JavaType.Method method, String name,
                                                            List<Expression> arguments) {
        List<@Nullable JavaType> argumentTypes = new ArrayList<>(arguments.size());
        for (Expression argument : arguments) {
            if (!(argument instanceof J.Empty)) {
                argumentTypes.add(argument.getType());
            }
        }
        boolean ownVarargs = name.equals(method.getName()) && varargsTakes(method, argumentTypes);
        JavaType.FullyQualified declaringType = method.getDeclaringType();
        boolean generic = !declaringType.getTypeParameters().isEmpty() ||
                          declaringType.getMethods().stream().anyMatch(candidate ->
                                  candidate.getName().equals(name) && namesTypeVariable(candidate));
        if (generic && !ownVarargs) {
            return null;
        }
        BiPredicate<JavaType.Method, JavaType.Method> byParameters =
                (candidate, other) -> takes(other.getParameterTypes(), candidate.getParameterTypes(), false);
        JavaType.Method overload = mostSpecific(declaringType, name,
                c -> takes(c.getParameterTypes(), argumentTypes, false), byParameters);
        if (overload == null) {
            overload = mostSpecific(declaringType, name,
                    c -> takes(c.getParameterTypes(), argumentTypes, true), byParameters);
        }
        if (overload == null && !ownVarargs) {
            // As in JLS 15.12.2.5, varargs methods compare by their parameter types expanded to the arguments
            int arity = argumentTypes.size();
            overload = mostSpecific(declaringType, name, c -> varargsTakes(c, argumentTypes), (candidate, other) -> {
                int length = other.getParameterTypes().size() == arity + 1 ? arity + 1 : arity;
                return takes(expanded(other, length), expanded(candidate, length), false);
            });
        }
        if (overload == null && ownVarargs) {
            overload = method;
        }
        if (overload == null || overload == method) {
            return overload;
        }
        // A listed overload lacks the generic declaring type that the parser gives the call, and the receiver's
        // type arguments that a generic declaring type substitutes in the return type
        overload = overload.withDeclaringType(declaringType);
        return generic ? overload.withReturnType(method.getReturnType()) : overload;
    }

    private static JavaType.@Nullable Method mostSpecific(JavaType.FullyQualified declaringType, String name,
                                                         Predicate<JavaType.Method> takesArguments,
                                                         BiPredicate<JavaType.Method, JavaType.Method> moreSpecific) {
        JavaType.Method overload = null;
        for (JavaType.Method candidate : declaringType.getMethods()) {
            if (candidate.getName().equals(name) && takesArguments.test(candidate) &&
                (overload == null || moreSpecific.test(candidate, overload))) {
                overload = candidate;
            }
        }
        return overload;
    }

    private static List<JavaType> expanded(JavaType.Method varargs, int length) {
        List<JavaType> parameters = varargs.getParameterTypes();
        JavaType last = parameters.get(parameters.size() - 1);
        JavaType.Array array = TypeUtils.asArray(last);
        List<JavaType> types = new ArrayList<>(parameters.subList(0, Math.min(length, parameters.size() - 1)));
        while (types.size() < length) {
            types.add(array == null ? last : array.getElemType());
        }
        return types;
    }

    private static boolean takes(List<JavaType> parameters, List<? extends @Nullable JavaType> types, boolean boxing) {
        if (parameters.size() != types.size()) {
            return false;
        }
        for (int i = 0; i < parameters.size(); i++) {
            if (!boxing && isPrimitive(parameters.get(i)) != isPrimitive(types.get(i)) ||
                !TypeUtils.isAssignableTo(parameters.get(i), types.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isVarargs(J.VariableDeclarations parameter) {
        if (parameter.getVarargs() != null) {
            return true;
        }
        TypeTree typeTree = parameter.getTypeExpression();
        while (typeTree instanceof J.AnnotatedType || typeTree instanceof J.ArrayType) {
            if (typeTree instanceof J.AnnotatedType) {
                typeTree = ((J.AnnotatedType) typeTree).getTypeExpression();
            } else if (typeTree.getMarkers().findFirst(Varargs.class).isPresent()) {
                return true;
            } else {
                typeTree = ((J.ArrayType) typeTree).getElementType();
            }
        }
        return false;
    }

    private static boolean isPrimitive(@Nullable JavaType type) {
        return type instanceof JavaType.Primitive &&
               type != JavaType.Primitive.String && type != JavaType.Primitive.Null;
    }

    private static boolean namesTypeVariable(JavaType.Method method) {
        Set<JavaType> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        return namesTypeVariable(method.getReturnType(), visited) ||
               method.getParameterTypes().stream().anyMatch(type -> namesTypeVariable(type, visited)) ||
               method.getThrownExceptions().stream().anyMatch(type -> namesTypeVariable(type, visited));
    }

    private static boolean namesTypeVariable(@Nullable JavaType type, Set<JavaType> visited) {
        if (type == null || !visited.add(type)) {
            return false;
        }
        if (type instanceof JavaType.GenericTypeVariable) {
            JavaType.GenericTypeVariable variable = (JavaType.GenericTypeVariable) type;
            return !"?".equals(variable.getName()) ||
                   variable.getBounds().stream().anyMatch(bound -> namesTypeVariable(bound, visited));
        }
        if (type instanceof JavaType.Parameterized) {
            return ((JavaType.Parameterized) type).getTypeParameters().stream()
                    .anyMatch(parameter -> namesTypeVariable(parameter, visited));
        }
        return type instanceof JavaType.Array && namesTypeVariable(((JavaType.Array) type).getElemType(), visited);
    }

    /**
     * Gives the body's reads of each new parameter that parameter's types. A parameter that keeps the name of one it
     * replaces keeps that one's readers, which still carry the replaced parameter's types.
     */
    private static J.MethodDeclaration retypeParameterReads(J.MethodDeclaration method, Cursor methodCursor) {
        if (method.getBody() == null) {
            return method;
        }
        Map<UUID, J.VariableDeclarations.NamedVariable> readers = new HashMap<>();
        for (Statement parameter : method.getParameters()) {
            if (parameter instanceof J.VariableDeclarations) {
                for (J.VariableDeclarations.NamedVariable variable : ((J.VariableDeclarations) parameter).getVariables()) {
                    if (variable.getVariableType() == null || !TypeUtils.isWellFormedType(variable.getType())) {
                        // an unattributed parameter, such as one typed by a type variable or by a type missing from the
                        // template's classpath, leaves its readers as they are
                        continue;
                    }
                    Scope.bindingOf(methodCursor, variable).ifPresent(binding -> binding.references()
                            .forEach(reference -> readers.put(reference.<J>getValue().getId(), variable)));
                }
            }
        }
        if (readers.isEmpty()) {
            return method;
        }
        return method.withBody((J.Block) new JavaIsoVisitor<Integer>() {
            @Override
            public J.Identifier visitIdentifier(J.Identifier identifier, Integer p) {
                J.VariableDeclarations.NamedVariable variable = readers.get(identifier.getId());
                return variable == null ? identifier :
                        identifier.withType(variable.getType()).withFieldType(variable.getVariableType());
            }
        }.visitNonNull(method.getBody(), 0));
    }

    private <J2 extends J> Comparator<J2> getComparatorOrThrow() {
        return requireNonNull(coordinates.getComparator());
    }
}
