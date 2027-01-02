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

import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.marker.CommentDelimiters;
import org.openrewrite.java.tree.Comment;
import org.openrewrite.java.tree.Space;
import org.openrewrite.java.tree.TextComment;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

import static org.openrewrite.Tree.randomId;

/**
 * Java reads unicode escapes before it looks for comments, so {@code \\u002a\\u002f} ends a comment, and code can follow it.
 * The parsers look for comments in the text as it is written. For them, this writes each start and end of a comment that
 * has an escape as a plain one of the same length, so that the positions of the compiler still hold. The characters that
 * fill the length up number the delimiter, which puts the original back after parsing.
 */
public class EscapedComments {
    private static final Pattern DELIMITER = Pattern.compile("\\\\u+00(2[aAfF]|0[aAdD])");

    private static final int DIGITS = 5;
    private static final int BASE = 16;

    private final String source;
    private final List<Delimiter> delimiters = new ArrayList<>(0);

    private EscapedComments(String source) {
        this.source = source.contains("\\u") && DELIMITER.matcher(source).find() ? new Lexer(source).replaceDelimiters() : source;
    }

    public static EscapedComments of(String source) {
        return new EscapedComments(source);
    }

    /**
     * @return The source with plain delimiters, as long as the original.
     */
    public String getSource() {
        return source;
    }

    /**
     * @return The space with the comments as the original source has them.
     */
    public Space restore(Space space) {
        return delimiters.isEmpty() ? space : space.withComments(ListUtils.map(space.getComments(), c ->
                c instanceof TextComment ? restore((TextComment) c) : c));
    }

    /**
     * @return Text taken from {@link #getSource()}, as the original source has it.
     */
    public String restore(String text) {
        for (Delimiter delimiter : delimiters) {
            text = text.replace(delimiter.plain, delimiter.original);
        }
        return text;
    }

    /**
     * @return Whether a comment of the space has an escape in a delimiter.
     */
    public static boolean isIn(Space space) {
        for (Comment comment : space.getComments()) {
            if (comment.getMarkers().findFirst(CommentDelimiters.class).isPresent()) {
                return true;
            }
        }
        return false;
    }

    private TextComment restore(TextComment comment) {
        String text = comment.getText();
        String suffix = comment.getSuffix();
        String start = comment.isMultiline() ? "/*" : "//";
        String end = comment.isMultiline() ? "*/" : "";
        for (Delimiter delimiter : delimiters) {
            if (delimiter.start && text.startsWith(delimiter.fill)) {
                text = text.substring(delimiter.fill.length());
                start = delimiter.original;
            } else if (!delimiter.start && text.endsWith(delimiter.fill)) {
                text = text.substring(0, text.length() - delimiter.fill.length());
                end = delimiter.original;
                if (!comment.isMultiline()) {
                    // The plain line terminator
                    suffix = suffix.substring(1);
                }
            }
        }
        return text.equals(comment.getText()) ? comment : new TextComment(comment.isMultiline(), text, suffix,
                comment.getMarkers().add(new CommentDelimiters(randomId(), comment.isMultiline(), start, end)));
    }

    private static class Delimiter {
        final boolean start;
        final String original;
        final String fill;
        final String plain;

        Delimiter(boolean start, String original, String fill, String plain) {
            this.start = start;
            this.original = original;
            this.fill = fill;
            this.plain = plain;
        }
    }

    /**
     * Finds the comments as the compiler does, in characters that may each be an escape of several in the source.
     */
    private class Lexer {
        private final String source;
        private final StringBuilder replaced;
        private final char firstDigit;

        // The characters, and where each one starts in the source
        private final char[] chars;
        private final int[] positions;
        private final int length;

        Lexer(String source) {
            this.source = source;
            this.replaced = new StringBuilder(source);
            this.firstDigit = unusedCharacters(source);
            chars = new char[source.length() + 1];
            positions = new int[source.length() + 1];
            int n = 0;
            for (int i = 0; i < source.length(); n++) {
                positions[n] = i;
                int digits = i + 1;
                if (source.charAt(i) == '\\' && !(n > 0 && chars[n - 1] == '\\' && isSecondBackslash(i))) {
                    while (digits < source.length() && source.charAt(digits) == 'u') {
                        digits++;
                    }
                }
                int value = digits == i + 1 ? -1 : hexadecimal(source, digits);
                chars[n] = value < 0 ? source.charAt(i) : (char) value;
                i = value < 0 ? i + 1 : digits + 4;
            }
            positions[n] = source.length();
            length = n;
        }

