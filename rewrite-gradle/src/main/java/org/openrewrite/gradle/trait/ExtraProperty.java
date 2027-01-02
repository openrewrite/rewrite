/*
 * Copyright 2025 the original author or authors.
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
package org.openrewrite.gradle.trait;

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.gradle.internal.ChangeStringLiteral;
import org.openrewrite.groovy.tree.G;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.kotlin.marker.By;
import org.openrewrite.kotlin.marker.IndexedAccess;
import org.openrewrite.trait.Trait;

import static java.util.Collections.singletonList;
import static java.util.Objects.requireNonNull;

/**
 * Represents an extra property in a Gradle build script where the value is a string literal.
 * <p>
 * This trait only matches properties where the value can be statically determined as a string literal.
 * Properties with variable references, expressions, or non-string values will not match and the trait
 * will not be created for them.
 * <p>
 * Handles multiple syntax forms:
 * <ul>
 *   <li>Variable declarations: {@code def propertyName = 'value'} or {@code val propertyName = "value"}</li>
 *   <li>ext block assignments: {@code ext { propertyName = 'value' }}</li>
 *   <li>ext field access: {@code ext.propertyName = 'value'}</li>
 *   <li>ext.set() method: {@code ext.set("propertyName", "value")}</li>
 *   <li>ext subscript access: {@code ext['propertyName'] = 'value'} or Kotlin {@code extra["propertyName"] = "value"}</li>
 *   <li>set() in ext block: {@code ext { set('propertyName', 'value') }}</li>
 *   <li>Kotlin delegated property: {@code val propertyName by extra("value")}</li>
 * </ul>
 */
@Value
public class ExtraProperty implements Trait<J> {
    Cursor cursor;
    String propertyName;
    String currentValue;
    PropertySyntax syntax;

    /**
     * The syntax form used to declare this property.
     */
    public enum PropertySyntax {
        /**
         * Variable declaration: {@code def foo = "bar"} or {@code val foo = "bar"}
         */
        VARIABLE_DECLARATION,
        /**
         * Assignment in ext block: {@code ext { foo = "bar" }}
         */
        EXT_BLOCK_ASSIGNMENT,
        /**
         * Field access assignment: {@code ext.foo = "bar"}
         */
        EXT_FIELD_ACCESS,
        /**
         * Method invocation: {@code ext.set("foo", "bar")}
         */
        EXT_SET_METHOD,
        /**
         * Subscript access: {@code ext['foo'] = "bar"}
         */
        EXT_SUBSCRIPT_ACCESS,
        /**
         * set() method inside ext block: {@code ext { set('foo', 'bar') }}
         */
        EXT_BLOCK_SET_METHOD,
        /**
         * Kotlin delegated property: {@code val foo by extra("bar")}
         */
        EXTRA_DELEGATE,
        /**
         * Entry of a map literal assigned to a property: {@code ext.versions = [foo: "bar"]}
         */
        MAP_ENTRY
    }

    public String getName() {
        return propertyName;
    }

    /**
     * Gets the string literal value of this property.
     * This method always returns a non-null string because the trait is only created
     * when a string literal value can be extracted from the source code.
     *
     * @return The property's string literal value
     */
    public String getValue() {
        return currentValue;
    }

    /**
     * Update the property value.
     *
     * @param newValue The new value to set
     * @return A new ExtraProperty with the updated value, or this if no change was made
     */
    public ExtraProperty withValue(String newValue) {
        if (newValue == null || newValue.equals(currentValue)) {
            return this;
        }

        J updatedTree = updateTreeWithValue(cursor.getValue(), newValue);
        if (updatedTree == cursor.getValue()) {
            return this;
        }

        return new ExtraProperty(new Cursor(cursor.getParent(), updatedTree), propertyName, newValue, syntax);
    }

