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
import lombok.RequiredArgsConstructor;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.search.DeclaresMethod;
import org.openrewrite.java.search.UsesMethod;
import org.openrewrite.java.trait.Scope;
import org.openrewrite.java.tree.*;
import org.openrewrite.marker.Markers;

import javax.lang.model.SourceVersion;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import static java.util.Collections.emptyList;
import static java.util.Objects.requireNonNull;

@Value
@EqualsAndHashCode(callSuper = false)
public class ChangeMethodName extends Recipe {

    private static final Predicate<String> IS_NOT_RESERVED = s -> !SourceVersion.isKeyword(s);
    private static final Predicate<String> IS_IDENTIFIER = SourceVersion::isIdentifier;
    private static final Predicate<String> LOOKS_LIKE_METHOD_PATTERN =
          s -> s != null && (s.indexOf('(') >= 0 || s.indexOf('.') >= 0 || s.indexOf(' ') >= 0);
    private static final Predicate<String> IS_VALID_METHOD_NAME = IS_NOT_RESERVED.and(IS_IDENTIFIER);

    @Option(displayName = "Method pattern",
            description = MethodMatcher.METHOD_PATTERN_INVOCATIONS_DESCRIPTION,
            example = "org.mockito.Matchers anyVararg()")
    String methodPattern;

    @Option(displayName = "New method name",
            description = "The method name that will replace the existing name.",
            example = "any")
    String newMethodName;

    @Option(displayName = "Match on overrides",
            description = "When enabled, find methods that are overrides of the method pattern.",
            required = false)
    @Nullable
    Boolean matchOverrides;

    @Option(displayName = "Ignore type definition",
            description = "When set to `true` the definition of the old type will be left untouched. " +
                          "This is useful when you're replacing usage of a class but don't want to rename it.",
            required = false)
    @Nullable
    Boolean ignoreDefinition;

    String displayName = "Change method name";

    @Override
    public String getInstanceNameSuffix() {
        return String.format("`%s` to `%s`", methodPattern, newMethodName);
    }

    String description = "Rename a method.";

    @Override
    public Validated<Object> validate() {
        return super.validate()
              .and(MethodMatcher.validate(methodPattern))
              .and(Validated.test("newMethodName",
                    "should not be a reserved keyword or literal.",
                    newMethodName,
                    IS_NOT_RESERVED))
              .and(Validated.test("newMethodName",
                    LOOKS_LIKE_METHOD_PATTERN.test(newMethodName) ?
                          "should be just the new name of the method, not a method pattern." :
                          "should be a valid method name.",
                    newMethodName,
                    IS_IDENTIFIER));
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        JavaIsoVisitor<ExecutionContext> condition = new JavaIsoVisitor<ExecutionContext>() {
            @Override
            public J visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (tree instanceof JavaSourceFile) {
                    JavaSourceFile cu = (JavaSourceFile) tree;
                    if (Boolean.TRUE.equals(ignoreDefinition)) {
                        J j = new DeclaresMethod<>(methodPattern, matchOverrides).visitNonNull(cu, ctx);
                        if (cu != j) {
                            return cu;
                        }
                    } else {
                        cu = (JavaSourceFile) new DeclaresMethod<>(methodPattern, matchOverrides).visitNonNull(cu, ctx);
                        if (cu != tree) {
                            return cu;
                        }
                    }
                    return new UsesMethod<>(methodPattern, matchOverrides).visitNonNull(cu, ctx);
                }
                return super.visit(tree, ctx);
            }
        };

