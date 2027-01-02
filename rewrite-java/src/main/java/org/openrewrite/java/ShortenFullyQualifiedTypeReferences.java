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
package org.openrewrite.java;

import lombok.Getter;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.SourceFile;
import org.openrewrite.Tree;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.internal.DefaultJavaTypeSignatureBuilder;
import org.openrewrite.java.marker.JavaSourceSet;
import org.openrewrite.java.service.ImportService;
import org.openrewrite.java.trait.Scope;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Space;
import org.openrewrite.java.tree.TypeUtils;

import java.lang.ref.WeakReference;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Predicate;

import static org.openrewrite.java.tree.TypeUtils.fullyQualifiedNamesAreEqual;
import static org.openrewrite.java.tree.TypeUtils.isOfClassType;
import static org.openrewrite.java.tree.TypeUtils.isWellFormedType;

public class ShortenFullyQualifiedTypeReferences extends Recipe {

    @Getter
    final String displayName = "Add imports for fully qualified references to types";

    @Getter
    final String description = "Any fully qualified references to Java types will be replaced with corresponding simple " +
        "names and import statements, provided that it doesn't result in " +
        "any conflicts with other imports or types declared in the local compilation unit.";

    @Getter
    final Duration estimatedEffortPerOccurrence = Duration.ofMinutes(2);