    private J updateTreeWithValue(J tree, String newValue) {
        switch (syntax) {
            case VARIABLE_DECLARATION:
                J.VariableDeclarations.NamedVariable var = (J.VariableDeclarations.NamedVariable) tree;
                if (var.getInitializer() instanceof J.Literal) {
                    J.Literal literal = (J.Literal) var.getInitializer();
                    return var.withInitializer(ChangeStringLiteral.withStringValue(literal, newValue));
                }
                break;

            case EXT_BLOCK_ASSIGNMENT:
            case EXT_FIELD_ACCESS:
            case EXT_SUBSCRIPT_ACCESS:
                J.Assignment assignment = (J.Assignment) tree;
                if (assignment.getAssignment() instanceof J.Literal) {
                    J.Literal literal = (J.Literal) assignment.getAssignment();
                    return assignment.withAssignment(ChangeStringLiteral.withStringValue(literal, newValue));
                }
                break;

            case EXT_SET_METHOD:
            case EXT_BLOCK_SET_METHOD:
                J.MethodInvocation method = (J.MethodInvocation) tree;
                if (method.getArguments().size() == 2 && method.getArguments().get(1) instanceof J.Literal) {
                    J.Literal valueLiteral = (J.Literal) method.getArguments().get(1);
                    J.Literal newValueLiteral = ChangeStringLiteral.withStringValue(valueLiteral, newValue);
                    return method.withArguments(ListUtils.mapLast(method.getArguments(), arg -> newValueLiteral));
                }
                break;

            case EXTRA_DELEGATE:
                J.VariableDeclarations.NamedVariable delegated = (J.VariableDeclarations.NamedVariable) tree;
                if (delegated.getInitializer() instanceof J.MethodInvocation) {
                    J.MethodInvocation extra = (J.MethodInvocation) delegated.getInitializer();
                    if (extra.getArguments().get(0) instanceof J.Literal) {
                        J.Literal newValueLiteral = ChangeStringLiteral.withStringValue((J.Literal) extra.getArguments().get(0), newValue);
                        return delegated.withInitializer(extra.withArguments(singletonList(newValueLiteral)));
                    }
                }
                break;

            case MAP_ENTRY:
                if (tree instanceof G.MapEntry && ((G.MapEntry) tree).getValue() instanceof J.Literal) {
                    G.MapEntry entry = (G.MapEntry) tree;
                    return entry.withValue(ChangeStringLiteral.withStringValue((J.Literal) entry.getValue(), newValue));
                }
                break;
        }

        return tree;
    }

    public static class Matcher extends GradleTraitMatcher<ExtraProperty> {
        @Nullable
        private String propertyName;

        private boolean matchVariableDeclarations = true;

        private boolean qualifiedNames;

        /**
         * Match only properties with the specified name.
         */
        public Matcher propertyName(@Nullable String propertyName) {
            this.propertyName = propertyName;
            return this;
        }

        /**
         * Control whether to match variable declarations (def/val).
         * Default is true.
         */
        public Matcher matchVariableDeclarations(boolean matchVariableDeclarations) {
            this.matchVariableDeclarations = matchVariableDeclarations;
            return this;
        }

        /**
         * Name a field of a class declared in the build script after its classes ({@code Versions.foo}), and also
         * match the entries of a map literal assigned to a property, named after the map ({@code versions.foo}).
         * Default is false.
         */
        public Matcher qualifiedNames(boolean qualifiedNames) {
            this.qualifiedNames = qualifiedNames;
            return this;
        }

        /**
         * Tests if the cursor points to an extra property with a string literal value.
         * Returns null if:
         * <ul>
         *   <li>The node is not an extra property declaration</li>
         *   <li>The property value is not a string literal (e.g., variable reference, expression)</li>
         *   <li>The property name doesn't match the configured filter (if set)</li>
         * </ul>
         *
         * @param cursor The cursor to test
         * @return An ExtraProperty trait if matched, null otherwise
         */
        @Override
        protected @Nullable ExtraProperty test(Cursor cursor) {
            Object node = cursor.getValue();
            String name;
            Expression value;
            PropertySyntax syntax;
            if (node instanceof J.VariableDeclarations.NamedVariable) {
                J.VariableDeclarations.NamedVariable var = (J.VariableDeclarations.NamedVariable) node;
                name = var.getSimpleName();
                if (isDelegatedToExtra(cursor, var)) {
                    value = ((J.MethodInvocation) requireNonNull(var.getInitializer())).getArguments().get(0);
                    syntax = PropertySyntax.EXTRA_DELEGATE;
                } else if (matchVariableDeclarations) {
                    value = var.getInitializer();
                    syntax = PropertySyntax.VARIABLE_DECLARATION;
                    if (qualifiedNames && stringLiteral(value) != null) {
                        name = qualifiedVariableName(cursor, name);
                    }
                } else {
                    return null;
                }
            } else if (node instanceof J.Assignment) {
                J.Assignment assignment = (J.Assignment) node;
                syntax = assignmentSyntax(assignment.getVariable(), cursor);
                name = assignedName(assignment.getVariable());
                value = assignment.getAssignment();
            } else if (node instanceof J.MethodInvocation) {
                J.MethodInvocation method = (J.MethodInvocation) node;
                syntax = setSyntax(method, cursor);
                name = syntax == null ? null : stringLiteral(method.getArguments().get(0));
                value = syntax == null ? null : method.getArguments().get(1);
            } else if (node instanceof G.MapEntry && qualifiedNames && stringLiteral(((G.MapEntry) node).getValue()) != null) {
                syntax = PropertySyntax.MAP_ENTRY;
                name = mapEntryName(cursor);
                value = ((G.MapEntry) node).getValue();
            } else {
                return null;
            }
            String literal = stringLiteral(value);
            if (syntax == null || name == null || literal == null || (propertyName != null && !propertyName.equals(name))) {
                return null;
            }
            return new ExtraProperty(cursor, name, literal, syntax);
        }

