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
package org.openrewrite.yaml;

import org.jspecify.annotations.Nullable;
import org.openrewrite.yaml.tree.Yaml;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/// The lines of a prefix that hold only template actions, such as Helm's `{{- if .Values.enabled }}` and
/// `{{- end }}`. The parser keeps such a line in the prefix of whatever follows it, so the line goes with that element
/// when it is removed, although the block the action opens or closes need not end with the element. The lines a
/// removed element takes with it are moved to what follows it instead, where a block left without content is dropped
/// together with its `end`.
final class TemplateDirectives {

    private TemplateDirectives() {
    }

    /// `DEFINE` opens a block that defines a named template, which is not dropped when empty like an `OPEN` block, as
    /// other templates can still use it.
    enum Kind {
        OPEN, DEFINE, MIDDLE, END, COMMENT, OTHER
    }

    static final class Action {
        final String text;
        final Kind kind;
        final boolean moved;

        private Action(String text, boolean moved) {
            this.text = text;
            this.kind = kindOf(text);
            this.moved = moved;
        }
    }

    /// A line holding only template actions, with `text` ending before the line break and `lineBreak` holding it, so
    /// that a line moved elsewhere keeps its own `\n` or `\r\n`.
    static final class Line {
        final String text;
        final String indent;
        final String lineBreak;
        final List<Action> actions;
        boolean changed;

        private Line(String text, String lineBreak, List<Action> actions) {
            this.text = text;
            int i = 0;
            while (i < text.length() && (text.charAt(i) == ' ' || text.charAt(i) == '\t')) {
                i++;
            }
            this.indent = text.substring(0, i);
            this.lineBreak = lineBreak;
            this.actions = actions;
        }

        private Line moved(Kind... kinds) {
            List<Action> kept = new ArrayList<>(actions.size());
            for (Action action : actions) {
                if (Arrays.asList(kinds).contains(action.kind)) {
                    kept.add(new Action(action.text, true));
                }
            }
            Line line = new Line(text, lineBreak, kept);
            line.changed = changed || kept.size() != actions.size();
            return line;
        }

        private Line indented(String indent) {
            Line line = new Line(indent + text.substring(this.indent.length()), lineBreak, actions);
            line.changed = changed;
            return line;
        }

        String print() {
            if (!changed) {
                return text;
            }
            StringBuilder printed = new StringBuilder(indent);
            for (Action action : actions) {
                printed.append(action.text);
            }
            return printed.toString();
        }
    }

    /// A part of a prefix up to and including a line break, or the rest of the prefix after its last line break.
    private static final class Piece {
        final String text;
        final boolean head;
        final @Nullable Line line;

        Piece(String text, boolean head, @Nullable Line line) {
            this.text = text;
            this.head = head;
            this.line = line;
        }

        String print() {
            if (line == null || !line.changed) {
                return text;
            }
            return line.print() + line.lineBreak;
        }
    }

    /// The template actions that outlive `removed`: those on the lines of its prefix, except comments, and those
    /// inside it that open or close a block that does not end inside it, all with the blocks left without content
    /// dropped. Those that end the line of a key inside it move to the column of `removed`.
    ///
    /// @param atLineStart whether the prefix starts a line, which it does after a block scalar, as the scalar holds
    ///                    the line break; otherwise the prefix starts with the rest of the line before
    static List<Line> survivors(Yaml removed, boolean atLineStart) {
        List<Line> lines = new ArrayList<>();
        for (Piece piece : pieces(removed.getPrefix(), atLineStart)) {
            if (!piece.head && piece.line != null) {
                lines.add(piece.line.moved(Kind.OPEN, Kind.DEFINE, Kind.MIDDLE, Kind.END, Kind.OTHER));
            }
        }
        String column = column(removed.getPrefix());
        for (Piece piece : innerPieces(removed)) {
            if (piece.line != null) {
                Line line = piece.line.moved(Kind.OPEN, Kind.DEFINE, Kind.MIDDLE, Kind.END);
                lines.add(piece.head && column != null ? line.indented(column) : line);
            }
        }
        dropEmptyBlocks(lines);
        lines.removeIf(line -> line.actions.isEmpty());
        return lines;
    }