    @Override
    public JavaVisitor<ExecutionContext> getVisitor() {
        // This wrapper is necessary so that the "correct" implementation is used when this recipe is used declaratively
        return new JavaVisitor<ExecutionContext>() {
            @Override
            public @Nullable J visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (tree instanceof JavaSourceFile) {
                    return ((JavaSourceFile) tree).service(ImportService.class).shortenFullyQualifiedTypeReferencesIn((J) tree).visit(tree, ctx);
                }
                return (J) tree;
            }
        };
    }

    /**
     * Returns a visitor which replaces all fully qualified references in the given subtree with simple names and adds
     * corresponding import statements.
     * <p>
     * For compatibility with other Java-based languages it is recommended to use this as a service via
     * {@link ImportService#shortenFullyQualifiedTypeReferencesIn(J)}, as that will dispatch to the correct
     * implementation for the language.
     *
     * @see ImportService#shortenFullyQualifiedTypeReferencesIn(J)
     * @see JavaVisitor#service(Class)
     */
    public static <J2 extends J> JavaVisitor<ExecutionContext> modifyOnly(J2 subtree) {
        return getVisitor(subtree, fqn -> false);
    }

    /**
     * Like {@link #modifyOnly(J)}, but leaves references to types matching {@code keepQualified} fully qualified.
     */
    public static <J2 extends J> JavaVisitor<ExecutionContext> modifyOnly(J2 subtree, Predicate<String> keepQualified) {
        return getVisitor(subtree, keepQualified);
    }

    private static JavaVisitor<ExecutionContext> getVisitor(@Nullable J scope, Predicate<String> keepQualified) {
        return getVisitor(scope, keepQualified, null);
    }

    static JavaVisitor<ExecutionContext> getVisitor(@Nullable J scope, Predicate<String> keepQualified,
                                                  @Nullable Set<String> requestedImports) {
        return new JavaVisitor<ExecutionContext>() {
            final Map<String, JavaType> usedTypes = new HashMap<>();
            final JavaTypeSignatureBuilder signatureBuilder = new DefaultJavaTypeSignatureBuilder();

            boolean modify = scope == null;

            private void ensureInitialized() {
                if (!usedTypes.isEmpty()) {
                    return;
                }
                SourceFile sourceFile = getCursor().firstEnclosing(SourceFile.class);
                if (sourceFile instanceof JavaSourceFile) {
                    JavaIsoVisitor<Map<String, JavaType>> typeCollector = new JavaIsoVisitor<Map<String, JavaType>>() {
                        @Override
                        public J.Import visitImport(J.Import import_, Map<String, JavaType> types) {
                            if (!import_.isStatic() && isWellFormedType(import_.getQualid().getType())) {
                                J.Identifier alias = import_.getAlias();
                                types.put(alias != null ? alias.getSimpleName() : import_.getQualid().getSimpleName(), import_.getQualid().getType());
                            }
                            return import_;
                        }

                        @Override
                        public J.FieldAccess visitFieldAccess(J.FieldAccess fieldAccess, Map<String, JavaType> types) {
                            if (fieldAccess.getTarget() instanceof J.Identifier) {
                                visitIdentifier((J.Identifier) fieldAccess.getTarget(), types);
                            } else if (fieldAccess.getTarget() instanceof J.FieldAccess) {
                                visitFieldAccess((J.FieldAccess) fieldAccess.getTarget(), types);
                            }
                            return fieldAccess;
                        }

                        @Override
                        public J.TypeParameter visitTypeParameter(J.TypeParameter typeParam, Map<String, JavaType> types) {
                            // using `null` since we don't have access to the type here
                            types.put(((J.Identifier) typeParam.getName()).getSimpleName(), null);
                            return typeParam;
                        }

                        @Override
                        public J.Identifier visitIdentifier(J.Identifier identifier, Map<String, JavaType> types) {
                            JavaType type = identifier.getType();
                            if (type instanceof JavaType.FullyQualified && identifier.getFieldType() == null) {
                                types.put(identifier.getSimpleName(), type);
                            }
                            return identifier;
                        }
                    };
                    typeCollector.visit(sourceFile, usedTypes);
                }
            }

            @Override
            public @Nullable J visit(@Nullable Tree tree, ExecutionContext ctx) {
                @SuppressWarnings("DataFlowIssue")
                boolean subtreeRoot = !modify && (scope.equals(tree) || scope.isScope(tree));
                if (subtreeRoot) {
                    modify = true;
                }
                try {
                    return super.visit(tree, ctx);
                } finally {
                    if (subtreeRoot) {
                        modify = false;
                    }
                }
            }

            @Override
            public J visitImport(J.Import import_, ExecutionContext ctx) {
                // stop recursion
                return import_;
            }

            @Override
            public Space visitSpace(Space space, Space.Location loc, ExecutionContext ctx) {
                // stop recursion into Javadoc comments
                return space;
            }

            @Override
            public J visitFieldAccess(J.FieldAccess fieldAccess, ExecutionContext ctx) {
                if (!modify) {
                    return super.visitFieldAccess(fieldAccess, ctx);
                }

                JavaType type = fieldAccess.getType();
                if (fieldAccess.getName().getFieldType() == null && type instanceof JavaType.Class && ((JavaType.Class) type).getOwningClass() == null &&
                    fieldAccess.getSimpleName().equals(((JavaType.Class) type).getClassName()) &&
                    !keepQualified.test(((JavaType.Class) type).getFullyQualifiedName())) {
                    ensureInitialized();

                    String simpleName = fieldAccess.getSimpleName();
                    if (!isTypeReferenceSafeToShorten(getCursor(), simpleName, (JavaType.FullyQualified) type)) {
                        return fieldAccess;
                    }
                    JavaType usedType = usedTypes.get(simpleName);
                    if (type == usedType || signatureBuilder.signature(type).equals(signatureBuilder.signature(usedType))) {
                        return shorten(fieldAccess);
                    } else if (!usedTypes.containsKey(simpleName)) {
                        String fullyQualifiedName = ((JavaType.FullyQualified) type).getFullyQualifiedName();
                        if ("java.lang".equals(((JavaType.FullyQualified) type).getPackageName())) {
                            if (!isAnnotationTypeName() || conflictsWithSamePackageType(simpleName, fullyQualifiedName)) {
                                return fieldAccess;
                            }
                        } else if (requestedImports == null) {
                            maybeAddImport(fullyQualifiedName);
                        }
                        usedTypes.put(simpleName, type);
                        return shorten(fieldAccess);
                    }
                }
                return super.visitFieldAccess(fieldAccess, ctx);
            }

            private J shorten(J.FieldAccess fieldAccess) {
                if (requestedImports != null) {
                    requestedImports.add(((JavaType.FullyQualified) fieldAccess.getType()).getFullyQualifiedName());
                }
                // the name has the type of the qualified name it replaces, which keeps the import that provides it
                J.Identifier name = fieldAccess.getName().withType(fieldAccess.getType());
                if (!name.getAnnotations().isEmpty()) {
                    return name.withAnnotations(ListUtils.map(name.getAnnotations(), (i, a) -> {
                        if (i == 0) {
                            return a.withPrefix(fieldAccess.getPrefix());
                        }
                        return a;
                    }));
                }
                return name.withPrefix(fieldAccess.getPrefix());
            }

            private boolean isAnnotationTypeName() {
                J.Annotation annotation = getCursor().firstEnclosing(J.Annotation.class);
                return annotation != null && annotation.getAnnotationType() == getCursor().getValue();
            }

            private boolean conflictsWithSamePackageType(String simpleName, String fullyQualifiedName) {
                SourceFile sourceFile = getCursor().firstEnclosing(SourceFile.class);
                if (!(sourceFile instanceof JavaSourceFile)) {
                    return false;
                }
                JavaSourceFile javaSourceFile = (JavaSourceFile) sourceFile;
                J.Package packageDeclaration = javaSourceFile.getPackageDeclaration();
                String packageName = packageDeclaration == null ? "" : packageDeclaration.getPackageName();
                String samePackageType = packageName.isEmpty() ? simpleName : packageName + "." + simpleName;
                return javaSourceFile.getMarkers().findFirst(JavaSourceSet.class)
                        .map(JavaSourceSet::getClasspath)
                        .orElseGet(java.util.Collections::emptyList)
                        .stream()
                        .anyMatch(fq -> !fullyQualifiedNamesAreEqual(fq.getFullyQualifiedName(), fullyQualifiedName) &&
                                fullyQualifiedNamesAreEqual(fq.getFullyQualifiedName(), samePackageType));
            }
        };
    }

    // AddImport also shortens references after inserting an import, so both visitors must honor the scope at each use.
    static boolean isTypeReferenceSafeToShorten(Cursor cursor, String simpleName, JavaType.FullyQualified type) {
        Scope scope = Scope.at(cursor);
        Scope.Binding binding = scope.lookup(simpleName, Scope.Namespace.TYPE).orElse(null);
        if (binding != null && !isOfClassType(binding.getType(), type.getFullyQualifiedName())) {
            return false;
        }
        return (!isTypeQualifierInExpression(cursor) || !scope.lookup(simpleName).isPresent()) &&
               !isInheritedMemberType(cursor, simpleName, type.getFullyQualifiedName());
    }

    /**
     * Whether a class around the cursor inherits another member type of this name, which hides an import.
     * {@link Scope} binds only those the file names, so this reads the others from the source set. That lists the
     * public member types of the JDK and of dependencies, not those the project declares.
     */
    private static boolean isInheritedMemberType(Cursor cursor, String simpleName, String fullyQualifiedName) {
        JavaSourceFile sourceFile = cursor.firstEnclosing(JavaSourceFile.class);
        JavaSourceSet sourceSet = sourceFile == null ? null : sourceFile.getMarkers().findFirst(JavaSourceSet.class).orElse(null);
        Set<String> owners = sourceSet == null ? null : DeclaringNames.of(sourceSet).get(simpleName);
        if (owners == null) {
            return false;
        }
        Set<String> supertypes = new HashSet<>();
        Object child = null;
        for (Cursor c = cursor; c != null; c = c.getParent()) {
            Object tree = c.getValue();
            // Only a class body sees the inherited names, not the class's own header or a constructor's arguments
            if (tree instanceof J.ClassDeclaration && ((J.ClassDeclaration) tree).getBody() == child) {
                JavaType.FullyQualified type = ((J.ClassDeclaration) tree).getType();
                if (type != null) {
                    addSupertypes(type.getSupertype(), supertypes);
                    type.getInterfaces().forEach(i -> addSupertypes(i, supertypes));
                }
            } else if (tree instanceof J.NewClass && ((J.NewClass) tree).getBody() == child && child != null) {
                addSupertypes(TypeUtils.asFullyQualified(((J.NewClass) tree).getType()), supertypes);
            }
            if (tree instanceof J) {
                child = tree;
            }
        }
        for (String supertype : supertypes) {
            if (owners.contains(supertype) && !fullyQualifiedNamesAreEqual(supertype + "$" + simpleName, fullyQualifiedName)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether another class hides a type of {@code java.lang} in this file. One of the same package does, and one that
     * an on-demand import brings in makes the name ambiguous. An import of the type itself outranks both, and is for
     * the caller to look for.
     */
    static boolean isJavaLangTypeHidden(Cursor cursor, String simpleName) {
        JavaSourceFile sourceFile = cursor.firstEnclosing(JavaSourceFile.class);
        JavaSourceSet sourceSet = sourceFile == null ? null : sourceFile.getMarkers().findFirst(JavaSourceSet.class).orElse(null);
        Set<String> owners = sourceSet == null ? null : DeclaringNames.of(sourceSet).get(simpleName);
        if (owners == null) {
            return false;
        }
        String packageName = sourceFile.getPackageDeclaration() == null ? "" : sourceFile.getPackageDeclaration().getPackageName();
        if (!"java.lang".equals(packageName) && owners.contains(packageName)) {
            return true;
        }
        for (J.Import import_ : sourceFile.getImports()) {
            if (!import_.isStatic() && "*".equals(import_.getQualid().getSimpleName())) {
                // `q.*` or `q.Outer$*`
                String imported = import_.getTypeName();
                imported = imported.substring(0, imported.length() - 2);
                if (!"java.lang".equals(imported) && owners.contains(imported)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * The types on a source set's classpath, each simple name with the types and packages that declare it. Reading them
     * takes a pass over the whole classpath, so that is done once per source set and not for every reference.
     */
    private static class DeclaringNames {
        private static final Map<JavaSourceSet, DeclaringNames> BY_SOURCE_SET = Collections.synchronizedMap(new WeakHashMap<>());

        // Source sets are equal by id, and keep that when a recipe changes their classpath
        private final WeakReference<List<JavaType.FullyQualified>> classpath;
        private final Map<String, Set<String>> ownersBySimpleName = new HashMap<>();

        private DeclaringNames(List<JavaType.FullyQualified> classpath) {
            this.classpath = new WeakReference<>(classpath);
            for (JavaType.FullyQualified type : classpath) {
                String name = type.getFullyQualifiedName();
                int simpleName = Math.max(name.lastIndexOf('.'), name.lastIndexOf('$')) + 1;
                ownersBySimpleName.computeIfAbsent(name.substring(simpleName), k -> new HashSet<>(2))
                        .add(name.substring(0, Math.max(simpleName - 1, 0)));
            }
        }

        static Map<String, Set<String>> of(JavaSourceSet sourceSet) {
            DeclaringNames names = BY_SOURCE_SET.get(sourceSet);
            if (names == null || names.classpath.get() != sourceSet.getClasspath()) {
                names = new DeclaringNames(sourceSet.getClasspath());
                BY_SOURCE_SET.put(sourceSet, names);
            }
            return names.ownersBySimpleName;
        }
    }

    private static void addSupertypes(JavaType.@Nullable FullyQualified type, Set<String> supertypes) {
        if (type != null && !"java.lang.Object".equals(type.getFullyQualifiedName()) &&
            supertypes.add(type.getFullyQualifiedName())) {
            addSupertypes(type.getSupertype(), supertypes);
            type.getInterfaces().forEach(i -> addSupertypes(i, supertypes));
        }
    }

    static boolean isTypeQualifierInExpression(Cursor cursor) {
        J qualifier = cursor.getValue();
        for (Cursor parent = cursor.getParentTreeCursor(); ; parent = parent.getParentTreeCursor()) {
            Object tree = parent.getValue();
            if (tree instanceof J.FieldAccess && ((J.FieldAccess) tree).getTarget() == qualifier) {
                J.FieldAccess access = (J.FieldAccess) tree;
                if ("class".equals(access.getSimpleName()) || "this".equals(access.getSimpleName()) || "super".equals(access.getSimpleName())) {
                    return false;
                }
                if (access.getName().getFieldType() != null) {
                    return true;
                }
                qualifier = access;
            } else if (tree instanceof J.MethodInvocation && ((J.MethodInvocation) tree).getSelect() == qualifier) {
                return true;
            } else if (tree instanceof J.MemberReference && ((J.MemberReference) tree).getContaining() == qualifier) {
                return !"new".equals(((J.MemberReference) tree).getReference().getSimpleName());
            } else {
                return false;
            }
        }
    }


}
