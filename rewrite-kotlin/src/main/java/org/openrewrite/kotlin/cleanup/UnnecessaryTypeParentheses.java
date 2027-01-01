/*
 * Copyright 2023 the original author or authors.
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
import org.openrewrite.TreeVisitor;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JRightPadded;
import org.openrewrite.java.tree.NameTree;
import org.openrewrite.java.tree.Space;
import org.openrewrite.java.tree.TypeTree;
import org.openrewrite.kotlin.KotlinVisitor;
import org.openrewrite.kotlin.tree.K;

import java.time.Duration;

public class UnnecessaryTypeParentheses extends Recipe {
    @Getter
    final String displayName = "Remove unnecessary parentheses on Kotlin types";

    @Getter
    final String description = "In Kotlin, it's possible to add redundant nested parentheses in type definitions. This recipe is designed to remove those unnecessary parentheses.";

    @Getter
    final Duration estimatedEffortPerOccurrence = Duration.ofMinutes(3);

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return new KotlinVisitor<ExecutionContext>() {
            @Override
            public J visitParenthesizedTypeTree(J.ParenthesizedTypeTree parTree, ExecutionContext ctx) {
                J j = super.visitParenthesizedTypeTree(parTree, ctx);
                if (!(j instanceof J.ParenthesizedTypeTree)) {
                    return j;
                }

                Space prefix = j.getPrefix();
                TypeTree tt = (TypeTree) j;
                TypeTree innermost = tt;
                while (tt instanceof J.ParenthesizedTypeTree) {
                    innermost = tt;
                    tt = ((J.ParenthesizedTypeTree) tt).getParenthesizedType().getTree();
                }

                return (tt instanceof K.FunctionType && isNullableOrReceiver(parTree) ? innermost : tt).withPrefix(prefix);
            }

            /**
             * `((Int) -> Int)?` is a nullable function, and `(Int) -> Int?` a function that returns a nullable `Int`.
             * In the same way, a function type before a `.` needs its parentheses to be the receiver.
             */
            private boolean isNullableOrReceiver(J.ParenthesizedTypeTree parTree) {
                Object parent = getCursor().getParentTreeCursor().getValue();
                if (parent instanceof K.FunctionType) {
                    JRightPadded<NameTree> receiver = ((K.FunctionType) parent).getReceiver();
                    return receiver != null && receiver.getElement().getId().equals(parTree.getId());
                }
                if (parent instanceof K.Property) {
                    Expression receiver = ((K.Property) parent).getReceiver();
                    return receiver != null && receiver.getId().equals(parTree.getId());
                }
                return parent instanceof J.NullableType ||
                       // The parser keeps the receiver of a function as a parameter of this name
                       parent instanceof J.VariableDeclarations.NamedVariable &&
                       "<receiverType>".equals(((J.VariableDeclarations.NamedVariable) parent).getSimpleName());
            }
        };
    }
}