        return Preconditions.check(condition, new JavaIsoVisitor<ExecutionContext>() {
            private final MethodMatcher methodMatcher = new MethodMatcher(methodPattern, matchOverrides);

            @Override
            public boolean isAcceptable(SourceFile sourceFile, ExecutionContext ctx) {
                if (IS_VALID_METHOD_NAME.test(newMethodName)) {
                    return super.isAcceptable(sourceFile, ctx);
                }
                return false;
            }

            @Override
            public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, ExecutionContext ctx) {
                J.MethodDeclaration m = super.visitMethodDeclaration(method, ctx);

                J.NewClass newClass = getCursor().firstEnclosing(J.NewClass.class);
                J.ClassDeclaration classDecl = getCursor().firstEnclosing(J.ClassDeclaration.class);
                boolean methodMatches = newClass != null && methodMatcher.matches(method, newClass) ||
                                        classDecl != null && methodMatcher.matches(method, classDecl);
                if (methodMatches && !declaresSiblingWithNewName(method)) {
                    JavaType.Method type = m.getMethodType();
                    if (type != null) {
                        type = type.withName(newMethodName);
                    }
                    m = m.withName(m.getName().withSimpleName(newMethodName).withType(type))
                            .withMethodType(type);
                }
                return m;
            }

            /**
             * A declaration should not be renamed when the enclosing type already declares a method
             * with the new name and the same parameter types, as that would produce a duplicate method.
             */
            private boolean declaresSiblingWithNewName(J.MethodDeclaration method) {
                J.Block body = getCursor().firstEnclosing(J.Block.class);
                if (body == null) {
                    return false;
                }
                for (Statement statement : body.getStatements()) {
                    if (statement != method && statement instanceof J.MethodDeclaration) {
                        J.MethodDeclaration sibling = (J.MethodDeclaration) statement;
                        if (sibling.getSimpleName().equals(newMethodName) && sameParameterTypes(method, sibling)) {
                            return true;
                        }
                    }
                }
                return false;
            }

            private boolean sameParameterTypes(J.MethodDeclaration m1, J.MethodDeclaration m2) {
                JavaType.Method t1 = m1.getMethodType();
                JavaType.Method t2 = m2.getMethodType();
                if (t1 == null || t2 == null) {
                    // Without type attribution, assume a clash when the arity matches
                    return m1.getParameters().size() == m2.getParameters().size();
                }
                return CalledMethod.sameTypes(t1.getParameterTypes(), t2.getParameterTypes());
            }

            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
                if (methodMatcher.matches(method) && !method.getSimpleName().equals(newMethodName)) {
                    JavaType.Method type = m.getMethodType();
                    if (type != null) {
                        if (subtypeOverloadMayTake(m, type)) {
                            m = castArguments(m, type);
                            if (m == null) {
                                return method;
                            }
                        } else if (overloadMayTake(m, type)) {
                            J.MethodInvocation cast = castArguments(m, type);
                            if (cast != null) {
                                m = cast;
                            }
                        }
                        type = renamed(m, type);
                    }
                    m = m.withName(m.getName().withSimpleName(newMethodName).withType(type))
                            .withMethodType(type);
                    return m.getSelect() == null ? qualifyIfHidden(m, method.getSimpleName()) : m;
                }
                return m;
            }

            /**
             * Whether the type of the receiver has an overload of the new name that could take the arguments of
             * {@code call}, where the type that declares the renamed method doesn't have it. javac picks it over the
             * renamed method when its parameters are more specific.
             */
            private boolean subtypeOverloadMayTake(J.MethodInvocation call, JavaType.Method type) {
                // Kotlin, Groovy and the other languages resolve a call by rules of their own
                if (getCursor().firstEnclosing(J.CompilationUnit.class) == null) {
                    return false;
                }
                JavaType.FullyQualified declaringType = type.getDeclaringType();
                int arguments = type.getParameterTypes().size();
                List<JavaType.Method> overloads = new ArrayList<>();
                if (call.getSelect() == null) {
                    Cursor body = getCursor().dropParentUntil(tree -> tree == Cursor.ROOT_VALUE ||
                            tree instanceof J.ClassDeclaration && isSubtype(((J.ClassDeclaration) tree).getType(), declaringType) ||
                            tree instanceof J.NewClass && ((J.NewClass) tree).getBody() != null &&
                            isSubtype(((J.NewClass) tree).getType(), declaringType));
                    if (body.getValue() instanceof J.ClassDeclaration) {
                        addOverloads(((J.ClassDeclaration) body.getValue()).getType(), arguments, overloads);
                    } else if (body.getValue() instanceof J.NewClass) {
                        // an anonymous class doesn't tell its type
                        J.NewClass anonymous = body.getValue();
                        addOverloads(anonymous.getType(), arguments, overloads);
                        for (Statement statement : requireNonNull(anonymous.getBody()).getStatements()) {
                            if (statement instanceof J.MethodDeclaration &&
                                ((J.MethodDeclaration) statement).getSimpleName().equals(newMethodName) &&
                                ((J.MethodDeclaration) statement).getMethodType() != null) {
                                overloads.add(((J.MethodDeclaration) statement).getMethodType());
                            }
                        }
                    }
                } else {
                    addOverloads(call.getSelect().getType(), arguments, overloads);
                }
                for (JavaType.Method overload : overloads) {
                    if (isOverloadOfSubtype(overload, type) && CalledMethod.mayTake(overload, call.getArguments())) {
                        return true;
                    }
                }
                return false;
            }

