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
package org.openrewrite.java.search;

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.AnnotationMatcher;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.MethodMatcher;
import org.openrewrite.java.service.AnnotationService;
import org.openrewrite.java.table.MethodCalls;
import org.openrewrite.java.tree.*;
import org.openrewrite.marker.SearchResult;

import java.util.Iterator;

import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.joining;

@Value
@EqualsAndHashCode(callSuper = false)
public class FindDeprecatedMethods extends Recipe {
    private static final AnnotationMatcher DEPRECATED_MATCHER = new AnnotationMatcher("@java.lang.Deprecated");

    @Option(displayName = "Method pattern",
            description = MethodMatcher.METHOD_PATTERN_INVOCATIONS_DESCRIPTION,
            example = "java.util.List add(..)",
            required = false)
    @Nullable
    String methodPattern;

    @Option(displayName = "Ignore deprecated scopes",
            description = "When set to `true` deprecated methods used within deprecated methods or classes will be ignored.",
            required = false)
    @Nullable
    Boolean ignoreDeprecatedScopes;

    transient MethodCalls deprecatedMethodCalls = new MethodCalls(this);

    private String dataTableInstanceName() {
        return methodPattern != null ? "Deprecated method calls matching `" + methodPattern + "`" : "Deprecated method calls";
    }

    String displayName = "Find uses of deprecated methods";

    @Override
    public String getInstanceNameSuffix() {
        if (methodPattern != null) {
            return "matching `" + methodPattern + "`";
        }
        return super.getInstanceNameSuffix();
    }

    String description = "Find uses of deprecated methods in any API.";

    @Override
    public Validated<Object> validate() {
        if (StringUtils.isBlank(methodPattern)) {
            return super.validate();
        }
        return super.validate().and(MethodMatcher.validate(methodPattern));
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        MethodMatcher methodMatcher = methodPattern == null || methodPattern.isEmpty() ? null : new MethodMatcher(methodPattern, true);

        TreeVisitor<?, ExecutionContext> precondition = new JavaIsoVisitor<ExecutionContext>() {
            @SuppressWarnings("NullableProblems")
            @Override
            public J visit(Tree tree, ExecutionContext ctx) {
                if (tree instanceof JavaSourceFile) {
                    JavaSourceFile cu = (JavaSourceFile) requireNonNull(tree);
                    for (JavaType.Method method : cu.getTypesInUse().getUsedMethods()) {
                        if (methodMatcher == null || methodMatcher.matches(method)) {
                            for (JavaType.FullyQualified annotation : method.getAnnotations()) {
                                if (TypeUtils.isOfClassType(annotation, "java.lang.Deprecated")) {
                                    return SearchResult.found(cu);
                                }
                            }
                        }
                    }
                }
                return (J) tree;
            }
        };

        // When a method pattern is provided, also require a matching method use so the recipe
        // only runs on source files that reference it.
        if (methodMatcher != null) {
            precondition = Preconditions.and(new UsesMethod<>(methodMatcher), precondition);
        }

        return Preconditions.check(precondition, new JavaIsoVisitor<ExecutionContext>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
                if (!isDeprecatedUse(method)) {
                    return m;
                }
                insertRow(method, ctx);
                return SearchResult.found(m);
            }

            @Override
            public J.NewClass visitNewClass(J.NewClass newClass, ExecutionContext ctx) {
                J.NewClass n = super.visitNewClass(newClass, ctx);
                if (!isDeprecatedUse(newClass)) {
                    return n;
                }
                insertRow(newClass, ctx);
                return SearchResult.found(n);
            }

            @Override
            public J.MemberReference visitMemberReference(J.MemberReference memberRef, ExecutionContext ctx) {
                J.MemberReference m = super.visitMemberReference(memberRef, ctx);
                if (!isDeprecatedUse(memberRef)) {
                    return m;
                }
                insertRow(memberRef, ctx);
                return m.withReference(SearchResult.found(m.getReference()));
            }

            private boolean isDeprecatedUse(MethodCall call) {
                JavaType.Method methodType = call.getMethodType();
                return methodType != null &&
                       (methodMatcher == null || methodMatcher.matches(methodType)) &&
                       isDeprecated(methodType) &&
                       !(Boolean.TRUE.equals(ignoreDeprecatedScopes) && isInDeprecatedScope());
            }

            private void insertRow(MethodCall call, ExecutionContext ctx) {
                JavaType.Method methodType = requireNonNull(call.getMethodType());
                JavaSourceFile javaSourceFile = getCursor().firstEnclosing(JavaSourceFile.class);
                if (javaSourceFile != null) {
                    deprecatedMethodCalls.insertRow(ctx, new MethodCalls.Row(
                            javaSourceFile.getSourcePath().toString(),
                            call.printTrimmed(getCursor().getParentTreeCursor()),
                            methodType.getDeclaringType().getFullyQualifiedName(),
                            methodType.getName(),
                            call.getArguments().stream()
                                    .map(Expression::getType)
                                    .map(String::valueOf)
                                    .collect(joining(", "))
                    ));
                }
            }

            private boolean isDeprecated(JavaType.Method methodType) {
                for (JavaType.FullyQualified annotation : methodType.getAnnotations()) {
                    if (TypeUtils.isOfClassType(annotation, "java.lang.Deprecated")) {
                        return true;
                    }
                }
                return false;
            }

            private boolean isInDeprecatedScope() {
                Iterator<Cursor> cursorPath = getCursor().getPathAsCursors();
                while (cursorPath.hasNext()) {
                    Cursor ancestor = cursorPath.next();
                    if (isDeprecatedScope(ancestor)) {
                        return true;
                    }
                }
                return false;
            }

            private boolean isDeprecatedScope(Cursor cursor) {
                Object value = cursor.getValue();
                if (value instanceof J.EnumValue) {
                    for (J.Annotation annotation : ((J.EnumValue) value).getAnnotations()) {
                        if (DEPRECATED_MATCHER.matches(annotation)) {
                            return true;
                        }
                    }
                    return false;
                }
                return (value instanceof J.ClassDeclaration || value instanceof J.MethodDeclaration ||
                        value instanceof J.VariableDeclarations) &&
                       service(AnnotationService.class).matches(cursor, DEPRECATED_MATCHER);
            }
        });
    }
}
