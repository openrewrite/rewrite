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

import org.openrewrite.ExecutionContext;
import org.openrewrite.csharp.CSharpVisitor;
import org.openrewrite.csharp.tree.Cs;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.tree.J;
import org.openrewrite.marker.SearchResult;

import static org.openrewrite.Tree.randomId;

/**
 * Gives each statement in a block a new id, so that it travels back to C# whole rather than as
 * unchanged, and reports how the compilation unit prints here.
 */
public class NewStatementsProbe extends CSharpVisitor<ExecutionContext> {

    @Override
    public J visitBlock(J.Block block, ExecutionContext ctx) {
        J.Block b = (J.Block) super.visitBlock(block, ctx);
        return b.withStatements(ListUtils.map(b.getStatements(), s -> s.withId(randomId())));
    }

    @Override
    public J visitCompilationUnit(Cs.CompilationUnit cu, ExecutionContext ctx) {
        String printed = cu.printAll();
        return SearchResult.found(super.visitCompilationUnit(cu, ctx), printed);
    }
}
