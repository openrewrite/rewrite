/*
 * Copyright 2027 the original author or authors.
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
import org.openrewrite.PrintOutputCapture;
import org.openrewrite.Tree;
import org.openrewrite.java.JavaPrinter;
import org.openrewrite.java.JavaVisitor;
import org.openrewrite.java.marker.UnicodeEscapes;
import org.openrewrite.java.tree.J;

import java.nio.charset.Charset;
import java.nio.charset.CharsetEncoder;
import java.util.*;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.openrewrite.Tree.randomId;

/**
 * Java translates unicode escapes before it looks for tokens (JLS 3.3), so an escape can be a part of a name, a keyword, a
 * sign, a line break or the end of a comment. This translates them for the parsers, which read the source as it is
 * written. Escapes within the text of a literal or a comment stay, since the tree holds that text as it is written.
 */
public class UnicodeEscapeTranslator {
    /**
     * Above this, what lies between the first and the last change of an element prints without its own escapes.
     */
    private static final int MAX_COMPARISONS = 4_000_000;

    private final String original;
    private final String source;

    /**
     * Where each character of the source starts in the original, or null if they are the same.
     */
    private final int @Nullable [] positions;

    /**
     * The characters of the source that are escapes in the original, in order.
     */
    private final NavigableSet<Integer> escapes = new TreeSet<>();

    private UnicodeEscapeTranslator(String original) {
        this.original = original;
        Lexer lexer = original.contains("\\u") ? new Lexer(original) : null;
        if (lexer == null || !lexer.translate()) {
            this.source = original;
            this.positions = null;
        } else {
            this.source = lexer.translated.toString();
            this.positions = Arrays.copyOf(lexer.translatedPositions, source.length() + 1);
            for (int i = 0; i < source.length(); i++) {
                if (positions[i + 1] - positions[i] > 1) {
                    escapes.add(i);
                }
            }
        }
    }

    public static UnicodeEscapeTranslator of(String original) {
        return new UnicodeEscapeTranslator(original);
    }

    /**
     * @return The source as the compiler reads it.
     */
    public String getSource() {
        return source;
    }

    /**
     * @return Whether the source differs from the original.
     */
    public boolean hasEscapes() {
        return positions != null;
    }

    /**
     * @return The original of a part of {@link #getSource()}.
     */
    public String getOriginal(int from, int to) {
        return original.substring(position(Math.min(from, source.length())), position(Math.min(to, source.length())));
    }

    /**
     * @param cu The tree of {@link #getSource()}.
     * @return A tree that prints the original.
     */
    public J.CompilationUnit restore(J.CompilationUnit cu) {
        if (positions == null) {
            return cu;
        }
        // The printer also prints elements that a visitor doesn't get to, and those can't be marked
        Set<UUID> visited = new HashSet<>();
        new JavaVisitor<Integer>() {
            @Override
            public J preVisit(J tree, Integer p) {
                visited.add(tree.getId());
                return tree;
            }
        }.visit(cu, 0);
        Map<UUID, String> texts = new HashMap<>();
        NavigableSet<Integer> left = new TreeSet<>(escapes);
        PrintOutputCapture<Integer> printed = new PrintOutputCapture<>(0);
        new JavaPrinter<Integer>() {
            @Override
            protected boolean hasUnicodeEscapes(J j) {
                return visited.contains(j.getId());
            }

            @Override
            protected void restoreUnicodeEscapes(J j, int start, PrintOutputCapture<Integer> p) {
                int end = p.out.length();
                // Elements within this one have taken their escapes already
                if (end <= source.length()) {
                    Set<Integer> own = left.subSet(start, end);
                    if (!own.isEmpty()) {
                        own.clear();
                        texts.put(j.getId(), original.substring(positions[start], positions[end]));
                    }
                }
            }
        }.visit(cu.withCharset(UTF_8), printed);
        if (!source.equals(printed.getOut())) {
            return cu;
        }
        return (J.CompilationUnit) new JavaVisitor<Integer>() {
            @Override
            public @Nullable J postVisit(J tree, Integer p) {
                String text = texts.get(tree.getId());
                return text == null ? tree : tree.withMarkers(tree.getMarkers().add(new UnicodeEscapes(randomId(), text)));
            }
        }.visitNonNull(cu, 0);
    }

    /**
     * Writes the escapes back into an element that has just been printed.
     *
     * @param out   The printed text, which ends with the element.
     * @param start Where the element starts.
     * @param text  The element as it was written.
     */
    public static void restore(StringBuilder out, int start, String text) {
        UnicodeEscapeTranslator written = of(text);
        UnicodeEscapeTranslator printed = of(out.substring(start));
        if (written.positions == null) {
            return;
        }
        String restored = written.restoreIn(printed);
        // An escape after a backslash that wasn't there before is none
        if (of(restored).source.equals(printed.source)) {
            out.setLength(start);
            out.append(restored);
        }
    }

