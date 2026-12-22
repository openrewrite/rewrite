/*
 * Copyright 2024 the original author or authors.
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
package org.openrewrite.maven.trait;

import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Tree;
import org.openrewrite.TreeVisitor;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.trait.SimpleTraitMatcher;
import org.openrewrite.trait.Trait;
import org.openrewrite.trait.VisitFunction2;
import org.openrewrite.xml.tree.Xml;

public abstract class MavenTraitMatcher<U extends Trait<?>> extends SimpleTraitMatcher<U> {

    protected @Nullable MavenResolutionResult getResolutionResult(Cursor cursor) {
        return find(cursor);
    }

    /**
     * The model of the pom a trait's tag is in. A trait is only made for a tag in a pom that has one.
     */
    static MavenResolutionResult resolutionResult(Cursor cursor) {
        MavenResolutionResult resolutionResult = find(cursor);
        if (resolutionResult == null) {
            throw new IllegalStateException("A Maven trait's pom has no MavenResolutionResult");
        }
        return resolutionResult;
    }

    /**
     * The model a Maven visitor left on the cursor, which has the edits made earlier in the run, or else the pom's
     * marker.
     */
    private static @Nullable MavenResolutionResult find(Cursor cursor) {
        MavenResolutionResult visited = cursor.getNearestMessage(MavenResolutionResult.class.getName());
        if (visited != null) {
            return visited;
        }
        Xml.Document document = cursor.firstEnclosing(Xml.Document.class);
        return document == null ? null : document.getMarkers().findFirst(MavenResolutionResult.class).orElse(null);
    }

    @Override
    public <P> TreeVisitor<? extends Tree, P> asVisitor(VisitFunction2<U, P> visitor) {
        return new TreeVisitor<Tree, P>() {
            @Override
            public Tree preVisit(Tree tree, P p) {
                if (tree instanceof Xml.Document && p instanceof ExecutionContext) {
                    MavenExecutionContextView.view((ExecutionContext) p).getResolutionResult((Xml.Document) tree)
                            .ifPresent(model -> getCursor().putMessage(MavenResolutionResult.class.getName(), model));
                }
                U u = test(getCursor());
                return u != null ? visitor.visit(u, p) : tree;
            }
        };
    }
}
