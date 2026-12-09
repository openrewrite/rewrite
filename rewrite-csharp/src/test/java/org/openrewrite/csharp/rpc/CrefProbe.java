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
import org.openrewrite.csharp.tree.Cs;
import org.openrewrite.csharp.tree.CsDocComment;
import org.openrewrite.java.tree.*;
import org.openrewrite.marker.SearchResult;

import java.util.List;
import java.util.StringJoiner;

/**
 * Lists the types and members that the {@code cref} references of a compilation unit's documentation comments
 * name, once they arrive from C#.
 */
public class CrefProbe extends CSharpVisitor<ExecutionContext> {
    private final StringJoiner found = new StringJoiner(", ");

    @Override
    public Space visitSpace(@Nullable Space space, Space.Location loc, ExecutionContext ctx) {
        if (space != null) {
            for (Comment comment : space.getComments()) {
                if (comment instanceof CsDocComment.DocComment) {
                    collect(((CsDocComment.DocComment) comment).getBody());
                }
            }
        }
        return super.visitSpace(space, loc, ctx);
    }

    private void collect(List<CsDocComment> nodes) {
        for (CsDocComment node : nodes) {
            if (node instanceof CsDocComment.XmlCrefAttribute) {
                found.add(describe(((CsDocComment.XmlCrefAttribute) node).getReference()));
            } else if (node instanceof CsDocComment.XmlElement) {
                collect(((CsDocComment.XmlElement) node).getAttributes());
                collect(((CsDocComment.XmlElement) node).getContent());
            } else if (node instanceof CsDocComment.XmlEmptyElement) {
                collect(((CsDocComment.XmlEmptyElement) node).getAttributes());
            }
        }
    }

    private static String describe(@Nullable J reference) {
        if (reference instanceof J.MethodInvocation) {
            return method(((J.MethodInvocation) reference).getMethodType());
        } else if (reference instanceof J.MemberReference) {
            return method(((J.MemberReference) reference).getMethodType());
        } else if (reference instanceof J.Identifier) {
            J.Identifier identifier = (J.Identifier) reference;
            return identifier.getFieldType() != null ?
                    identifier.getFieldType().getName() :
                    String.valueOf(TypeUtils.asFullyQualified(identifier.getType()) == null ? null :
                            TypeUtils.asFullyQualified(identifier.getType()).getFullyQualifiedName());
        }
        return String.valueOf(reference);
    }

    private static String method(JavaType.@Nullable Method method) {
        return method == null || method.getDeclaringType() == null ? "null" :
                method.getDeclaringType().getFullyQualifiedName() + "." + method.getName();
    }

    @Override
    public J visitCompilationUnit(Cs.CompilationUnit cu, ExecutionContext ctx) {
        cu = (Cs.CompilationUnit) super.visitCompilationUnit(cu, ctx);
        return SearchResult.found(cu, "Crefs: " + found);
    }
}
