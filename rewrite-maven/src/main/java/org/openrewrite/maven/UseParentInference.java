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
package org.openrewrite.maven;

import lombok.Getter;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.maven.trait.MavenParent;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.xml.tree.Xml;

import java.nio.file.Path;

public class UseParentInference extends Recipe {

    @Getter
    final String displayName = "Use Maven 4 parent inference";

    @Getter
    final String description = "Maven 4.1.0 supports automatic parent version inference when using a relative path. " +
        "This recipe simplifies parent declarations by using the shorthand `<parent/>` form " +
        "when the parent is in the default location (`..`), removing the explicit `<relativePath>`, " +
        "`<groupId>`, `<artifactId>`, and `<version>` elements. Maven automatically infers these " +
        "values from the parent POM.";

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return new MavenIsoVisitor<ExecutionContext>() {
            private final MavenParent.Matcher parents = new MavenParent.Matcher();

            @Override
            public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
                Xml.Tag t = super.visitTag(tag, ctx);
                return parents.get(getCursor())
                        .filter(this::isInDefaultLocation)
                        .map(parent -> {
                            maybeUpdateModel();
                            return Xml.Tag.build("<parent/>").withPrefix(t.getPrefix());
                        })
                        .orElse(t);
            }

            /**
             * Whether Maven finds this parent at {@code ../pom.xml}. A parent from a repository can't be inferred.
             */
            private boolean isInDefaultLocation(MavenParent parent) {
                String relativePath = parent.getRelativePath();
                if (!"..".equals(relativePath) && !"../".equals(relativePath) && !"../pom.xml".equals(relativePath)) {
                    return false;
                }
                MavenResolutionResult parentPom = getResolutionResult().getParent();
                Path sourcePath = getResolutionResult().getPom().getRequested().getSourcePath();
                return parentPom != null && sourcePath != null &&
                       sourcePath.resolveSibling("../pom.xml").normalize().equals(parentPom.getPom().getRequested().getSourcePath());
            }
        };
    }
}
