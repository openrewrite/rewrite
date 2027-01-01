/*
 * Copyright 2021 the original author or authors.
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
import org.openrewrite.*;
import org.openrewrite.java.search.UsesMethod;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.Flag;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static java.util.Collections.reverse;
import static java.util.stream.Collectors.toList;

@Value
@EqualsAndHashCode(callSuper = false)
public class SimplifyMethodChain extends Recipe {
    @Option(displayName = "Method pattern chain",
            description = "A list of method patterns that are called in sequence",
            example = "['java.util.Map keySet()', 'java.util.Set contains(..)']")
    List<String> methodPatternChain;

    @Option(displayName = "New method name",
            description = "The method name that will replace the existing name. The new method name target is assumed to have the same arguments as the last method in the chain.",
            example = "containsKey")
    String newMethodName;

    @Option(displayName = "Match on overrides",
            description = "When enabled, find methods that are overrides of the method pattern.",
            required = false,
            example = "false")
    @Nullable
    Boolean matchOverrides;

    String displayName = "Simplify a call chain";

    String description = "Simplify `a.b().c()` to `a.d()`.";

    @Override
    public Validated<Object> validate() {
        return super.validate().and(Validated.test("methodPatternChain",
                "Requires more than one pattern",
                methodPatternChain, c -> c != null && c.size() > 1));
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        List<MethodMatcher> matchers = methodPatternChain.stream()
                .map(matcher -> new MethodMatcher(matcher, matchOverrides))
                .collect(toList());
        reverse(matchers);
        @SuppressWarnings("unchecked")
        TreeVisitor<?, ExecutionContext> allMethods = Preconditions.and(matchers.stream()
                .<TreeVisitor<?, ExecutionContext>>map(UsesMethod::new)
                .toArray(TreeVisitor[]::new));
        return Preconditions.check(allMethods, new JavaIsoVisitor<ExecutionContext>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                J.MethodInvocation m = super.visitMethodInvocation(method, ctx);

                Expression select = m;
                Expression next = m;
                for (MethodMatcher matcher : matchers) {
                    select = next;
                    if (!(select instanceof J.MethodInvocation) || !matcher.matches((J.MethodInvocation) select)) {
                        return m;
                    }
                    next = ((J.MethodInvocation) select).getSelect();
                }

                if (select instanceof J.MethodInvocation) {
                    assert m.getMethodType() != null;
                    JavaType.Method mt = m.getMethodType().withName(newMethodName);
                    // the new method is called on what the chain's first method is called on, and so is static
                    // where that one is
                    JavaType.Method first = ((J.MethodInvocation) select).getMethodType();
                    if (first != null) {
                        Set<Flag> flags = EnumSet.noneOf(Flag.class);
                        flags.addAll(mt.getFlags());
                        if (first.hasFlags(Flag.Static)) {
                            flags.add(Flag.Static);
                        } else {
                            flags.remove(Flag.Static);
                        }
                        mt = mt.withDeclaringType(first.getDeclaringType()).withFlags(flags);
                    }
                    return m.withSelect(((J.MethodInvocation) select).getSelect())
                            .withName(m.getName().withSimpleName(newMethodName).withType(mt))
                            .withMethodType(mt);
                }

                return m;
            }
        });
    }
}
