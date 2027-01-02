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
package org.openrewrite.java;

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.java.search.DeclaresMethod;
import org.openrewrite.java.tree.J;
import org.openrewrite.trait.Comments;

import java.util.regex.Pattern;

/**
 * This recipe adds a comment to method declarations in a Java source file. The comment can be a single line or a multiline comment.
 * <p>
 * The {@link AddCommentToMethod#comment} must be supplied and is the comment to add.
 * <p>
 * The {@link AddCommentToMethod#methodPattern} is a pattern to match methods to add the comment to.
 * <p>
 * The {@link AddCommentToMethod#isMultiline} is an optional flag (defaulted to false) to indicate if the comment is a multiline comment.
 */
@Value
@EqualsAndHashCode(callSuper = false)
public class AddCommentToMethod extends Recipe {
    String displayName = "Add comment to method declarations";

    String description = "Add a comment to method declarations in a Java source file.";

    @Option(displayName = "Comment",
            description = "The comment to add.",
            example = "This is a comment.")
    String comment;

    @Option(displayName = "Method pattern",
            description = "A pattern to match methods to add the comment to. " + MethodMatcher.METHOD_PATTERN_DECLARATIONS_DESCRIPTION,
            example = "java.util.List add*(..)")
    String methodPattern;

    @Option(displayName = "Multiline",
            description = "Comments use by default single line // but they can use multiline /* */.",
            required = false)
    @Nullable
    Boolean isMultiline;

    private static final Pattern NEWLINE = Pattern.compile("\\R");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    @Override
    public Validated<Object> validate() {
        return super.validate().and(MethodMatcher.validate(methodPattern));
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        MethodMatcher methodMatcher = new MethodMatcher(methodPattern);
        return Preconditions.check(new DeclaresMethod<>(methodMatcher), new JavaIsoVisitor<ExecutionContext>() {
            @Override
            public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, ExecutionContext ctx) {
                J.MethodDeclaration m = super.visitMethodDeclaration(method, ctx);
                J.ClassDeclaration cd = getCursor().firstEnclosingOrThrow(J.ClassDeclaration.class);

                if (methodMatcher.matches(m, cd)) {
                    boolean createMultiline = Boolean.TRUE.equals(isMultiline);
                    Comments comments = Comments.of(new Cursor(getCursor().getParentOrThrow(), m));
                    // Only the line break and the indentation, not any blank lines before the method
                    String whitespace = m.getPrefix().getLastWhitespace();
                    int lineStart = whitespace.lastIndexOf('\n');
                    String newLine = lineStart == -1 ? null :
                            (whitespace.contains("\r\n") ? "\r\n" : "\n") + whitespace.substring(lineStart + 1);
                    if (!createMultiline) {
                        return comments.comment(NEWLINE.matcher(comment).replaceAll(" "), Comments.Placement.BEFORE, newLine);
                    }
                    String newCommentText = NEWLINE.matcher(comment).replaceAll(newLine == null ? "\n" : newLine).replace("*/", "* /");
                    // Formatting can have changed the indentation within a comment added before
                    String words = WHITESPACE.matcher(newCommentText).replaceAll(" ");
                    for (String existing : comments.getComments()) {
                        if (WHITESPACE.matcher(existing).replaceAll(" ").equals(words)) {
                            return m;
                        }
                    }
                    return comments.multilineComment(newCommentText, Comments.Placement.BEFORE, newLine);
                }
                return m;
            }
        });
    }
}
