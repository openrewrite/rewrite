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
package org.openrewrite.java.trait;

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.java.JavaVisitor;
import org.openrewrite.java.tree.*;
import org.openrewrite.trait.SimpleTraitMatcher;
import org.openrewrite.trait.Trait;
import org.openrewrite.trait.VisitFunction2;

import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Stream;

@Incubating(since = "8.30.0")
@Value
public class VariableAccess implements Trait<J.Identifier> {
    Cursor cursor;

    /**
     * Whether the access gives the variable a value: as the destination of an assignment, simple or compound, or as
     * the operand of {@code ++} or {@code --}.
     */
    public boolean isWriteAccess() {
        return isSimpleAssignmentTarget() || isModifiedInPlace();
    }

    /**
     * Whether the access takes the variable's value, which every access does except the destination of a simple
     * assignment. A compound assignment and {@code ++} or {@code --} read the variable as well as write it.
     */
    public boolean isReadAccess() {
        return !isSimpleAssignmentTarget();
    }

    private boolean isSimpleAssignmentTarget() {
        Object[] used = usedAs();
        return used[1] instanceof J.Assignment && ((J.Assignment) used[1]).getVariable() == used[0];
    }

    private boolean isModifiedInPlace() {
        Object[] used = usedAs();
        return used[1] instanceof J.AssignmentOperation && ((J.AssignmentOperation) used[1]).getVariable() == used[0] ||
               used[1] instanceof J.Unary && ((J.Unary) used[1]).getOperator().isModifying() &&
               ((J.Unary) used[1]).getExpression() == used[0];
    }

    /**
     * The expression that stands for the variable and the tree using it: outside the field access that names the
     * variable, as in {@code this.x}, and outside any parentheses.
     */
    private Object[] usedAs() {
        Object expression = cursor.getValue();
        Cursor parent = cursor.getParentTreeCursor();
        if (parent.getValue() instanceof J.FieldAccess && ((J.FieldAccess) parent.getValue()).getName() == expression) {
            expression = parent.getValue();
            parent = parent.getParentTreeCursor();
        }
        while (parent.getValue() instanceof J.Parentheses) {
            expression = parent.getValue();
            parent = parent.getParentTreeCursor();
        }
        return new Object[]{expression, parent.getValue()};
    }