        /**
         * The property assigned at the cursor through any {@code ext}/{@code extra} form, whatever the value's shape.
         */
        public static @Nullable String assignedProperty(Cursor cursor) {
            Object node = cursor.getValue();
            if (node instanceof J.Assignment) {
                J.Assignment assignment = (J.Assignment) node;
                return assignmentSyntax(assignment.getVariable(), cursor) == null ? null : assignedName(assignment.getVariable());
            }
            if (node instanceof J.MethodInvocation) {
                J.MethodInvocation method = (J.MethodInvocation) node;
                return setSyntax(method, cursor) == null ? null : stringLiteral(method.getArguments().get(0));
            }
            if (node instanceof J.VariableDeclarations) {
                // Kotlin's val foo by extra("bar"), as opposed to val foo: String by extra reading it
                J.VariableDeclarations declarations = (J.VariableDeclarations) node;
                return declarations.getMarkers().findFirst(By.class).isPresent() && declarations.getVariables().size() == 1 &&
                       isExtraDelegate(declarations.getVariables().get(0).getInitializer()) ?
                        declarations.getVariables().get(0).getSimpleName() : null;
            }
            return null;
        }

        /**
         * Whether the invocation configures extra properties in a closure or lambda: {@code ext { }}, or Kotlin's
         * {@code extra.apply { }} and {@code with(extra) { }}.
         */
        public static boolean isExtBlock(J.MethodInvocation method) {
            switch (method.getSimpleName()) {
                case "ext":
                    return true;
                case "apply":
                    return isExt(method.getSelect());
                case "with":
                    return method.getArguments().size() == 2 && isExt(method.getArguments().get(0));
                default:
                    return false;
            }
        }

        /**
         * The name of the property a dotted reference reads, as {@link #qualifiedNames(boolean)} names its
         * declaration: without a leading {@code project}, {@code rootProject} and {@code ext}, so
         * {@code rootProject.ext.versions.foo} becomes {@code versions.foo}. A reference that would become
         * {@code version}, such as {@code project.version}, is kept, as it reads the project's own version.
         */
        public static @Nullable String referenceName(@Nullable String reference) {
            if (reference == null) {
                return null;
            }
            String name = reference;
            while (name.startsWith("project.") || name.startsWith("rootProject.")) {
                name = name.substring(name.indexOf('.') + 1);
            }
            if (name.startsWith("ext.")) {
                name = name.substring("ext.".length());
            }
            return "version".equals(name) ? reference : name;
        }

        // A Kotlin companion object adds no name, as `Deps.foo` refers to its field
        private static String qualifiedVariableName(Cursor cursor, String name) {
            String qualified = name;
            for (Cursor c = cursor.getParent(); c != null; c = c.getParent()) {
                Object value = c.getValue();
                if (value instanceof J.MethodDeclaration) {
                    return name;
                }
                if (value instanceof J.ClassDeclaration &&
                    ((J.ClassDeclaration) value).getModifiers().stream().noneMatch(modifier -> "companion".equals(modifier.getKeyword()))) {
                    qualified = ((J.ClassDeclaration) value).getSimpleName() + "." + qualified;
                }
            }
            return qualified;
        }

        private static @Nullable String mapEntryName(Cursor cursor) {
            Cursor map = cursor.getParentTreeCursor();
            if (!(map.getValue() instanceof G.MapLiteral)) {
                return null;
            }
            Expression keyTree = ((G.MapEntry) cursor.getValue()).getKey();
            String key = keyTree instanceof J.Identifier ? ((J.Identifier) keyTree).getSimpleName() : stringLiteral(keyTree);
            String mapName = key == null ? null : mapName(map.getParentTreeCursor());
            return mapName == null ? null : mapName + "." + key;
        }

