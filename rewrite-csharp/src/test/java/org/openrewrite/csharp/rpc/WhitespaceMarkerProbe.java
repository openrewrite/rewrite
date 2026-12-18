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
import org.openrewrite.csharp.marker.ConstraintParentheses;
import org.openrewrite.csharp.marker.RecordClass;
import org.openrewrite.csharp.marker.SemicolonPrefix;
import org.openrewrite.csharp.marker.Struct;
import org.openrewrite.csharp.tree.Cs;
import org.openrewrite.java.marker.NullSafe;
import org.openrewrite.java.marker.TrailingComma;
import org.openrewrite.java.tree.J;
import org.openrewrite.marker.Marker;
import org.openrewrite.marker.SearchResult;

import static org.openrewrite.Tree.randomId;

/**
 * Gives each marker that holds whitespace a new id, so that it travels back to C# whole rather
 * than as unchanged, and reports how the compilation unit prints here.
 */
public class WhitespaceMarkerProbe extends CSharpVisitor<ExecutionContext> {

    @Override
    public <M extends Marker> M visitMarker(Marker marker, ExecutionContext ctx) {
        Marker m = super.visitMarker(marker, ctx);
        if (m instanceof TrailingComma) {
            m = ((TrailingComma) m).withId(randomId());
        } else if (m instanceof NullSafe) {
            m = ((NullSafe) m).withId(randomId());
        } else if (m instanceof Struct) {
            m = ((Struct) m).withId(randomId());
        } else if (m instanceof RecordClass) {
            m = ((RecordClass) m).withId(randomId());
        } else if (m instanceof SemicolonPrefix) {
            m = ((SemicolonPrefix) m).withId(randomId());
        } else if (m instanceof ConstraintParentheses) {
            m = ((ConstraintParentheses) m).withId(randomId());
        }
        //noinspection unchecked
        return (M) m;
    }

    @Override
    public J visitCompilationUnit(Cs.CompilationUnit cu, ExecutionContext ctx) {
        String printed = cu.printAll();
        return SearchResult.found(super.visitCompilationUnit(cu, ctx), printed);
    }
}
