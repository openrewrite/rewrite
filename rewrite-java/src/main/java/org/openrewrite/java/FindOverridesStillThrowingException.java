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

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.openrewrite.*;
import org.openrewrite.java.search.DeclaresMethod;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.NameTree;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.marker.Markup;

@Value
@EqualsAndHashCode(callSuper = false)
public class FindOverridesStillThrowingException extends Recipe {

    @Option(displayName = "Method pattern",
            description = "The methods that no longer declare the exception, as a method pattern; their overrides are matched too.",
            example = "org.springframework.beans.factory.InitializingBean afterPropertiesSet()")
    String methodPattern;

    @Option(displayName = "Exception type",
            description = "The fully qualified name of the checked exception the methods no longer declare.",
            example = "java.io.IOException")
    String exceptionType;

    String displayName = "Find overrides still throwing an exception the overridden method no longer declares";

    String description = "Marks the methods matching the pattern, overrides included, that declare the exception or a " +
            "subtype of it in their `throws` clause while their body can still throw it through something other than " +
            "calls of methods matching the pattern. Once the overridden method no longer declares the exception, such " +
            "an override cannot declare it either, so its body has to handle it. Meant to run before " +
            "`org.openrewrite.java.RemoveMethodThrows`, so the mark stays on the method once the exception is removed " +
            "from its `throws` clause.";

    @Override
    public Validated<Object> validate() {
        return super.validate().and(MethodMatcher.validate(methodPattern));
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        MethodMatcher matcher = new MethodMatcher(methodPattern, true);
        return Preconditions.check(new DeclaresMethod<>(matcher), new JavaIsoVisitor<ExecutionContext>() {
            @Override
            public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, ExecutionContext ctx) {
                J.MethodDeclaration m = super.visitMethodDeclaration(method, ctx);
                if (m.getThrows() == null || m.getBody() == null || !matches(m)) {
                    return m;
                }
                for (NameTree thrown : m.getThrows()) {
                    JavaType.FullyQualified type = TypeUtils.asFullyQualified(thrown.getType());
                    if (type == null || !TypeUtils.isAssignableTo(exceptionType, type)) {
                        continue;
                    }
                    String name = "`" + type.getClassName() + "`";
                    ExceptionSources sources = ExceptionSources.of(m.getBody(), matcher, type);
                    if (sources.others) {
                        return Markup.warn(m, new IllegalStateException("`" + methodPattern + "` no longer declares " +
                                name + ", but this body still throws it: handle it in the body."));
                    }
                    if (sources.unresolved != null) {
                        return Markup.warn(m, new IllegalStateException(sources.unresolved + " is missing type information: " +
                                "if it can throw " + name + ", handle it in the body."));
                    }
                }
                return m;
            }

            private boolean matches(J.MethodDeclaration m) {
                Object enclosing = getCursor().dropParentUntil(o -> o instanceof J.ClassDeclaration || o instanceof J.NewClass || o == Cursor.ROOT_VALUE).getValue();
                if (enclosing instanceof J.NewClass) {
                    return matcher.matches(m, (J.NewClass) enclosing);
                } else if (enclosing instanceof J.ClassDeclaration) {
                    return matcher.matches(m, (J.ClassDeclaration) enclosing);
                }
                return matcher.matches(m.getMethodType());
            }
        });
    }
}