            /**
             * Whether the type that declares the renamed method has the new one and also another overload of it, which
             * could take the arguments of {@code call} and isn't less specific. javac then picks that overload, or finds
             * the call ambiguous.
             */
            private boolean overloadMayTake(J.MethodInvocation call, JavaType.Method type) {
                if (getCursor().firstEnclosing(J.CompilationUnit.class) == null) {
                    return false;
                }
                List<JavaType> parameterTypes = type.getParameterTypes();
                List<JavaType.Method> overloads = new ArrayList<>();
                addOverloads(type.getDeclaringType(), parameterTypes.size(), overloads);
                return overloads.removeIf(overload -> CalledMethod.sameTypes(overload.getParameterTypes(), parameterTypes)) &&
                       overloads.stream().anyMatch(overload -> !overload.hasFlags(Flag.Varargs) &&
                                                               !CalledMethod.isAsSpecific(type, overload) &&
                                                               CalledMethod.mayTake(overload, call.getArguments()));
            }

            private boolean isOverloadOfSubtype(JavaType.Method overload, JavaType.Method type) {
                JavaType.FullyQualified declaringType = type.getDeclaringType();
                return !TypeUtils.isOfClassType(overload.getDeclaringType(), declaringType.getFullyQualifiedName()) &&
                       isSubtype(overload.getDeclaringType(), declaringType) &&
                       !CalledMethod.sameTypes(overload.getParameterTypes(), type.getParameterTypes());
            }

            /**
             * Like {@link #subtypeOverloadMayTake}, where the types of the arguments aren't known and can't be cast.
             */
            private boolean subtypeOverloadMayBeMeant(J.MemberReference reference, JavaType.Method type) {
                if (getCursor().firstEnclosing(J.CompilationUnit.class) == null) {
                    return false;
                }
                List<JavaType.Method> overloads = new ArrayList<>();
                addOverloads(reference.getContaining().getType(), type.getParameterTypes().size(), overloads);
                return overloads.stream().anyMatch(overload -> isOverloadOfSubtype(overload, type));
            }

            private boolean isSubtype(@Nullable JavaType type, JavaType.FullyQualified supertype) {
                return type != null && TypeUtils.isAssignableTo(supertype.getFullyQualifiedName(), type);
            }

            private void addOverloads(@Nullable JavaType receiver, int arguments, List<JavaType.Method> overloads) {
                if (receiver instanceof JavaType.GenericTypeVariable) {
                    for (JavaType bound : ((JavaType.GenericTypeVariable) receiver).getBounds()) {
                        addOverloads(bound, arguments, overloads);
                    }
                } else if (receiver instanceof JavaType.Intersection) {
                    for (JavaType bound : ((JavaType.Intersection) receiver).getBounds()) {
                        addOverloads(bound, arguments, overloads);
                    }
                } else if (receiver instanceof JavaType.FullyQualified) {
                    overloads.addAll(CalledMethod.candidates((JavaType.FullyQualified) receiver, newMethodName,
                            arguments));
                }
            }