    /// `prefix` with the `moved` lines put before its own lines, after the rest of the line it starts with, unless it
    /// starts a line itself, and with the blocks that are now without content dropped.
    static String insert(String prefix, boolean atLineStart, List<Line> moved) {
        if (moved.isEmpty()) {
            return prefix;
        }
        List<Piece> pieces = pieces(prefix, atLineStart);
        List<Piece> combined = new ArrayList<>(pieces.size() + moved.size());
        int i = 0;
        String headWithoutLineBreak = null;
        if (!atLineStart) {
            Piece head = pieces.get(0);
            if (head.text.endsWith("\n")) {
                combined.add(head);
            } else {
                headWithoutLineBreak = head.text;
            }
            i = 1;
        }
        int firstMoved = combined.size();
        for (Line line : moved) {
            Line copy = line.moved(Kind.values());
            combined.add(new Piece(copy.print() + copy.lineBreak, false, copy));
        }
        for (; i < pieces.size(); i++) {
            combined.add(pieces.get(i));
        }

        List<Line> lines = new ArrayList<>(combined.size());
        for (Piece piece : combined) {
            if (piece.line != null) {
                lines.add(piece.line);
            }
        }
        dropEmptyBlocks(lines);

        StringBuilder printed = new StringBuilder(prefix.length());
        if (headWithoutLineBreak != null) {
            printed.append(headWithoutLineBreak);
            for (int j = firstMoved; j < combined.size(); j++) {
                Line line = combined.get(j).line;
                if (line != null && !line.actions.isEmpty()) {
                    printed.append(line.lineBreak).append(line.print());
                }
            }
            return printed.toString();
        }
        for (Piece piece : combined) {
            if (piece.line == null || !piece.line.actions.isEmpty()) {
                printed.append(piece.print());
            }
        }
        Piece last = combined.get(combined.size() - 1);
        if (last.line != null && last.line.actions.isEmpty() && !last.text.endsWith("\n")) {
            // the line break before the dropped last line went with it
            return printed.toString().replaceFirst("\r?\n$", "");
        }
        return printed.toString();
    }

    /// `prefix` without its lines that hold only template actions.
    static String withoutLines(String prefix, boolean atLineStart) {
        StringBuilder kept = new StringBuilder(prefix.length());
        for (Piece piece : pieces(prefix, atLineStart)) {
            if (piece.head || piece.line == null) {
                kept.append(piece.text);
            }
        }
        return kept.toString();
    }

    /// `tree` without the lines that hold only template actions in any of its prefixes, and without the template
    /// actions that end the line of a key inside it, so it can be copied into a comment, which Helm would still
    /// render the actions of.
    ///
    /// @param atLineStart whether the prefix of `tree` itself starts a line
    static <Y extends Yaml> Y withoutLines(Y tree, boolean atLineStart) {
        Set<Object> lineStarts = Collections.newSetFromMap(new IdentityHashMap<>());
        if (atLineStart) {
            lineStarts.add(tree);
        }
        //noinspection unchecked
        return (Y) new YamlIsoVisitor<Integer>() {
            @Override
            public Yaml preVisit(Yaml node, Integer p) {
                if (node == tree) {
                    return node.withPrefix(withoutLines(node.getPrefix(), atLineStart));
                }
                StringBuilder kept = new StringBuilder(node.getPrefix().length());
                for (Piece piece : pieces(node.getPrefix(), lineStarts.contains(node))) {
                    if (piece.line == null) {
                        kept.append(piece.text);
                    } else if (piece.head) {
                        kept.append(piece.text.endsWith("\n") ? piece.line.lineBreak : piece.line.indent);
                    }
                }
                return node.withPrefix(kept.toString());
            }

            @Override
            public Yaml.Mapping visitMapping(Yaml.Mapping mapping, Integer p) {
                lineStarts.addAll(afterBlockScalars(mapping.getEntries()));
                return super.visitMapping(mapping, p);
            }

            @Override
            public Yaml.Sequence visitSequence(Yaml.Sequence sequence, Integer p) {
                lineStarts.addAll(afterBlockScalars(sequence.getEntries()));
                return super.visitSequence(sequence, p);
            }
        }.visitNonNull(tree, 0);
    }

