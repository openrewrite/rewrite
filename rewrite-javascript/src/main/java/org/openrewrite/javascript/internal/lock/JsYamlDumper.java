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
package org.openrewrite.javascript.internal.lock;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.util.Objects.requireNonNull;

/**
 * Port of @zkochan/js-yaml 0.0.11 lib/dumper.js {@code dump} under the options of pnpm 11.2.2's
 * {@code lockfileYamlDump}, and of 0.0.7 and 0.0.9 under those of pnpm 10's write-yaml-file writes of
 * pnpm-workspace.yaml: from 10.8.0 {@code lockfileYamlDump}'s but {@code blankLines}, before it the defaults; and of
 * 0.0.6 under those of pnpm 8's writeWantedLockfile, whose {@code lineWidth} is 1000 before 8.15.2; and of the
 * {@code lockfileYamlDump} pnpm 11.29.0 has of its own, where it writes otherwise than 0.0.11.
 */
public final class JsYamlDumper {

    private static final int INDENT = 2;
    private static final int DEFAULT_LINE_WIDTH = 80;

    private static final List<String> DEPRECATED_BOOLEANS_SYNTAX = Arrays.asList("y", "Y", "yes", "Yes", "YES",
            "on", "On", "ON", "n", "N", "no", "No", "NO", "off", "Off", "OFF");
    private static final Pattern DEPRECATED_BASE60_SYNTAX =
            Pattern.compile("^[-+]?[0-9_]+(?::[0-9_]+)+(?:\\.[0-9_]*)?\\z");

    private static final int STYLE_PLAIN = 1;
    private static final int STYLE_SINGLE = 2;
    private static final int STYLE_LITERAL = 3;
    private static final int STYLE_FOLDED = 4;
    private static final int STYLE_DOUBLE = 5;

    private static final Map<Integer, String> ESCAPE_SEQUENCES = new HashMap<>();
    private static final Set<String> SINGLE_LINE_KEYS = new HashSet<>();

    static {
        ESCAPE_SEQUENCES.put(0x00, "\\0");
        ESCAPE_SEQUENCES.put(0x07, "\\a");
        ESCAPE_SEQUENCES.put(0x08, "\\b");
        ESCAPE_SEQUENCES.put(0x09, "\\t");
        ESCAPE_SEQUENCES.put(0x0A, "\\n");
        ESCAPE_SEQUENCES.put(0x0B, "\\v");
        ESCAPE_SEQUENCES.put(0x0C, "\\f");
        ESCAPE_SEQUENCES.put(0x0D, "\\r");
        ESCAPE_SEQUENCES.put(0x1B, "\\e");
        ESCAPE_SEQUENCES.put(0x22, "\\\"");
        ESCAPE_SEQUENCES.put(0x5C, "\\\\");
        ESCAPE_SEQUENCES.put(0x85, "\\N");
        ESCAPE_SEQUENCES.put(0xA0, "\\_");
        ESCAPE_SEQUENCES.put(0x2028, "\\L");
        ESCAPE_SEQUENCES.put(0x2029, "\\P");
        SINGLE_LINE_KEYS.add("cpu");
        SINGLE_LINE_KEYS.add("engines");
        SINGLE_LINE_KEYS.add("os");
        SINGLE_LINE_KEYS.add("libc");
        // a plain object: Object.prototype's members are truthy keys of it too
        SINGLE_LINE_KEYS.addAll(Arrays.asList("constructor", "__defineGetter__", "__defineSetter__",
                "hasOwnProperty", "__lookupGetter__", "__lookupSetter__", "isPrototypeOf", "propertyIsEnumerable",
                "toString", "valueOf", "__proto__", "toLocaleString"));
    }

