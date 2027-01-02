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

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.TreeVisitor;
import org.openrewrite.java.trait.Scope;
import org.openrewrite.java.tree.*;
import org.openrewrite.marker.Markers;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static java.util.Collections.emptyList;
import static org.openrewrite.Tree.randomId;

@Value
@EqualsAndHashCode(callSuper = false)
public class ChangeFieldName<P> extends JavaIsoVisitor<P> {
    String classType;
    String hasName;
    String toName;

    @Override
    public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, P p) {
        J.VariableDeclarations.NamedVariable v = super.visitVariable(variable, p);
        J.ClassDeclaration enclosingClass = getCursor().firstEnclosing(J.ClassDeclaration.class);
        if (enclosingClass == null) {
            return v;
        }
        if (variable.isField(getCursor()) && matchesClass(enclosingClass.getType()) &&
                variable.getSimpleName().equals(hasName)) {
            if (v.getVariableType() != null) {
                v = v.withVariableType(v.getVariableType().withName(toName));
            }
        }
        if (variable.getPadding().getInitializer() != null) {
            v = v.getPadding().withInitializer(visitLeftPadded(variable.getPadding().getInitializer(),
                    JLeftPadded.Location.VARIABLE_INITIALIZER, p));
        }
        return v;
    }

    @Override
    public J.FieldAccess visitFieldAccess(J.FieldAccess fieldAccess, P p) {
        J.FieldAccess f = super.visitFieldAccess(fieldAccess, p);
        if (fieldAccess.getSimpleName().equals(hasName) && hasField(fieldAccess.getTarget().getType())) {
            f = f.getPadding().withName(f.getPadding().getName().withElement(f.getPadding().getName().getElement().withSimpleName(toName)));
        }
        return f;
    }

    @Override
    public J.Identifier visitIdentifier(J.Identifier ident, P p) {
        J.Identifier i = super.visitIdentifier(ident, p);

        if (i.getFieldType() != null) {
            JavaType.Variable varType = i.getFieldType();
            if (TypeUtils.isFieldDeclaredBy(varType, classType, hasName)) {
                J.Identifier renamed = i.withSimpleName(toName).withFieldType(varType.withName(toName));
                Expression qualifier = qualifierWhereShadowed(varType);
                if (qualifier != null) {
                    qualifyAfterVisit(renamed, qualifier);
                    if (varType.hasFlags(Flag.Static) && getCursor().firstEnclosing(JavaSourceFile.class) != null) {
                        // A static field read by its bare name may come from a class the file does not import
                        maybeAddImport(TypeUtils.asFullyQualified(varType.getOwner()));
                    }
                }
                return renamed;
            }
        }

        return i;
    }

    /**
     * What the field has to be selected from at the cursor once it has its new name, or {@code null} where the bare
     * name still reads it or nothing names the instance holding it. A local variable of the new name would otherwise
     * be read in its place, as would a field of that name in a class nested inside the field's own.
     */
    private @Nullable Expression qualifierWhereShadowed(JavaType.Variable field) {
        Object parent = getCursor().getParentTreeCursor().getValue();
        if (parent instanceof J.FieldAccess && ((J.FieldAccess) parent).getName() == getCursor().getValue() ||
            parent instanceof J.VariableDeclarations.NamedVariable &&
            ((J.VariableDeclarations.NamedVariable) parent).getName() == getCursor().getValue() ||
            !isCaptured(Scope.at(getCursor()))) {
            return null;
        }
        return qualifier(field, getCursor());
    }

    /**
     * What to select the field from at the cursor, or {@code null} where nothing names the instance holding it.
     */
    static @Nullable Expression qualifier(JavaType.Variable field, Cursor cursor) {
        JavaType.FullyQualified owner = TypeUtils.asFullyQualified(field.getOwner());
        if (owner == null) {
            return null;
        }
        if (field.hasFlags(Flag.Static)) {
            return new J.Identifier(randomId(), Space.EMPTY, Markers.EMPTY, emptyList(), owner.getClassName(), owner,
                    null);
        }
        // The field belongs to the nearest enclosing class that declares or inherits it
        boolean innermost = true;
        for (Cursor c = cursor; c != null; c = c.getParent()) {
            Object tree = c.getValue();
            JavaType.FullyQualified enclosing;
            if (tree instanceof J.ClassDeclaration) {
                enclosing = ((J.ClassDeclaration) tree).getType();
            } else if (tree instanceof J.NewClass && ((J.NewClass) tree).getBody() != null) {
                enclosing = TypeUtils.asFullyQualified(((J.NewClass) tree).getType());
            } else {
                continue;
            }
            if (enclosing != null && TypeUtils.isAssignableTo(owner, enclosing)) {
                J.Identifier this_ = new J.Identifier(randomId(), Space.EMPTY, Markers.EMPTY, emptyList(), "this",
                        enclosing, null);
                if (innermost) {
                    return this_;
                }
                if (!(tree instanceof J.ClassDeclaration)) {
                    // An anonymous class further out has no name to select `this` from
                    return null;
                }
                J.Identifier className = new J.Identifier(randomId(), Space.EMPTY, Markers.EMPTY, emptyList(),
                        ((J.ClassDeclaration) tree).getSimpleName(), enclosing, null);
                return new J.FieldAccess(randomId(), Space.EMPTY, Markers.EMPTY, className,
                        JLeftPadded.build(this_), enclosing);
            }
            innermost = false;
        }
        return null;
    }

    /**
     * Whether the new name, read from the scope's position, finds a local or a member of a class nested inside the
     * one the old name finds the field in.
     */
    private boolean isCaptured(Scope scope) {
        Scope.Binding capturing = scope.lookup(toName).orElse(null);
        if (capturing == null || capturing.isLocal()) {
            return capturing != null;
        }
        Scope.Binding current = scope.lookup(hasName).orElse(null);
        if (current == null) {
            return false;
        }
        J fieldScope = current.getScope().getTree();
        for (Cursor c = capturing.getScope().getCursor().getParent(); c != null; c = c.getParent()) {
            if (c.getValue() instanceof J && ((J) c.getValue()).getId().equals(fieldScope.getId())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Records the qualifier on the single queued visitor that qualifies every shadowed name in one pass.
     */
    private void qualifyAfterVisit(J.Identifier name, Expression qualifier) {
        Qualify<P> qualify = null;
        for (TreeVisitor<?, P> queued : getAfterVisit()) {
            if (queued instanceof Qualify) {
                //noinspection unchecked
                qualify = (Qualify<P>) queued;
                break;
            }
        }
        if (qualify == null) {
            qualify = new Qualify<>();
            doAfterVisit(qualify);
        }
        qualify.qualifiers.put(name.getId(), qualifier);
    }

    private static class Qualify<P> extends JavaVisitor<P> {
        private final Map<UUID, Expression> qualifiers = new HashMap<>();

        @Override
        public J visitIdentifier(J.Identifier identifier, P p) {
            Expression qualifier = qualifiers.get(identifier.getId());
            if (qualifier == null) {
                return identifier;
            }
            return new J.FieldAccess(randomId(), identifier.getPrefix(), Markers.EMPTY, qualifier,
                    JLeftPadded.build(identifier.withPrefix(Space.EMPTY)), identifier.getType());
        }
    }

    /**
     * Whether the field, as reached through the type, is declared by the class. The type is the class, or a subtype
     * inheriting the field from it, as the subtype named by a static import is.
     */
    private boolean hasField(@Nullable JavaType test) {
        JavaType.FullyQualified type = TypeUtils.asFullyQualified(test);
        return TypeUtils.findDeclaredField(type, hasName)
                .map(field -> matchesClass(field.getOwner()))
                .orElse(matchesClass(type));
    }

    private boolean matchesClass(@Nullable JavaType test) {
        JavaType.FullyQualified testClassType = TypeUtils.asFullyQualified(test);
        return testClassType != null && testClassType.getFullyQualifiedName().equals(classType);
    }
}