    /// The `entries` that follow one ending with a block scalar, which holds the line break, so that their prefix
    /// starts a line.
    static Set<Object> afterBlockScalars(List<?> entries) {
        Set<Object> after = Collections.newSetFromMap(new IdentityHashMap<>());
        for (int i = 1; i < entries.size(); i++) {
            if (TrailingComments.endsWithBlockScalar(entries.get(i - 1))) {
                after.add(entries.get(i));
            }
        }
        return after;
    }

    /// Whether the first line of `prefix`, which starts a line, holds only template actions.
    static boolean startsWithLine(String prefix) {
        return pieces(prefix, true).get(0).line != null;
    }

    private static void dropEmptyBlocks(List<Line> lines) {
        boolean dropped = true;
        while (dropped) {
            dropped = false;
            Line previousLine = null;
            Action previous = null;
            for (Line line : lines) {
                for (Action action : line.actions) {
                    if (action.kind == Kind.COMMENT) {
                        continue;
                    }
                    if (previous != null && (previous.moved || action.moved) && action.kind == Kind.END) {
                        if (previous.kind == Kind.OPEN) {
                            remove(previousLine, previous);
                            remove(line, action);
                            dropped = true;
                        } else if (previous.kind == Kind.MIDDLE) {
                            remove(previousLine, previous);
                            dropped = true;
                        }
                    }
                    if (dropped) {
                        break;
                    }
                    previousLine = line;
                    previous = action;
                }
                if (dropped) {
                    break;
                }
            }
        }
    }

    private static void remove(Line line, Action action) {
        line.actions.remove(action);
        line.changed = true;
    }

    private static List<Piece> pieces(String prefix, boolean atLineStart) {
        List<HelmTemplateScanner.Span> spans = HelmTemplateScanner.scan(prefix);
        List<Piece> pieces = new ArrayList<>();
        int start = 0;
        int span = 0;
        for (int i = 0; i < prefix.length(); i++) {
            while (span < spans.size() && spans.get(span).getEnd() <= i) {
                span++;
            }
            if (prefix.charAt(i) == '\n' && (span == spans.size() || spans.get(span).getStart() > i)) {
                pieces.add(piece(prefix, start, i + 1, !atLineStart && pieces.isEmpty(), spans));
                start = i + 1;
            }
        }
        pieces.add(piece(prefix, start, prefix.length(), !atLineStart && pieces.isEmpty(), spans));
        return pieces;
    }

    private static Piece piece(String prefix, int start, int end, boolean head, List<HelmTemplateScanner.Span> spans) {
        String text = prefix.substring(start, end);
        int contentEnd = end;
        String lineBreak = "\n";
        if (text.endsWith("\r\n")) {
            contentEnd -= 2;
            lineBreak = "\r\n";
        } else if (text.endsWith("\n")) {
            contentEnd--;
        }
        List<Action> actions = new ArrayList<>();
        int i = start;
        for (HelmTemplateScanner.Span span : spans) {
            if (span.getStart() < start || span.getEnd() > contentEnd) {
                continue;
            }
            if (!isBlank(prefix, i, span.getStart())) {
                return new Piece(text, head, null);
            }
            actions.add(new Action(prefix.substring(span.getStart(), span.getEnd()), false));
            i = span.getEnd();
        }
        if (actions.isEmpty() || !isBlank(prefix, i, contentEnd)) {
            return new Piece(text, head, null);
        }
        return new Piece(text, head, new Line(prefix.substring(start, contentEnd), lineBreak, actions));
    }

    private static boolean isBlank(String s, int start, int end) {
        for (int i = start; i < end; i++) {
            char c = s.charAt(i);
            if (c != ' ' && c != '\t') {
                return false;
            }
        }
        return true;
    }

