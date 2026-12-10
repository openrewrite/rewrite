/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://docs.moderne.io/licensing/moderne-source-available-license
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.csharp.rpc;

import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.csharp.CSharpVisitor;
import org.openrewrite.csharp.marker.CalledMethod;
import org.openrewrite.csharp.tree.Cs;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.marker.SearchResult;

import java.util.StringJoiner;

/**
 * Lists the methods that the {@link CalledMethod} markers of a compilation unit name, once they arrive from C#.
 */
public class CalledMethodProbe extends CSharpVisitor<ExecutionContext> {
    private final StringJoiner called = new StringJoiner(", ");

    @Override
    public @Nullable J preVisit(J tree, ExecutionContext ctx) {
        for (CalledMethod marker : tree.getMarkers().findAll(CalledMethod.class)) {
            JavaType.Method method = marker.getMethodType();
            if (method == null || method.getDeclaringType() == null) {
                throw new IllegalStateException("A called method arrived without its method type");
            }
            called.add(method.getDeclaringType().getFullyQualifiedName() + "." + method.getName() +
                       "(" + method.getParameterTypes().size() + ")");
        }
        return tree;
    }

    @Override
    public J visitCompilationUnit(Cs.CompilationUnit cu, ExecutionContext ctx) {
        cu = (Cs.CompilationUnit) super.visitCompilationUnit(cu, ctx);
        return SearchResult.found(cu, "Called: " + called);
    }
}
