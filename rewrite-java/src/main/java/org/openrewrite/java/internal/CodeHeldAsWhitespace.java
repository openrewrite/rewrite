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
package org.openrewrite.java.internal;

import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.Comment;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.Space;

/**
 * Finds code that a Java parser put into whitespace or into a comment because it has no tree element for it. Such a file
 * prints back the same, but a recipe that changes whitespace or comments would change or delete that code.
 */
public class CodeHeldAsWhitespace extends JavaIsoVisitor<String[]> {

    private final boolean syntaxError;

    private CodeHeldAsWhitespace(boolean syntaxError) {
        this.syntaxError = syntaxError;
    }

    /**
     * @param syntaxError Whether the compiler reported a syntax error in the file, which then may have erroneous elements.
     * @return The first piece of code held as whitespace, or null if there is none.
     */
    public static @Nullable String find(J.CompilationUnit cu, boolean syntaxError) {
        String[] found = new String[1];
        new CodeHeldAsWhitespace(syntaxError).visit(cu, found);
        return found[0];
    }

    /**
     * In a file without a syntax error, this is code that the parser couldn't place.
     */
    @Override
    public J.Erroneous visitErroneous(J.Erroneous erroneous, String[] found) {
        if (!syntaxError && found[0] == null) {
            found[0] = erroneous.getText();
        }
        return super.visitErroneous(erroneous, found);
    }

    @Override
    public Space visitSpace(@Nullable Space space, Space.Location loc, String[] found) {
        if (space == null || space.isEmpty() || found[0] != null) {
            //noinspection DataFlowIssue
            return space;
        }
        // A module declaration has no tree element. It is at the end of a file that has no classes.
        boolean mayHoldModule = loc == Space.Location.COMPILATION_UNIT_EOF &&
                                getCursor().firstEnclosingOrThrow(J.CompilationUnit.class).getClasses().isEmpty();
        if (!mayHoldModule && !StringUtils.isBlank(space.getWhitespace())) {
            found[0] = space.getWhitespace();
        }
        for (Comment comment : space.getComments()) {
            if (!mayHoldModule && !StringUtils.isBlank(comment.getSuffix())) {
                found[0] = comment.getSuffix();
            }
            String printed = comment.printComment(new Cursor(getCursor(), space));
            if (endsEarly(printed, comment.isMultiline())) {
                found[0] = printed;
            }
        }
        return super.visitSpace(space, loc, found);
    }

    /**
     * Java reads {@code \\u002a\\u002f} as the end of a comment too, and the parser doesn't. It then takes the code after
     * it for a part of the comment.
     */
    static boolean endsEarly(String comment, boolean multiline) {
        if (comment.indexOf('\\') < 0) {
            return false;
        }
        char last = 0;
        int next;
        for (int i = 2; i < comment.length(); i = next) {
            char c = comment.charAt(i);
            next = i + 1;
            if (c == '\\') {
                int digits = next;
                while (digits < comment.length() && comment.charAt(digits) == 'u') {
                    digits++;
                }
                if (digits == next) {
                    // A backslash before another one, which then can't start an escape
                    if (next < comment.length() && comment.charAt(next) == '\\') {
                        next++;
                    }
                } else if (digits + 4 <= comment.length()) {
                    c = (char) Integer.parseInt(comment.substring(digits, digits + 4), 16);
                    next = digits + 4;
                }
            }
            // Nothing is lost where only whitespace comes after the end of a line comment, as in `// line feed \u005cu000A`
            if (multiline ? last == '*' && c == '/' && next < comment.length() :
                    (c == '\n' || c == '\r') && !StringUtils.isBlank(comment.substring(next))) {
                return true;
            }
            last = c;
        }
        return false;
    }
}
