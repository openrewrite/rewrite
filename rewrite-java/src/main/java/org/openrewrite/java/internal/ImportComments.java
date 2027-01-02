/*
 * Copyright 2026 the original author or authors.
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
package org.openrewrite.java.internal;

import lombok.Getter;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.tree.Comment;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JRightPadded;
import org.openrewrite.java.tree.Javadoc;
import org.openrewrite.java.tree.Space;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static java.util.Collections.emptyList;
import static org.openrewrite.internal.StringUtils.hasLineBreak;

/**
 * Keeps the import-section header in place and associates end-of-line comments with their import.
 * This state is shared through cursor messaging for one source-file visit, without changing tree markers.
 */
public final class ImportComments {
    public static final String CURSOR_MESSAGE_KEY = "org.openrewrite.java.internal.ImportComments";

    private final Space header;
    private final Map<UUID, Space> trailingComments = new HashMap<>();
    @Getter
    private final J.CompilationUnit prepared;

    public ImportComments(J.CompilationUnit cu) {
        header = Space.firstPrefix(cu.getImports());
        List<J.Import> imports = new ArrayList<>(cu.getImports());
        imports.set(0, imports.get(0).withPrefix(header.withComments(emptyList())));
        Space following = following(cu);
        for (int i = 0; i < imports.size(); i++) {
            Space next = i + 1 < imports.size() ? imports.get(i + 1).getPrefix() : following;
            int count = endOfLineCommentCount(next);
            if (count == 0) {
                continue;
            }
            String whitespace = next.getComments().get(count - 1).getSuffix();
            J.Import anImport = imports.get(i);
            Space trailing = Space.build(next.getWhitespace(), next.getComments().subList(0, count));
            trailingComments.put(anImport.getId(), trailing);
            Space remaining = Space.build(whitespace, next.getComments().subList(count, next.getComments().size()));
            if (i + 1 < imports.size()) {
                imports.set(i + 1, imports.get(i + 1).withPrefix(remaining));
            } else {
                following = remaining;
            }
        }
        prepared = withFollowing(cu.withImports(imports), following);
    }

    public J.CompilationUnit restore(J.CompilationUnit cu) {
        List<J.Import> imports = new ArrayList<>(cu.getImports());
        Space following = following(cu);
        for (int i = imports.size() - 1; i >= 0; i--) {
            Space trailing = trailingComments.get(imports.get(i).getId());
            if (trailing == null) {
                continue;
            }
            Space next = i + 1 < imports.size() ? imports.get(i + 1).getPrefix() : following;
            boolean endOfFile = i + 1 == imports.size() && cu.getClasses().isEmpty() && next.getComments().isEmpty();
            List<Comment> comments = ListUtils.mapLast(trailing.getComments(), comment -> {
                String suffix = next.getWhitespace();
                if (!comment.isMultiline() && suffix.indexOf('\n') < 0 && suffix.indexOf('\r') < 0 && !endOfFile) {
                    // only these two end a line comment, and hasLineBreak also accepts a form feed
                    suffix = (comment.getSuffix().startsWith("\r\n") ? "\r\n" : "\n") + suffix;
                }
                return comment.withSuffix(suffix);
            });
            Space prefix = trailing.withComments(ListUtils.concatAll(comments, next.getComments()));
            if (i + 1 < imports.size()) {
                imports.set(i + 1, imports.get(i + 1).withPrefix(prefix));
            } else {
                following = prefix;
            }
        }
        if (!imports.isEmpty()) {
            J.Import first = imports.get(0);
            imports.set(0, first.withPrefix(header.withComments(
                    ListUtils.concatAll(header.getComments(), first.getComments()))));
        } else if (!header.getComments().isEmpty()) {
            following = header.withComments(ListUtils.concatAll(header.getComments(), following.getComments()));
        }
        return withFollowing(cu.withImports(imports), following);
    }

    /** Move comments from imports being folded above the surviving wildcard. */
    public static J.Import foldComments(List<JRightPadded<J.Import>> imports, @Nullable ImportComments importComments) {
        J.Import first = imports.get(0).getElement();
        List<Comment> comments = first.getComments();
        for (int i = 1; i < imports.size(); i++) {
            JRightPadded<J.Import> padded = imports.get(i);
            J.Import anImport = padded.getElement();
            List<Comment> moved = ListUtils.concatAll(anImport.getComments(), padded.getAfter().getComments());
            Space trailing = importComments == null ? null : importComments.trailingComments.get(anImport.getId());
            if (trailing != null) {
                moved = ListUtils.concatAll(moved, trailing.getComments());
            }
            String newline = first.getPrefix().getWhitespace().contains("\r\n") ||
                    anImport.getPrefix().getWhitespace().contains("\r\n") ? "\r\n" : "\n";
            comments = ListUtils.concatAll(comments, ListUtils.map(moved,
                    comment -> hasLineBreak(comment.getSuffix()) ? comment : comment.withSuffix(newline)));
        }
        return first.withPrefix(first.getPrefix().withComments(comments));
    }

    /** Associate a wildcard's trailing comment with its last replacement import. */
    public static void unfoldComments(Cursor cursor, J.Import original, List<JRightPadded<J.Import>> unfolded) {
        ImportComments comments = cursor.getNearestMessage(CURSOR_MESSAGE_KEY);
        if (comments != null && !unfolded.isEmpty()) {
            Space trailing = comments.trailingComments.remove(original.getId());
            if (trailing != null) {
                comments.trailingComments.put(unfolded.get(unfolded.size() - 1).getElement().getId(), trailing);
            }
        }
    }

    /// Counts the leading comments of an import's prefix that still sit on the previous import's line,
    /// such as a `// NOPMD` trailing it. A Javadoc comment belongs to the class after it, and its `@deprecated`
    /// gets into the class file.
    public static int endOfLineCommentCount(Space prefix) {
        int count = 0;
        String whitespace = prefix.getWhitespace();
        while (count < prefix.getComments().size() && !hasLineBreak(whitespace) &&
               !(prefix.getComments().get(count) instanceof Javadoc)) {
            whitespace = prefix.getComments().get(count++).getSuffix();
        }
        return count;
    }

    public boolean hasTrailingComments(J.Import anImport) {
        return trailingComments.containsKey(anImport.getId());
    }

    private static Space following(J.CompilationUnit cu) {
        return cu.getClasses().isEmpty() ? cu.getEof() : cu.getClasses().get(0).getPrefix();
    }

    private static J.CompilationUnit withFollowing(J.CompilationUnit cu, Space space) {
        if (following(cu).equals(space)) {
            return cu;
        }
        return cu.getClasses().isEmpty() ? cu.withEof(space) :
                cu.withClasses(ListUtils.mapFirst(cu.getClasses(), cd -> cd.withPrefix(space)));
    }
}
