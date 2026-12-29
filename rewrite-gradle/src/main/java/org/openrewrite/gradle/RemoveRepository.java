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
package org.openrewrite.gradle;

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.gradle.internal.RemoveStatementsVisitor;
import org.openrewrite.java.tree.J;

@Value
@EqualsAndHashCode(callSuper = false)
public class RemoveRepository extends Recipe {
    String displayName = "Remove repository";

    String description = "Removes a repository from Gradle build scripts, along with the `repositories` block it leaves empty. " +
            "Named repositories include \"jcenter\", \"mavenCentral\", \"mavenLocal\", and \"google\".";

    @Option(displayName = "Repository",
            description = "The name of the repository to remove",
            example = "jcenter")
    String repository;

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return Preconditions.check(new IsBuildGradle<>(), new RemoveStatementsVisitor<ExecutionContext>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
                if (repository.equals(m.getSimpleName()) &&
                        isRepositoriesBlock(getCursor().getParentTreeCursor().firstEnclosing(J.MethodInvocation.class))) {
                    remove(m);
                } else if (!isEmptyRepositoriesBlock(method) && isEmptyRepositoriesBlock(m)) {
                    remove(m);
                }
                return m;
            }
        });
    }

    private static boolean isRepositoriesBlock(J.@Nullable MethodInvocation method) {
        return method != null && "repositories".equals(method.getSimpleName()) &&
                method.getArguments().size() == 1 &&
                method.getArguments().get(0) instanceof J.Lambda &&
                ((J.Lambda) method.getArguments().get(0)).getBody() instanceof J.Block;
    }

    private static boolean isEmptyRepositoriesBlock(J.MethodInvocation method) {
        if (!isRepositoriesBlock(method)) {
            return false;
        }
        J.Block body = (J.Block) ((J.Lambda) method.getArguments().get(0)).getBody();
        return body.getStatements().isEmpty() && body.getEnd().getComments().isEmpty();
    }
}