            /**
             * With each argument of exactly the type that the renamed method takes, no other overload is more
             * specific than that method.
             *
             * @return {@code null} where a parameter has a type that an argument can't be cast to without a change to
             * what javac infers.
             */
            private J.@Nullable MethodInvocation castArguments(J.MethodInvocation call, JavaType.Method type) {
                List<JavaType> parameterTypes = type.getParameterTypes();
                if (type.hasFlags(Flag.Varargs) || parameterTypes.size() != call.getArguments().size()) {
                    return null;
                }
                for (JavaType parameterType : parameterTypes) {
                    if (!(parameterType instanceof JavaType.Primitive) && !(parameterType instanceof JavaType.Class)) {
                        return null;
                    }
                }
                return call.withArguments(ListUtils.map(call.getArguments(), (i, argument) -> {
                    JavaType parameterType = parameterTypes.get(i);
                    Expression unwrapped = argument.unwrap();
                    if (!(unwrapped instanceof J.Lambda) && !(unwrapped instanceof J.MemberReference) &&
                        TypeUtils.isOfType(argument.getType(), parameterType)) {
                        return argument;
                    }
                    TypeTree typeTree = parameterType instanceof JavaType.Primitive ?
                            new J.Primitive(Tree.randomId(), Space.EMPTY, Markers.EMPTY, (JavaType.Primitive) parameterType) :
                            TypeTree.build(((JavaType.Class) parameterType).getFullyQualifiedName().replace('$', '.'));
                    if (parameterType instanceof JavaType.Class) {
                        typeTree = typeTree.withType(parameterType);
                        doAfterVisit(ShortenFullyQualifiedTypeReferences.modifyOnly(typeTree));
                    }
                    Expression operand = needsParentheses(argument, parameterType) ?
                            new J.Parentheses<>(Tree.randomId(), Space.EMPTY, Markers.EMPTY,
                                    JRightPadded.build(argument.withPrefix(Space.EMPTY))) : argument;
                    return new J.TypeCast(Tree.randomId(), argument.getPrefix(), Markers.EMPTY,
                            new J.ControlParentheses<>(Tree.randomId(), Space.EMPTY, Markers.EMPTY, JRightPadded.build(typeTree)),
                            operand.withPrefix(Space.SINGLE_SPACE));
                }));
            }

            private boolean needsParentheses(Expression operand, JavaType castTo) {
                if (operand instanceof J.Unary || operand instanceof J.Literal &&
                                                  String.valueOf(((J.Literal) operand).getValueSource()).startsWith("-")) {
                    // `(Number) -1` is a subtraction
                    return !(castTo instanceof JavaType.Primitive);
                }
                return operand instanceof J.Binary || operand instanceof J.Ternary || operand instanceof J.InstanceOf ||
                       operand instanceof J.Assignment || operand instanceof J.AssignmentOperation ||
                       operand instanceof J.SwitchExpression;
            }

            /**
             * An unqualified call reaches the methods of the innermost class that has one of its name. Where a class
             * nearer than the one of the renamed method has a method of the new name, the call needs a receiver.
             */
            private J.MethodInvocation qualifyIfHidden(J.MethodInvocation call, String oldName) {
                if (call.getMethodType() == null || getCursor().firstEnclosing(J.CompilationUnit.class) == null) {
                    return call;
                }
                Scope.Binding hiding = Scope.at(getCursor()).lookup(newMethodName, Scope.Namespace.METHOD).orElse(null);
                if (hiding == null || hiding.getKind() == Scope.Kind.IMPORTED) {
                    return call;
                }
                Scope.Binding renamed = Scope.at(getCursor()).lookup(oldName, Scope.Namespace.METHOD).orElse(null);
                boolean isStatic = call.getMethodType().hasFlags(Flag.Static);
                JavaType.FullyQualified declaringType = call.getMethodType().getDeclaringType();
                Object owner = null;
                if (renamed != null && renamed.getKind() != Scope.Kind.IMPORTED) {
                    owner = renamed.getScope().getCursor().getValue();
                    Cursor hidingClass = hiding.getScope().getCursor();
                    if (hidingClass.getValue() == owner || !hidingClass.isScopeInPath((J) owner)) {
                        return call;
                    }
                }
                Space prefix = call.getName().getPrefix();
                if (owner instanceof J.ClassDeclaration) {
                    J.ClassDeclaration ownerClass = (J.ClassDeclaration) owner;
                    Expression receiver = ownerClass.getName().withId(Tree.randomId()).withPrefix(Space.EMPTY);
                    if (!isStatic) {
                        receiver = new J.FieldAccess(Tree.randomId(), Space.EMPTY, Markers.EMPTY, receiver,
                                JLeftPadded.build(new J.Identifier(Tree.randomId(), Space.EMPTY, Markers.EMPTY,
                                        emptyList(), "this", ownerClass.getType(), null)), ownerClass.getType());
                    }
                    return call.withSelect(receiver.withPrefix(prefix))
                            .withName(call.getName().withPrefix(Space.EMPTY));
                }
                if (isStatic) {
                    String typeName = declaringType.getFullyQualifiedName().replace('$', '.');
                    Expression receiver = ((Expression) TypeTree.build(typeName)).withPrefix(prefix);
                    doAfterVisit(removeUnusedStaticImport(declaringType.getFullyQualifiedName()));
                    doAfterVisit(ShortenFullyQualifiedTypeReferences.modifyOnly(receiver));
                    return call.withSelect(receiver).withName(call.getName().withPrefix(Space.EMPTY));
                }
                // an anonymous class has no name to qualify `this` with
                return call;
            }

