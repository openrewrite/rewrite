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
package org.openrewrite.java;

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jetbrains.annotations.Contract;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.search.UsesType;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;

import java.util.*;
import java.util.function.Function;

import static java.lang.Boolean.TRUE;
import static java.util.Collections.*;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toList;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.java.tree.Space.SINGLE_SPACE;
import static org.openrewrite.marker.Markers.EMPTY;

@Value
@EqualsAndHashCode(callSuper = false)
public class AddOrUpdateAnnotationAttribute extends Recipe {
    String displayName = "Add or update annotation attribute";

    String description = "Some annotations accept arguments. This recipe sets an existing argument to the specified value, " +
                "or adds the argument if it is not already set.";

    @Option(displayName = "Annotation type",
            description = "The fully qualified name of the annotation.",
            example = "org.junit.Test")
    String annotationType;

    @Option(displayName = "Attribute name",
            description = "The name of attribute to change. If omitted defaults to 'value'.",
            required = false,
            example = "timeout")
    @Nullable
    String attributeName;

    @Option(displayName = "Attribute value",
            description = "The value to set the attribute to. If the attribute is an array, provide values separated by comma to add multiple attributes at once. Set to `null` to remove the attribute.",
            required = false,
            example = "500")
    @Nullable
    String attributeValue;

    @Option(displayName = "Old Attribute value",
            description = "The current value of the attribute, this can be used to filter where the change is applied. Set to `null` for wildcard behavior.",
            required = false,
            example = "400")
    @Nullable
    String oldAttributeValue;

    @Option(displayName = "Add only",
            description = "If `true`, disables upgrading existing annotation attribute values, thus the recipe will only add the attribute if it does not already exist. " +
                    "If omitted or `false`, the recipe adds the attribute if missing or updates its value if present.",
            required = false)
    @Nullable
    Boolean addOnly;

