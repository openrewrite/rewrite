/*
 * Copyright 2026 the original author or authors.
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

import org.jspecify.annotations.Nullable;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.java.tree.TypedTree;
import org.openrewrite.java.tree.TypeUtils;

import java.util.Optional;

import static java.util.Collections.emptyList;

/**
 * What in a block can throw a checked exception that the methods of a pattern no longer declare: calls of those
 * methods, and everything else that still can, such as a `throw`, another call declaring the exception, a subtype or
 * a supertype of it, or the implicit `close()` of a try-with-resources resource; and, apart, the first source whose
 * type information is missing, which may or may not throw it.
 */
final class ExceptionSources {
    final boolean matchingCalls;
    final boolean others;

    /**
     * The code of the first source without complete type information, such as {@code `parse()`}.
     */
    final @Nullable String unresolved;

    private ExceptionSources(boolean matchingCalls, boolean others, @Nullable String unresolved) {
        this.matchingCalls = matchingCalls;
        this.others = others;
        this.unresolved = unresolved;
    }

    static ExceptionSources of(J.Block body, MethodMatcher matcher, JavaType.FullyQualified exceptionType) {
        return of(body, null, matcher, exceptionType);
    }

    /**
     * The sources of a `try` statement's own body and resources, without its catches and `finally`.
     */
    static ExceptionSources of(J.Try tryable, MethodMatcher matcher, JavaType.FullyQualified exceptionType) {
        return of(tryable.getBody(), tryable.getResources(), matcher, exceptionType);
    }

    private static ExceptionSources of(J.Block body, @Nullable Iterable<J.Try.Resource> resources, MethodMatcher matcher, JavaType.FullyQualified exceptionType) {
        boolean[] found = new boolean[2];
        String[] unresolved = new String[1];
        JavaIsoVisitor<Integer> visitor = new JavaIsoVisitor<Integer>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer p) {
                check(method.getMethodType(), matcher.matches(method), method);
                return super.visitMethodInvocation(method, p);
            }

            @Override
            public J.NewClass visitNewClass(J.NewClass newClass, Integer p) {
                check(newClass.getMethodType(), matcher.matches(newClass), newClass);
                if (newClass.getBody() == null) {
                    return super.visitNewClass(newClass, p);
                }
                // the methods of an anonymous class are not run here, its arguments and initializers are
                visit(newClass.getEnclosing(), p);
                for (Expression argument : newClass.getArguments()) {
                    visit(argument, p);
                }
                for (Statement statement : newClass.getBody().getStatements()) {
                    if (statement instanceof J.Block || statement instanceof J.VariableDeclarations) {
                        visit(statement, p);
                    }
                }
                return newClass;
            }

            @Override
            public J.Try visitTry(J.Try tryable, Integer p) {
                for (J.Try.Catch c : tryable.getCatches()) {
                    if (TypeUtils.isAssignableTo(c.getParameter().getType(), exceptionType)) {
                        // what the body and resources throw is caught here
                        for (J.Try.Catch other : tryable.getCatches()) {
                            visit(other, p);
                        }
                        visit(tryable.getFinally(), p);
                        return tryable;
                    }
                }
                return super.visitTry(tryable, p);
            }

            @Override
            public J.Throw visitThrow(J.Throw thrown, Integer p) {
                JavaType type = thrown.getException().getType();
                if (!TypeUtils.isWellFormedType(type)) {
                    unresolved(thrown);
                } else if (related(type, exceptionType)) {
                    found[1] = true;
                }
                return super.visitThrow(thrown, p);
            }

            @Override
            public J.Try.Resource visitTryResource(J.Try.Resource tryResource, Integer p) {
                TypedTree resource = tryResource.getVariableDeclarations();
                Optional<JavaType.Method> close = TypeUtils.findDeclaredMethod(TypeUtils.asFullyQualified(resource.getType()), "close", emptyList());
                if (!close.isPresent()) {
                    unresolved(tryResource);
                } else {
                    checkThrown(close.get(), tryResource);
                }
                return super.visitTryResource(tryResource, p);
            }

            @Override
            public J.Lambda visitLambda(J.Lambda lambda, Integer p) {
                return lambda;
            }

            @Override
            public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, Integer p) {
                return classDecl;
            }

            private void check(JavaType.@Nullable Method methodType, boolean matches, J source) {
                if (matches) {
                    // whatever its type still lists, as another recipe may already have removed the exception from it
                    found[0] = true;
                } else if (!TypeUtils.isWellFormedType(methodType)) {
                    unresolved(source);
                } else {
                    checkThrown(methodType, source);
                }
            }

            private void checkThrown(JavaType.Method methodType, J source) {
                for (JavaType thrown : methodType.getThrownExceptions()) {
                    if (!TypeUtils.isWellFormedType(thrown)) {
                        unresolved(source);
                    } else if (related(thrown, exceptionType)) {
                        found[1] = true;
                    }
                }
            }

            private void unresolved(J source) {
                if (unresolved[0] == null) {
                    unresolved[0] = describe(source);
                }
            }
        };
        visitor.visit(body, 0);
        if (resources != null) {
            for (J.Try.Resource resource : resources) {
                visitor.visit(resource, 0);
            }
        }
        return new ExceptionSources(found[0], found[1], unresolved[0]);
    }

    private static String describe(J source) {
        if (source instanceof J.MethodInvocation) {
            return "`" + ((J.MethodInvocation) source).getSimpleName() + "()`";
        } else if (source instanceof J.NewClass) {
            return "`new " + name(((J.NewClass) source).getClazz()) + "()`";
        } else if (source instanceof J.Throw) {
            Expression exception = ((J.Throw) source).getException();
            return exception instanceof J.Identifier ? "`throw " + ((J.Identifier) exception).getSimpleName() + "`" : "a `throw`";
        }
        return "the `close()` of `" + name(((J.Try.Resource) source).getVariableDeclarations()) + "`";
    }

    private static String name(@Nullable J tree) {
        if (tree instanceof J.Identifier) {
            return ((J.Identifier) tree).getSimpleName();
        } else if (tree instanceof J.FieldAccess) {
            return ((J.FieldAccess) tree).getSimpleName();
        } else if (tree instanceof J.ParameterizedType) {
            return name(((J.ParameterizedType) tree).getClazz());
        } else if (tree instanceof J.VariableDeclarations) {
            return ((J.VariableDeclarations) tree).getVariables().get(0).getSimpleName();
        }
        return "";
    }

    /**
     * Whether the exception or one of its subtypes or supertypes is the type.
     */
    private static boolean related(JavaType type, JavaType.FullyQualified exceptionType) {
        return TypeUtils.isAssignableTo(exceptionType, type) || TypeUtils.isAssignableTo(type, exceptionType);
    }
}
