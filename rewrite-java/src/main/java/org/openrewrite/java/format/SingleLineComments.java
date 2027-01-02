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
package org.openrewrite.java.format;

import lombok.Getter;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.SourceFile;
import org.openrewrite.TreeVisitor;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.Comment;
import org.openrewrite.java.tree.Space;
import org.openrewrite.java.tree.TextComment;

import java.util.regex.Pattern;

public class SingleLineComments extends Recipe {

    /**
     * What Go's tools read as an instruction, such as {@code //go:build linux}, and only without a space before it.
     * This is the rule of {@code isDirective} in Go's {@code go/ast}.
     */
    private static final Pattern GO_DIRECTIVE = Pattern.compile("(line|extern|export) |[a-z0-9]+:[a-z0-9]");

    @Getter
    final String displayName = "Single line comments begin with a whitespace";

    @Getter
    final String description = "Write `// hi` instead of `//hi`.";

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return new JavaIsoVisitor<ExecutionContext>() {
            @Override
            public Space visitSpace(Space space, Space.Location loc, ExecutionContext ctx) {
                if (holdsCode(space)) {
                    return space;
                }
                return space.withComments(ListUtils.map(space.getComments(), c -> {
                    if (!c.isMultiline()) {
                        TextComment tc = (TextComment) c;
                        String commentText = tc.getText();
                        if (!commentText.isEmpty() && !commentText.startsWith(" ") && !isReadByTools(commentText)) {
                            return tc.withText(" " + commentText);
                        }
                    }
                    return c;
                }));
            }

            /**
             * Some comments mean something only without the space. {@code ///} starts a Markdown documentation
             * comment in Java and a directive in TypeScript, and {@code //> using} is a directive of Scala CLI.
             */
            private boolean isReadByTools(String commentText) {
                return commentText.startsWith("/") ||
                       commentText.startsWith("> using ") ||
                       GO_DIRECTIVE.matcher(commentText).lookingAt() && isGoSource();
            }

            private boolean isGoSource() {
                SourceFile sourceFile = getCursor().firstEnclosing(SourceFile.class);
                return sourceFile != null && sourceFile.getSourcePath().toString().endsWith(".go");
            }
        };
    }

    /**
     * A parser puts code that it has no tree element for into the whitespace, such as the annotation in
     * {@code new int @A("x") [2]}. A {@code //} there can be in a string.
     */
    private static boolean holdsCode(Space space) {
        if (holdsCode(space.getWhitespace())) {
            return true;
        }
        for (Comment comment : space.getComments()) {
            if (holdsCode(comment.getSuffix())) {
                return true;
            }
        }
        return false;
    }

    private static boolean holdsCode(String whitespace) {
        for (int i = 0; i < whitespace.length(); i++) {
            char c = whitespace.charAt(i);
            // some parsers leave a trailing comma or a line continuation here
            if (c != ',' && c != '\\' && !Character.isWhitespace(c)) {
                return true;
            }
        }
        return false;
    }
}
