/*
 * Copyright 2024 the original author or authors.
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
package org.openrewrite.java;

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.search.DeclaresType;
import org.openrewrite.java.service.ImportService;
import org.openrewrite.java.tree.*;
import org.openrewrite.marker.Markers;
import org.openrewrite.marker.SearchResult;

import java.util.*;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.openrewrite.Tree.randomId;

@Value
@EqualsAndHashCode(callSuper = false)
public class AddMethodParameter extends Recipe {

    /**
     * A method pattern that is used to find matching method declarations.
     * See {@link  MethodMatcher} for details on the expression's syntax.
     */
    @Option(displayName = "Method pattern",
            description = "A method pattern that is used to find the method declarations to modify.",
            example = "com.yourorg.A foo(int, int)")
    String methodPattern;

    @Option(displayName = "Parameter type",
            description = "The type of the parameter that gets added.",
            example = "java.lang.String")
    String parameterType;

    @Option(displayName = "Parameter name",
            description = "The name of the parameter that gets added.",
            example = "name")
    String parameterName;

    @Option(displayName = "Parameter index",
            description = "A zero-based index that indicates the position at which the parameter will be added. At the end by default, or before a trailing varargs parameter.",
            example = "0",
            required = false)
    @Nullable
    Integer parameterIndex;

    @Override
    public String getInstanceNameSuffix() {
        return String.format("`%s %s` in methods `%s`", parameterType, parameterName, methodPattern);
    }

    String displayName = "Add method parameter to a method declaration";

    String description = "Adds a new method parameter to an existing method declaration.";

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        int idx = methodPattern.indexOf('#');
        idx = idx == -1 ? methodPattern.indexOf(' ') : idx;
        boolean typePattern = idx != -1 && methodPattern.lastIndexOf('*', idx) != -1;
        return Preconditions.check(
                typePattern ?
                        new DeclaresMatchingType(methodPattern.substring(0, idx)) :
                        new DeclaresType<>(methodPattern.substring(0, idx), true),
                new AddNullMethodArgumentVisitor(methodPattern));
    }

    private class AddNullMethodArgumentVisitor extends JavaIsoVisitor<ExecutionContext> {
        private final MethodMatcher methodMatcher;

        public AddNullMethodArgumentVisitor(String methodPattern) {
            this.methodMatcher = new MethodMatcher(methodPattern, true);
        }

        @Override
        public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, ExecutionContext ctx) {
            method = super.visitMethodDeclaration(method, ctx);
            J.ClassDeclaration enclosing = getCursor().firstEnclosing(J.ClassDeclaration.class);
            if (enclosing != null && methodMatcher.matches(method, enclosing)) {
                for (Statement parameter : method.getParameters()) {
                    if (parameter instanceof J.VariableDeclarations && ((J.VariableDeclarations) parameter).getVariables().get(0).getSimpleName().equals(parameterName)) {
                        return method;
                    }
                }
                if (method.getBody() != null) {
                    KeepReadingField keepReadingField = new KeepReadingField(getCursor());
                    J.Block body = (J.Block) keepReadingField.visitNonNull(method.getBody(), ctx, getCursor());
                    if (keepReadingField.isNameTaken()) {
                        return method;
                    }
                    for (JavaType.FullyQualified owner : keepReadingField.staticOwners) {
                        maybeAddImport(owner);
                    }
                    method = method.withBody(body);
                }
                J.VariableDeclarations parameter = createParameter(method);
                method = autoFormat(addParameter(method, parameter), parameter, ctx, getCursor().getParentTreeCursor());
            }
            return method;
        }

        private J.MethodDeclaration addParameter(J.MethodDeclaration method, J.VariableDeclarations parameter) {
            List<Statement> originalParameters = method.getParameters();
            Integer index = parameterIndex == null && method.getMethodType() != null && method.getMethodType().hasFlags(Flag.Varargs) ?
                    Integer.valueOf(originalParameters.size() - 1) : parameterIndex;
            if (method.getParameters().isEmpty() || method.getParameters().size() == 1 && method.getParameters().get(0) instanceof J.Empty) {
                originalParameters = new ArrayList<>();
            } else {
                if (index == null || index != 0) {
                    parameter = parameter.withPrefix(Space.SINGLE_SPACE);
                } else {
                    originalParameters = ListUtils.mapFirst(originalParameters, p -> p.getPrefix().isEmpty() ? p.withPrefix(Space.SINGLE_SPACE) : p);
                }
            }

            if (index == null) {
                method = method.withParameters(ListUtils.concat(originalParameters, parameter));
            } else {
                method = method.withParameters(ListUtils.insert(originalParameters, parameter, index));
            }

            JavaType.Method methodType = method.getMethodType();
            if (methodType != null) {
                int typeIndex = index == null ? methodType.getParameterNames().size() : index;
                JavaType type = parameter.getType() == null ? JavaType.Unknown.getInstance() : parameter.getType();
                methodType = methodType
                        .withParameterNames(ListUtils.insert(methodType.getParameterNames(), parameterName, typeIndex))
                        .withParameterTypes(ListUtils.insert(methodType.getParameterTypes(), type, typeIndex));
                method = method.withMethodType(methodType).withName(method.getName().withType(methodType));
            }

            if (parameter.getTypeExpression() != null && !(parameter.getTypeExpression() instanceof J.Identifier || parameter.getTypeExpression() instanceof J.Primitive)) {
                doAfterVisit(service(ImportService.class).shortenFullyQualifiedTypeReferencesIn(parameter.getTypeExpression()));
            }
            return method;
        }

        private J.VariableDeclarations createParameter(J.MethodDeclaration method) {
            TypeTree typeTree = createTypeTree(parameterType);

            return new J.VariableDeclarations(
                    randomId(),
                    Space.EMPTY,
                    Markers.EMPTY,
                    emptyList(),
                    emptyList(),
                    typeTree,
                    null,
                    singletonList(
                            new JRightPadded<>(
                                    new J.VariableDeclarations.NamedVariable(
                                            randomId(),
                                            Space.EMPTY,
                                            Markers.EMPTY,
                                            new J.Identifier(
                                                    randomId(),
                                                    Space.EMPTY,
                                                    Markers.EMPTY,
                                                    emptyList(),
                                                    parameterName,
                                                    typeTree.getType(),
                                                    new JavaType.Variable(
                                                            null,
                                                            0,
                                                            parameterName,
                                                            method.getMethodType(),
                                                            typeTree.getType(),
                                                            null
                                                    )
                                            ),
                                            emptyList(),
                                            null,
                                            null
                                    ),
                                    Space.EMPTY,
                                    Markers.EMPTY
                            )
                    )
            );
        }

        private TypeTree createTypeTree(String typeName) {
            if (typeName.endsWith("]") && !typeName.startsWith("?")) {
                TypeTree elementType = createTypeTree(typeName.substring(0, typeName.lastIndexOf('[')));
                return new J.ArrayType(
                        randomId(),
                        Space.EMPTY,
                        Markers.EMPTY,
                        elementType,
                        null,
                        JLeftPadded.build(Space.EMPTY),
                        new JavaType.Array(null, elementType.getType(), null)
                );
            }
            int genericsIndex = typeName.indexOf('<');
            if (genericsIndex != -1 && !typeName.startsWith("?")) {
                TypeTree rawType = createTypeTree(typeName.substring(0, genericsIndex));
                List<JRightPadded<Expression>> typeParameters = new ArrayList<>();
                List<JavaType> typeArguments = new ArrayList<>();
                for (String typeParam : splitTypeArguments(typeName.substring(genericsIndex + 1, typeName.lastIndexOf('>')))) {
                    TypeTree typeArgument = createTypeTree(typeParam.trim());
                    typeParameters.add(JRightPadded.build((Expression) typeArgument));
                    typeArguments.add(typeArgumentType(typeArgument));
                }
                return new J.ParameterizedType(
                        randomId(),
                        Space.EMPTY,
                        Markers.EMPTY,
                        rawType,
                        JContainer.build(Space.EMPTY, typeParameters, Markers.EMPTY),
                        new JavaType.Parameterized(null, (JavaType.FullyQualified) rawType.getType(), typeArguments)
                );
            }
            JavaType.Primitive type = JavaType.Primitive.fromKeyword(typeName);
            // the parser makes String a name of the class, not a primitive
            if (type != null && type != JavaType.Primitive.String) {
                return new J.Primitive(
                        randomId(),
                        Space.EMPTY,
                        Markers.EMPTY,
                        type
                );
            }
            if ("?".equals(typeName)) {
                return new J.Wildcard(
                        randomId(),
                        Space.EMPTY,
                        Markers.EMPTY,
                        null,
                        null
                );
            }
            if (typeName.startsWith("?") && typeName.substring(1).trim().startsWith("super ")) {
                return new J.Wildcard(
                        randomId(),
                        Space.EMPTY,
                        Markers.EMPTY,
                        new JLeftPadded<>(Space.SINGLE_SPACE, J.Wildcard.Bound.Super, Markers.EMPTY),
                        createTypeTree(typeName.substring(typeName.indexOf("super") + "super".length() + 1).trim()).withPrefix(Space.SINGLE_SPACE)
                );
            }
            if (typeName.startsWith("?") && typeName.contains("extends")) {
                return new J.Wildcard(
                        randomId(),
                        Space.EMPTY,
                        Markers.EMPTY,
                        new JLeftPadded<>(Space.SINGLE_SPACE, J.Wildcard.Bound.Extends, Markers.EMPTY),
                        createTypeTree(typeName.substring(typeName.indexOf("extends") + "extends".length() + 1).trim()).withPrefix(Space.SINGLE_SPACE)
                );
            }
            if (typeName.indexOf('.') == -1) {
                String javaLangType = TypeUtils.findQualifiedJavaLangTypeName(typeName);
                if (javaLangType != null) {
                    return new J.Identifier(
                            randomId(),
                            Space.EMPTY,
                            Markers.EMPTY,
                            emptyList(),
                            typeName,
                            JavaType.buildType(javaLangType),
                            null
                    );
                }
            }
            TypeTree typeTree = TypeTree.build(typeName);
            // somehow the type attribution is incomplete, but `ChangeType` relies on this
            if (typeTree instanceof J.FieldAccess) {
                typeTree = ((J.FieldAccess) typeTree).withName(((J.FieldAccess) typeTree).getName().withType(typeTree.getType()));
            } else if (typeTree.getType() == null) {
                typeTree = ((J.Identifier) typeTree).withType(JavaType.ShallowClass.build(typeName));
            }
            return typeTree;
        }
    }

    /**
     * Splits {@code String, Map<String, Integer>} at the first comma, but not at the second.
     */
    private static List<String> splitTypeArguments(String typeArguments) {
        List<String> split = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < typeArguments.length(); i++) {
            char c = typeArguments.charAt(i);
            if (c == '<') {
                depth++;
            } else if (c == '>') {
                depth--;
            } else if (c == ',' && depth == 0) {
                split.add(typeArguments.substring(start, i));
                start = i + 1;
            }
        }
        split.add(typeArguments.substring(start));
        return split;
    }

    /**
     * A wildcard has no type of its own, so its type as an argument is the generic type variable the parser makes of
     * it, without the bound {@code Object}, which the parser leaves out.
     */
    private static JavaType typeArgumentType(TypeTree typeArgument) {
        if (!(typeArgument instanceof J.Wildcard)) {
            return typeArgument.getType() == null ? JavaType.Unknown.getInstance() : typeArgument.getType();
        }
        J.Wildcard wildcard = (J.Wildcard) typeArgument;
        JavaType bound = wildcard.getBoundedType() == null ? null : wildcard.getBoundedType().getType();
        JavaType.GenericTypeVariable.Variance variance = wildcard.getBound() == null ?
                JavaType.GenericTypeVariable.Variance.INVARIANT :
                wildcard.getBound() == J.Wildcard.Bound.Extends ?
                        JavaType.GenericTypeVariable.Variance.COVARIANT :
                        JavaType.GenericTypeVariable.Variance.CONTRAVARIANT;
        return new JavaType.GenericTypeVariable(null, "?", variance,
                bound == null || TypeUtils.isObject(bound) ? emptyList() : singletonList(bound));
    }

    private static class DeclaresMatchingType extends JavaIsoVisitor<ExecutionContext> {
        private final TypeMatcher typeMatcher;

        public DeclaresMatchingType(String type) {
            this.typeMatcher = new TypeMatcher(type, true);
        }

        @Override
        public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, ExecutionContext ctx) {
            if (classDecl.getType() != null && typeMatcher.matches(classDecl.getType())) {
                return SearchResult.found(classDecl);
            }
            return super.visitClassDeclaration(classDecl, ctx);
        }
    }

    /**
     * Selects a field from {@code this} or its class where the new parameter would hide it from the method's body.
     */
    private class KeepReadingField extends JavaVisitor<ExecutionContext> {
        private final Cursor method;
        private final Set<JavaType.FullyQualified> staticOwners = new LinkedHashSet<>();
        private boolean hasConflict;
        private boolean nestedClassReadsLocal;
        private boolean nestedClassDeclaresLocal;

        KeepReadingField(Cursor method) {
            this.method = method;
        }

        /**
         * Whether the name already belongs to a variable in or around the method, which the parameter would clash
         * with or hide.
         */
        boolean isNameTaken() {
            return hasConflict || nestedClassReadsLocal && !nestedClassDeclaresLocal;
        }

        @Override
        public J visitVariable(J.VariableDeclarations.NamedVariable variable, ExecutionContext ctx) {
            if (parameterName.equals(variable.getSimpleName())) {
                if (nestedClasses().isEmpty()) {
                    hasConflict = true;
                } else {
                    nestedClassDeclaresLocal = true;
                }
            }
            return super.visitVariable(variable, ctx);
        }

        @Override
        public J visitIdentifier(J.Identifier identifier, ExecutionContext ctx) {
            JavaType.Variable variable = identifier.getFieldType();
            if (variable == null || !parameterName.equals(identifier.getSimpleName()) || !isReadByName(identifier)) {
                return identifier;
            }
            List<JavaType> nestedClasses = nestedClasses();
            if (!(variable.getOwner() instanceof JavaType.FullyQualified)) {
                if (nestedClasses.isEmpty()) {
                    hasConflict = true;
                } else {
                    nestedClassReadsLocal = true;
                }
                return identifier;
            }
            for (JavaType nestedClass : nestedClasses) {
                if (TypeUtils.isAssignableTo(variable.getOwner(), nestedClass)) {
                    return identifier;
                }
            }
            Expression qualifier = ChangeFieldName.qualifier(variable, getCursor());
            if (qualifier == null) {
                hasConflict = true;
                return identifier;
            }
            if (variable.hasFlags(Flag.Static)) {
                staticOwners.add((JavaType.FullyQualified) variable.getOwner());
            }
            return new J.FieldAccess(randomId(), identifier.getPrefix(), Markers.EMPTY, qualifier,
                    JLeftPadded.build(identifier.withPrefix(Space.EMPTY)), identifier.getType());
        }

        private boolean isReadByName(J.Identifier identifier) {
            Object parent = getCursor().getParentTreeCursor().getValue();
            return !(parent instanceof J.FieldAccess && ((J.FieldAccess) parent).getName() == identifier ||
                     parent instanceof J.VariableDeclarations.NamedVariable &&
                     ((J.VariableDeclarations.NamedVariable) parent).getName() == identifier ||
                     // A case label names an enum constant without its class
                     parent instanceof J.Case && identifier.getFieldType() != null &&
                     identifier.getFieldType().hasFlags(Flag.Enum));
        }

        /**
         * The types of the classes between the cursor and the method.
         */
        private List<JavaType> nestedClasses() {
            List<JavaType> types = new ArrayList<>();
            for (Cursor c = getCursor(); c != null && c != method; c = c.getParent()) {
                if (c.getValue() instanceof J.ClassDeclaration) {
                    types.add(c.<J.ClassDeclaration>getValue().getType());
                } else if (c.getValue() instanceof J.NewClass && c.<J.NewClass>getValue().getBody() != null) {
                    types.add(c.<J.NewClass>getValue().getType());
                }
            }
            return types;
        }
    }
}