            /**
             * Removes the static import of the new name from {@code type} where only qualified uses are left.
             */
            private JavaIsoVisitor<ExecutionContext> removeUnusedStaticImport(String type) {
                return new JavaIsoVisitor<ExecutionContext>() {
                    private boolean used;

                    @Override
                    public J.CompilationUnit visitCompilationUnit(J.CompilationUnit cu, ExecutionContext ctx) {
                        String member = type.replace('$', '.') + "." + newMethodName;
                        if (cu.getImports().stream().noneMatch(i -> i.isStatic() &&
                                member.equals(i.getQualid().printTrimmed(getCursor())))) {
                            return cu;
                        }
                        super.visitCompilationUnit(cu, ctx);
                        return used ? cu : (J.CompilationUnit) new RemoveImport<ExecutionContext>(member, true)
                                .visitNonNull(cu, ctx);
                    }

                    @Override
                    public J.Import visitImport(J.Import _import, ExecutionContext ctx) {
                        return _import;
                    }

                    @Override
                    public J.FieldAccess visitFieldAccess(J.FieldAccess fieldAccess, ExecutionContext ctx) {
                        // the name after the dot is qualified
                        visit(fieldAccess.getTarget(), ctx);
                        return fieldAccess;
                    }

                    @Override
                    public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                        if (method.getSelect() == null && method.getSimpleName().equals(newMethodName)) {
                            used |= method.getMethodType() == null ||
                                    TypeUtils.isOfClassType(method.getMethodType().getDeclaringType(), type);
                        }
                        return super.visitMethodInvocation(method, ctx);
                    }

                    @Override
                    public J.Identifier visitIdentifier(J.Identifier identifier, ExecutionContext ctx) {
                        if (identifier.getSimpleName().equals(newMethodName)) {
                            JavaType.FullyQualified nested = TypeUtils.asFullyQualified(identifier.getType());
                            used |= TypeUtils.isOfClassType(identifier.getFieldType() != null ?
                                    identifier.getFieldType().getOwner() :
                                    nested == null ? null : nested.getOwningClass(), type);
                        }
                        return identifier;
                    }
                };
            }

            /**
             * The method named {@code newMethodName} that {@code call} calls, such as a {@code select()} that
             * returns another type than the {@code transform()} it replaces, or {@code type} with the new name where
             * that can't be told.
             */
            private JavaType.Method renamed(J.MethodInvocation call, JavaType.Method type) {
                JavaType.Method renamed = type.withName(newMethodName);
                JavaType.FullyQualified declaringType = type.getDeclaringType();
                JavaType.FullyQualified receiver = call.getSelect() != null ?
                        TypeUtils.asFullyQualified(call.getSelect().getType()) : thisType(declaringType);
                // Kotlin, Groovy and the other languages resolve a call by rules of their own
                if (receiver == null || getCursor().firstEnclosing(J.CompilationUnit.class) == null) {
                    return renamed;
                }
                JavaType.Method called;
                if (!TypeUtils.isAssignableTo(declaringType.getFullyQualifiedName(), receiver)) {
                    // an earlier recipe gave the receiver another type, as in `multi.select().byTakingFirstItems(2)`
                    called = CalledMethod.find(receiver, newMethodName, call.getArguments());
                } else {
                    // Where this recipe renames the old method's declaration too, the call calls that method, which
                    // its type's members don't hold. The declaration keeps its name only where its type declares the
                    // new name with the same parameters, so only then is a method of the new name there to call.
                    JavaType.Method original = declared(declaringType, type.getName(),
                            method -> TypeUtils.isOfTypeIgnoringGenerics(method, type));
                    if (original == null) {
                        return renamed;
                    }
                    JavaType.Method target = declared(declaringType, newMethodName,
                            method -> CalledMethod.sameTypes(method.getParameterTypes(), original.getParameterTypes()));
                    if (target == null) {
                        return renamed;
                    }
                    // the receiver's own type may override that method, or overload it for these arguments
                    List<JavaType.Method> candidates = CalledMethod.candidates(receiver, newMethodName,
                            call.getArguments());
                    called = candidates.size() == 1 ? candidates.get(0) :
                            CalledMethod.find(receiver, newMethodName, call.getArguments());
                    if (called != null && TypeUtils.isOfType(called, target) &&
                        TypeUtils.isOfType(original.getReturnType(), target.getReturnType()) &&
                        CalledMethod.sameTypes(original.getThrownExceptions(), target.getThrownExceptions())) {
                        // javac inferred the call's types from this signature, type variables of the method included
                        return target.withDeclaringType(declaringType)
                                .withReturnType(type.getReturnType())
                                .withParameterTypes(type.getParameterTypes())
                                .withThrownExceptions(type.getThrownExceptions());
                    }
                }
                if (called == null || CalledMethod.isErased(receiver, called, call.getArguments())) {
                    return renamed;
                }
                called = CalledMethod.calledOn(receiver, called);
                return called == null ? renamed : called;
            }

            /**
             * The type of {@code this} for the call at the cursor, which has no receiver and calls a method of
             * {@code declaringType}. It is the class around the call where that is a subtype. An anonymous class
             * doesn't tell its type and a static import has none, so there it is {@code declaringType} as a raw type.
             */
            private JavaType.FullyQualified thisType(JavaType.FullyQualified declaringType) {
                Object enclosing = getCursor().dropParentUntil(tree -> tree instanceof J.ClassDeclaration ||
                        tree instanceof J.NewClass && ((J.NewClass) tree).getBody() != null ||
                        tree == Cursor.ROOT_VALUE).getValue();
                if (enclosing instanceof J.ClassDeclaration) {
                    JavaType.FullyQualified type = ((J.ClassDeclaration) enclosing).getType();
                    if (type != null && TypeUtils.isAssignableTo(declaringType.getFullyQualifiedName(), type)) {
                        return type;
                    }
                }
                return declaringType instanceof JavaType.Parameterized ?
                        ((JavaType.Parameterized) declaringType).getType() : declaringType;
            }

            /**
             * The one method that {@code type} itself declares with the name {@code name} that passes {@code test}.
             */
            private JavaType.@Nullable Method declared(JavaType.FullyQualified type, String name,
                                                       Predicate<JavaType.Method> test) {
                JavaType.Method declared = null;
                for (JavaType.Method method : type.getMethods()) {
                    if (method.getName().equals(name) && test.test(method)) {
                        if (declared != null) {
                            return null;
                        }
                        declared = method;
                    }
                }
                return declared;
            }

            @Override
            public J.MemberReference visitMemberReference(J.MemberReference memberRef, ExecutionContext ctx) {
                J.MemberReference m = super.visitMemberReference(memberRef, ctx);
                if (methodMatcher.matches(m.getMethodType()) && !m.getReference().getSimpleName().equals(newMethodName)) {
                    JavaType.Method type = m.getMethodType();
                    if (type != null) {
                        if (subtypeOverloadMayBeMeant(m, type)) {
                            return m;
                        }
                        if (isTypedByItsOnlyMethod(m, type)) {
                            return m;
                        }
                        type = type.withName(newMethodName);
                    }
                    m = m.withReference(m.getReference().withSimpleName(newMethodName)).withMethodType(type);
                }
                return m;
            }

            /**
             * A method reference to a name with one method has the types of that method. javac uses them to choose
             * between the overloads that take the reference, and to infer the type variables of a generic method. Where
             * the new name has several methods it can do neither, and the code around the reference may not compile.
             */
            private boolean isTypedByItsOnlyMethod(J.MemberReference reference, JavaType.Method type) {
                JavaType.FullyQualified containing = TypeUtils.asFullyQualified(reference.getContaining().getType());
                if (containing == null || getCursor().firstEnclosing(J.CompilationUnit.class) == null ||
                    CalledMethod.named(containing, type.getName()).size() != 1 ||
                    CalledMethod.named(containing, newMethodName).size() < 2) {
                    return false;
                }
                Cursor argument = getCursor();
                Cursor parent = argument.getParentTreeCursor();
                while (parent.getValue() instanceof J.Parentheses || parent.getValue() instanceof J.Ternary) {
                    argument = parent;
                    parent = argument.getParentTreeCursor();
                }
                Object call = parent.getValue();
                List<Expression> arguments;
                JavaType.Method called;
                if (call instanceof J.MethodInvocation) {
                    arguments = ((J.MethodInvocation) call).getArguments();
                    called = ((J.MethodInvocation) call).getMethodType();
                } else if (call instanceof J.NewClass) {
                    arguments = ((J.NewClass) call).getArguments();
                    called = ((J.NewClass) call).getMethodType();
                } else {
                    return false;
                }
                int index = -1;
                for (int i = 0; i < arguments.size(); i++) {
                    if (arguments.get(i).isScope(argument.getValue())) {
                        index = i;
                    }
                }
                if (called == null || index < 0) {
                    return false;
                }
                List<JavaType.Method> functional = new ArrayList<>();
                for (JavaType.Method candidate : CalledMethod.candidates(called.getDeclaringType(), called.getName(), arguments)) {
                    List<JavaType> parameterTypes = candidate.getParameterTypes();
                    if (functionOf(parameterTypes.get(Math.min(index, parameterTypes.size() - 1))) != null) {
                        functional.add(candidate);
                    }
                }
                if (functional.size() != 1) {
                    return functional.size() > 1;
                }
                JavaType.Method declared = functional.get(0);
                Object user = parent.getParentTreeCursor().getValue();
                boolean hasTargetType = !(user instanceof J.MethodInvocation && ((J.MethodInvocation) user).getSelect() == call ||
                                          user instanceof J.FieldAccess || isVar(parent));
                return !hasTargetType && index < declared.getParameterTypes().size() &&
                       takesVariableOf(declared, declared.getParameterTypes().get(index));
            }

            private boolean isVar(Cursor initializer) {
                J.VariableDeclarations declarations = initializer.getParentTreeCursor().getValue() instanceof J.VariableDeclarations.NamedVariable ?
                        initializer.firstEnclosing(J.VariableDeclarations.class) : null;
                return declarations != null && declarations.getTypeExpression() instanceof J.Identifier &&
                       "var".equals(((J.Identifier) declarations.getTypeExpression()).getSimpleName());
            }

            /**
             * Whether the function that {@code parameter} stands for takes a type variable of {@code method} itself,
             * as in {@code <T> comparing(Function<T, ?>)}. javac then infers that variable from the reference.
             */
            private boolean takesVariableOf(JavaType.Method method, JavaType parameter) {
                JavaType.Method function = functionOf(parameter);
                if (function == null || !(parameter instanceof JavaType.Parameterized)) {
                    return false;
                }
                JavaType.Parameterized functionalInterface = (JavaType.Parameterized) parameter;
                List<JavaType> variables = functionalInterface.getType().getTypeParameters();
                for (int i = 0; i < variables.size() && i < functionalInterface.getTypeParameters().size(); i++) {
                    if (variables.get(i) instanceof JavaType.GenericTypeVariable) {
                        String name = ((JavaType.GenericTypeVariable) variables.get(i)).getName();
                        JavaType argument = functionalInterface.getTypeParameters().get(i);
                        if (function.getParameterTypes().stream().anyMatch(taken -> names(taken, name)) &&
                            method.getDeclaredFormalTypeNames().stream().anyMatch(own -> names(argument, own))) {
                            return true;
                        }
                    }
                }
                return false;
            }

            private boolean names(JavaType type, String variable) {
                if (type instanceof JavaType.GenericTypeVariable) {
                    JavaType.GenericTypeVariable generic = (JavaType.GenericTypeVariable) type;
                    return variable.equals(generic.getName()) || "?".equals(generic.getName()) &&
                            generic.getBounds().stream().anyMatch(bound -> names(bound, variable));
                }
                return type instanceof JavaType.Parameterized ?
                        ((JavaType.Parameterized) type).getTypeParameters().stream().anyMatch(t -> names(t, variable)) :
                        type instanceof JavaType.Array && names(((JavaType.Array) type).getElemType(), variable);
            }

            /**
             * The one abstract method of a functional interface.
             */
            private JavaType.@Nullable Method functionOf(JavaType type) {
                JavaType.FullyQualified functionalInterface = TypeUtils.asFullyQualified(type);
                if (functionalInterface == null || functionalInterface.getKind() != JavaType.FullyQualified.Kind.Interface) {
                    return null;
                }
                JavaType.Method function = null;
                for (JavaType.Method method : CalledMethod.named(functionalInterface, null)) {
                    // a default method has both flags
                    if (method.hasFlags(Flag.Abstract) && !method.hasFlags(Flag.Default) &&
                        !CalledMethod.isMethodOfObject(method)) {
                        if (function != null) {
                            return null;
                        }
                        function = method;
                    }
                }
                return function;
            }

            /**
             * The only time field access should be relevant to changing method names is static imports.
             * This exists to turn
             * import static com.abc.B.static1;
             * into
             * import static com.abc.B.static2;
             */
            @Override
            public J.FieldAccess visitFieldAccess(J.FieldAccess fieldAccess, ExecutionContext ctx) {
                J.FieldAccess f = super.visitFieldAccess(fieldAccess, ctx);
                if (getCursor().getParentTreeCursor().getValue() instanceof J.Import && f.getTarget() instanceof J.FieldAccess) {
                    JavaSourceFile cu = getCursor().firstEnclosingOrThrow(JavaSourceFile.class);
                    boolean matches = methodMatcher.isFullyQualifiedClassReference(f);
                    if (!matches && cu.getTypesInUse().getUsedMethods().stream()
                            .noneMatch(used -> used.getName().equals(f.getSimpleName()))) {
                        return f;
                    }
                    ImportedMember imported = new ImportedMember(f.getTarget().getType(), f.getSimpleName());
                    imported.visit(cu, ctx);
                    if (!imported.renamed && !matches) {
                        return f;
                    }
                    String className = f.getTarget().printTrimmed(getCursor());
                    if (imported.stillUsed) {
                        if (imported.renamed) {
                            maybeAddImport(className, newMethodName, false);
                        }
                        return f;
                    }
                    return TypeTree.build(className + "." + newMethodName)
                            .withPrefix(f.getPrefix());
                }
                return f;
            }

            /**
             * How a file uses what it imports as {@code name} from {@code type}. One static import covers all
             * overloads of a method, and a field and a nested type of the same name too.
             */
            @RequiredArgsConstructor
            class ImportedMember extends JavaIsoVisitor<ExecutionContext> {
                private final @Nullable JavaType type;
                private final String name;

                /** whether the file calls a method that this recipe renames */
                private boolean renamed;
                /** whether the file uses a member that keeps its name */
                private boolean stillUsed;

                @Override
                public J.Import visitImport(J.Import _import, ExecutionContext ctx) {
                    return _import;
                }

                @Override
                public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                    JavaType.Method called = method.getMethodType();
                    if (method.getSelect() == null && method.getSimpleName().equals(name) &&
                        called != null && isStatic(called.getFlags()) && isMember(called.getDeclaringType())) {
                        if (methodMatcher.matches(method)) {
                            renamed = true;
                        } else {
                            stillUsed = true;
                        }
                    }
                    return super.visitMethodInvocation(method, ctx);
                }

                @Override
                public J.Identifier visitIdentifier(J.Identifier identifier, ExecutionContext ctx) {
                    if (identifier.getSimpleName().equals(name)) {
                        Object parent = getCursor().getParentTreeCursor().getValue();
                        boolean qualified = parent instanceof J.FieldAccess && ((J.FieldAccess) parent).getName() == identifier;
                        JavaType.Variable field = identifier.getFieldType();
                        JavaType.FullyQualified nested = TypeUtils.asFullyQualified(identifier.getType());
                        if (!qualified && (field != null ?
                                isStatic(field.getFlags()) && isMember(field.getOwner()) :
                                nested != null && nested.getOwningClass() != null && isMember(nested.getOwningClass()))) {
                            stillUsed = true;
                        }
                    }
                    return super.visitIdentifier(identifier, ctx);
                }

                private boolean isStatic(Set<Flag> flags) {
                    // Kotlin also imports the members of an object, which aren't static
                    return flags.contains(Flag.Static) || getCursor().firstEnclosing(J.CompilationUnit.class) == null;
                }

                private boolean isMember(@Nullable JavaType owner) {
                    JavaType.FullyQualified declaring = TypeUtils.asFullyQualified(owner);
                    return declaring != null && TypeUtils.isAssignableTo(declaring.getFullyQualifiedName(), type);
                }
            }
        });
    }
}