    /**
     * The @zkochan/js-yaml release, by what its dumper writes: 0.0.6 and 0.0.7 write every {@code resolution} on one
     * line, 0.0.9 and 0.0.11 all but a {@code variations} or {@code binary} one; 0.0.6 writes no blank lines between
     * the pairs of a mapping keyed {@code snapshots}.
     */
    public enum Release {
        V0_0_6, V0_0_7, V0_0_9
    }

    private final boolean blankLines;
    private final boolean blankLinesUnderSnapshots;
    private final Supplier<Release> release;
    private final int lineWidth;
    private final boolean noCompatMode;
    private final BooleanSupplier writesWithItsOwn;
    private final List<Object> duplicates = new ArrayList<>();
    private boolean @Nullable [] usedDuplicates;
    private @Nullable String tag;
    private @Nullable Object dump;

    private static final Pattern LINE = Pattern.compile("(\\n+)([^\\n]*)");
    private static final Pattern BREAK = Pattern.compile(" [^ ]");

    private JsYamlDumper(boolean blankLines, Supplier<Release> release, boolean defaults) {
        this(blankLines, true, release, defaults ? DEFAULT_LINE_WIDTH : -1, !defaults, () -> false);
    }

    private JsYamlDumper(boolean blankLines, boolean blankLinesUnderSnapshots, Supplier<Release> release,
                         int lineWidth, boolean noCompatMode, BooleanSupplier writesWithItsOwn) {
        this.blankLines = blankLines;
        this.blankLinesUnderSnapshots = blankLinesUnderSnapshots;
        this.release = release;
        this.lineWidth = lineWidth;
        this.noCompatMode = noCompatMode;
        this.writesWithItsOwn = writesWithItsOwn;
    }

    /**
     * {@code dump}: the YAML text of a value, or the empty string for one js-yaml skips ({@code undefined}).
     */
    public static String dump(@Nullable Object input) {
        return dump(input, true, Release.V0_0_9);
    }

    /**
     * {@link #dump(Object)}, or pnpm 11.29.0's own {@code lockfileYamlDump} where {@code writesWithItsOwn}, which is
     * asked only where the two write the value otherwise.
     */
    public static String lockfileYamlDump(@Nullable Object input, BooleanSupplier writesWithItsOwn) {
        return new JsYamlDumper(true, true, () -> Release.V0_0_9, -1, true, writesWithItsOwn).dumped(input);
    }

    /**
     * {@code dump} under {@code lineWidth: -1}, {@code noCompatMode}, {@code noRefs} and unsorted keys, a blank line
     * before each pair of the top level (and of a mapping keyed packages, importers or snapshots) where
     * {@code blankLines}, as {@code release} writes.
     */
    public static String dump(@Nullable Object input, boolean blankLines, Release release) {
        return dump(input, blankLines, () -> release);
    }

    /**
     * {@link #dump(Object, boolean, Release)}, asked which release dumps only where a {@code resolution} is written
     * otherwise by the two.
     */
    public static String dump(@Nullable Object input, boolean blankLines, Supplier<Release> release) {
        return new JsYamlDumper(blankLines, release, false).dumped(input);
    }

    /**
     * {@link #dump(Object, boolean, Release)} under {@code lineWidth}, -1 for lines of any width: a scalar with a
     * line wider than it less its indent (and at least 40 columns) is written folded.
     */
    public static String dump(@Nullable Object input, boolean blankLines, Release release, int lineWidth) {
        return new JsYamlDumper(blankLines, release != Release.V0_0_6, () -> release, lineWidth, true,
                () -> false).dumped(input);
    }

    /**
     * {@code dump} under js-yaml's default options, as write-yaml-file writes without any: lines of at most 80
     * columns where a scalar can be folded, a string YAML 1.1 reads as a boolean or a sexagesimal number quoted
     * (compat mode), an object met twice written once with an anchor ({@code &ref_N}) and then as its alias.
     */
    public static String dumpWithTheDefaultOptions(@Nullable Object input, Release release) {
        return dumpWithTheDefaultOptions(input, () -> release);
    }

