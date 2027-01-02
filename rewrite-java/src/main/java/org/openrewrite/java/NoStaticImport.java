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

import lombok.*;
import lombok.experimental.FieldDefaults;
import org.openrewrite.*;
import org.openrewrite.java.search.UsesMethod;
import org.openrewrite.java.tree.*;
import org.openrewrite.marker.Markers;

import java.util.concurrent.atomic.AtomicBoolean;

import static java.util.Collections.emptyList;

@ToString
@FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
@Getter
@RequiredArgsConstructor
@EqualsAndHashCode(callSuper = false)
public class NoStaticImport extends Recipe {

    /**
     * A method pattern that is used to find matching method invocations.
     * See {@link  MethodMatcher} for details on the expression's syntax.
     */
    @Option(displayName = "Method pattern",
            description = MethodMatcher.METHOD_PATTERN_INVOCATIONS_DESCRIPTION,
            example = "java.util.Collections emptyList()")
    String methodPattern;

    @Getter
    final String displayName = "Remove static import";

    @Getter
    final String description = "Removes static imports and replaces them with qualified references. For example, `emptyList()` becomes `Collections.emptyList()`.";

    @Override
    public Validated<Object> validate() {
        return super.validate().and(MethodMatcher.validate(methodPattern));
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return Preconditions.check(new UsesMethod<>(methodPattern), new JavaIsoVisitor<ExecutionContext>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                MethodMatcher methodMatcher = new MethodMatcher(methodPattern);
                J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
                // An inherited instance method is called by its name alone too, and has no qualified form
                if (methodMatcher.matches(m) && m.getSelect() == null && m.getMethodType() != null &&
                    m.getMethodType().hasFlags(Flag.Static)) {
                    // Do not replace calls to super() in constructors
                    if ("super".equals(m.getName().getSimpleName())) {
                        return m;
                    }

                    J.ClassDeclaration enclosingClass = getCursor().firstEnclosing(J.ClassDeclaration.class);
                    // Do not replace when we can not determine the enclosing class, such as in build.gradle files
                    if (enclosingClass == null || enclosingClass.getType() == null) {
                        return m;
                    }

                    JavaType.FullyQualified receiverType = m.getMethodType().getDeclaringType();
                    // In other languages a method can be static only in the class file, such as a top-level function of Kotlin
                    JavaSourceFile cu = getCursor().firstEnclosingOrThrow(JavaSourceFile.class);
                    if (!(cu instanceof J.CompilationUnit) && !isImported(receiverType, method.getSimpleName(), cu)) {
                        return m;
                    }
                    // A public subclass can offer the methods of a type that this file can't name
                    if (!receiverType.getPackageName().isEmpty() && !UseStaticImport.isImportable(receiverType, getCursor())) {
                        return m;
                    }
                    RemoveImport<ExecutionContext> op = new RemoveImport<>(receiverType.getFullyQualifiedName() + "." + method.getSimpleName(), true);
                    if (!getAfterVisit().contains(op) && !importsUsedFieldOrType(receiverType, method.getSimpleName()) &&
                            !isCalledOutsideClass(method.getSimpleName())) {
                        doAfterVisit(op);
                    }

                    // Do not replace if method is in java.lang.Object
                    if ("java.lang.Object".equals(receiverType.getFullyQualifiedName()) ||
                            // Do not replace if receiverType is the same as surrounding class
                            enclosingClass.getType().equals(receiverType) ||
                            // Do not replace if method is in a wrapping outer class; not looking up more than one level
                            enclosingClass.getType().getOwningClass() != null && enclosingClass.getType().getOwningClass().equals(receiverType) ||
                            // Do not replace if class extends receiverType
                            enclosingClass.getType().getSupertype() != null && enclosingClass.getType().getSupertype().equals(receiverType)

                    ) {
                        return m;
                    }

                    // Change method invocation to use the name that the import of the type brings in
                    String className = receiverType.getClassName();
                    JavaSourceFile cu = getCursor().firstEnclosingOrThrow(JavaSourceFile.class);
                    if (receiverType.getOwningClass() != null && receiverType.getPackageName().equals(
                            cu.getPackageDeclaration() == null ? "" : cu.getPackageDeclaration().getPackageName())) {
                        // `AddImport` adds no import of a type in the file's own package, where the outer type needs none
                        return m.withSelect(nameWithOuterTypes(receiverType));
                    }
                    maybeAddImport(receiverType.getFullyQualifiedName());
                    if (receiverType.getOwningClass() != null) {
                        // Importing a nested type also shortens `Outer.Nested`, which can leave the import of `Outer` unused
                        maybeRemoveImport(receiverType.getOwningClass());
                    }
                    m = m.withSelect(new J.Identifier(Tree.randomId(),
                            Space.EMPTY,
                            Markers.EMPTY,
                            emptyList(),
                            className.substring(className.lastIndexOf('.') + 1),
                            // The name of a generic type before a static call has no type arguments
                            receiverType instanceof JavaType.Parameterized ?
                                    ((JavaType.Parameterized) receiverType).getType() : receiverType,
                            null));
                }
                return m;
            }

            private Expression nameWithOuterTypes(JavaType.FullyQualified type) {
                JavaType.FullyQualified raw = type instanceof JavaType.Parameterized ? ((JavaType.Parameterized) type).getType() : type;
                String className = raw.getClassName();
                JavaType.FullyQualified outer = raw.getOwningClass();
                J.Identifier name = new J.Identifier(Tree.randomId(), Space.EMPTY, Markers.EMPTY, emptyList(),
                        className.substring(className.lastIndexOf('.') + 1), raw, null);
                return outer == null ? name : new J.FieldAccess(Tree.randomId(), Space.EMPTY, Markers.EMPTY,
                        nameWithOuterTypes(outer), JLeftPadded.build(name), raw);
            }

            /**
             * A call outside a class, such as in a Groovy script, keeps its name and so still needs the import.
             */
            private boolean isCalledOutsideClass(String name) {
                return new JavaIsoVisitor<AtomicBoolean>() {
                    @Override
                    public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, AtomicBoolean found) {
                        return classDecl;
                    }

                    @Override
                    public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, AtomicBoolean found) {
                        if (method.getSelect() == null && name.equals(method.getSimpleName())) {
                            found.set(true);
                        }
                        return super.visitMethodInvocation(method, found);
                    }
                }.reduce(getCursor().firstEnclosingOrThrow(JavaSourceFile.class), new AtomicBoolean()).get();
            }

            private boolean isImported(JavaType.FullyQualified type, String name, JavaSourceFile cu) {
                return cu.getImports().stream().anyMatch(i ->
                        TypeUtils.fullyQualifiedNamesAreEqual(type.getFullyQualifiedName(), i.getTypeName()) &&
                        (name.equals(i.getQualid().getSimpleName()) || "*".equals(i.getQualid().getSimpleName())));
            }

            /**
             * A static import brings in every static member of the name, so a field or nested type of the method's name
             * still needs it.
             */
            private boolean importsUsedFieldOrType(JavaType.FullyQualified owner, String name) {
                return new JavaIsoVisitor<AtomicBoolean>() {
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
                            JavaType.FullyQualified type = TypeUtils.asFullyQualified(identifier.getType());
                            JavaType usedFrom = field != null ? field.getOwner() : type == null ? null : type.getOwningClass();
                            if (TypeUtils.isOfClassType(usedFrom, owner.getFullyQualifiedName())) {
                                found.set(true);
                            }
                        }
                        return identifier;
                    }
                }.reduce(getCursor().firstEnclosingOrThrow(JavaSourceFile.class), new AtomicBoolean()).get();
            }
        });
    }
}