    /**
     * For code that counts the characters a printer appends. The printer writes unicode escapes back after an element, so
     * the characters that it appends have none.
     *
     * @return What the tree prints, as the translation of it is appended. It has no escapes if none are written back, as for
     * a tree that holds them as they were written.
     */
    public static UnicodeEscapeTranslator ofPrinted(Tree tree, Cursor cursor) {
        StringBuilder appended = new StringBuilder();
        UnicodeEscapeTranslator printed = of(tree.print(cursor, new PrintOutputCapture<Integer>(0) {
            @Override
            public PrintOutputCapture<Integer> append(@Nullable String text) {
                appended.append(text == null ? "" : text);
                return super.append(text);
            }

            @Override
            public PrintOutputCapture<Integer> append(char c) {
                appended.append(c);
                return super.append(c);
            }
        }));
        return printed.source.contentEquals(appended) ? printed : of("");
    }

    /**
     * Writes characters as escapes that would be a question mark in the file otherwise, such as in a new import of a class
     * whose name the file had as an escape.
     */
    public static void escapeWhatCannotBeEncoded(StringBuilder out, int start, Charset charset) {
        if (charset.name().startsWith("UTF-") || !charset.canEncode()) {
            return;
        }
        CharsetEncoder encoder = charset.newEncoder();
        for (int i = out.length() - 1; i >= start; i--) {
            char c = out.charAt(i);
            // What can't be decoded is read as the replacement character
            if (c > 127 && c != '\uFFFD' && !encoder.canEncode(c)) {
                if (Character.isLowSurrogate(c) && i > start && Character.isHighSurrogate(out.charAt(i - 1))) {
                    if (encoder.canEncode(out.subSequence(i - 1, i + 1))) {
                        i--;
                        continue;
                    }
                    out.replace(i, i + 1, escape(c));
                    i--;
                    c = out.charAt(i);
                }
                out.replace(i, i + 1, escape(c));
            }
        }
    }

    private static String escape(char c) {
        return String.format("\\u%04x", (int) c);
    }

    private String restoreIn(UnicodeEscapeTranslator printed) {
        int length = Math.min(source.length(), printed.source.length());
        int before = 0;
        while (before < length && source.charAt(before) == printed.source.charAt(before)) {
            before++;
        }
        // Both characters of a pair are written in the same way
        if (before > 0 && Character.isHighSurrogate(source.charAt(before - 1))) {
            before--;
        }
        int after = 0;
        while (after < length - before && source.charAt(source.length() - 1 - after) ==
                                          printed.source.charAt(printed.source.length() - 1 - after)) {
            after++;
        }
        if (after > 0 && Character.isLowSurrogate(source.charAt(source.length() - after))) {
            after--;
        }
        return original.substring(0, position(before)) +
               restoreTokens(before, source.length() - after, printed, before, printed.source.length() - after) +
               original.substring(position(source.length() - after));
    }