    /**
     * {@link #dumpWithTheDefaultOptions(Object, Release)}, asked which release dumps only where a {@code resolution}
     * is written otherwise by the two.
     */
    public static String dumpWithTheDefaultOptions(@Nullable Object input, Supplier<Release> release) {
        JsYamlDumper state = new JsYamlDumper(false, release, true);
        state.getDuplicateReferences(input);
        return state.dumped(input);
    }

    private String dumped(@Nullable Object input) {
        if (writeNode(0, input, true, true, false, false, null, false)) {
            return dump + "\n";
        }
        return "";
    }

    // getDuplicateReferences and inspectNode, by identity as JavaScript compares objects; a Date or Uint8Array is an
    // object there too, which numbers the anchors after it though it is never one
    @SuppressWarnings("unchecked")
    private void getDuplicateReferences(@Nullable Object object) {
        List<Object> objects = new ArrayList<>();
        List<Integer> duplicatesIndexes = new ArrayList<>();
        inspectNode(object, objects, duplicatesIndexes);
        for (int index : duplicatesIndexes) {
            duplicates.add(objects.get(index));
        }
        usedDuplicates = new boolean[duplicatesIndexes.size()];
    }

    @SuppressWarnings("unchecked")
    private static void inspectNode(@Nullable Object object, List<Object> objects, List<Integer> duplicatesIndexes) {
        if (!(object instanceof Map) && !(object instanceof List) && !(object instanceof JsYaml.Timestamp) &&
            !(object instanceof byte[])) {
            return;
        }
        int index = identityIndexOf(objects, object);
        if (index != -1) {
            if (!duplicatesIndexes.contains(index)) {
                duplicatesIndexes.add(index);
            }
            return;
        }
        objects.add(object);
        if (object instanceof List) {
            for (Object item : (List<@Nullable Object>) object) {
                inspectNode(item, objects, duplicatesIndexes);
            }
        } else if (object instanceof Map) {
            Map<String, @Nullable Object> map = (Map<String, @Nullable Object>) object;
            for (String key : EcmaScript.keys(map)) {
                inspectNode(map.get(key), objects, duplicatesIndexes);
            }
        }
    }

