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

import lombok.*;
import lombok.experimental.FieldDefaults;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.java.search.DeclaresMethod;
import org.openrewrite.java.search.UsesMethod;
import org.openrewrite.java.trait.Scope;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.Flag;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Javadoc;
import org.openrewrite.java.tree.TypeUtils;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

@ToString
@FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
@Getter
@RequiredArgsConstructor
@EqualsAndHashCode(callSuper = false)
public class UseStaticImport extends Recipe {

    /**
     * A method pattern that is used to find matching method invocations.
     * See {@link  MethodMatcher} for details on the expression's syntax.
     */
    @Option(displayName = "Method pattern",
            description = MethodMatcher.METHOD_PATTERN_INVOCATIONS_DESCRIPTION,
            example = "java.util.Collections emptyList()")
    String methodPattern;

    @Getter
    final String displayName = "Use static import";

    @Getter
    final String description = "Removes unnecessary receiver types from static method invocations. For example, `Collections.emptyList()` becomes `emptyList()`.";

    @Override
    public Validated<Object> validate() {
        return super.validate().and(MethodMatcher.validate(methodPattern));
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        TreeVisitor<?, ExecutionContext> preconditions = new UsesMethod<>(methodPattern);
        if (!methodPattern.contains(" *(")) {
            int indexSpace = Math.max(methodPattern.indexOf(' '), methodPattern.indexOf('#'));
            int indexBrace = methodPattern.indexOf('(', indexSpace);
            String methodNameMatcher = methodPattern.substring(indexSpace, indexBrace);
            preconditions = Preconditions.and(preconditions,
                    Preconditions.not(new DeclaresMethod<>("*..* " + methodNameMatcher + "(..)")));
        }
        return Preconditions.check(preconditions, new UseStaticImportVisitor());
    }

    private class UseStaticImportVisitor extends JavaIsoVisitor<ExecutionContext> {
        final MethodMatcher methodMatcher = new MethodMatcher(methodPattern);

        @Override
        public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
            J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
            if (methodMatcher.matches(m)) {
                if (m.getTypeParameters() != null && !m.getTypeParameters().isEmpty()) {
                    return m;
                }

                if (m.getMethodType() == null ||
                        !m.getMethodType().hasFlags(Flag.Static) ||
                        !isAccessibleToImport(m.getMethodType(), getCursor()) ||
                        hasConflictingImport(m.getMethodType().getDeclaringType().getFullyQualifiedName(), m.getSimpleName(), getCursor()) ||
                        hasConflictingMethod(m.getSimpleName(), getCursor()) ||
                        // Java allows no unqualified call of a method named `yield`
                        "yield".equals(m.getSimpleName()) ||
                        !isImportable(m.getMethodType().getDeclaringType(), getCursor()) ||
                        isTopLevelClassOfFile(m.getMethodType().getDeclaringType(), getCursor()) ||
                        hidesWildcardImport(m.getMethodType().getDeclaringType(), m.getSimpleName(), getCursor())) {
                    return m;
                }

                if (m.getSelect() != null && canDrop(m.getSelect()) &&
                        !isArgument(m.getSelect(), m.getMethodType().getDeclaringType(), getCursor())) {
                    JavaType.FullyQualified receiverType = m.getMethodType().getDeclaringType();
                    // One file can import a method of a name from one type only, so the first type to have it keeps it
                    Map<String, String> importedFrom = getCursor().dropParentUntil(JavaSourceFile.class::isInstance)
                            .computeMessageIfAbsent("importedFrom", key -> new HashMap<>());
                    if (!receiverType.getFullyQualifiedName().equals(
                            importedFrom.computeIfAbsent(m.getSimpleName(), key -> receiverType.getFullyQualifiedName()))) {
                        return m;
                    }
                    maybeRemoveImport(receiverType);
                    maybeAddImport(receiverType.getFullyQualifiedName(), m.getSimpleName(), false);
                    return m.withSelect(null).withName(m.getName().withPrefix(m.getSelect().getPrefix()));
                }
            }
            return m;
        }