    /**
     * Writes the tokens that both have, in the longest common order, as the original has them.
     */
    private String restoreTokens(int from, int to, UnicodeEscapeTranslator printed, int printedFrom, int printedTo) {
        int[] a = tokens(source, from, to);
        int[] b = tokens(printed.source, printedFrom, printedTo);
        int n = a.length - 1;
        int m = b.length - 1;
        if (escapes.subSet(from, to).isEmpty() || (long) n * m > MAX_COMPARISONS) {
            return escapeOtherCharacters(printed.original.substring(printed.position(printedFrom), printed.position(printedTo)));
        }
        int[][] common = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--) {
            for (int j = m - 1; j >= 0; j--) {
                common[i][j] = isSameToken(a, i, printed, b, j) ? common[i + 1][j + 1] + 1 :
                        Math.max(common[i + 1][j], common[i][j + 1]);
            }
        }
        StringBuilder restored = new StringBuilder();
        for (int i = 0, j = 0; j < m; ) {
            if (i < n && isSameToken(a, i, printed, b, j)) {
                restored.append(original, position(a[i]), position(a[i + 1]));
                i++;
                j++;
            } else if (i < n && common[i + 1][j] >= common[i][j + 1]) {
                i++;
            } else {
                restored.append(escapeOtherCharacters(printed.original.substring(printed.position(b[j]), printed.position(b[j + 1]))));
                j++;
            }
        }
        return restored.toString();
    }

    private boolean isSameToken(int[] a, int i, UnicodeEscapeTranslator printed, int[] b, int j) {
        int length = a[i + 1] - a[i];
        return length == b[j + 1] - b[j] && source.regionMatches(a[i], printed.source, b[j], length);
    }

    /**
     * @return Where each word and each other character starts, and the end of the last one.
     */
    private static int[] tokens(String source, int from, int to) {
        int[] starts = new int[to - from + 1];
        int n = 0;
        boolean inWord = false;
        for (int i = from; i < to; i += Character.charCount(source.codePointAt(i))) {
            boolean isWord = Character.isJavaIdentifierPart(source.codePointAt(i));
            if (!isWord || !inWord) {
                starts[n++] = i;
            }
            inWord = isWord;
        }
        starts[n++] = to;
        return Arrays.copyOf(starts, n);
    }

    private int position(int i) {
        return positions == null ? i : positions[i];
    }

    /**
     * The encoding of the file may not have the characters beyond ASCII that it writes as escapes.
     */
    private String escapeOtherCharacters(String changed) {
        Map<Integer, String> written = new HashMap<>();
        for (int i : escapes) {
            int c = source.codePointAt(i);
            int end = i + Character.charCount(c);
            if (c > 127 && !(end == i + 1 && Character.isSurrogate(source.charAt(i))) && escapes.contains(end - 1)) {
                written.put(c, original.substring(position(i), position(end)));
            }
        }
        if (written.isEmpty()) {
            return changed;
        }
        StringBuilder escaped = new StringBuilder();
        changed.codePoints().forEach(c -> {
            String escape = written.get(c);
            if (escape == null) {
                escaped.appendCodePoint(c);
            } else {
                escaped.append(escape);
            }
        });
        return escaped.toString();
    }

    /**
     * Finds the literals and comments as the compiler does, in characters that may each be an escape in the source.
     */
    private static class Lexer {
        private final String source;
        private final StringBuilder translated;
        private final int[] translatedPositions;
        private boolean changed;

        // The characters, and where each one starts in the source
        private final char[] chars;
        private final int[] positions;
        private final int length;

        Lexer(String source) {
            this.source = source;
            translated = new StringBuilder(source.length());
            translatedPositions = new int[source.length() + 1];
            chars = new char[source.length()];
            positions = new int[source.length() + 1];
            int n = 0;
            boolean escapedByBackslash = false;
            for (int i = 0; i < source.length(); n++) {
                positions[n] = i;
                chars[n] = source.charAt(i);
                int next = i + 1;
                if (chars[n] == '\\' && !escapedByBackslash) {
                    int digits = next;
                    while (digits < source.length() && source.charAt(digits) == 'u') {
                        digits++;
                    }
                    int value = digits == next ? -1 : hexadecimal(digits);
                    if (value >= 0) {
                        chars[n] = (char) value;
                        next = digits + 4;
                    }
                }
                // JLS 3.3: a backslash starts an escape only after an even number of others. One that is an escape itself
                // isn't the first of a pair here.
                escapedByBackslash = next == i + 1 && chars[n] == '\\' && !escapedByBackslash;
                i = next;
            }
            positions[n] = source.length();
            length = n;
        }

        private int hexadecimal(int start) {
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
         * @return Whether an escape was translated.
         */
        boolean translate() {
            int i = 0;
            while (i < length) {
                if (is(i, "//")) {
                    int end = i + 2;
                    while (end < length && chars[end] != '\n' && chars[end] != '\r') {
                        end++;
                    }
                    translateTo(i, i + 2);
                    keepTo(i + 2, end);
                    i = end;
                } else if (is(i, "/*")) {
                    int end = i + 2;
                    while (end < length && !is(end, "*/")) {
                        end++;
                    }
                    translateTo(i, i + 2);
                    keepTo(i + 2, end);
                    i = Math.min(length, end + 2);
                    translateTo(end, i);
                } else if (chars[i] == '"' || chars[i] == '\'') {
                    String quotes = is(i, "\"\"\"") ? "\"\"\"" : String.valueOf(chars[i]);
                    int end = endOfText(i + quotes.length(), quotes);
                    translateTo(i, i + quotes.length());
                    keepTo(i + quotes.length(), end);
                    i = is(end, quotes) ? end + quotes.length() : end;
                    translateTo(end, i);
                } else {
                    translateTo(i, i + 1);
                    i++;
                }
            }
            translatedPositions[translated.length()] = source.length();
            return changed;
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
            return Math.min(length, i);
        }

        private void translateTo(int from, int to) {
            for (int i = from; i < to; i++) {
                translatedPositions[translated.length()] = positions[i];
                translated.append(chars[i]);
                changed |= positions[i + 1] - positions[i] > 1;
            }
        }

        private void keepTo(int from, int to) {
            for (int i = positions[from]; i < positions[to]; i++) {
                translatedPositions[translated.length()] = i;
                translated.append(source.charAt(i));
            }
        }
    }
}