    private static List<Piece> innerPieces(Yaml removed) {
        List<Piece> pieces = new ArrayList<>();
        Set<Object> lineStarts = Collections.newSetFromMap(new IdentityHashMap<>());
        new YamlIsoVisitor<List<Piece>>() {
            @Override
            public Yaml preVisit(Yaml tree, List<Piece> p) {
                if (tree != removed) {
                    p.addAll(pieces(tree.getPrefix(), lineStarts.contains(tree)));
                }
                return tree;
            }

            @Override
            public Yaml.Scalar visitScalar(Yaml.Scalar scalar, List<Piece> p) {
                Line line = actionsOf(scalar.getValue());
                if (line != null) {
                    p.add(new Piece(line.text + line.lineBreak, false, line));
                }
                return super.visitScalar(scalar, p);
            }

            @Override
            public Yaml.Mapping visitMapping(Yaml.Mapping mapping, List<Piece> p) {
                lineStarts.addAll(afterBlockScalars(mapping.getEntries()));
                if (mapping.getOpeningBracePrefix() != null) {
                    p.addAll(pieces(mapping.getOpeningBracePrefix(), false));
                }
                Yaml.Mapping m = super.visitMapping(mapping, p);
                if (mapping.getClosingBracePrefix() != null) {
                    p.addAll(pieces(mapping.getClosingBracePrefix(), false));
                }
                return m;
            }

            @Override
            public Yaml.Sequence visitSequence(Yaml.Sequence sequence, List<Piece> p) {
                lineStarts.addAll(afterBlockScalars(sequence.getEntries()));
                if (sequence.getOpeningBracketPrefix() != null) {
                    p.addAll(pieces(sequence.getOpeningBracketPrefix(), false));
                }
                Yaml.Sequence s = super.visitSequence(sequence, p);
                if (sequence.getClosingBracketPrefix() != null) {
                    p.addAll(pieces(sequence.getClosingBracketPrefix(), false));
                }
                return s;
            }
        }.visit(removed, pieces);
        return pieces;
    }

    /// The template actions inside a scalar, such as the `{{- end }}` in `b: {{ .Values.b }}{{- end }}`, as a line of
    /// their own, so the blocks they open or close are matched with those around the scalar.
    private static @Nullable Line actionsOf(String value) {
        List<Action> actions = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        for (HelmTemplateScanner.Span span : HelmTemplateScanner.scan(value)) {
            String action = value.substring(span.getStart(), span.getEnd());
            actions.add(new Action(action, false));
            text.append(action);
        }
        return actions.isEmpty() ? null : new Line(text.toString(), "\n", actions);
    }

    /// The indentation `prefix` ends with, or `null` when it ends with more than whitespace.
    private static @Nullable String column(String prefix) {
        String column = prefix.substring(prefix.lastIndexOf('\n') + 1);
        return isBlank(column, 0, column.length()) ? column : null;
    }

    /// The kind of block structure `action` makes, from its keyword, the first word after "{{" and an optional "-".
    static Kind kindOf(String action) {
        int i = 2;
        if (i + 1 < action.length() && action.charAt(i) == '-' && isWhitespace(action.charAt(i + 1))) {
            i += 2;
        }
        while (i < action.length() && isWhitespace(action.charAt(i))) {
            i++;
        }
        if (action.startsWith("/*", i)) {
            return Kind.COMMENT;
        }
        int wordEnd = i;
        while (wordEnd < action.length() && (Character.isLetterOrDigit(action.charAt(wordEnd)) || action.charAt(wordEnd) == '_')) {
            wordEnd++;
        }
        switch (action.substring(i, wordEnd)) {
            case "if":
            case "with":
            case "range":
                return Kind.OPEN;
            case "define":
            case "block":
                return Kind.DEFINE;
            case "else":
                return Kind.MIDDLE;
            case "end":
                return Kind.END;
            default:
                return Kind.OTHER;
        }
    }

    private static boolean isWhitespace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r';
    }
}