    private static int identityIndexOf(List<Object> objects, Object object) {
        for (int i = 0; i < objects.size(); i++) {
            if (objects.get(i) == object) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isWhiteSpace(int c) {
        return c == ' ' || c == '\t';
    }

    private static boolean isPrintable(int c) {
        return (0x00020 <= c && c <= 0x00007E) ||
               ((0x000A1 <= c && c <= 0x00D7FF) && c != 0x2028 && c != 0x2029) ||
               ((0x0E000 <= c && c <= 0x00FFFD) && c != 0xFEFF) ||
               (0x10000 <= c && c <= 0x10FFFF);
    }

    private static boolean isNsCharOrWhitespace(int c) {
        return isPrintable(c) && c != 0xFEFF && c != '\r' && c != '\n';
    }

    private static boolean isPlainSafe(int c, int prev, boolean inblock) {
        boolean cIsNsCharOrWhitespace = isNsCharOrWhitespace(c);
        boolean cIsNsChar = cIsNsCharOrWhitespace && !isWhiteSpace(c);
        return ((inblock ? cIsNsCharOrWhitespace :
                cIsNsCharOrWhitespace && c != ',' && c != '[' && c != ']' && c != '{' && c != '}') &&
                c != '#' && !(prev == ':' && !cIsNsChar)) ||
               (isNsCharOrWhitespace(prev) && !isWhiteSpace(prev) && c == '#') ||
               (prev == ':' && cIsNsChar);
    }

    private static boolean isPlainSafeFirst(int c) {
        return isPrintable(c) && c != 0xFEFF && !isWhiteSpace(c) &&
               c != '-' && c != '?' && c != ':' && c != ',' && c != '[' && c != ']' && c != '{' && c != '}' &&
               c != '#' && c != '&' && c != '*' && c != '!' && c != '|' && c != '=' && c != '>' && c != '\'' &&
               c != '"' && c != '%' && c != '@' && c != '`';
    }

    private static boolean isPlainSafeLast(int c) {
        return !isWhiteSpace(c) && c != ':';
    }

    // String.prototype.codePointAt, NaN past the end standing as -1
    private static int codePointAt(String string, int pos) {
        if (pos < 0 || pos >= string.length()) {
            return -1;
        }
        char first = string.charAt(pos);
        if (Character.isHighSurrogate(first) && pos + 1 < string.length()) {
            char second = string.charAt(pos + 1);
            if (Character.isLowSurrogate(second)) {
                return Character.toCodePoint(first, second);
            }
        }
        return first;
    }

    private boolean testImplicitResolving(String string) {
        boolean resolves = false;
        for (String type : JsYaml.IMPLICIT) {
            resolves = resolves || JsYaml.resolve(type, string);
        }
        boolean itsOwn = JsYaml.resolvesImplicitly(string);
        return itsOwn != resolves && writesWithItsOwn.getAsBoolean() ? itsOwn : resolves;
    }

    private boolean writesEveryResolutionOnOneLine() {
        Release r = release.get();
        return r == Release.V0_0_6 || r == Release.V0_0_7;
    }

    private int chooseScalarStyle(String string, boolean singleLineOnly, int lineWidth, boolean inblock) {
        int i;
        int c = 0;
        int prevChar = -1;
        boolean hasLineBreak = false;
        boolean hasFoldableLine = false;
        boolean shouldTrackWidth = lineWidth != -1;
        int previousLineBreak = -1;
        boolean plain = isPlainSafeFirst(codePointAt(string, 0)) &&
                        isPlainSafeLast(codePointAt(string, string.length() - 1));
        if (singleLineOnly) {
            for (i = 0; i < string.length(); i += c >= 0x10000 ? 2 : 1) {
                c = codePointAt(string, i);
                if (!isPrintable(c)) {
                    return STYLE_DOUBLE;
                }
                plain = plain && isPlainSafe(c, prevChar, inblock);
                prevChar = c;
            }
        } else {
            for (i = 0; i < string.length(); i += c >= 0x10000 ? 2 : 1) {
                c = codePointAt(string, i);
                if (c == '\n') {
                    hasLineBreak = true;
                    if (shouldTrackWidth) {
                        hasFoldableLine = hasFoldableLine || i - previousLineBreak - 1 > lineWidth &&
                                                             string.charAt(previousLineBreak + 1) != ' ';
                        previousLineBreak = i;
                    }
                } else if (!isPrintable(c)) {
                    return STYLE_DOUBLE;
                }
                plain = plain && isPlainSafe(c, prevChar, inblock);
                prevChar = c;
            }
            hasFoldableLine = hasFoldableLine || shouldTrackWidth && i - previousLineBreak - 1 > lineWidth &&
                                                 string.charAt(previousLineBreak + 1) != ' ';
        }
        if (!hasLineBreak && !hasFoldableLine) {
            if (plain && !testImplicitResolving(string)) {
                return STYLE_PLAIN;
            }
            return STYLE_SINGLE;
        }
        return hasFoldableLine ? STYLE_FOLDED : STYLE_LITERAL;
    }

    private void writeScalar(String string, int level, boolean iskey, boolean inblock, boolean singleLO) {
        if (string.isEmpty()) {
            dump = "''";
            return;
        }
        if (!noCompatMode && (DEPRECATED_BOOLEANS_SYNTAX.contains(string) ||
                              DEPRECATED_BASE60_SYNTAX.matcher(string).find())) {
            dump = "'" + string + "'";
            return;
        }
        int indent = INDENT * Math.max(1, level);
        int width = lineWidth == -1 ? -1 : Math.max(Math.min(lineWidth, 40), lineWidth - indent);
        boolean singleLineOnly = iskey || singleLO;
        switch (chooseScalarStyle(string, singleLineOnly, width, inblock)) {
            case STYLE_PLAIN:
                dump = string;
                return;
            case STYLE_SINGLE:
                dump = "'" + string.replace("'", "''") + "'";
                return;
            case STYLE_LITERAL:
                dump = "|" + blockHeader(string) + dropEndingNewline(indentString(string, indent));
                return;
            case STYLE_FOLDED:
                dump = ">" + blockHeader(string) + dropEndingNewline(indentString(foldString(string, width), indent));
                return;
            case STYLE_DOUBLE:
                dump = "\"" + escapeString(string) + "\"";
                return;
            default:
                throw new IllegalStateException("impossible error: invalid scalar style");
        }
    }

    private static String blockHeader(String string) {
        String indentIndicator = string.matches("(?s)^\\n* .*") ? String.valueOf(INDENT) : "";
        boolean clip = string.charAt(string.length() - 1) == '\n';
        boolean keep = clip && (string.length() >= 2 && string.charAt(string.length() - 2) == '\n' ||
                                "\n".equals(string));
        String chomp = keep ? "+" : (clip ? "" : "-");
        return indentIndicator + chomp + "\n";
    }

    // foldString: k newlines written as k + 1, but before or after a more-indented line or at either end
    private static String foldString(String string, int width) {
        int nextLF = string.indexOf('\n');
        nextLF = nextLF != -1 ? nextLF : string.length();
        StringBuilder result = new StringBuilder(foldLine(string.substring(0, nextLF), width));
        boolean prevMoreIndented = !string.isEmpty() && (string.charAt(0) == '\n' || string.charAt(0) == ' ');
        Matcher match = LINE.matcher(string);
        int from = nextLF;
        while (from < string.length() && match.find(from)) {
            String prefix = match.group(1);
            String line = match.group(2);
            boolean moreIndented = !line.isEmpty() && line.charAt(0) == ' ';
            result.append(prefix).append(!prevMoreIndented && !moreIndented && !line.isEmpty() ? "\n" : "")
                    .append(foldLine(line, width));
            prevMoreIndented = moreIndented;
            from = match.end();
        }
        return result.toString();
    }

    // foldLine: greedy, the longest line under the width each time, else the shortest over it; a more-indented line
    // is not folded
    private static String foldLine(String line, int width) {
        if (line.isEmpty() || line.charAt(0) == ' ') {
            return line;
        }
        Matcher breaks = BREAK.matcher(line);
        int start = 0;
        int end;
        int curr = 0;
        int next;
        StringBuilder result = new StringBuilder();
        while (breaks.find()) {
            next = breaks.start();
            if (next - start > width) {
                end = curr > start ? curr : next;
                result.append('\n').append(line, start, end);
                start = end + 1;
            }
            curr = next;
        }
        result.append('\n');
        if (line.length() - start > width && curr > start) {
            result.append(line, start, curr).append('\n').append(line.substring(curr + 1));
        } else {
            result.append(line.substring(start));
        }
        return result.substring(1);
    }

    private static String dropEndingNewline(String string) {
        return !string.isEmpty() && string.charAt(string.length() - 1) == '\n' ?
                string.substring(0, string.length() - 1) : string;
    }

    // indents every line; empty lines (\n only) are not indented
    private static String indentString(String string, int spaces) {
        String ind = EcmaScript.repeat(" ", spaces);
        int position = 0;
        StringBuilder result = new StringBuilder();
        while (position < string.length()) {
            int next = string.indexOf('\n', position);
            String line;
            if (next == -1) {
                line = string.substring(position);
                position = string.length();
            } else {
                line = string.substring(position, next + 1);
                position = next + 1;
            }
            if (!line.isEmpty() && !"\n".equals(line)) {
                result.append(ind);
            }
            result.append(line);
        }
        return result.toString();
    }

    private static String escapeString(String string) {
        StringBuilder result = new StringBuilder();
        int c = 0;
        for (int i = 0; i < string.length(); i += c >= 0x10000 ? 2 : 1) {
            c = codePointAt(string, i);
            String escapeSeq = ESCAPE_SEQUENCES.get(c);
            if (escapeSeq == null && isPrintable(c)) {
                result.append(string.charAt(i));
                if (c >= 0x10000) {
                    result.append(string.charAt(i + 1));
                }
            } else {
                result.append(escapeSeq != null ? escapeSeq : encodeHex(c));
            }
        }
        return result.toString();
    }

    private static String encodeHex(int character) {
        String string = Integer.toHexString(character).toUpperCase();
        String handle;
        int length;
        if (character <= 0xFF) {
            handle = "x";
            length = 2;
        } else if (character <= 0xFFFF) {
            handle = "u";
            length = 4;
        } else {
            handle = "U";
            length = 8;
        }
        return "\\" + handle + EcmaScript.repeat("0", length - string.length()) + string;
    }

    private static String generateNextLine(int level, boolean doubleLine) {
        return "\n" + (doubleLine ? "\n" : "") + EcmaScript.repeat(" ", INDENT * level);
    }

    @SuppressWarnings("unchecked")
    private void writeFlowSequence(int level, List<@Nullable Object> object) {
        StringBuilder result = new StringBuilder();
        String savedTag = tag;
        for (Object value : object) {
            boolean singleLineOnly = value instanceof String && ((String) value).indexOf('\n') != -1 &&
                                     writesWithItsOwn.getAsBoolean();
            if (writeNode(level, value, false, false, false, false, null, singleLineOnly) ||
                value == EcmaScript.UNDEFINED && writeNode(level, null, false, false, false, false, null, false)) {
                if (result.length() > 0) {
                    result.append(", ");
                }
                result.append(dump);
            }
        }
        tag = savedTag;
        dump = "[" + result + "]";
    }

    private void writeBlockSequence(int level, List<@Nullable Object> object, boolean compact) {
        StringBuilder result = new StringBuilder();
        String savedTag = tag;
        for (Object value : object) {
            if (writeNode(level + 1, value, true, true, false, true, null, false) ||
                value == EcmaScript.UNDEFINED && writeNode(level + 1, null, true, true, false, true, null, false)) {
                if (!compact || result.length() > 0) {
                    result.append(generateNextLine(level, false));
                }
                if (dump instanceof String && !((String) dump).isEmpty() && ((String) dump).charAt(0) == '\n') {
                    result.append('-');
                } else {
                    result.append("- ");
                }
                result.append(dump);
            }
        }
        tag = savedTag;
        dump = result.length() > 0 ? result.toString() : "[]";
    }

    private void writeFlowMapping(int level, Map<String, @Nullable Object> object, boolean singleLineOnly) {
        StringBuilder result = new StringBuilder();
        String savedTag = tag;
        for (String objectKey : EcmaScript.keys(object)) {
            StringBuilder pairBuffer = new StringBuilder();
            if (result.length() > 0) {
                pairBuffer.append(", ");
            }
            Object objectValue = object.get(objectKey);
            if (!writeNode(level, objectKey, false, false, singleLineOnly, false, null, false)) {
                continue;
            }
            String key = String.valueOf(dump);
            if (key.length() > 1024) {
                pairBuffer.append("? ");
            }
            pairBuffer.append(key).append(": ");
            if (!writeNode(level, objectValue, false, false, singleLineOnly, false, null, false)) {
                continue;
            }
            pairBuffer.append(dump);
            result.append(pairBuffer);
        }
        tag = savedTag;
        dump = "{" + result + "}";
    }

    private void writeBlockMapping(int level, Map<String, @Nullable Object> object, boolean compact,
                                   boolean doubleLine) {
        StringBuilder result = new StringBuilder();
        String savedTag = tag;
        for (String objectKey : EcmaScript.keys(object)) {
            StringBuilder pairBuffer = new StringBuilder();
            if (!compact || result.length() > 0) {
                pairBuffer.append(generateNextLine(level, doubleLine));
            }
            Object objectValue = object.get(objectKey);
            if (!writeNode(level + 1, objectKey, true, true, true, false, null, false)) {
                continue;
            }
            String key = String.valueOf(dump);
            boolean explicitPair = (tag != null && !"?".equals(tag)) || key.length() > 1024;
            if (explicitPair) {
                if (!key.isEmpty() && key.charAt(0) == '\n') {
                    pairBuffer.append('?');
                } else {
                    pairBuffer.append("? ");
                }
            }
            pairBuffer.append(key);
            if (explicitPair) {
                pairBuffer.append(generateNextLine(level, false));
            }
            if (!writeNode(level + 1, objectValue, true, explicitPair, false, false, objectKey, false)) {
                continue;
            }
            String value = String.valueOf(dump);
            if (!value.isEmpty() && value.charAt(0) == '\n') {
                pairBuffer.append(':');
            } else {
                pairBuffer.append(": ");
            }
            pairBuffer.append(value);
            result.append(pairBuffer);
        }
        tag = savedTag;
        dump = result.length() > 0 ? result.toString() : "{}";
    }

    // the implicit types that represent a value (null, bool, int, float, timestamp), then the explicit (binary)
    private boolean detectType(@Nullable Object object) {
        if (object == null) {
            tag = "?";
            dump = "null";
            return true;
        }
        if (object instanceof Boolean) {
            tag = "?";
            dump = (Boolean) object ? "true" : "false";
            return true;
        }
        if (object instanceof Number) {
            double d = ((Number) object).doubleValue();
            tag = "?";
            boolean negativeZero = d == 0 && 1 / d < 0;
            if (!Double.isNaN(d) && !Double.isInfinite(d) && d % 1 == 0 && !negativeZero) {
                dump = EcmaScript.numberToString(d);
            } else if (Double.isNaN(d)) {
                dump = ".nan";
            } else if (d == Double.POSITIVE_INFINITY) {
                dump = ".inf";
            } else if (d == Double.NEGATIVE_INFINITY) {
                dump = "-.inf";
            } else if (negativeZero) {
                dump = "-0.0";
            } else {
                String res = EcmaScript.numberToString(d);
                dump = res.matches("^[-+]?[0-9]+e.*") ? res.replaceFirst("e", ".e") : res;
            }
            return true;
        }
        if (object instanceof JsYaml.Timestamp) {
            tag = "?";
            dump = ((JsYaml.Timestamp) object).toIsoString();
            return true;
        }
        if (object instanceof byte[]) {
            tag = JsYaml.TAG_BINARY;
            dump = representBinary((byte[]) object);
            return true;
        }
        return false;
    }

    private static String representBinary(byte[] object) {
        String map = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/=";
        StringBuilder result = new StringBuilder();
        int bits = 0;
        int max = object.length;
        for (int idx = 0; idx < max; idx++) {
            if (idx % 3 == 0 && idx != 0) {
                result.append(map.charAt((bits >> 18) & 0x3F));
                result.append(map.charAt((bits >> 12) & 0x3F));
                result.append(map.charAt((bits >> 6) & 0x3F));
                result.append(map.charAt(bits & 0x3F));
            }
            bits = (bits << 8) + (object[idx] & 0xFF);
        }
        int tail = max % 3;
        if (tail == 0) {
            result.append(map.charAt((bits >> 18) & 0x3F));
            result.append(map.charAt((bits >> 12) & 0x3F));
            result.append(map.charAt((bits >> 6) & 0x3F));
            result.append(map.charAt(bits & 0x3F));
        } else if (tail == 2) {
            result.append(map.charAt((bits >> 10) & 0x3F));
            result.append(map.charAt((bits >> 4) & 0x3F));
            result.append(map.charAt((bits << 2) & 0x3F));
            result.append(map.charAt(64));
        } else {
            result.append(map.charAt((bits >> 2) & 0x3F));
            result.append(map.charAt((bits << 4) & 0x3F));
            result.append(map.charAt(64));
            result.append(map.charAt(64));
        }
        return result.toString();
    }

    @SuppressWarnings("unchecked")
    private boolean writeNode(int level, @Nullable Object object, boolean block, boolean compact, boolean iskey,
                              boolean isblockseq, @Nullable String objectKey, boolean singleLineOnly) {
        tag = null;
        dump = object;
        if (object == EcmaScript.UNDEFINED) {
            return false;
        }
        detectType(object);
        boolean inblock = block;
        int duplicateIndex = dump instanceof Map || dump instanceof List ? identityIndexOf(duplicates, dump) : -1;
        boolean duplicate = duplicateIndex != -1;
        if (tag != null && !"?".equals(tag) || duplicate) {
            compact = false;
        }
        if (duplicate && requireNonNull(usedDuplicates)[duplicateIndex]) {
            dump = "*ref_" + duplicateIndex;
            return true;
        }
        if (duplicate) {
            requireNonNull(usedDuplicates)[duplicateIndex] = true;
        }
        if (dump instanceof Map) {
            Map<String, @Nullable Object> map = (Map<String, @Nullable Object>) dump;
            singleLineOnly = objectKey != null && (SINGLE_LINE_KEYS.contains(objectKey) ||
                                                   "resolution".equals(objectKey) &&
                                                   (!isVariationsOrBinary(map) || writesEveryResolutionOnOneLine()));
            if (block && !map.isEmpty() && !singleLineOnly) {
                boolean doubleLine = blankLines && ("packages".equals(objectKey) || "importers".equals(objectKey) ||
                                                    "snapshots".equals(objectKey) && blankLinesUnderSnapshots ||
                                                    level == 0);
                writeBlockMapping(level, map, compact, doubleLine);
                if (duplicate) {
                    dump = "&ref_" + duplicateIndex + dump;
                }
            } else {
                writeFlowMapping(level, map, singleLineOnly);
                if (duplicate) {
                    dump = "&ref_" + duplicateIndex + " " + dump;
                }
            }
        } else if (dump instanceof List) {
            List<@Nullable Object> list = (List<@Nullable Object>) dump;
            singleLineOnly = objectKey != null && (SINGLE_LINE_KEYS.contains(objectKey) ||
                                                   "resolution".equals(objectKey) && block && !list.isEmpty() &&
                                                   writesEveryResolutionOnOneLine());
            if (block && !list.isEmpty() && !singleLineOnly) {
                writeBlockSequence(level, list, compact);
                if (duplicate) {
                    dump = "&ref_" + duplicateIndex + dump;
                }
            } else {
                writeFlowSequence(level, list);
                if (duplicate) {
                    dump = "&ref_" + duplicateIndex + " " + dump;
                }
            }
        } else if (dump instanceof String) {
            if (!"?".equals(tag)) {
                writeScalar((String) dump, level, iskey, inblock, singleLineOnly);
            }
        } else {
            throw new IllegalArgumentException("unacceptable kind of an object to dump " + dump.getClass());
        }
        if (tag != null && !"?".equals(tag)) {
            String tagStr = tag.startsWith("tag:yaml.org,2002:") ? "!!" + tag.substring(18) : "!<" + tag + ">";
            dump = tagStr + " " + dump;
        }
        return true;
    }

    private static boolean isVariationsOrBinary(Map<String, @Nullable Object> resolution) {
        Object type = resolution.get("type");
        return "variations".equals(type) || "binary".equals(type);
    }
}
