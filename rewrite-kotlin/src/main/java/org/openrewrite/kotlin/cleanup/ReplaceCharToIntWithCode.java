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

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Preconditions;
import org.openrewrite.Recipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.java.MethodMatcher;
import org.openrewrite.java.search.UsesMethod;
import org.openrewrite.java.tree.J;
import org.openrewrite.kotlin.KotlinTemplate;
import org.openrewrite.kotlin.KotlinVisitor;
import org.openrewrite.kotlin.marker.IsNullSafe;


@Value
@EqualsAndHashCode(callSuper = false)
public class ReplaceCharToIntWithCode extends Recipe {
    private static final MethodMatcher CHAR_TO_INT_METHOD_MATCHER = new MethodMatcher("kotlin.Char toInt()");

    String displayName = "Replace `Char#toInt()` with `Char#code`";

    String description = "Replace the usage of the deprecated `Char#toInt()` with `Char#code`. " +
               "Please ensure that your Kotlin version is 1.5 or later to support the `Char#code` property. " +
               "Note that the current implementation does not perform a Kotlin version check.";

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return Preconditions.check(new UsesMethod<>(CHAR_TO_INT_METHOD_MATCHER), new KotlinVisitor<ExecutionContext>() {
            @Override
            public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                J.MethodInvocation m = (J.MethodInvocation) super.visitMethodInvocation(method, ctx);
                if (CHAR_TO_INT_METHOD_MATCHER.matches(m) && m.getSelect() != null) {
                    // Receiver may be JVM primitive `char` (Kotlin's non-nullable Char
                    // collapses to a primitive in the type model) or boxed Character.
                    J code = KotlinTemplate.builder("#{any()}.code")
                            .build()
                            .apply(updateCursor(m), m.getCoordinates().replace(), m.getSelect());
                    return code.withPrefix(m.getPrefix())
                            // `c?.toInt()` becomes `c?.code`
                            .withMarkers(m.getMarkers().findFirst(IsNullSafe.class)
                                    .map(safe -> code.getMarkers().addIfAbsent(safe))
                                    .orElse(code.getMarkers()));
                }
                return m;
            }
        });
    }

}
