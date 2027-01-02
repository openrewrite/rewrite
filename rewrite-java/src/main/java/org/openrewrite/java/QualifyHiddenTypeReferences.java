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

import org.openrewrite.java.trait.Scope;
import org.openrewrite.java.tree.*;

import static org.openrewrite.java.ShortenFullyQualifiedTypeReferences.isTypeQualifierInExpression;
import static org.openrewrite.java.ShortenFullyQualifiedTypeReferences.isTypeReferenceSafeToShorten;

/**
 * Writes the full name of a type where its simple name means something else. That is so where a class around the
 * reference declares or inherits a type of that name, or where a variable of that name comes before the type.
 */
public class QualifyHiddenTypeReferences<P> extends JavaVisitor<P> {

    @Override
    public J visitPackage(J.Package pkg, P p) {
        return pkg;
    }

    @Override
    public J visitImport(J.Import import_, P p) {
        return import_;
    }

    @Override
    public Space visitSpace(Space space, Space.Location loc, P p) {
        return space;
    }

    @Override
    public J visitIdentifier(J.Identifier identifier, P p) {
        if (identifier.getFieldType() != null || !(identifier.getType() instanceof JavaType.FullyQualified) ||
            identifier.getType() instanceof JavaType.Unknown || isDeclaredName(identifier)) {
            return super.visitIdentifier(identifier, p);
        }
        JavaType.FullyQualified type = (JavaType.FullyQualified) identifier.getType();
        String name = type.getFullyQualifiedName();
        int simpleName = Math.max(name.lastIndexOf('.'), name.lastIndexOf('$')) + 1;
        // A name without a package has no longer form, and neither has a local class
        if (name.indexOf('.') < 0 || !name.startsWith(identifier.getSimpleName(), simpleName) ||
            name.length() != simpleName + identifier.getSimpleName().length() ||
            isImported(identifier.getSimpleName(), name) ||
            isTypeReferenceSafeToShorten(getCursor(), identifier.getSimpleName(), type)) {
            return super.visitIdentifier(identifier, p);
        }
        return FullyQualifyTypeReference.qualifiedName(type, identifier.getPrefix(), identifier.getAnnotations());
    }

    /**
     * Whether the name is that of an import of this type. Attribution leaves out the type of some imports, such as a
     * static import of a member type.
     */
    private boolean isImported(String simpleName, String fullyQualifiedName) {
        Scope.Binding binding = Scope.at(getCursor()).lookup(simpleName, Scope.Namespace.TYPE).orElse(null);
        return binding != null && binding.getTree() instanceof J.Import &&
               ((J.Import) binding.getTree()).getTypeName().equals(fullyQualifiedName) &&
               !(isTypeQualifierInExpression(getCursor()) && Scope.at(getCursor()).lookup(simpleName).isPresent());
    }

    private boolean isDeclaredName(J.Identifier identifier) {
        Object parent = getCursor().getParentTreeCursor().getValue();
        return parent instanceof J.ClassDeclaration && ((J.ClassDeclaration) parent).getName().isScope(identifier) ||
               parent instanceof J.MethodDeclaration && ((J.MethodDeclaration) parent).getName().isScope(identifier) ||
               parent instanceof J.FieldAccess && ((J.FieldAccess) parent).getName().isScope(identifier) ||
               parent instanceof J.MethodInvocation && ((J.MethodInvocation) parent).getName().isScope(identifier);
    }
}