        /**
         * A backslash after an odd number of others is escaped by the one before it, and starts no unicode escape.
         */
        private boolean isSecondBackslash(int i) {
            int before = i;
            while (before > 0 && source.charAt(before - 1) == '\\') {
                before--;
            }
            return (i - before) % 2 == 1;
        }

        private int hexadecimal(String source, int start) {
            if (start + 4 > source.length()) {
                return -1;
            }
            int value = 0;
            for (int i = start; i < start + 4; i++) {
                int digit = Character.digit(source.charAt(i), 16);
                if (digit < 0) {
                    return -1;
                }
                value = value * 16 + digit;
            }
            return value;
        }

        /**
         * @return The first of 32 characters for private use that aren't in the source. Starts are numbered with the
         * first half of them and ends with the second, so that neither can look like the other.
         */
        private char unusedCharacters(String source) {
            for (char first = '\uE000'; first < '\uF8E0'; first += 2 * BASE) {
                char from = first;
                if (source.chars().noneMatch(c -> c >= from && c < from + 2 * BASE)) {
                    return first;
                }
            }
            throw new IllegalArgumentException("The source has characters from every block for private use.");
        }

        String replaceDelimiters() {
            for (int i = 0; i < length; ) {
                if (is(i, "//")) {
                    int end = i + 2;
                    while (end < length && chars[end] != '\n' && chars[end] != '\r') {
                        end++;
                    }
                    replace(i, i + 2, "//", true);
                    if (end == length) {
                        break;
                    }
                    i = end + 1;
                    if (positions[i] - positions[end] > 1) {
                        if (chars[end] == '\r' && is(i, "\n") && positions[i + 1] - positions[i] > 1) {
                            i++;
                        }
                        replace(end, i, "\n", false);
                    }
                } else if (is(i, "/*")) {
                    int end = i + 2;
                    while (end < length && !is(end, "*/")) {
                        end++;
                    }
                    if (end == length) {
                        break;
                    }
                    replace(i, i + 2, "/*", true);
                    replace(end, end + 2, "*/", false);
                    i = end + 2;
                } else if (is(i, "\"\"\"")) {
                    i = endOfText(i + 3, "\"\"\"");
                } else if (chars[i] == '"' || chars[i] == '\'') {
                    i = endOfText(i + 1, String.valueOf(chars[i]));
                } else {
                    i++;
                }
            }
            return replaced.toString();
        }

        private boolean is(int i, String text) {
            if (i + text.length() > length) {
                return false;
            }
            for (int k = 0; k < text.length(); k++) {
                if (chars[i + k] != text.charAt(k)) {
                    return false;
                }
            }
            return true;
        }

        private int endOfText(int i, String quotes) {
            while (i < length && !is(i, quotes)) {
                if (quotes.length() == 1 && (chars[i] == '\n' || chars[i] == '\r')) {
                    // A string that isn't closed is a syntax error and ends with its line
                    return i;
                }
                i += chars[i] == '\\' ? 2 : 1;
            }
            return Math.min(length, i + quotes.length());
        }

        private void replace(int from, int to, String plain, boolean start) {
            String original = source.substring(positions[from], positions[to]);
            if (original.length() == plain.length()) {
                return;
            }
            char zero = (char) (start ? firstDigit : firstDigit + BASE);
            char[] fill = new char[original.length() - plain.length()];
            Arrays.fill(fill, zero);
            int number = delimiters.size();
            for (int k = 0; k < DIGITS; k++) {
                fill[start ? k : fill.length - 1 - k] = (char) (zero + number % BASE);
                number /= BASE;
            }
            String filled = new String(fill);
            String replacement = start ? plain + filled : filled + plain;
            replaced.replace(positions[from], positions[to], replacement);
            delimiters.add(new Delimiter(start, original, filled, replacement));
        }
    }
}
