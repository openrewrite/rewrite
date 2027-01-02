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

import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.SourceFile;
import org.openrewrite.Tree;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.cleanup.RenameJavaDocParamNameVisitor;
import org.openrewrite.java.marker.Quoted;
import org.openrewrite.java.trait.Scope;
import org.openrewrite.java.tree.*;

import javax.lang.model.SourceVersion;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Renames a NamedVariable to the target name.
 * Prevents variables from being renamed to reserved java keywords.
 * Notes:
 * - The current version will rename variables even if a variable with `toName` is already declared in the same scope.
 */
public class RenameVariable<P> extends JavaIsoVisitor<P> {
    private final J.VariableDeclarations.NamedVariable variable;
    private final String toName;

    public RenameVariable(J.VariableDeclarations.NamedVariable variable, String toName) {
        this.variable = variable;
        this.toName = toName;
    }

    @Override
    public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, P p) {
        if (isAllowedName(toName) && variable.equals(this.variable)) {
            doAfterVisit(new RenameVariableVisitor(variable, toName));
            return variable;
        }
        return super.visitVariable(variable, p);
    }

    private static boolean isAllowedName(String name) {
        // `_` is a keyword since Java 9, but names an unnamed variable since Java 22
        return "_".equals(name) || !StringUtils.isBlank(name) && !SourceVersion.isKeyword(name);
    }

    @RequiredArgsConstructor
    private class RenameVariableVisitor extends JavaIsoVisitor<P> {
        private final J.VariableDeclarations.NamedVariable renameVariable;
        private final String newName;

        /**
         * The declaring identifier and every identifier the scope model resolves to it, by id.
         */
        private final Set<UUID> renamed = new HashSet<>();

        /**
         * Whether the variable is a field, whose name a Javadoc reference such as {@code {@link #name}} also spells.
         */
        private boolean field;

        /**
         * Whether the references were collected, which happens on the tree the visit starts from.
         */
        private boolean resolved;

        @Override
        public @Nullable J visit(@Nullable Tree tree, P p) {
            if (!resolved && tree instanceof J) {
                resolved = true;
                Scope.bindingOf(new Cursor(getCursor(), tree), renameVariable).ifPresent(binding -> {
                    field = binding.getKind() == Scope.Kind.MEMBER;
                    renamed.add(renameVariable.getName().getId());
                    binding.references().forEach(reference -> renamed.add(reference.<J>getValue().getId()));
                });
            }
            return super.visit(tree, p);
        }

        @Override
        public J.Identifier visitIdentifier(J.Identifier ident, P p) {
            if (getCursor().dropParentUntil(it -> it instanceof Javadoc.Parameter ||
                    it instanceof Comment ||
                    it instanceof J.ClassDeclaration ||
                    it instanceof J.MethodDeclaration ||
                    it instanceof J.VariableDeclarations ||
                    it instanceof SourceFile).getValue() instanceof Javadoc.Parameter) {
                return ident;
            }

            Cursor parent = getCursor().getParentTreeCursor();
            if (ident.getSimpleName().equals(renameVariable.getSimpleName())) {
                if (ident.getFieldType() != null && ident.getFieldType().getOwner() instanceof JavaType.FullyQualified &&
                        TypeUtils.isOfType(ident.getFieldType(), renameVariable.getVariableType())) {
                    parent.putMessage("renamed", true);
                    return ident.withFieldType(ident.getFieldType().withName(newName)).withSimpleName(newName);
                } else if (parent.getValue() instanceof J.FieldAccess &&
                        !ident.equals(((J.FieldAccess) parent.getValue()).getTarget())) {
                    if (fieldAccessTargetsVariable(parent.getValue())) {
                        if (ident.getFieldType() != null) {
                            ident = ident.withFieldType(ident.getFieldType().withName(newName));
                        }
                        parent.putMessage("renamed", true);
                        return ident.withSimpleName(newName);
                    }
                } else if (renamed.contains(ident.getId()) || field && isJavadocFieldReference(parent, ident)) {
                    if (parent.getValue() instanceof J.VariableDeclarations.NamedVariable) {
                        Tree variableDeclaration = parent.getParentTreeCursor().getValue();
                        J maybeParameter = getCursor().dropParentUntil(is -> is instanceof JavaSourceFile || is instanceof J.ClassDeclaration || is instanceof J.MethodDeclaration).getValue();
                        if (maybeParameter instanceof J.MethodDeclaration) {
                            J.MethodDeclaration methodDeclaration = (J.MethodDeclaration) maybeParameter;
                            if (methodDeclaration.getParameters().contains((Statement) variableDeclaration) &&
                                    methodDeclaration.getComments().stream().anyMatch(Javadoc.DocComment.class::isInstance) &&
                                    ((J.MethodDeclaration) maybeParameter).getMethodType() != null) {
                                doAfterVisit(new RenameJavaDocParamNameVisitor<>((J.MethodDeclaration) maybeParameter, renameVariable.getSimpleName(), newName));
                            }
                        }
                    }

                    if (ident.getFieldType() != null) {
                        ident = ident.withFieldType(ident.getFieldType().withName(newName));
                    }
                    parent.putMessage("renamed", true);
                    return ident.withSimpleName(newName);
                }
            }
            return super.visitIdentifier(ident, p);
        }

        @Override
        public J.FieldAccess visitFieldAccess(J.FieldAccess fieldAccess, P p) {
            if ("class".equals(fieldAccess.getName().getSimpleName()) &&
                    // a quoted name is a member called `class`, not a class literal
                    !fieldAccess.getName().getMarkers().findFirst(Quoted.class).isPresent() &&
                    fieldAccess.getType() instanceof JavaType.Parameterized &&
                    ((JavaType.Parameterized) fieldAccess.getType()).getType() instanceof JavaType.Class) {
                return fieldAccess; // Avoid renaming `Foo` in `Foo.class`
            }
            return super.visitFieldAccess(fieldAccess, p);
        }

        @Override
        public J.MemberReference visitMemberReference(J.MemberReference memberRef, P p) {
            J.MemberReference m = super.visitMemberReference(memberRef, p);
            if (m != memberRef && m.getVariableType() != null && m.getVariableType().getName().equals(renameVariable.getSimpleName())) {
                m = m.withVariableType(m.getVariableType().withName(newName));
            }
            return m;
        }

        /**
         * Whether the identifier in a Javadoc links to the field. Attribution tells where it resolved the link.
         * Where it did not, the link means the class its qualifier names, or without one a class it is written in.
         */
        private boolean isJavadocFieldReference(Cursor parent, J.Identifier ident) {
            JavaType.Variable field = renameVariable.getVariableType();
            JavaType.FullyQualified owner = field == null ? null : TypeUtils.asFullyQualified(field.getOwner());
            Object tree = parent.getValue();
            if (owner == null || getCursor().firstEnclosing(Javadoc.class) == null ||
                tree instanceof J.MethodInvocation && ((J.MethodInvocation) tree).getName() == ident) {
                return false;
            }
            if (tree instanceof J.MemberReference && ((J.MemberReference) tree).getReference() == ident) {
                J.MemberReference link = (J.MemberReference) tree;
                if (link.getVariableType() != null || link.getMethodType() != null) {
                    return link.getVariableType() != null && TypeUtils.isOfType(link.getVariableType(), field);
                }
                Expression qualifier = link.getContaining();
                if (!(qualifier instanceof J.Identifier && ((J.Identifier) qualifier).getSimpleName().isEmpty())) {
                    JavaType.FullyQualified named = TypeUtils.asFullyQualified(qualifier.getType());
                    return named != null && named.getFullyQualifiedName().equals(owner.getFullyQualifiedName());
                }
            }
            for (Cursor c = parent; c != null; c = c.getParent()) {
                if (c.getValue() instanceof J.ClassDeclaration) {
                    JavaType.FullyQualified enclosing = ((J.ClassDeclaration) c.getValue()).getType();
                    if (enclosing != null && enclosing.getFullyQualifiedName().equals(owner.getFullyQualifiedName())) {
                        return true;
                    }
                }
            }
            return false;
        }

        /**
         * FieldAccess targets the variable if its target type equals variable.Name.FieldType.Owner. A field declared as
         * a parameter of the primary constructor is owned by that constructor, and so by the class it constructs. What
         * is selected from a subclass can be a field the subclass inherits, whose own attribution names its class.
         */
        private boolean fieldAccessTargetsVariable(J.FieldAccess fieldAccess) {
            if (renameVariable.getName().getFieldType() != null &&
                    fieldAccess.getTarget().getType() != null) {
                JavaType targetType = resolveType(fieldAccess.getTarget().getType());
                JavaType.Variable variableNameFieldType = renameVariable.getName().getFieldType();
                JavaType owner = variableNameFieldType.getOwner();
                if (field && owner instanceof JavaType.Method) {
                    owner = ((JavaType.Method) owner).getDeclaringType();
                    JavaType.Variable selected = fieldAccess.getName().getFieldType();
                    if (selected != null && selected.getOwner() instanceof JavaType.FullyQualified) {
                        targetType = resolveType(selected.getOwner());
                    }
                }
                return TypeUtils.isOfType(resolveType(owner), targetType);
            }
            return false;
        }

        private @Nullable JavaType resolveType(@Nullable JavaType type) {
            return type instanceof JavaType.Parameterized ? ((JavaType.Parameterized) type).getType() : type;
        }

        @Override
        public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable namedVariable, P p) {
            J.VariableDeclarations.NamedVariable v = super.visitVariable(namedVariable, p);
            if (namedVariable.getSimpleName().equals(renameVariable.getSimpleName()) && v.getVariableType() != null &&
                Boolean.TRUE.equals(getCursor().pollMessage("renamed"))) {
                v = v.withVariableType(v.getVariableType().withName(newName));
            }
            return v;
        }
    }

}