    @Option(displayName = "Append array",
            description = "If the attribute is an array and attribute is present, setting this option to `true` will append the value(s). Duplicate values will not be added. " +
                    "If omitted or `false`, the recipe will replace the existing value(s) with the new value(s).",
            required = false)
    @Nullable
    Boolean appendArray;

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return Preconditions.check(new UsesType<>(annotationType, false), new JavaIsoVisitor<ExecutionContext>() {
            private JavaType.@Nullable FullyQualified enumType;

            @Override
            public J.Annotation visitAnnotation(J.Annotation original, ExecutionContext ctx) {
                J.Annotation a = super.visitAnnotation(original, ctx);
                if (!TypeUtils.isOfClassType(a.getType(), annotationType) ||
                        !(a.getType() instanceof JavaType.ShallowClass || findMethod(a, attributeName()).isPresent())) {
                    return a;
                }
                enumType = attributeEnumType(a);
                J.Annotation updated = addOrUpdate(original, a, ctx);
                return updated == a || enumType == null ? updated : typeEnumConstants(updated, enumType);
            }

            private J.Annotation addOrUpdate(J.Annotation original, J.Annotation a, ExecutionContext ctx) {
                String newAttributeValue;
                if (isFullyQualifiedClass()) {
                    maybeAddImport(fullyQualifiedClassName());
                    newAttributeValue = attributeValue;
                } else if (isFullyQualifiedEnumValue(a)) {
                    maybeAddImport(getEnumClassName(attributeValue), false);
                    newAttributeValue = getShortenedEnumValue(attributeValue);
                } else {
                    newAttributeValue = maybeQuoteStringArgument(a, attributeValue);
                }
                List<Expression> currentArgs = a.getArguments();

                // ADD the value when the annotation has no arguments, e.g. @Foo` to @Foo(name="new")
                if (currentArgs == null || currentArgs.isEmpty() || currentArgs.get(0) instanceof J.Empty) {
                    if (newAttributeValue == null || oldAttributeValue != null) {
                        return a;
                    }
                    if ("value".equals(attributeName())) {
                        String attrVal = newAttributeValue.contains(",") && attributeIsArray(a) ? getAttributeValuesAsArray(a) : newAttributeValue;
                        return getJavaTemplate("#{}").apply(getCursor(), a.getCoordinates().replaceArguments(), attrVal);
                    }
                    String attrVal = newAttributeValue.contains(",") && attributeIsArray(a) ? getAttributeValuesAsString(a) : newAttributeValue;
                    return getJavaTemplate("#{} = #{}").apply(getCursor(), a.getCoordinates().replaceArguments(), attributeName, attrVal);
                }

                // UPDATE the value when the annotation has arguments, e.g. @Foo(name="old") to `@Foo(name="new")
                if (!TRUE.equals(addOnly)) {
                    final J.Annotation finalA = a;
                    a = a.withArguments(ListUtils.map(currentArgs, it -> {
                        if (it instanceof J.Assignment) {
                            return update((J.Assignment) it, finalA, newAttributeValue);
                        } else if (it instanceof J.Literal) {
                            return update((J.Literal) it, finalA, newAttributeValue);
                        } else if (it instanceof J.FieldAccess) {
                            return update((J.FieldAccess) it, finalA, newAttributeValue);
                        } else if (it instanceof J.NewArray) {
                            return update((J.NewArray) it, finalA, newAttributeValue);
                        }
                        return it;
                    }));
                }

                // ADD the value into the argument list when there was no existing value to update and no requirements on a pre-existing old value, e.g. @Foo(name="old") to @Foo(value="new", name="old")
                if (oldAttributeValue == null && newAttributeValue != null && !attributeNameOrValIsAlreadyPresent(a.getArguments(), getAttributeValues(a))) {
                    J.Assignment as = createAnnotationAssignment(a, attributeName(), newAttributeValue);
                    List<Expression> args = a.getArguments();
                    // Case for existing attribute: `@Foo("q")` -> @Foo(value = "q")
                    if (args.size() == 1 && !(args.get(0) instanceof J.Assignment)) {
                        args = singletonList(createAnnotationAssignment(a, "value", a.getArguments().get(0)));
                    }
                    a = a.withArguments(ListUtils.concat(as, args));
                }

                if (original != a) {
                    List<Expression> kept = a.getArguments() == null ? emptyList() : a.getArguments();
                    for (Expression arg : requireNonNull(original.getArguments())) {
                        // Compare instances, since an updated argument keeps its id
                        if (kept.stream().noneMatch(k -> k == arg)) {
                            RemoveImport.namesReferencedBy(arg).forEach(this::maybeRemoveImport);
                        }
                    }
                    doAfterVisit(new SimplifySingleElementAnnotation().getVisitor());
                    if (isFullyQualifiedClass()) {
                        doAfterVisit(new ShortenFullyQualifiedTypeReferences().getVisitor());
                    }
                }
                return maybeAutoFormat(original, a, ctx);
            }

            private @Nullable Expression update(J.Assignment as, J.Annotation annotation, @Nullable String newAttributeValue) {
                J.Identifier var_ = (J.Identifier) as.getVariable();
                if ((attributeName == null && !"value".equals(var_.getSimpleName())) ||
                        (attributeName != null && !attributeName.equals(var_.getSimpleName()))) {
                    return as;
                }
                if (newAttributeValue == null) {
                    return null;
                }
                Expression exp = as.getAssignment();
                if (exp instanceof J.NewArray) {
                    List<Expression> initializerList = requireNonNull(((J.NewArray) exp).getInitializer());
                    return as.withAssignment(((J.NewArray) exp)
                            .withInitializer(updateInitializer(annotation, initializerList, getAttributeValues(annotation),
                                    value -> newElement(annotation, value))));
                }
                if (exp instanceof J.Literal) {
                    if (!valueMatches(exp, oldAttributeValue) || newAttributeValue.equals(((J.Literal) exp).getValueSource())) {
                        return as;
                    }
                    // If appendArray is true and attribute is an array, convert literal to array and append
                    if (TRUE.equals(appendArray) && attributeIsArray(annotation)) {
                        return as.withAssignment(createNewArrayWithExistingAndNew(annotation, (J.Literal) exp, getAttributeValues(annotation)));
                    }
                    return as.withAssignment(createAnnotationLiteral(annotation, newAttributeValue));
                }
                if (exp instanceof J.FieldAccess) {
                    if (oldAttributeValue != null) {
                        return as;
                    }
                    if (alreadySetTo((J.FieldAccess) exp, newAttributeValue)) {
                        return as;
                    }
                    // If appendArray is true and attribute is an array, convert FieldAccess to array and append
                    if (TRUE.equals(appendArray) && attributeIsArray(annotation)) {
                        return as.withAssignment(createNewArrayWithExistingAndNew(annotation, (J.FieldAccess) exp, getAttributeValues(annotation)));
                    }
                    //noinspection ConstantConditions
                    return getJavaTemplate("#{} = #{}").<J.Annotation>apply(getCursor(), as.getCoordinates().replace(), var_.getSimpleName(), newAttributeValue)
                            .getArguments().get(annotation.getArguments().indexOf(as));
                }
                return as;
            }

            private @Nullable Expression update(J.Literal literal, J.Annotation annotation, @Nullable String newAttributeValue) {
                // The only way anything except an assignment can appear is if there's an implicit assignment to "value"
                if ("value".equals(attributeName())) {
                    if (newAttributeValue == null) {
                        return null;
                    }
                    if (!valueMatches(literal, oldAttributeValue) || newAttributeValue.equals(literal.getValueSource())) {
                        return literal;
                    }
                    // If appendArray is true and attribute is an array, convert literal to array and append
                    if (TRUE.equals(appendArray) && attributeIsArray(annotation)) {
                        return createNewArrayWithExistingAndNew(annotation, literal, getAttributeValues(annotation));
                    }
                    return createAnnotationLiteral(annotation, newAttributeValue);
                }
                if (oldAttributeValue == null && newAttributeValue != null) {
                    // Without an oldAttributeValue and an attributeName not matching `value` we want to add an extra argument to the annotation.
                    // Make the attribute name explicit, before we add the new value below
                    return createAnnotationAssignment(annotation, "value", literal);
                }
                return literal;
            }

            private @Nullable Expression update(J.FieldAccess fieldAccess, J.Annotation annotation, @Nullable String newAttributeValue) {
                // The only way anything except an assignment can appear is if there's an implicit assignment to "value"
                if ("value".equals(attributeName())) {
                    if (newAttributeValue == null) {
                        return null;
                    }
                    if (alreadySetTo(fieldAccess, newAttributeValue)) {
                        return fieldAccess;
                    }
                    if (!valueMatches(fieldAccess, oldAttributeValue)) {
                        return fieldAccess;
                    }
                    // If appendArray is true and attribute is an array, convert FieldAccess to array and append
                    if (TRUE.equals(appendArray) && attributeIsArray(annotation)) {
                        return createNewArrayWithExistingAndNew(annotation, fieldAccess, getAttributeValues(annotation));
                    }
                    String attrVal = newAttributeValue.contains(",") && attributeIsArray(annotation) ?
                            getAttributeValues(annotation).stream().map(String::valueOf).collect(joining(",", "{", "}")) :
                            newAttributeValue;
                    //noinspection ConstantConditions
                    return getJavaTemplate("#{}").<J.Annotation>apply(getCursor(), annotation.getCoordinates().replaceArguments(), attrVal)
                            .getArguments().get(0);
                }
                // Make the attribute name explicit, before we add the new value below
                return createAnnotationAssignment(annotation, "value", fieldAccess);
            }

            private JavaTemplate getJavaTemplate(String template) {
                JavaTemplate.Builder builder = JavaTemplate.builder(template);
                if (isFullyQualifiedClass()) {
                    JavaType.ShallowClass fqn = JavaType.ShallowClass.build(fullyQualifiedClassName());
                    builder
                            .javaParser(JavaParser.fromJavaVersion().dependsOn(String.format("package %s;\npublic interface %s {}\n", fqn.getPackageName(), fqn.getClassName())))
                            .imports(fqn.getFullyQualifiedName());
                } else if (enumType != null) {
                    builder.imports(TypeUtils.toFullyQualifiedName(enumType.getFullyQualifiedName()));
                }
                return builder.build();
            }

            private @Nullable Expression update(J.NewArray arrayValue, J.Annotation annotation, @Nullable String newAttributeValue) {
                if (newAttributeValue == null) {
                    return null;
                }
                if (attributeName != null && !"value".equals(attributeName)) {
                    return isAnnotationWithOnlyValueMethod(annotation) ? arrayValue : createAnnotationAssignment(annotation, "value", arrayValue);
                }
                return arrayValue.withInitializer(updateInitializer(annotation, requireNonNull(arrayValue.getInitializer()), getAttributeValues(annotation),
                        value -> newElement(annotation, value)));
            }

            /**
             * A new array element, which is a string literal when the attribute holds strings, and otherwise what the
             * parser makes of its text, such as an int literal or an enum constant.
             */
            private Expression newElement(J.Annotation annotation, String value) {
                String source = requireNonNull(maybeQuoteStringArgument(annotation, value));
                if (source.startsWith("\"")) {
                    return new J.Literal(randomId(), SINGLE_SPACE, EMPTY, value, source, null, JavaType.Primitive.String);
                }
                //noinspection ConstantConditions
                return getJavaTemplate("#{}").<J.Annotation>apply(getCursor(), annotation.getCoordinates().replaceArguments(), source)
                        .getArguments().get(0).withPrefix(SINGLE_SPACE);
            }

            private Expression createAnnotationLiteral(J.Annotation annotation, String newAttributeValue) {
                String attrVal = newAttributeValue.contains(",") && attributeIsArray(annotation) ? getAttributeValuesAsString(annotation) : newAttributeValue;
                //noinspection ConstantConditions
                return getJavaTemplate("#{}").<J.Annotation>apply(getCursor(), annotation.getCoordinates().replaceArguments(), attrVal)
                        .getArguments().get(0);
            }

            private J.Assignment createAnnotationAssignment(J.Annotation annotation, String name, @Nullable Object parameter) {
                //noinspection ConstantConditions
                return (J.Assignment) getJavaTemplate(name + " = " + (parameter instanceof J ? "#{any()}" : "#{}")).<J.Annotation>apply(getCursor(), annotation.getCoordinates().replaceArguments(), parameter)
                        .getArguments().get(0);
            }

            private J.NewArray createNewArrayWithExistingAndNew(J.Annotation annotation, J.Literal existingLiteral, List<String> newValues) {
                List<Expression> initializer = new ArrayList<>();
                // Add the existing literal value first
                initializer.add(existingLiteral.withPrefix(SINGLE_SPACE));
                // Add new values, skipping duplicates
                for (String attribute : newValues) {
                    if (initializer.stream().noneMatch(it -> elementMatches(it, attribute))) {
                        initializer.add(newElement(annotation, attribute));
                    }
                }
                // Use a template to create the array structure, then replace the initializer
                //noinspection ConstantConditions
                J.NewArray template = (J.NewArray) getJavaTemplate("{#{any()}}").<J.Annotation>apply(getCursor(), annotation.getCoordinates().replaceArguments(), existingLiteral)
                        .getArguments().get(0);
                return template.withInitializer(initializer);
            }

            private J.NewArray createNewArrayWithExistingAndNew(J.Annotation annotation, J.FieldAccess existingFieldAccess, List<String> newValues) {
                List<Expression> initializer = new ArrayList<>();
                // Add the existing field access value first
                initializer.add(existingFieldAccess.withPrefix(SINGLE_SPACE));
                // Add new values, skipping duplicates - use template for non-string values
                for (String attribute : newValues) {
                    if (initializer.stream().noneMatch(it -> elementMatches(it, attribute))) {
                        String templateValue = attribute;
                        // For FQ classes, add stub so type info is resolved and use FQ name in template
                        if (isFullyQualifiedClass()) {
                            templateValue = getFullyQualifiedClass(attributeValue);
                        }
                        //noinspection ConstantConditions
                        Expression newExpr = getJavaTemplate("#{}").<J.Annotation>apply(getCursor(), annotation.getCoordinates().replaceArguments(), templateValue)
                                .getArguments().get(0).withPrefix(SINGLE_SPACE);
                        initializer.add(newExpr);
                    }
                }
                // Use a template to create the array structure, then replace the initializer
                //noinspection ConstantConditions
                J.NewArray template = (J.NewArray) JavaTemplate.<J.Annotation>apply("{#{any()}}", getCursor(), annotation.getCoordinates().replaceArguments(), existingFieldAccess)
                        .getArguments().get(0);
                return template.withInitializer(initializer);
            }
        });
    }

    private boolean isFullyQualifiedClass() {
        return attributeValue != null &&
               !attributeValue.contains(",") &&
               attributeValue.endsWith(".class") &&
               StringUtils.countOccurrences(attributeValue, ".") > 1;
    }

    private String fullyQualifiedClassName() {
        return requireNonNull(attributeValue).substring(0, attributeValue.length() - 6);
    }

    private boolean alreadySetTo(J.FieldAccess fieldAccess, String newAttributeValue) {
        if (isFullyQualifiedClass()) {
            JavaType targetType = fieldAccess.getTarget().getType();
            if ("class".equals(fieldAccess.getSimpleName()) &&
                targetType instanceof JavaType.FullyQualified && !(targetType instanceof JavaType.Unknown)) {
                return TypeUtils.isOfClassType(targetType, fullyQualifiedClassName());
            }
            String name = dottedName(fieldAccess);
            return getFullyQualifiedClass(newAttributeValue).equals(name) || newAttributeValue.equals(name);
        }
        return newAttributeValue.equals(dottedName(fieldAccess));
    }

    private static String dottedName(Expression expression) {
        if (expression instanceof J.Identifier) {
            return ((J.Identifier) expression).getSimpleName();
        }
        if (expression instanceof J.FieldAccess) {
            return dottedName(((J.FieldAccess) expression).getTarget()) + "." + ((J.FieldAccess) expression).getSimpleName();
        }
        if (expression instanceof J.Primitive) {
            return ((J.Primitive) expression).getType().getKeyword();
        }
        if (expression instanceof J.ArrayType) {
            return dottedName((Expression) ((J.ArrayType) expression).getElementType()) + "[]";
        }
        return expression.toString();
    }

    private static String getFullyQualifiedClass(String fqn) {
        String withoutClassSuffix = fqn.substring(0, fqn.length() - 6);
        return withoutClassSuffix.substring(withoutClassSuffix.lastIndexOf('.') + 1) + ".class";
    }

    private boolean isFullyQualifiedEnumValue(J.Annotation annotation) {
        if (attributeValue == null || attributeValue.endsWith(".class") || attributeValue.contains(",")) {
            return false;
        }
        JavaType.FullyQualified enumType = attributeEnumType(annotation);
        if (!attributeValue.matches("[\\w.$]+") || enumType == null || attributeValue.lastIndexOf('.') <= 0) {
            return false;
        }
        return TypeUtils.toFullyQualifiedName(enumType.getFullyQualifiedName()).equals(getEnumClassName(attributeValue));
    }

    private static String getEnumClassName(String fqn) {
        // Extract the enum class name from a fully qualified enum value
        // e.g., org.example.Values.ONE -> org.example.Values
        int lastDot = fqn.lastIndexOf('.');
        return fqn.substring(0, lastDot);
    }

    private static String getShortenedEnumValue(String fqn) {
        // Shorten org.example.Values.ONE to Values.ONE
        String enumClassName = getEnumClassName(fqn);
        String simpleName = enumClassName.substring(enumClassName.lastIndexOf('.') + 1);
        String enumConstant = fqn.substring(fqn.lastIndexOf('.') + 1);
        return simpleName + "." + enumConstant;
    }

    private String attributeName() {
        return attributeName == null ? "value" : attributeName;
    }

    private List<Expression> updateInitializer(J.Annotation annotation, List<Expression> initializerList, List<String> attributeList,
                                               Function<String, Expression> newElement) {
        // If `oldAttributeValue` is defined, replace the old value with the new value(s). Ignore the `appendArray` option in this case.
        if (oldAttributeValue != null) {
            return ListUtils.flatMap(initializerList, it -> {
                if (it instanceof J.Literal && oldAttributeValue.equals(((J.Literal) it).getValue())) {
                    List<Expression> newItemsList = new ArrayList<>();
                    for (String attribute : attributeList) {
                        newItemsList.add(newElement.apply(attribute));
                    }
                    return newItemsList;
                }
                return it;
            });
        }

        // If `appendArray` is true, add the new value(s) to the existing array (no duplicates)
        if (TRUE.equals(appendArray)) {
            List<Expression> newItemsList = new ArrayList<>();
            for (String attribute : attributeList) {
                if (initializerList.stream().anyMatch(it -> elementMatches(it, attribute))) {
                    continue;
                }
                newItemsList.add(newElement.apply(attribute));
            }
            // Filter out empty elements (e.g., from an empty array initializer `{}`)
            List<Expression> nonEmptyInitializer = ListUtils.filter(initializerList, it -> !(it instanceof J.Empty));
            return ListUtils.concatAll(nonEmptyInitializer, newItemsList);
        }

        // If no option is defined, replace the old array elements with the new elements
        List<Expression> list = ListUtils.map(initializerList, (i, it) -> {
            if (i >= attributeList.size()) {
                return null;
            }
            if (elementMatches(it, attributeList.get(i))) {
                return it;
            }
            return newElement.apply(attributeList.get(i)).withPrefix(it.getPrefix());
        });
        // and add extra new items if needed
        for (int i = initializerList.size(); i < attributeList.size(); i++) {
            list.add(newElement.apply(attributeList.get(i)));
        }
        return list;
    }

    private List<String> getAttributeValues(J.Annotation annotation) {
        if (attributeValue == null) {
            return emptyList();
        }
        if (isFullyQualifiedClass()) {
            return singletonList(getFullyQualifiedClass(attributeValue));
        }
        if (isFullyQualifiedEnumValue(annotation)) {
            return singletonList(getShortenedEnumValue(attributeValue));
        }
        String values = attributeValue.trim();
        if (values.startsWith("{") && values.endsWith("}")) {
            values = values.substring(1, values.length() - 1);
        }
        return Arrays.stream(values.split(","))
                .map(String::trim)
                .map(value -> value.length() > 1 && value.startsWith("\"") && value.endsWith("\"") ?
                        value.substring(1, value.length() - 1) : value)
                .collect(toList());
    }

    private String getAttributeValuesAsString(J.Annotation annotation) {
        return getAttributeValues(annotation).stream().map(String::valueOf).collect(joining("\", \"", "{\"", "\"}"));
    }

    private String getAttributeValuesAsArray(J.Annotation annotation) {
        return getAttributeValues(annotation).stream().map(String::valueOf).collect(joining(", ", "{", "}"));
    }

    private static boolean isAnnotationWithOnlyValueMethod(J.Annotation annotation) {
        return getMethods(annotation).size() == 1 && "value".equals(getMethods(annotation).get(0).getName());
    }

    private static boolean valueMatches(@Nullable Expression expression, @Nullable String oldAttributeValue) {
        if (expression == null) {
            return oldAttributeValue == null;
        } else if (oldAttributeValue == null) { // null means wildcard
            return true;
        } else if (expression instanceof J.Literal) {
            return oldAttributeValue.equals(((J.Literal) expression).getValue());
        } else if (expression instanceof J.FieldAccess) {
            return oldAttributeValue.equals(dottedName(expression));
        } else if (expression instanceof J.Identifier) { // class names, static variables, ...
            if (oldAttributeValue.endsWith(".class")) {
                String className = TypeUtils.toString(requireNonNull(expression.getType())) + ".class";
                return className.endsWith(oldAttributeValue);
            }
            return oldAttributeValue.equals(((J.Identifier) expression).getSimpleName());
        }
        throw new IllegalArgumentException("Unexpected expression type: " + expression.getClass());
    }

    @Contract("_, null -> null; _, !null -> !null")
    private @Nullable String maybeQuoteStringArgument(J.Annotation annotation, @Nullable String attributeValue) {
        if (attributeValue != null && attributeIsString(annotation)) {
            return "\"" + attributeValue + "\"";
        }
        return attributeValue;
    }

    private boolean attributeIsArray(J.Annotation annotation) {
        return findMethod(annotation, attributeName())
                .map(it -> it.getReturnType() instanceof JavaType.Array)
                .orElse(false);
    }

    private boolean attributeIsString(J.Annotation annotation) {
        return findMethod(annotation, attributeName())
                .map(it -> TypeUtils.isOfClassType(it.getReturnType(), "java.lang.String"))
                .orElse(false);
    }

    private JavaType.@Nullable FullyQualified attributeEnumType(J.Annotation annotation) {
        return findMethod(annotation, attributeName())
                .map(it -> it.getReturnType() instanceof JavaType.Array ?
                        ((JavaType.Array) it.getReturnType()).getElemType() : it.getReturnType())
                .map(TypeUtils::asFullyQualified)
                .filter(it -> it.getKind() == JavaType.FullyQualified.Kind.Enum)
                .orElse(null);
    }

    /**
     * The template's parser sees only the JDK, so it leaves the constants of any other enum untyped.
     */
    private J.Annotation typeEnumConstants(J.Annotation annotation, JavaType.FullyQualified enumType) {
        return annotation.withArguments(ListUtils.map(annotation.getArguments(), argument -> {
            if (argument instanceof J.Assignment) {
                J.Assignment assignment = (J.Assignment) argument;
                return assignment.getVariable() instanceof J.Identifier &&
                       attributeName().equals(((J.Identifier) assignment.getVariable()).getSimpleName()) ?
                        assignment.withAssignment(typeEnumValue(assignment.getAssignment(), enumType)) : assignment;
            }
            return "value".equals(attributeName()) ? typeEnumValue(argument, enumType) : argument;
        }));
    }

    private static Expression typeEnumValue(Expression value, JavaType.FullyQualified enumType) {
        if (value instanceof J.NewArray) {
            J.NewArray array = (J.NewArray) value;
            return array.withInitializer(ListUtils.map(array.getInitializer(), element -> typeEnumValue(element, enumType)));
        }
        if (value instanceof J.Identifier) {
            J.Identifier identifier = (J.Identifier) value;
            JavaType.Variable constant = findMember(enumType, identifier.getSimpleName());
            return constant == null ? identifier : identifier.withType(constant.getType()).withFieldType(constant);
        }
        if (value instanceof J.FieldAccess) {
            J.FieldAccess fieldAccess = (J.FieldAccess) value;
            JavaType.Variable constant = findMember(enumType, fieldAccess.getSimpleName());
            Expression target = typeReference(fieldAccess.getTarget(), enumType);
            return constant == null || target == null ? fieldAccess : fieldAccess.withTarget(target)
                    .withType(constant.getType())
                    .withName(fieldAccess.getName().withType(constant.getType()).withFieldType(constant));
        }
        return value;
    }

    /**
     * The reference typed as {@code type}, or null when it names another type.
     */
    private static @Nullable Expression typeReference(Expression reference, JavaType.FullyQualified type) {
        String simpleName = type.getClassName().substring(type.getClassName().lastIndexOf('.') + 1);
        if (reference instanceof J.Identifier) {
            return simpleName.equals(((J.Identifier) reference).getSimpleName()) ? reference.withType(type) : null;
        }
        if (!(reference instanceof J.FieldAccess) || !simpleName.equals(((J.FieldAccess) reference).getSimpleName())) {
            return null;
        }
        J.FieldAccess fieldAccess = (J.FieldAccess) reference;
        JavaType.FullyQualified owner = type.getOwningClass();
        Expression target = owner == null ? fieldAccess.getTarget() : typeReference(fieldAccess.getTarget(), owner);
        return target == null ? null :
                fieldAccess.withTarget(target).withType(type).withName(fieldAccess.getName().withType(type));
    }

    private static JavaType.@Nullable Variable findMember(JavaType.FullyQualified type, String name) {
        for (JavaType.Variable member : type.getMembers()) {
            if (member.getName().equals(name)) {
                return member;
            }
        }
        return null;
    }

    private static Optional<JavaType.Method> findMethod(J.Annotation annotation, String methodName) {
        for (JavaType.Method it : getMethods(annotation)) {
            if (methodName.equals(it.getName())) {
                return Optional.of(it);
            }
        }
        return Optional.empty();
    }

    private static List<JavaType.Method> getMethods(J.Annotation annotation) {
        return ((JavaType.FullyQualified) requireNonNull(annotation.getAnnotationType().getType())).getMethods();
    }

    private boolean attributeNameOrValIsAlreadyPresent(Collection<Expression> expression, Collection<?> values) {
        for (Expression e : expression) {
            if (attributeNameOrValIsAlreadyPresent(e, values)) {
                return true;
            }
        }
        return false;
    }

    private boolean attributeNameOrValIsAlreadyPresent(Expression e, Collection<?> values) {
        if (e instanceof J.Assignment) {
            J.Assignment as = (J.Assignment) e;
            if (as.getVariable() instanceof J.Identifier) {
                return ((J.Identifier) as.getVariable()).getSimpleName().equals(attributeName());
            }
        } else if (e instanceof J.Literal) {
            return values.contains(((J.Literal) e).getValue() + "");
        } else if (e instanceof J.FieldAccess) {
            J.FieldAccess fa = (J.FieldAccess) e;
            String fullString = dottedName(fa);
            if (values.contains(fullString)) {
                return true;
            }
            // For class literals, also check the simple name (e.g., com.example.MyClass.class -> MyClass.class)
            if (fullString.endsWith(".class") && fa.getTarget() instanceof J.FieldAccess) {
                String simpleName = getFullyQualifiedClass(fullString);
                return values.contains(simpleName);
            }
            return false;
        } else if (e instanceof J.NewArray) {
            List<Expression> initializer = ((J.NewArray) e).getInitializer();
            return (initializer == null && attributeValue == null) || (initializer != null && attributeNameOrValIsAlreadyPresent(initializer, values));
        }
        return false;
    }

    /**
     * A bare constant matches as an array element, though as an argument it is the implicit {@code value} attribute.
     */
    private boolean elementMatches(Expression element, String value) {
        return element instanceof J.Identifier ? value.equals(((J.Identifier) element).getSimpleName()) :
                attributeNameOrValIsAlreadyPresent(element, singleton(value));
    }
}