    /**
     * The variable this access reads or writes, found by its position in the tree rather than by its type
     * attribution, so it tells apart two locals of one name, type and method declared in sibling blocks.
     * A field selected from an instance of a class that is not around the access has no binding here.
     * {@link J.Identifier#getFieldType()} identifies such a field. An identifier that declares a variable is no
     * access, and {@link Scope#bindingOf(Cursor, J)} gives its binding.
     */
    @Incubating(since = "8.113.0")
    public Optional<Scope.Binding> getBinding() {
        String name = getTree().getSimpleName();
        Object parent = cursor.getParentTreeCursor().getValue();
        if (!(parent instanceof J.FieldAccess && ((J.FieldAccess) parent).getName() == getTree())) {
            return Scope.at(cursor).lookup(name);
        }
        // A field selected with a dot belongs to a class around the access. Attribution tells which one, and where
        // it is missing the qualifier does. A field of a class that is not around the access is not bound here.
        Expression target = ((J.FieldAccess) parent).getTarget();
        JavaType.Variable attributed = getTree().getFieldType();
        String qualifier = target instanceof J.Identifier ? ((J.Identifier) target).getSimpleName() :
                target instanceof J.FieldAccess && "this".equals(((J.FieldAccess) target).getSimpleName()) &&
                ((J.FieldAccess) target).getTarget() instanceof J.Identifier ?
                        ((J.Identifier) ((J.FieldAccess) target).getTarget()).getSimpleName() : null;
        if (attributed == null && qualifier == null) {
            return Optional.empty();
        }
        boolean viaSuper = target instanceof J.Identifier && "super".equals(qualifier);
        boolean innermost = target instanceof J.Identifier && ("this".equals(qualifier) || viaSuper);
        for (Scope scope = Scope.at(cursor); scope != null; scope = scope.enclosing().orElse(null)) {
            J tree = scope.getTree();
            if (!(tree instanceof J.ClassDeclaration || tree instanceof J.NewClass) ||
                attributed == null && !innermost &&
                !(tree instanceof J.ClassDeclaration && ((J.ClassDeclaration) tree).getSimpleName().equals(qualifier))) {
                continue;
            }
            for (Scope.Binding binding : scope.getBindings()) {
                if (binding.getNamespace() == Scope.Namespace.VARIABLE && binding.getName().equals(name) &&
                    !binding.isLocal() &&
                    (attributed != null ? TypeUtils.isOfType(binding.getType(), attributed) :
                            !viaSuper || binding.getKind() == Scope.Kind.INHERITED)) {
                    return Optional.of(binding);
                }
            }
            if (attributed == null) {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    public static class Matcher extends SimpleTraitMatcher<VariableAccess> {
        private Predicate<JavaType> typeTest = t -> true;

        public Matcher isOfType(JavaType type) {
            this.typeTest = t -> TypeUtils.isOfType(t, type);
            return this;
        }

        public Matcher isOfClassType(String fullyQualifiedName) {
            this.typeTest = t -> TypeUtils.isOfClassType(t, fullyQualifiedName);
            return this;
        }

        @Override
        public <P> TreeVisitor<? extends Tree, P> asVisitor(VisitFunction2<VariableAccess, P> visitor) {
            return new JavaVisitor<P>() {
                @Override
                public J visitIdentifier(J.Identifier ident, P p) {
                    VariableAccess varAccess = test(getCursor());
                    return varAccess != null ?
                            (J) visitor.visit(varAccess, p) :
                            super.visitIdentifier(ident, p);
                }
            };
        }

        /**
         * Since variable access is a trait of a leaf LST element (J.Identifier),
         * there are no higher elements in the tree that could potentially match.
         */
        @Override
        public Stream<VariableAccess> higher(Cursor cursor) {
            return Stream.empty();
        }

        @Override
        protected @Nullable VariableAccess test(Cursor cursor) {
            if (!(cursor.getValue() instanceof J.Identifier)) {
                return null;
            }

            J.Identifier ident = cursor.getValue();
            String name = ident.getSimpleName();
            if ("this".equals(name) || "super".equals(name) ||
                checkNamePart(cursor, J.VariableDeclarations.NamedVariable.class,
                        J.VariableDeclarations.NamedVariable::getName) ||
                checkNamePart(cursor, J.InstanceOf.class, J.InstanceOf::getPattern)) {
                return null;
            }

            if (ident.getFieldType() != null) {
                return checkFilters(cursor);
            }

            // Without attribution, the identifier's position decides.
            return namespaceOf(cursor) == Scope.Namespace.VARIABLE ? checkFilters(cursor) : null;
        }

        private @Nullable VariableAccess checkFilters(Cursor cursor) {
            return typeTest.test(cursor.<J.Identifier>getValue().getType()) ?
                    new VariableAccess(cursor) :
                    null;
        }

        private <J2> boolean checkParent(Cursor cursor, Class<J2> parentType, Predicate<J2> test) {
            if (cursor.getValue() instanceof SourceFile) {
                return false;
            }
            Object parent = cursor.getParentTreeCursor().getValue();
            return parentType.isInstance(parent) && test.test(parentType.cast(parent));
        }

        private <J2 extends J> boolean checkNamePart(Cursor cursor, Class<J2> parentType, Function<J2, J> nameExtractor) {
            return checkParent(cursor, parentType, j -> nameExtractor.apply(j) == cursor.getValue());
        }
    }

    /**
     * The namespace the identifier at the cursor refers into, or null where it declares a name or names a member
     * selected with a dot, an enum constant in a case label, a label or a package. An ambiguous name such as
     * {@code A} in {@code A.b} reads a type only where attribution marks it one and no variable of its name is in
     * scope, as a variable obscures a type of its name (JLS 6.4.2).
     */
    static Scope.@Nullable Namespace namespaceOf(Cursor identifier) {
        J.Identifier ident = identifier.getValue();
        if ("this".equals(ident.getSimpleName()) || "super".equals(ident.getSimpleName()) || isInImportPackageOrJavadoc(identifier)) {
            return null;
        }
        Cursor parentCursor = identifier.getParentTreeCursor();
        Object parent = parentCursor.getValue();
        if (parent instanceof J.VariableDeclarations.NamedVariable && ((J.VariableDeclarations.NamedVariable) parent).getName() == ident ||
            parent instanceof J.MethodDeclaration && ((J.MethodDeclaration) parent).getName() == ident ||
            parent instanceof J.ClassDeclaration && ((J.ClassDeclaration) parent).getName() == ident ||
            parent instanceof J.TypeParameter && ((J.TypeParameter) parent).getName() == ident ||
            parent instanceof J.InstanceOf && ((J.InstanceOf) parent).getPattern() == ident ||
            parent instanceof J.EnumValue || parent instanceof J.Label || parent instanceof J.Break ||
            parent instanceof J.Continue ||
            parent instanceof J.FieldAccess && ((J.FieldAccess) parent).getName() == ident ||
            parent instanceof J.MemberReference && ((J.MemberReference) parent).getReference() == ident ||
            parent instanceof J.Assignment && ((J.Assignment) parent).getVariable() == ident && parentTree(parentCursor) instanceof J.Annotation ||
            parent instanceof J.Case && ("default".equals(ident.getSimpleName()) || isEnumCaseLabel((J.Case) parent, ident))) {
            return null;
        }
        if (parent instanceof J.MethodInvocation && ((J.MethodInvocation) parent).getName() == ident) {
            return ((J.MethodInvocation) parent).getSelect() == null ? Scope.Namespace.METHOD : null;
        }
        if (isTypePosition(parentCursor, parent, ident) || isTypeName(ident) && !isVariableInScope(identifier)) {
            return Scope.Namespace.TYPE;
        }
        return isPackage(parentCursor, ident) ? null : Scope.Namespace.VARIABLE;
    }

    /**
     * The walk stops at the first block, as none of the three can hold one.
     */
    private static boolean isInImportPackageOrJavadoc(Cursor identifier) {
        for (Cursor c = identifier.getParent(); c != null; c = c.getParent()) {
            Object tree = c.getValue();
            if (tree instanceof J.Import || tree instanceof J.Package || tree instanceof Javadoc) {
                return true;
            } else if (tree instanceof J.Block) {
                return false;
            }
        }
        return false;
    }

    /**
     * Whether the identifier starts the package of a qualified type name, as {@code java} does in
     * {@code java.util.List}. Attribution tells, as the names selected from it lead to a type of exactly that name.
     */
    private static boolean isPackage(Cursor parentCursor, J.Identifier ident) {
        if (ident.getFieldType() != null || ident.getType() != null && !(ident.getType() instanceof JavaType.Unknown)) {
            return false;
        }
        StringBuilder qualified = new StringBuilder(ident.getSimpleName());
        Object selected = ident;
        for (Cursor c = parentCursor; c.getValue() instanceof J.FieldAccess; c = c.getParentTreeCursor()) {
            J.FieldAccess select = c.getValue();
            if (select.getTarget() != selected) {
                return false;
            }
            qualified.append('.').append(select.getSimpleName());
            JavaType.FullyQualified type = TypeUtils.asFullyQualified(select.getType());
            if (type != null && !(type instanceof JavaType.Unknown)) {
                return type.getFullyQualifiedName().contentEquals(qualified);
            }
            selected = select;
        }
        return false;
    }

    private static boolean isTypePosition(Cursor parentCursor, Object parent, J.Identifier ident) {
        if (parent instanceof J.VariableDeclarations ||
            parent instanceof J.ClassDeclaration || parent instanceof J.TypeParameter ||
            parent instanceof J.ParameterizedType || parent instanceof J.ArrayType || parent instanceof J.Wildcard ||
            parent instanceof J.DeconstructionPattern ||
            parent instanceof J.AnnotatedType || parent instanceof J.IntersectionType || parent instanceof J.MultiCatch) {
            return true;
        } else if (parent instanceof J.MethodDeclaration) {
            return ((J.MethodDeclaration) parent).getDefaultValue() != ident;
        } else if (parent instanceof J.NewArray) {
            return ((J.NewArray) parent).getTypeExpression() == ident;
        } else if (parent instanceof J.NewClass) {
            return ((J.NewClass) parent).getClazz() == ident;
        } else if (parent instanceof J.InstanceOf) {
            return ((J.InstanceOf) parent).getClazz() == ident;
        } else if (parent instanceof J.Annotation) {
            return ((J.Annotation) parent).getAnnotationType() == ident;
        } else if (parent instanceof J.ControlParentheses) {
            return parentTree(parentCursor) instanceof J.TypeCast;
        }
        return false;
    }

    /**
     * Whether the identifier is a case label naming a constant of the enum switched on, which is looked up in that
     * enum rather than in scope (JLS 14.11.1).
     */
    private static boolean isEnumCaseLabel(J.Case case_, J.Identifier identifier) {
        return identifier.getFieldType() != null && identifier.getFieldType().hasFlags(Flag.Enum) &&
               case_.getCaseLabels().contains(identifier);
    }

    /**
     * Whether a variable of the identifier's name is visible where it stands. An identifier a recipe built may
     * carry a variable's type without its field type, and would otherwise pass for a type name.
     */
    private static boolean isVariableInScope(Cursor identifier) {
        return identifier.firstEnclosing(JavaSourceFile.class) != null &&
               Scope.at(identifier).lookup(identifier.<J.Identifier>getValue().getSimpleName()).isPresent();
    }

    private static boolean isTypeName(J.Identifier identifier) {
        return identifier.getFieldType() == null && identifier.getType() instanceof JavaType.FullyQualified &&
               !(identifier.getType() instanceof JavaType.Unknown);
    }

    private static @Nullable Object parentTree(Cursor cursor) {
        for (Cursor c = cursor.getParent(); c != null; c = c.getParent()) {
            if (c.getValue() instanceof Tree) {
                return c.getValue();
            }
        }
        return null;
    }
}
