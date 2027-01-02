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
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.search.UsesType;
import org.openrewrite.java.service.AnnotationService;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Space;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.marker.SearchResult;

import java.util.HashSet;
import java.util.Set;

import static java.util.stream.Collectors.toList;
import static org.openrewrite.java.tree.TypeUtils.isOfClassType;

@Value
@EqualsAndHashCode(callSuper = false)
public class RemoveImplements extends Recipe {

    private static final AnnotationMatcher OVERRIDE_MATCHER = new AnnotationMatcher("java.lang.Override");

    String displayName = "Remove interface implementations";

    String description = "Removes `implements` clauses from classes implementing the specified interface. " +
               "Removes `@Overrides` annotations from methods which no longer override anything.";

    @Option(displayName = "Interface type",
            description = "The fully qualified name of the interface to remove.",
            example = "java.io.Serializable")
    String interfaceType;

    @Option(displayName = "Filter",
            description = "Only apply the interface removal to classes with fully qualified names that begin with this filter. " +
                          "`null` or empty matches all classes.",
            example = "com.yourorg.",
            required = false)
    @Nullable
    String filter;

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        // Also require the interface type to be used so the recipe only runs on source files
        // that reference it.
        return Preconditions.check(Preconditions.and(new UsesType<>(interfaceType, true), new JavaIsoVisitor<ExecutionContext>() {
            @Override
            public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDeclaration, ExecutionContext ctx) {
                if (implementsInterface(classDeclaration)) {
                    return SearchResult.found(classDeclaration, "");
                }
                return super.visitClassDeclaration(classDeclaration, ctx);
            }
        }), new JavaIsoVisitor<ExecutionContext>() {
            @Nullable
            AnnotationService annotationService;

            @Nullable
            Set<String> changedClasses;

            @Override
            public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration cd, ExecutionContext ctx) {
                if (annotationService == null) {
                     annotationService = service(AnnotationService.class);
                }
                if (implementsInterface(cd)) {
                    JavaType.Class cdt = (JavaType.Class) cd.getType();
                    Space afterKeyword = cd.getImplements().get(0).getPrefix();
                    cd = cd.withImplements(ListUtils.filter(cd.getImplements(),
                            implement -> !isOfClassType(implement.getType(), interfaceType)));
                    // The new first interface may have had nothing between the comma and its name
                    cd = cd.withImplements(ListUtils.mapFirst(cd.getImplements(), implement -> implement.withPrefix(afterKeyword)));
                    cdt = cdt.withInterfaces(cdt.getInterfaces().stream()
                            .filter(it -> !isOfClassType(it, interfaceType))
                            .collect(toList()));
                    cd = cd.withType(cdt);
                    maybeRemoveImport(interfaceType);
                }
                return super.visitClassDeclaration(cd, ctx);
            }

            @Override
            public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration md, ExecutionContext ctx) {
                if (md.getMethodType() == null) {
                    return super.visitMethodDeclaration(md, ctx);
                }
                JavaType.FullyQualified declaringType = md.getMethodType().getDeclaringType();
                JavaType.FullyQualified cdt = withoutInterface(declaringType);
                if (cdt == declaringType) {
                    return super.visitMethodDeclaration(md, ctx);
                }
                JavaType.Method mt = md.getMethodType().withDeclaringType(cdt);
                md = md.withMethodType(mt);
                if (md.getName().getType() != null) {
                    md = md.withName(md.getName().withType(mt));
                }
                updateCursor(md);
                assert annotationService != null;
                if (!annotationService.matches(getCursor(), OVERRIDE_MATCHER) || TypeUtils.isOverride(md.getMethodType())) {
                    return super.visitMethodDeclaration(md, ctx);
                }
                md = (J.MethodDeclaration) new RemoveAnnotation("@java.lang.Override").getVisitor().visitNonNull(md, ctx, getCursor().getParentOrThrow());
                return super.visitMethodDeclaration(md, ctx);
            }

            /**
             * @return The type as it is after this recipe, also where a class that it extends loses the interface.
             */
            private JavaType.@Nullable FullyQualified withoutInterface(JavaType.@Nullable FullyQualified type) {
                if (type instanceof JavaType.Parameterized) {
                    JavaType.Parameterized parameterized = (JavaType.Parameterized) type;
                    return parameterized.withType(withoutInterface(parameterized.getType()));
                }
                if (!(type instanceof JavaType.Class)) {
                    return type;
                }
                JavaType.Class clazz = (JavaType.Class) type;
                if (changedClasses().contains(clazz.getFullyQualifiedName())) {
                    clazz = clazz.withInterfaces(ListUtils.map(clazz.getInterfaces(), it -> isOfClassType(it, interfaceType) ? null : it));
                }
                return clazz.withSupertype(withoutInterface(clazz.getSupertype()));
            }

            private Set<String> changedClasses() {
                if (changedClasses == null) {
                    changedClasses = new HashSet<>();
                    new JavaIsoVisitor<Set<String>>() {
                        @Override
                        public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration cd, Set<String> names) {
                            if (implementsInterface(cd)) {
                                names.add(((JavaType.Class) cd.getType()).getFullyQualifiedName());
                            }
                            return super.visitClassDeclaration(cd, names);
                        }
                    }.visit(getCursor().firstEnclosing(JavaSourceFile.class), changedClasses);
                }
                return changedClasses;
            }
        });
    }

    private boolean implementsInterface(J.ClassDeclaration cd) {
        if (!(cd.getType() instanceof JavaType.Class) || cd.getImplements() == null) {
            return false;
        }
        JavaType.Class type = (JavaType.Class) cd.getType();
        return (filter == null || type.getFullyQualifiedName().startsWith(filter)) &&
               type.getInterfaces().stream().anyMatch(it -> isOfClassType(it, interfaceType));
    }
}