        private static @Nullable String mapName(Cursor owner) {
            Object ownerValue = owner.getValue();
            if (ownerValue instanceof G.MapEntry) {
                return mapEntryName(owner);
            }
            if (ownerValue instanceof J.VariableDeclarations.NamedVariable) {
                return qualifiedVariableName(owner, ((J.VariableDeclarations.NamedVariable) ownerValue).getSimpleName());
            }
            if (ownerValue instanceof J.AssignmentOperation &&
                ((J.AssignmentOperation) ownerValue).getOperator() == J.AssignmentOperation.Type.Addition) {
                // versions += [foo: "1.0"] adds to a map declared before
                Expression variable = ((J.AssignmentOperation) ownerValue).getVariable();
                return variable instanceof J.Identifier || variable instanceof J.FieldAccess && isExt(((J.FieldAccess) variable).getTarget()) ?
                        assignedName(variable) : null;
            }
            return assignedProperty(owner);
        }

        private static boolean isDelegatedToExtra(Cursor cursor, J.VariableDeclarations.NamedVariable variable) {
            J.VariableDeclarations declarations = cursor.firstEnclosing(J.VariableDeclarations.class);
            return declarations != null && declarations.getMarkers().findFirst(By.class).isPresent() &&
                   isExtraDelegate(variable.getInitializer());
        }

        private static boolean isExtraDelegate(@Nullable Expression initializer) {
            if (!(initializer instanceof J.MethodInvocation)) {
                return false;
            }
            J.MethodInvocation delegate = (J.MethodInvocation) initializer;
            return "extra".equals(delegate.getSimpleName()) && delegate.getArguments().size() == 1 &&
                   !(delegate.getArguments().get(0) instanceof J.Empty);
        }

        private static @Nullable PropertySyntax assignmentSyntax(Expression variable, Cursor cursor) {
            if (variable instanceof J.Identifier) {
                J.MethodInvocation enclosingMethod = cursor.firstEnclosing(J.MethodInvocation.class);
                return enclosingMethod != null && "ext".equals(enclosingMethod.getSimpleName()) ? PropertySyntax.EXT_BLOCK_ASSIGNMENT : null;
            }
            if (variable instanceof J.FieldAccess) {
                return isExt(((J.FieldAccess) variable).getTarget()) ? PropertySyntax.EXT_FIELD_ACCESS : null;
            }
            if (variable instanceof G.Binary) {
                G.Binary binary = (G.Binary) variable;
                return binary.getOperator() == G.Binary.Type.Access && isExt(binary.getLeft()) && stringLiteral(binary.getRight()) != null ?
                        PropertySyntax.EXT_SUBSCRIPT_ACCESS : null;
            }
            if (variable instanceof J.MethodInvocation) {
                // Kotlin extra["foo"] parses as an indexed <get> invocation
                J.MethodInvocation get = (J.MethodInvocation) variable;
                return get.getMarkers().findFirst(IndexedAccess.class).isPresent() && isExt(get.getSelect()) &&
                        get.getArguments().size() == 1 && stringLiteral(get.getArguments().get(0)) != null ?
                        PropertySyntax.EXT_SUBSCRIPT_ACCESS : null;
            }
            return null;
        }

        private static @Nullable String assignedName(Expression variable) {
            if (variable instanceof J.Identifier) {
                return ((J.Identifier) variable).getSimpleName();
            }
            if (variable instanceof J.FieldAccess) {
                return ((J.FieldAccess) variable).getSimpleName();
            }
            if (variable instanceof G.Binary) {
                return stringLiteral(((G.Binary) variable).getRight());
            }
            if (variable instanceof J.MethodInvocation) {
                return stringLiteral(((J.MethodInvocation) variable).getArguments().get(0));
            }
            return null;
        }

        private static @Nullable PropertySyntax setSyntax(J.MethodInvocation method, Cursor cursor) {
            if (!"set".equals(method.getSimpleName()) || method.getArguments().size() != 2) {
                return null;
            }
            if (isExt(method.getSelect())) {
                return PropertySyntax.EXT_SET_METHOD;
            }
            return cursor.getPathAsStream().anyMatch(v -> v instanceof J.MethodInvocation && isExtBlock((J.MethodInvocation) v)) ?
                    PropertySyntax.EXT_BLOCK_SET_METHOD : null;
        }

        private static boolean isExt(@Nullable Expression expression) {
            String name = expression instanceof J.Identifier ? ((J.Identifier) expression).getSimpleName() :
                    expression instanceof J.FieldAccess ? ((J.FieldAccess) expression).getSimpleName() : null;
            return "ext".equals(name) || "extra".equals(name);
        }

        private static @Nullable String stringLiteral(@Nullable Expression expression) {
            return expression instanceof J.Literal && ((J.Literal) expression).getValue() instanceof String ?
                    (String) ((J.Literal) expression).getValue() : null;
        }
    }
}