        @Override
        protected JavadocVisitor<ExecutionContext> getJavadocVisitor() {
            return new JavadocVisitor<ExecutionContext>(this) {
                /**
                 * Do not visit the method referenced from the Javadoc.
                 * Otherwise, the Javadoc method reference would eventually be refactored to static import, which is not valid for Javadoc.
                 */
                @Override
                public Javadoc visitReference(Javadoc.Reference reference, ExecutionContext ctx) {
                    return reference;
                }
            };
        }
    }

    /**
     * Whether an import can name the type. It can't name a type of the unnamed package, nor a type that is not
     * public in another package, whose methods a public subclass may still offer.
     */
    static boolean isImportable(JavaType.FullyQualified type, Cursor cursor) {
        if (type.getPackageName().isEmpty()) {
            return false;
        }
        JavaSourceFile cu = cursor.firstEnclosing(JavaSourceFile.class);
        if (cu != null && cu.getPackageDeclaration() != null &&
            type.getPackageName().equals(cu.getPackageDeclaration().getPackageName())) {
            return true;
        }
        for (JavaType.FullyQualified t = type; t != null; t = t.getOwningClass()) {
            if (!t.hasFlags(Flag.Public)) {
                return false;
            }
        }
        return true;
    }

    /**
     * `AddImport` adds no import of a member of a class that the file itself declares.
     */
    private static boolean isTopLevelClassOfFile(JavaType.FullyQualified type, Cursor cursor) {
        JavaSourceFile cu = cursor.firstEnclosing(JavaSourceFile.class);
        return cu != null && cu.getClasses().stream()
                .anyMatch(c -> TypeUtils.isOfClassType(c.getType(), type.getFullyQualifiedName()));
    }

    /**
     * Whether an import reaches the method. It stands outside every class body, so it reaches no private member, not even
     * one of a class in its own file, and no protected member of another package.
     */
    private static boolean isAccessibleToImport(JavaType.Method method, Cursor cursor) {
        if (method.hasFlags(Flag.Private)) {
            return false;
        }
        for (JavaType.FullyQualified t = method.getDeclaringType(); t != null; t = t.getOwningClass()) {
            if (t.hasFlags(Flag.Private)) {
                return false;
            }
        }
        if (method.hasFlags(Flag.Public)) {
            return true;
        }
        JavaSourceFile cu = cursor.firstEnclosing(JavaSourceFile.class);
        return cu != null && cu.getPackageDeclaration() != null &&
               method.getDeclaringType().getPackageName().equals(cu.getPackageDeclaration().getPackageName());
    }

    private static boolean hasConflictingImport(String typeName, String methodName, Cursor cursor) {
        JavaSourceFile cu = cursor.firstEnclosing(JavaSourceFile.class);
        if (cu != null) {
            for (J.Import imp : cu.getImports()) {
                if (imp.isStatic() &&
                        methodName.equals(imp.getQualid().getSimpleName()) &&
                        !typeName.equals(imp.getTypeName())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Whether the receiver of a static call is only a name. Java evaluates any other expression there, such as a call,
     * and dropping it would drop what it does.
     */
    private static boolean canDrop(Expression receiver) {
        return receiver instanceof J.Identifier ||
               receiver instanceof J.FieldAccess && ((J.FieldAccess) receiver).getName().getFieldType() == null;
    }

    /**
     * Whether the receiver is an argument of the call. Groovy and Kotlin compile an extension method to a static method
     * that takes the receiver as its first argument. There, only a name of the declaring type is no argument.
     */
    private static boolean isArgument(Expression receiver, JavaType.FullyQualified declaringType, Cursor cursor) {
        if (cursor.firstEnclosing(JavaSourceFile.class) instanceof J.CompilationUnit) {
            return false;
        }
        JavaType.FullyQualified type = TypeUtils.asFullyQualified(receiver.getType());
        if (type == null || !TypeUtils.isAssignableTo(declaringType.getFullyQualifiedName(), type)) {
            return true;
        }
        String name = receiver instanceof J.FieldAccess ? ((J.FieldAccess) receiver).getSimpleName() : ((J.Identifier) receiver).getSimpleName();
        return !name.equals(type.getClassName().substring(type.getClassName().lastIndexOf('.') + 1));
    }

    /**
     * Whether the file uses another method, field or type of the name through a static wildcard import, which an import
     * of this method by its name would hide. Such an import brings in all static members of the name.
     */
    private static boolean hidesWildcardImport(JavaType.FullyQualified declaringType, String name, Cursor cursor) {
        String typeName = declaringType.getFullyQualifiedName();
        JavaSourceFile cu = cursor.firstEnclosing(JavaSourceFile.class);
        if (cu == null || cu.getImports().stream().noneMatch(imp -> imp.isStatic() &&
                "*".equals(imp.getQualid().getSimpleName()) && !typeName.equals(imp.getTypeName()))) {
            return false;
        }
        boolean importsField = hasStaticField(declaringType, name);
        return new JavaIsoVisitor<AtomicBoolean>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, AtomicBoolean found) {
                JavaType.Method type = method.getMethodType();
                if (method.getSelect() == null && name.equals(method.getSimpleName()) &&
                    type != null && type.hasFlags(Flag.Static) &&
                    !typeName.equals(type.getDeclaringType().getFullyQualifiedName()) &&
                    !hasConflictingMethod(name, getCursor())) {
                    found.set(true);
                }
                return found.get() ? method : super.visitMethodInvocation(method, found);
            }

            @Override
            public J.FieldAccess visitFieldAccess(J.FieldAccess fieldAccess, AtomicBoolean found) {
                // The name after the dot is qualified
                visit(fieldAccess.getTarget(), found);
                return fieldAccess;
            }

            @Override
            public J.Identifier visitIdentifier(J.Identifier identifier, AtomicBoolean found) {
                if (name.equals(identifier.getSimpleName())) {
                    JavaType.Variable field = identifier.getFieldType();
                    JavaType.FullyQualified owner;
                    Scope.Namespace namespace;
                    if (field != null) {
                        owner = importsField ? TypeUtils.asFullyQualified(field.getOwner()) : null;
                        namespace = Scope.Namespace.VARIABLE;
                    } else {
                        JavaType.FullyQualified type = TypeUtils.asFullyQualified(identifier.getType());
                        // A type doesn't list its nested types, so the import is taken to bring in one of the name
                        owner = type == null ? null : type.getOwningClass();
                        namespace = Scope.Namespace.TYPE;
                    }
                    if (owner != null && !typeName.equals(owner.getFullyQualifiedName()) &&
                        !isDeclaredInClass(name, namespace, getCursor())) {
                        found.set(true);
                    }
                }
                return identifier;
            }
        }.reduce(cu, new AtomicBoolean()).get();
    }

    private static boolean hasStaticField(JavaType.@Nullable FullyQualified type, String name) {
        return type != null &&
               (type.getMembers().stream().anyMatch(field -> name.equals(field.getName()) && field.hasFlags(Flag.Static)) ||
                hasStaticField(type.getSupertype(), name) ||
                type.getInterfaces().stream().anyMatch(i -> hasStaticField(i, name)));
    }

    /**
     * Whether an unqualified call of the name at the cursor would reach a method of an enclosing class, anonymous
     * ones included, declared or inherited.
     */
    private static boolean hasConflictingMethod(String methodName, Cursor cursor) {
        return isDeclaredInClass(methodName, Scope.Namespace.METHOD, cursor);
    }

    private static boolean isDeclaredInClass(String name, Scope.Namespace namespace, Cursor cursor) {
        return Scope.at(cursor).lookup(name, namespace)
                .filter(binding -> binding.getKind() != Scope.Kind.IMPORTED)
                .isPresent();
    }
}
