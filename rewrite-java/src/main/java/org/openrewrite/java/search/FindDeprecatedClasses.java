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
import org.openrewrite.java.AnnotationMatcher;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.TypeMatcher;
import org.openrewrite.java.service.AnnotationService;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.NameTree;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.marker.SearchResult;

import java.util.Iterator;

@Value
@EqualsAndHashCode(callSuper = false)
public class FindDeprecatedClasses extends Recipe {

    private static final AnnotationMatcher DEPRECATED_MATCHER = new AnnotationMatcher("@java.lang.Deprecated");

    @Option(displayName = "Type pattern",
            description = "A type pattern that is used to find matching classes.",
            example = "org.springframework..*",
            required = false)
    @Nullable
    String typePattern;

    @Option(displayName = "Match inherited",
            description = "When enabled, find types that inherit from a deprecated type.",
            required = false)
    @Nullable
    Boolean matchInherited;

    @Option(displayName = "Ignore deprecated scopes",
            description = "When a deprecated type is used in a deprecated method or class, ignore it.",
            required = false)
    @Nullable
    Boolean ignoreDeprecatedScopes;

    String displayName = "Find uses of deprecated classes";

    @Override
    public String getInstanceNameSuffix() {
        if (typePattern != null) {
            return "matching `" + typePattern + "`";
        }
        return super.getInstanceNameSuffix();
    }

    String description = "Find uses of deprecated classes, optionally ignoring those classes that are inside deprecated scopes.";

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        TypeMatcher typeMatcher = typePattern == null ? null : new TypeMatcher(typePattern,
                Boolean.TRUE.equals(matchInherited));

        TreeVisitor<?, ExecutionContext> precondition = new JavaIsoVisitor<ExecutionContext>() {
            @Override
            public J visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (tree instanceof JavaSourceFile) {
                    JavaSourceFile cu = (JavaSourceFile) tree;
                    for (JavaType javaType : cu.getTypesInUse().getTypesInUse()) {
                        JavaType.FullyQualified fqn = TypeUtils.asFullyQualified(javaType);
                        if (fqn != null && (typeMatcher == null || typeMatcher.matches(fqn))) {
                            for (JavaType.FullyQualified annotation : fqn.getAnnotations()) {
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

        // When a type pattern is provided, also require a matching type use so the recipe
        // only runs on source files that reference it.
        if (typeMatcher != null) {
            precondition = Preconditions.and(new UsesType<>(typePattern, true), precondition);
        }

        return Preconditions.check(precondition, new JavaIsoVisitor<ExecutionContext>() {
            @Override
            public <N extends NameTree> N visitTypeName(N nameTree, ExecutionContext ctx) {
                if (nameTree instanceof J.FieldAccess && isTypeName(((J.FieldAccess) nameTree).getName()) &&
                    !isFound(nameTree) && isDeprecatedTypeUse(nameTree.getType())) {
                    return SearchResult.found(nameTree);
                }
                return nameTree;
            }

            // Simple type names, wherever they appear, including `o instanceof Old` and `Old.CONSTANT`
            @Override
            public J.Identifier visitIdentifier(J.Identifier identifier, ExecutionContext ctx) {
                J.Identifier i = super.visitIdentifier(identifier, ctx);
                if (isTypeName(i) && !isNameOfParent(identifier) && isDeprecatedTypeUse(i.getType())) {
                    return SearchResult.found(i);
                }
                return i;
            }

            private boolean isDeprecatedTypeUse(@Nullable JavaType type) {
                if (getCursor().firstEnclosing(J.Import.class) != null) {
                    return false;
                }
                JavaType.FullyQualified fqn = TypeUtils.asFullyQualified(type);
                if (fqn == null || (typeMatcher != null && !typeMatcher.matches(fqn))) {
                    return false;
                }
                for (JavaType.FullyQualified annotation : fqn.getAnnotations()) {
                    if (TypeUtils.isOfClassType(annotation, "java.lang.Deprecated")) {
                        return !(Boolean.TRUE.equals(ignoreDeprecatedScopes) && isInDeprecatedScope());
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

            // A type expression is visited both as a `J.FieldAccess` and as a type name
            private boolean isFound(Tree tree) {
                return tree.getMarkers().findFirst(SearchResult.class).isPresent();
            }

            // Comparing names keeps out `var`, `this` and `super`, which carry the type without naming it
            private boolean isTypeName(J.Identifier identifier) {
                JavaType.FullyQualified fqn = TypeUtils.asFullyQualified(identifier.getType());
                if (identifier.getFieldType() != null || fqn == null) {
                    return false;
                }
                String className = fqn.getClassName();
                return identifier.getSimpleName().equals(className.substring(className.lastIndexOf('.') + 1));
            }

            // Declared names aren't uses, and qualified names are marked as a whole by `visitTypeName`
            private boolean isNameOfParent(J.Identifier identifier) {
                Object parent = getCursor().getParentTreeCursor().getValue();
                return parent instanceof J.ClassDeclaration && ((J.ClassDeclaration) parent).getName() == identifier ||
                       parent instanceof J.MethodDeclaration && ((J.MethodDeclaration) parent).getName() == identifier ||
                       parent instanceof J.FieldAccess && ((J.FieldAccess) parent).getName() == identifier;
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
