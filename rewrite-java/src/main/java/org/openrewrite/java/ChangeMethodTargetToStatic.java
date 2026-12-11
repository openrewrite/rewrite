/*
 * Copyright 2020 the original author or authors.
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

import com.fasterxml.jackson.annotation.JsonCreator;
import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.java.search.UsesMethod;
import org.openrewrite.java.trait.Scope;
import org.openrewrite.java.tree.*;
import org.openrewrite.marker.Markers;

import java.util.LinkedHashSet;
import java.util.Set;

import static java.util.Collections.emptyList;
import static org.openrewrite.Tree.randomId;

@Value
@EqualsAndHashCode(callSuper = false)
public class ChangeMethodTargetToStatic extends Recipe {

    /**
     * See {@link  MethodMatcher} for details on the expression's syntax.
     */
    @Option(displayName = "Method pattern",
            description = "The original method call may or may not be a static method invocation. " + MethodMatcher.METHOD_PATTERN_INVOCATIONS_DESCRIPTION,
            example = "com.google.common.collect.ImmutableSet of(..)")
    String methodPattern;

    @Option(displayName = "Fully-qualified target type name",
            description = "A fully-qualified class name of the type upon which the static method is defined.",
            example = "java.util.Set")
    String fullyQualifiedTargetTypeName;

    @Option(displayName = "Return type after change",
            description = "Sometimes changing the target type also changes the return type. In the Guava example, changing from `ImmutableSet#of(..)` to `Set#of(..)` widens the return type from Guava's `ImmutableSet` to just `java.util.Set`.",
            example = "java.util.Set",
            required = false)
    @Nullable
    String returnType;

    @Option(displayName = "Match on overrides",
            description = "When enabled, find methods that are overrides of the method pattern.",
            required = false)
    @Nullable
    Boolean matchOverrides;

    @Option(displayName = "Match unknown types",
            description = "When enabled, include method invocations which appear to match if full type information is missing. " +
                          "Using matchUnknownTypes can improve recipe resiliency for an AST with missing type information, but " +
                          "also increases the risk of false-positive matches on unrelated method invocations.",
            required = false)
    @Nullable
    Boolean matchUnknownTypes;

    public ChangeMethodTargetToStatic(String methodPattern, String fullyQualifiedTargetTypeName,
                                      @Nullable String returnType, @Nullable Boolean matchOverrides) {
        this(methodPattern, fullyQualifiedTargetTypeName, returnType, matchOverrides, false);
    }

    @JsonCreator
    public ChangeMethodTargetToStatic(String methodPattern, String fullyQualifiedTargetTypeName, @Nullable String returnType, @Nullable Boolean matchOverrides, @Nullable Boolean matchUnknownTypes) {
        this.methodPattern = methodPattern;
        this.fullyQualifiedTargetTypeName = fullyQualifiedTargetTypeName;
        this.returnType = returnType;
        this.matchOverrides = matchOverrides;
        this.matchUnknownTypes = matchUnknownTypes;
    }

    String displayName = "Change method target to static";

    @Override
    public String getInstanceNameSuffix() {
        String targetType = fullyQualifiedTargetTypeName.substring(fullyQualifiedTargetTypeName.lastIndexOf('.') + 1);
        return String.format("`%s` to `%s`", methodPattern, targetType);
    }

    String description = "Change method invocations to static method calls.";

    @Override
    public Validated<Object> validate() {
        return super.validate().and(MethodMatcher.validate(methodPattern));
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        boolean matchUnknown = Boolean.TRUE.equals(matchUnknownTypes);
        ChangeMethodTargetToStaticVisitor visitor = new ChangeMethodTargetToStaticVisitor(new MethodMatcher(methodPattern, matchOverrides), matchUnknown);
        return matchUnknown ? visitor : Preconditions.check(new UsesMethod<>(methodPattern, matchOverrides), visitor);
    }

    private class ChangeMethodTargetToStaticVisitor extends JavaVisitor<ExecutionContext> {
        private final MethodMatcher methodMatcher;
        private final boolean matchUnknownTypes;
        private final JavaType.FullyQualified classType = JavaType.ShallowClass.build(fullyQualifiedTargetTypeName);

        public ChangeMethodTargetToStaticVisitor(MethodMatcher methodMatcher, boolean matchUnknownTypes) {
            this.methodMatcher = methodMatcher;
            this.matchUnknownTypes = matchUnknownTypes;
        }

        /**
         * Check if the method call is already a static call on the target type.
         */
        private boolean isAlreadyStaticCallOnTargetType(@Nullable Expression target, MethodCall methodCall) {
            boolean isStatic = methodCall.getMethodType() != null && methodCall.getMethodType().hasFlags(Flag.Static);
            boolean isSameReceiverType = target != null && TypeUtils.isOfClassType(target.getType(), fullyQualifiedTargetTypeName);
            boolean calledOnTargetType = target instanceof J.Identifier && ((J.Identifier) target).getFieldType() == null;
            return isStatic && isSameReceiverType && calledOnTargetType;
        }

        /**
         * Returns true when dropping the receiver cannot change program behavior. Expressions that can have side
         * effects or throw return false.
         */
        private boolean isSafeToDiscard(@Nullable Expression expression) {
            Expression unwrapped = Expression.unwrap(expression);
            if (unwrapped == null || unwrapped instanceof J.Empty || unwrapped instanceof J.Literal) {
                return true;
            }
            if (unwrapped instanceof J.Identifier) {
                JavaType.Variable fieldType = ((J.Identifier) unwrapped).getFieldType();
                return fieldType == null || isSafeToDiscard(fieldType);
            }
            if (unwrapped instanceof J.FieldAccess) {
                J.FieldAccess fieldAccess = (J.FieldAccess) unwrapped;
                if (isTypeReference(fieldAccess)) {
                    return true;
                }
                JavaType.Variable fieldType = fieldAccess.getName().getFieldType();
                return isTypeReference(fieldAccess.getTarget()) &&
                       (fieldType == null || isSafeToDiscard(fieldType));
            }
            if (unwrapped instanceof J.NewClass) {
                // `new A().staticMethod()` is the shape this recipe exists to rewrite, so the instantiation is
                // dropped even though a constructor can throw. Its arguments still have to stand on their own.
                J.NewClass newClass = (J.NewClass) unwrapped;
                if (newClass.getBody() != null || newClass.getEnclosing() != null) {
                    return false;
                }
                for (Expression argument : newClass.getArguments()) {
                    if (!isSafeToDiscard(argument)) {
                        return false;
                    }
                }
                return true;
            }
            return false;
        }

        private boolean isSafeToDiscard(JavaType.Variable field) {
            return !field.hasFlags(Flag.Volatile) &&
                   (!field.hasFlags(Flag.Static) || isInitializedWhereCalled(TypeUtils.asFullyQualified(field.getOwner())));
        }

        /**
         * Reading a static field initializes its declaring class (JLS 12.4.1), unless that already happened. Code
         * running in a class has initialized it and its superclasses, and code in a local, anonymous or inner class
         * runs only once its enclosing class has been initialized too.
         */
        private boolean isInitializedWhereCalled(JavaType.@Nullable FullyQualified owner) {
            if (owner == null) {
                return false;
            }
            for (Cursor c = getCursor(); c != null; c = c.getParent()) {
                Object value = c.getValue();
                JavaType.FullyQualified type;
                if (value instanceof J.ClassDeclaration) {
                    type = ((J.ClassDeclaration) value).getType();
                } else if (value instanceof J.NewClass && ((J.NewClass) value).getBody() != null) {
                    type = TypeUtils.asFullyQualified(((J.NewClass) value).getType());
                    if (type != null && type.getKind() == JavaType.FullyQualified.Kind.Interface) {
                        type = null;
                    }
                } else {
                    continue;
                }
                for (JavaType.FullyQualified t = type; t != null; t = t.getSupertype()) {
                    if (TypeUtils.fullyQualifiedNamesAreEqual(t.getFullyQualifiedName(), owner.getFullyQualifiedName())) {
                        return true;
                    }
                }
                if (value instanceof J.ClassDeclaration && isStaticMemberClass(c)) {
                    return false;
                }
            }
            return false;
        }

        private boolean isStaticMemberClass(Cursor classCursor) {
            J.ClassDeclaration classDecl = classCursor.getValue();
            Object enclosing = classCursor.getParentTreeCursor().getParentTreeCursor().getValue();
            if (enclosing instanceof J.ClassDeclaration) {
                return classDecl.hasModifier(J.Modifier.Type.Static) ||
                       classDecl.getKind() != J.ClassDeclaration.Kind.Type.Class ||
                       ((J.ClassDeclaration) enclosing).getKind() == J.ClassDeclaration.Kind.Type.Interface;
            }
            return false;
        }

        /**
         * Returns true when every receiver and argument in a matched call chain is safe to drop.
         */
        private boolean collapsesOntoTargetType(@Nullable Expression expression) {
            Expression unwrapped = Expression.unwrap(expression);
            if (!(unwrapped instanceof J.MethodInvocation)) {
                return false;
            }
            J.MethodInvocation qualifier = (J.MethodInvocation) unwrapped;
            if (isAlreadyStaticCallOnTargetType(qualifier.getSelect(), qualifier) ||
                !methodMatcher.matches(qualifier, matchUnknownTypes) ||
                !(isSafeToDiscard(qualifier.getSelect()) || collapsesOntoTargetType(qualifier.getSelect()))) {
                return false;
            }
            for (Expression argument : qualifier.getArguments()) {
                if (!isSafeToDiscard(argument)) {
                    return false;
                }
            }
            return true;
        }

        /**
         * Returns true when this expression is the receiver of another matched call. The outer call then decides
         * whether the whole chain is safe to rewrite.
         */
        private boolean isQualifierOfMatchedCall(Expression expression) {
            Cursor parent = getCursor().getParentTreeCursor();
            while (parent.getValue() instanceof J.Parentheses) {
                parent = parent.getParentTreeCursor();
            }
            Object value = parent.getValue();
            if (value instanceof J.MethodInvocation) {
                J.MethodInvocation outer = (J.MethodInvocation) value;
                return Expression.unwrap(outer.getSelect()) == expression &&
                       !isAlreadyStaticCallOnTargetType(outer.getSelect(), outer) &&
                       methodMatcher.matches(outer, matchUnknownTypes);
            }
            if (value instanceof J.MemberReference) {
                J.MemberReference outer = (J.MemberReference) value;
                return Expression.unwrap(outer.getContaining()) == expression &&
                       !isAlreadyStaticCallOnTargetType(outer.getContaining(), outer) &&
                       methodMatcher.matches(outer);
            }
            return false;
        }

        /**
         * Returns true for a type name, {@code this}, or {@code Outer.this}.
         */
        private boolean isTypeReference(@Nullable Expression expression) {
            if (expression instanceof J.Identifier) {
                J.Identifier identifier = (J.Identifier) expression;
                return identifier.getFieldType() == null || "this".equals(identifier.getSimpleName());
            }
            if (expression instanceof J.FieldAccess) {
                J.Identifier name = ((J.FieldAccess) expression).getName();
                return (name.getFieldType() == null || "this".equals(name.getSimpleName())) &&
                       name.getType() instanceof JavaType.FullyQualified;
            }
            return false;
        }

        /**
         * Transform the method type to reflect the new declaring type and static flag.
         */
        private JavaType.Method transformMethodType(JavaType.Method methodType) {
            JavaType.Method transformedType = methodType.withDeclaringType(classType);
            if (!methodType.hasFlags(Flag.Static)) {
                Set<Flag> flags = new LinkedHashSet<>(methodType.getFlags());
                flags.add(Flag.Static);
                // a static method is neither abstract nor an interface's default method
                flags.remove(Flag.Abstract);
                flags.remove(Flag.Default);
                transformedType = transformedType.withFlags(flags);
            }
            if (returnType != null) {
                JavaType returnTypeType = JavaType.ShallowClass.build(returnType);
                transformedType = transformedType.withReturnType(returnTypeType);
            }
            return transformedType;
        }

        @Override
        public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
            J.MethodInvocation m = (J.MethodInvocation) super.visitMethodInvocation(method, ctx);
            Expression select = method.getSelect();
            if (!isAlreadyStaticCallOnTargetType(select, method) &&
                methodMatcher.matches(method, matchUnknownTypes) &&
                !isQualifierOfMatchedCall(method) &&
                (isSafeToDiscard(select) || collapsesOntoTargetType(select))) {
                JavaType.Method transformedType = null;
                if (method.getMethodType() != null) {
                    maybeRemoveImport(method.getMethodType().getDeclaringType());
                    transformedType = transformMethodType(method.getMethodType());
                }
                if (m.getSelect() == null && !enclosingClassHasMethodNamed(m.getSimpleName())) {
                    maybeAddImport(fullyQualifiedTargetTypeName, m.getSimpleName(), !matchUnknownTypes);
                } else {
                    maybeAddImport(fullyQualifiedTargetTypeName, !matchUnknownTypes);
                    m = m.withSelect(
                            new J.Identifier(randomId(),
                                    select == null ?
                                            Space.EMPTY :
                                            select.getPrefix(),
                                    Markers.EMPTY,
                                    emptyList(),
                                    classType.getClassName(),
                                    classType,
                                    null
                            )
                    );
                }
                m = m.withMethodType(transformedType)
                        .withName(m.getName().withType(transformedType));
            }
            return m;
        }

        /**
         * A method of this name that is a member of a class enclosing the call, declared or inherited,
         * shadows a static import of the name.
         */
        private boolean enclosingClassHasMethodNamed(String name) {
            return Scope.at(getCursor()).lookup(name, Scope.Namespace.METHOD)
                    .filter(binding -> binding.getKind() != Scope.Kind.IMPORTED)
                    .isPresent();
        }

        @Override
        public J visitMemberReference(J.MemberReference memberRef, ExecutionContext ctx) {
            J.MemberReference m = (J.MemberReference) super.visitMemberReference(memberRef, ctx);
            Expression containing = memberRef.getContaining();
            if (!isAlreadyStaticCallOnTargetType(containing, memberRef) &&
                methodMatcher.matches(memberRef) &&
                (isTypeReference(containing) || collapsesOntoTargetType(containing))) {
                JavaType.Method transformedType = null;
                if (memberRef.getMethodType() != null) {
                    maybeRemoveImport(memberRef.getMethodType().getDeclaringType());
                    transformedType = transformMethodType(memberRef.getMethodType());
                }
                maybeAddImport(fullyQualifiedTargetTypeName, !matchUnknownTypes);
                m = m.withContaining(
                        new J.Identifier(randomId(),
                                containing.getPrefix(),
                                Markers.EMPTY,
                                emptyList(),
                                classType.getClassName(),
                                classType,
                                null
                        )
                );
                m = m.withMethodType(transformedType);
            }
            return m;
        }

        @Override
        public J visitNewClass(J.NewClass newClass, ExecutionContext ctx) {
            J.NewClass n = (J.NewClass) super.visitNewClass(newClass, ctx);
            if (n.getBody() != null || n.getEnclosing() != null) {
                return n;
            }
            if (!methodPattern.contains("<constructor>") && !methodPattern.contains("<init>")) {
                return n;
            }
            if (methodMatcher.matches(n)) {
                String methodName;
                JavaType.Method transformedType = null;
                if (n.getConstructorType() != null) {
                    methodName = n.getConstructorType().getConstructorName();
                    if (methodName == null) {
                        return n;
                    }
                    maybeRemoveImport(n.getConstructorType().getDeclaringType());
                    transformedType = transformMethodType(n.getConstructorType())
                            .withName(methodName);
                } else {
                    return n;
                }

                maybeAddImport(fullyQualifiedTargetTypeName, !matchUnknownTypes);

                J.Identifier selectId = new J.Identifier(
                        randomId(),
                        n.getPrefix(),
                        Markers.EMPTY,
                        emptyList(),
                        classType.getClassName(),
                        classType,
                        null
                );

                J.Identifier nameId = new J.Identifier(
                        randomId(),
                        Space.EMPTY,
                        Markers.EMPTY,
                        emptyList(),
                        methodName,
                        transformedType,
                        null
                );

                return new J.MethodInvocation(
                        randomId(),
                        Space.EMPTY,
                        Markers.EMPTY,
                        JRightPadded.build(selectId),
                        null,
                        nameId,
                        n.getPadding().getArguments(),
                        transformedType
                );
            }
            return n;
        }
    }
}
