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
package org.openrewrite.kotlin.cleanup;

import lombok.Getter;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.Tree;
import org.openrewrite.TreeVisitor;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.marker.OmitParentheses;
import org.openrewrite.java.marker.TrailingComma;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.JContainer;
import org.openrewrite.java.tree.JRightPadded;
import org.openrewrite.java.tree.Space;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.kotlin.KotlinVisitor;
import org.openrewrite.kotlin.tree.K;
import org.openrewrite.marker.Markers;

import java.time.Duration;
import java.util.List;

public class RemoveLambdaArgumentParentheses extends Recipe {

    @Getter
    final String displayName = "Remove method invocation parentheses around single lambda argument";

    @Getter
    final String description = "For example, convert `1.let({ it + 1 })` to `1.let { it + 1 }`.";

    @Getter
    final Duration estimatedEffortPerOccurrence = Duration.ofMinutes(1);

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return new KotlinVisitor<ExecutionContext>() {
            @Override
            public J visitDelegatedSuperType(K.DelegatedSuperType delegatedSuperType, ExecutionContext ctx) {
                // `class A : B by run { ... } { }` does not compile
                return delegatedSuperType;
            }

            @Override
            public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                if (method.getArguments().size() == 1 && method.getArguments().get(0) instanceof J.Lambda && isOnlyParameter(method)) {
                    J.MethodInvocation.Padding padding = method.getPadding();
                    JContainer<Expression> arguments = padding.getArguments();
                    Markers argumentsMarkers = arguments.getMarkers();
                    Space beforeLambda = method.getArguments().get(0).getPrefix();
                    if (!argumentsMarkers.findFirst(OmitParentheses.class).isPresent() &&
                        arguments.getBefore().getComments().isEmpty() && beforeLambda.getComments().isEmpty()) {
                        return padding.withArguments(arguments.getPadding().withElements(ListUtils.map(arguments.getPadding().getElements(), this::withoutParentheses))
                                .withMarkers(argumentsMarkers.add(new OmitParentheses(Tree.randomId())))
                                .withBefore(Space.SINGLE_SPACE));
                    }
                }
                return method;
            }

            private JRightPadded<Expression> withoutParentheses(JRightPadded<Expression> lambda) {
                return lambda
                        .withElement(lambda.getElement().withPrefix(Space.EMPTY))
                        .withAfter(lambda.getAfter().getComments().isEmpty() ? Space.EMPTY : lambda.getAfter())
                        .withMarkers(lambda.getMarkers().removeByType(TrailingComma.class));
            }

            /**
             * A lambda after the parentheses goes to the last parameter, which can't be a vararg.
             */
            private boolean isOnlyParameter(J.MethodInvocation method) {
                JavaType.Method type = method.getMethodType();
                // A call of what another call returns has no name, and its lambda would go to that other call
                if (type == null || "<empty>".equals(method.getSimpleName())) {
                    return false;
                }
                List<String> names = type.getParameterNames();
                int receivers = !names.isEmpty() && names.get(0).startsWith("$this$") ? 1 : 0;
                List<JavaType> parameters = type.getParameterTypes();
                return parameters.size() == receivers + 1 && TypeUtils.asArray(parameters.get(receivers)) == null &&
                       !TypeUtils.isOfClassType(parameters.get(receivers), "kotlin.Array");
            }
        };
    }

}
