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
package org.openrewrite.java;

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.java.search.UsesMethod;
import org.openrewrite.java.trait.MethodAccess;
import org.openrewrite.java.tree.*;

@Value
@EqualsAndHashCode(callSuper = false)
public class ReplaceMethodInvocationWithConstant extends Recipe {

    @Option(displayName = "Method pattern",
            description = "A pattern to match method invocations to replace. " + MethodMatcher.METHOD_PATTERN_INVOCATIONS_DESCRIPTION,
            example = "java.lang.StringBuilder append(java.lang.String)")
    String methodPattern;

    @Option(displayName = "Replacement",
            description = "The constant to replace the method invocation with.",
            example = "null")
    String replacement;

    String displayName = "Replace method invocation with constant";

    String description = "Replace all method invocations matching the method pattern with the specified constant.";

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return Preconditions.check(
                new UsesMethod<>(methodPattern),
                new MethodAccess.Matcher(methodPattern)
                        .asVisitor(ma -> needsCall(ma.getCursor()) ? ma.getTree() :
                                JavaTemplate.apply(replacement, ma.getCursor(),
                                        ((Expression) ma.getCursor().getValue()).getCoordinates().replace())));
    }

    /**
     * A constant is no statement, and a method reference has no value to replace.
     */
    private static boolean needsCall(Cursor call) {
        if (call.getValue() instanceof J.MemberReference) {
            return true;
        }
        Cursor parentCursor = call.getParentTreeCursor();
        Object parent = parentCursor.getValue();
        if (parent instanceof J.Lambda) {
            return returnsVoid(TypeUtils.asFullyQualified(((J.Lambda) parent).getType()));
        }
        if (parent instanceof J.ForLoop.Control) {
            return ((J.ForLoop.Control) parent).getCondition() != call.getValue();
        }
        if (parent instanceof J.Case) {
            return ((J.Case) parent).getGuard() != call.getValue() &&
                   !(((J.Case) parent).getType() == J.Case.Type.Rule &&
                     parentCursor.getParentTreeCursor().getParentTreeCursor().getValue() instanceof J.SwitchExpression);
        }
        // The conditions of these are in parentheses, which are a tree of their own
        return parent instanceof JavaSourceFile || parent instanceof J.Block || parent instanceof J.Label ||
               parent instanceof J.If || parent instanceof J.If.Else || parent instanceof Loop;
    }

    private static boolean returnsVoid(JavaType.@Nullable FullyQualified functionalInterface) {
        if (functionalInterface == null) {
            return false;
        }
        for (JavaType.Method method : functionalInterface.getMethods()) {
            // A default method has both flags
            if (method.hasFlags(Flag.Abstract) && !method.hasFlags(Flag.Default)) {
                return method.getReturnType() == JavaType.Primitive.Void;
            }
        }
        return functionalInterface.getInterfaces().stream().anyMatch(ReplaceMethodInvocationWithConstant::returnsVoid);
    }
}
