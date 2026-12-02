/*
 * Copyright 2023 the original author or authors.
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
package org.openrewrite.ruby;

import org.jspecify.annotations.Nullable;
import org.openrewrite.FileAttributes;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.marker.ImplicitReturn;
import org.openrewrite.java.marker.OmitBraces;
import org.openrewrite.java.marker.OmitParentheses;
import org.openrewrite.java.marker.Semicolon;
import org.openrewrite.java.marker.TrailingComma;
import org.openrewrite.java.tree.*;
import org.openrewrite.marker.Markers;
import org.openrewrite.ruby.internal.PrismSource;
import org.openrewrite.ruby.internal.RubyLocalBindings;
import org.openrewrite.ruby.internal.StringUtils;
import org.openrewrite.ruby.marker.*;
import org.openrewrite.ruby.tree.Rb;
import org.openrewrite.ruby.tree.RubySpace;
import org.ruby_lang.prism.AbstractNodeVisitor;
import org.ruby_lang.prism.Nodes;
import org.ruby_lang.prism.ParseResult;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Supplier;

import static java.util.Collections.*;
import static java.util.Objects.requireNonNull;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.java.tree.Space.EMPTY;

/**
 * Maps Prism's byte-offset AST onto the {@code Rb}/{@code J} LST. Prism gives every node an exact
 * span but no comments and no token-level positions, so whitespace, comments and keywords are still
 * re-lexed from the source with a linear cursor — now anchored to node offsets rather than guessed.
 */
public class RubyParserVisitor extends AbstractNodeVisitor<J> {
    private final Path sourcePath;

    @Nullable
    private final FileAttributes fileAttributes;

    private final PrismSource src;
    private final String source;
    private final boolean charsetBomMarked;

    private int cursor = 0;
    private int heredocBodyDepth = 0;
    private final RubyLocalBindings localBindings;

    /**
     * Heredoc markers seen on the current line whose bodies have not been reached yet. The bodies
     * live outside the parent node's span, so the linear cursor claims them the first time it
     * crosses a newline.
     */
    private Deque<PendingHeredoc> pendingHeredocs = new ArrayDeque<>();

    /**
     * A heredoc's body is only known once the cursor reaches it, which is after the LST node has
     * already been placed in the tree, so the completed values are folded in by a final pass.
     * Keyed by id rather than identity, because the placeholder in the tree may have been copied
     * (e.g. re-prefixed) since it was queued.
     */
    private Map<UUID, Rb.Heredoc> finalizedHeredocs = new HashMap<>();

    public RubyParserVisitor(Path sourcePath, @Nullable FileAttributes fileAttributes, PrismSource src,
                             boolean charsetBomMarked) {
        this.sourcePath = sourcePath;
        this.fileAttributes = fileAttributes;
        this.src = src;
        this.source = src.getText();
        this.charsetBomMarked = charsetBomMarked;
        this.localBindings = new RubyLocalBindings(src.getCharset());
    }

    private static final class PendingHeredoc {
        final Rb.Heredoc placeholder;
        final String id;
        final boolean squiggly;
        final Nodes.Node[] parts;
        final RubyLocalBindings.Context localContext;

        /**
         * {@code <<~} and {@code <<-} accept an indented terminator; a plain {@code <<ID} requires
         * it at column 0.
         */
        final boolean indentable;

        PendingHeredoc(Rb.Heredoc placeholder, String id, boolean squiggly, boolean indentable,
                       Nodes.Node[] parts, RubyLocalBindings.Context localContext) {
            this.placeholder = placeholder;
            this.id = id;
            this.squiggly = squiggly;
            this.parts = parts;
            this.localContext = localContext;
            this.indentable = indentable;
        }
    }

    @Override
    protected J defaultVisit(Nodes.Node node) {
        throw new UnsupportedOperationException(String.format(
                "Prism node type %s is not yet implemented (%s at offset %d)",
                node.getClass().getSimpleName(), sourcePath, charStart(node)));
    }

    public Rb.CompilationUnit visitProgram(ParseResult result) {
        Nodes.ProgramNode program = (Nodes.ProgramNode) result.value;
        localBindings.expect(program);
        Rb.CompilationUnit cu = (Rb.CompilationUnit) inLocalScope(
                program == null ? new byte[0][] : program.locals, LocalScope.Kind.Program, 0, null,
                () -> program(result));
        return localBindings.finish(cu);
    }

    private J inLocalScope(byte[][] locals, LocalScope.Kind kind, int start, Nodes.@Nullable Node parameters,
                           Supplier<J> parse) {
        localBindings.enter(locals, kind, start, parameters);
        J result;
        try {
            result = parse.get();
        } catch (Throwable t) {
            localBindings.abort();
            throw t;
        }
        return localBindings.leave(result);
    }

    private Rb.CompilationUnit program(ParseResult result) {
        Nodes.ProgramNode program = (Nodes.ProgramNode) result.value;
        Space prefix = whitespace();
        List<JRightPadded<Statement>> statements = program == null ?
                emptyList() : statements(program.statements);
        Space eof = whitespace();
        // Prism stops at `__END__` and reports the rest as the data section, which the cursor is
        // now sitting on. Its own end offset can run past the source, so the text is taken from
        // the cursor to the end rather than from the reported span.
        Rb.DataSection dataSection = result.dataLocation == null ? null :
                new Rb.DataSection(randomId(), EMPTY, Markers.EMPTY, source.substring(cursor));
        if (dataSection != null) {
            cursor = source.length();
        }
        Rb.CompilationUnit cu = new Rb.CompilationUnit(
                randomId(),
                prefix,
                Markers.EMPTY,
                sourcePath,
                fileAttributes,
                src.getCharset().name(),
                charsetBomMarked,
                null,
                statements,
                eof,
                dataSection
        );
        if (finalizedHeredocs.isEmpty()) {
            return cu;
        }
        return (Rb.CompilationUnit) new RubyIsoVisitor<Integer>() {
            @Override
            public Rb.Heredoc visitHeredoc(Rb.Heredoc heredoc, Integer p) {
                Rb.Heredoc finalized = finalizedHeredocs.get(heredoc.getId());
                Rb.Heredoc h = finalized == null ? heredoc :
                        heredoc.withValue(finalized.getValue()).withEnd(finalized.getEnd()).withParts(finalized.getParts());
                return super.visitHeredoc(h, p);
            }
        }.visitNonNull(cu, 0);
    }

    // ------------------------------------------------------------------ offsets

    private int charStart(Nodes.Node node) {
        return src.charOffset(node.startOffset);
    }

    private int charEnd(Nodes.Node node) {
        return src.charOffset(node.endOffset());
    }

    private String text(Nodes.Node node) {
        return source.substring(charStart(node), charEnd(node));
    }

    /**
     * Prism hands back constant-pool and unescaped bytes in the source's own encoding, so they have
     * to be decoded with the same charset the byte offsets were built from.
     */
    private String str(byte[] bytes) {
        return new String(bytes, src.getCharset());
    }

    /**
     * Consumes whitespace and comments and asserts that the cursor then sits exactly on the node's
     * start, so a desync fails here rather than corrupting everything downstream.
     */
    private Space prefix(Nodes.Node node) {
        Space space = whitespace();
        int expected = charStart(node);
        if (cursor != expected) {
            throw new IllegalStateException(String.format(
                    "Cursor desync in %s: expected to be at offset %d (start of %s) but was at %d. " +
                    "Source at cursor: |%s|",
                    sourcePath, expected, node.getClass().getSimpleName(), cursor,
                    source.substring(Math.max(0, cursor - 20), Math.min(source.length(), cursor + 20))));
        }
        return space;
    }

    // ------------------------------------------------------------------ cursor

    private Space whitespace() {
        int next = indexOfNextNonWhitespace(cursor);
        if (!pendingHeredocs.isEmpty()) {
            int newline = source.indexOf('\n', cursor);
            if (newline >= 0 && newline < next) {
                String before = source.substring(cursor, newline + 1);
                cursor = newline + 1;
                flushHeredocs();
                int after = cursor;
                whitespace();
                return RubySpace.format(before + source.substring(after, cursor));
            }
        }
        Space space = RubySpace.format(source, cursor, next);
        cursor = next;
        return space;
    }

    private void flushHeredocs() {
        while (!pendingHeredocs.isEmpty()) {
            PendingHeredoc pending = pendingHeredocs.poll();
            int bodyStart = cursor;
            List<J> parts = pending.parts.length == 0 ? null : heredocParts(pending);
            int terminator = indexOfHeredocTerminator(cursor, pending.id, pending.indentable);
            if (parts != null && cursor < terminator) {
                parts.add(heredocText(source.substring(cursor, terminator)));
            }
            String body = source.substring(bodyStart, terminator);
            cursor = terminator + pending.id.length();

            Rb.Heredoc heredoc = pending.placeholder.withValue(new J.Literal(
                    randomId(),
                    EMPTY,
                    Markers.EMPTY,
                    pending.squiggly ? org.openrewrite.internal.StringUtils.trimIndentPreserveCRLF(body) : body,
                    body,
                    null,
                    JavaType.Primitive.String
            ));

            // When another heredoc body follows on the next line, this heredoc's trailing space is
            // just the newline that closes its terminator line.
            Space end;
            if (pendingHeredocs.isEmpty() && heredocBodyDepth == 0) {
                end = whitespace();
            } else {
                int newline = source.indexOf('\n', cursor);
                int stop = newline < 0 ? source.length() : newline + 1;
                end = RubySpace.format(source, cursor, stop);
                cursor = stop;
            }

            finalizedHeredocs.put(pending.placeholder.getId(), heredoc.withEnd(end).withParts(parts));
        }
    }

    private List<J> heredocParts(PendingHeredoc pending) {
        // Bodies opened inside an interpolation must drain before later bodies on the outer line.
        Deque<PendingHeredoc> outer = pendingHeredocs;
        pendingHeredocs = new ArrayDeque<>();
        heredocBodyDepth++;
        try {
            return localBindings.inContext(pending.localContext, () -> {
                List<J> parts = new ArrayList<>();
                for (Nodes.Node part : pending.parts) {
                    if (cursor < charStart(part)) {
                        heredocText(parts, charStart(part));
                    }
                    if (part instanceof Nodes.StringNode && !pendingHeredocs.isEmpty()) {
                        heredocText(parts, charEnd(part));
                    } else {
                        parts.add(interpolatedPart(part));
                    }
                }
                return parts;
            });
        } finally {
            heredocBodyDepth--;
            pendingHeredocs = outer;
        }
    }

    private void heredocText(List<J> parts, int end) {
        int newline = source.indexOf('\n', cursor);
        if (!pendingHeredocs.isEmpty() && newline >= 0 && newline < end) {
            parts.add(heredocText(source.substring(cursor, newline + 1)));
            cursor = newline + 1;
            flushHeredocs();
        }
        if (cursor < end) {
            parts.add(heredocText(source.substring(cursor, end)));
            cursor = end;
        }
    }

    private J.Literal heredocText(String text) {
        return new J.Literal(randomId(), EMPTY, Markers.EMPTY, text, text, null, JavaType.Primitive.String);
    }

    /**
     * A heredoc closes on a line that holds nothing but the terminator: leading blanks are allowed
     * only for the indentable {@code <<~}/{@code <<-} forms, and nothing at all may follow the id.
     * Returns the offset of the id itself.
     */
    private int indexOfHeredocTerminator(int from, String id, boolean indentable) {
        for (int lineStart = from; lineStart <= source.length(); ) {
            int newline = source.indexOf('\n', lineStart);
            int lineEnd = newline < 0 ? source.length() : newline;
            if (lineEnd > lineStart && source.charAt(lineEnd - 1) == '\r') {
                lineEnd--;
            }
            // Match from the end of the line: quoted identifiers may themselves begin with
            // whitespace (or be empty), so skipping indentation first would consume the id.
            int candidate = lineEnd - id.length();
            if (candidate >= lineStart && source.startsWith(id, candidate)) {
                int prefixEnd = lineStart;
                if (indentable) {
                    while (prefixEnd < candidate &&
                           (source.charAt(prefixEnd) == ' ' || source.charAt(prefixEnd) == '\t')) {
                        prefixEnd++;
                    }
                }
                if (prefixEnd == candidate) {
                    return candidate;
                }
            }
            if (newline < 0) {
                break;
            }
            lineStart = newline + 1;
        }
        throw new IllegalStateException("Unterminated heredoc <<" + id + " in " + sourcePath);
    }

    private Space sourceBefore(String untilDelim) {
        return peekWhitespace(0, (n, before) -> {
            if (source.startsWith(untilDelim, cursor)) {
                cursor += untilDelim.length();
                return before;
            }
            return null;
        }).orElse(EMPTY);
    }

    private <T, U> Optional<U> peekWhitespace(T t, BiFunction<T, Space, U> conditional) {
        int cursorBefore = cursor;
        Deque<PendingHeredoc> heredocsBefore = new ArrayDeque<>(pendingHeredocs);
        Map<UUID, Rb.Heredoc> finalizedBefore = finalizedHeredocs.isEmpty() ?
                emptyMap() : new HashMap<>(finalizedHeredocs);
        U converted = conditional.apply(t, whitespace());
        if (converted != null) {
            return Optional.of(converted);
        }
        cursor = cursorBefore;
        pendingHeredocs = heredocsBefore;
        finalizedHeredocs = finalizedBefore.isEmpty() && finalizedHeredocs.isEmpty() ?
                finalizedHeredocs : new HashMap<>(finalizedBefore);
        return Optional.empty();
    }

    /**
     * Consumes everything up to {@code to} as prefix without scanning for comments. Used inside
     * string literals, where {@code #} starts an interpolation rather than a comment and where the
     * exact span of every part is already known.
     */
    private Space prefixTo(int to) {
        Space space = RubySpace.format(source, cursor, to);
        cursor = to;
        return space;
    }

    private boolean skip(@Nullable String token) {
        if (token != null && source.startsWith(token, cursor)) {
            cursor += token.length();
            return true;
        }
        return false;
    }

    private boolean peekKeyword(String keyword) {
        return peekKeywordAt(keyword, cursor);
    }

    private boolean peekKeywordAt(String keyword, int at) {
        if (!source.startsWith(keyword, at)) {
            return false;
        }
        int after = at + keyword.length();
        return after >= source.length() || !Character.isJavaIdentifierPart(source.charAt(after));
    }

    /**
     * A parameter or argument list is written on the same line as the name it follows; a `(` that
     * starts the next line opens a new expression (`def offset` / `(page - 1) * per_page`) and must
     * not be adopted as an empty list.
     */
    private boolean sameLineAs(int from) {
        return cursor <= from || source.lastIndexOf('\n', cursor - 1) < from;
    }

    private int indexOfNextNonWhitespace(int from) {
        boolean inMultiLineComment = false;
        boolean inSingleLineComment = false;

        int length = source.length();
        int i = from;
        for (; i < length; i++) {
            char current = source.charAt(i);
            if (inSingleLineComment) {
                inSingleLineComment = current != '\n';
                continue;
            } else if (current == '#') {
                // deliberately does not skip the next character: an empty `#` comment line
                // would otherwise swallow the newline and take the following line with it
                inSingleLineComment = true;
                continue;
            } else if (length > i + 1) {
                if (i == 0 || i == source.length() - "=end".length() ||
                    source.charAt(i - 1) == '\n') {
                    if (source.startsWith("=begin", i)) {
                        inMultiLineComment = true;
                        i++;
                        continue;
                    } else if (source.startsWith("=end", i)) {
                        inMultiLineComment = false;
                        i += "=end".length() - 1; // the loop increment adds another 1
                        continue;
                    }
                }
            }
            if (!inMultiLineComment && !Character.isWhitespace(current)) {
                char next = i < source.length() - 1 ? source.charAt(i + 1) : '\0';
                // line continuations count as whitespace in Ruby
                if (current != '\\' || !(next == '\n' || next == '\r')) {
                    break;
                }
            }
        }
        return i;
    }

    // ------------------------------------------------------------------ padding

    private <T> JRightPadded<T> padRight(T tree, Space right) {
        return new JRightPadded<>(tree, right, Markers.EMPTY);
    }

    private <T> JLeftPadded<T> padLeft(Space left, T tree) {
        return new JLeftPadded<>(left, tree, Markers.EMPTY);
    }

    private Space maybeTrailingComma(AtomicReference<Markers> markers, @Nullable String after) {
        return peekWhitespace(0, (n, next) -> {
            if (cursor < source.length() && source.charAt(cursor) == ',') {
                cursor++;
                markers.set(markers.get().add(new TrailingComma(randomId(),
                        after == null ? EMPTY : sourceBefore(after))));
                return next;
            } else if (after != null) {
                skip(after);
                return next;
            }
            return null;
        }).orElse(EMPTY);
    }

    // ------------------------------------------------------------------ conversion entry points

    private J convert(Nodes.Node node) {
        return node.accept(this);
    }

    private Expression convertExpression(Nodes.@Nullable Node node) {
        if (node == null) {
            return new J.Empty(randomId(), EMPTY, Markers.EMPTY);
        }
        J j = convert(node);
        return j instanceof Expression ? (Expression) j :
                new Rb.StatementExpression(randomId(), (Statement) j);
    }

    private Statement convertStatement(Nodes.@Nullable Node node) {
        if (node == null) {
            return new J.Empty(randomId(), EMPTY, Markers.EMPTY);
        }
        J j = convert(node);
        return j instanceof Statement ? (Statement) j :
                new Rb.ExpressionStatement(randomId(), (Expression) j);
    }

    private TypeTree convertTypeTree(Nodes.@Nullable Node node) {
        return asTypeTree(convertExpression(node));
    }

    private TypeTree asTypeTree(J j) {
        return j instanceof TypeTree ? (TypeTree) j :
                new Rb.ExpressionTypeTree(randomId(), j.getPrefix(), Markers.EMPTY, j.withPrefix(EMPTY));
    }

    private List<JRightPadded<Statement>> statements(Nodes.@Nullable StatementsNode statements) {
        List<JRightPadded<Statement>> converted = new ArrayList<>(
                statements == null ? 0 : statements.body.length);
        if (statements != null) {
            for (Nodes.Node statement : statements.body) {
                emptySeparators(converted);
                converted.add(separated(convertStatement(statement)));
            }
        }
        emptySeparators(converted);
        return converted;
    }

    /**
     * @return The statements as a single {@link Statement}, collapsing to the sole statement when
     * there is exactly one so that the common case does not gain a synthetic block. A `;` anywhere
     * in the list keeps the block, because only a right-padded statement can carry the separator.
     */
    private Statement bodyStatement(Nodes.@Nullable StatementsNode statements) {
        List<JRightPadded<Statement>> converted = statements(statements);
        if (converted.isEmpty()) {
            return new J.Empty(randomId(), EMPTY, Markers.EMPTY);
        }
        JRightPadded<Statement> only = converted.get(0);
        if (converted.size() == 1 && only.getAfter().isEmpty() && only.getMarkers().getMarkers().isEmpty()) {
            return only.getElement();
        }
        return new J.Block(randomId(), EMPTY, Markers.EMPTY, JRightPadded.build(false),
                converted, EMPTY);
    }

    private Expression bodyExpression(Nodes.@Nullable StatementsNode statements) {
        Statement statement = bodyStatement(statements);
        return statement instanceof Expression ? (Expression) statement :
                new Rb.StatementExpression(randomId(), statement);
    }

    private List<JRightPadded<Statement>> bodyStatements(Nodes.@Nullable Node body) {
        if (body instanceof Nodes.StatementsNode) {
            return statements((Nodes.StatementsNode) body);
        }
        List<JRightPadded<Statement>> converted = new ArrayList<>(1);
        emptySeparators(converted);
        if (body != null) {
            converted.add(separated(convertStatement(body)));
            emptySeparators(converted);
        }
        return converted;
    }

    /**
     * A `;` after a statement rides on that statement's right padding as a {@link Semicolon}
     * marker, with the space in front of it as the padding's suffix.
     */
    private JRightPadded<Statement> separated(Statement statement) {
        return peekWhitespace(statement, (s, before) -> {
            if (!source.startsWith(";", cursor)) {
                return null;
            }
            cursor++;
            return padRight(s, before).withMarkers(Markers.EMPTY.add(new Semicolon(randomId())));
        }).orElseGet(() -> padRight(statement, EMPTY));
    }

    /**
     * A `;` with no statement in front of it — after a `def`/`class`/`if` header, or doubled up as
     * in {@code a;;b} — becomes a {@link J.Empty} statement carrying the {@link Semicolon} marker,
     * so that the statement list still accounts for every byte.
     */
    private void emptySeparators(List<JRightPadded<Statement>> into) {
        while (true) {
            Optional<JRightPadded<Statement>> separator = peekWhitespace(0, (n, before) -> {
                if (!source.startsWith(";", cursor)) {
                    return null;
                }
                cursor++;
                return padRight((Statement) new J.Empty(randomId(), before, Markers.EMPTY), EMPTY)
                        .withMarkers(Markers.EMPTY.add(new Semicolon(randomId())));
            });
            if (!separator.isPresent()) {
                return;
            }
            into.add(separator.get());
        }
    }

    /**
     * A {@code do ... end}, {@code class ... end} or {@code def ... end} body: the whitespace before
     * the first statement is the block's prefix and the whitespace before the terminator is its end.
     */
    private J.Block keywordBlock(Nodes.@Nullable Node body, String terminator) {
        Space prefix = whitespace();
        List<JRightPadded<Statement>> statements = bodyStatements(body);
        return new J.Block(randomId(), prefix, Markers.EMPTY, JRightPadded.build(false),
                statements, sourceBefore(terminator));
    }

    private J.Identifier identifier(String name) {
        return new J.Identifier(randomId(), sourceBefore(name), Markers.EMPTY, emptyList(), name,
                null, null);
    }

    private J.Identifier identifier(Nodes.Node node) {
        Space prefix = prefix(node);
        String name = text(node);
        cursor = charEnd(node);
        return localBindings.bind(new J.Identifier(randomId(), prefix, Markers.EMPTY, emptyList(), name, null, null), node);
    }

    // ------------------------------------------------------------------ literals

    @Override
    public J visitIntegerNode(Nodes.IntegerNode node) {
        Space prefix = prefix(node);
        String valueSource = text(node);
        cursor = charEnd(node);
        return new J.Literal(randomId(), prefix, Markers.EMPTY, node.value, valueSource, null,
                JavaType.Primitive.Long);
    }

    @Override
    public J visitFloatNode(Nodes.FloatNode node) {
        Space prefix = prefix(node);
        String valueSource = text(node);
        cursor = charEnd(node);
        return new J.Literal(randomId(), prefix, Markers.EMPTY, node.value, valueSource, null,
                JavaType.Primitive.Float);
    }

    @Override
    public J visitTrueNode(Nodes.TrueNode node) {
        return new J.Literal(randomId(), prefix(node), Markers.EMPTY, true, skipText(node), null,
                JavaType.Primitive.Boolean);
    }

    @Override
    public J visitFalseNode(Nodes.FalseNode node) {
        return new J.Literal(randomId(), prefix(node), Markers.EMPTY, false, skipText(node), null,
                JavaType.Primitive.Boolean);
    }

    private String skipText(Nodes.Node node) {
        String text = text(node);
        cursor = charEnd(node);
        return text;
    }

    @Override
    public J visitNilNode(Nodes.NilNode node) {
        return identifier(node);
    }

    @Override
    public J visitSelfNode(Nodes.SelfNode node) {
        return identifier(node);
    }

    @Override
    public J visitSourceEncodingNode(Nodes.SourceEncodingNode node) {
        return identifier(node);
    }

    @Override
    public J visitSourceFileNode(Nodes.SourceFileNode node) {
        return identifier(node);
    }

    @Override
    public J visitSourceLineNode(Nodes.SourceLineNode node) {
        return identifier(node);
    }

    @Override
    public J visitImaginaryNode(Nodes.ImaginaryNode node) {
        return new Rb.NumericDomain(
                randomId(),
                prefix(node),
                Markers.EMPTY,
                padRight(convertExpression(node.numeric), sourceBefore("i")),
                Rb.NumericDomain.Domain.Complex,
                null
        );
    }

    @Override
    public J visitRationalNode(Nodes.RationalNode node) {
        Space prefix = prefix(node);
        int numeratorEnd = charEnd(node) - 1;
        J.Literal numerator = new J.Literal(randomId(), EMPTY, Markers.EMPTY, node.numerator,
                source.substring(cursor, numeratorEnd), null, JavaType.Primitive.Long);
        cursor = numeratorEnd;
        return new Rb.NumericDomain(
                randomId(),
                prefix,
                Markers.EMPTY,
                padRight(numerator, sourceBefore("r")),
                Rb.NumericDomain.Domain.Rational,
                null
        );
    }

    @Override
    public J visitBackReferenceReadNode(Nodes.BackReferenceReadNode node) {
        return identifier(node);
    }

    @Override
    public J visitNumberedReferenceReadNode(Nodes.NumberedReferenceReadNode node) {
        return identifier(node);
    }

    @Override
    public J visitItLocalVariableReadNode(Nodes.ItLocalVariableReadNode node) {
        return identifier(node);
    }

    // ------------------------------------------------------------------ strings

    /**
     * A heredoc's own span covers only its {@code <<~ID} marker; the body sits further down the
     * file and is claimed later by {@link #flushHeredocs()}.
     */
    private boolean isHeredocMarker(Nodes.Node node) {
        String text = text(node);
        if (!text.startsWith("<<")) {
            return false;
        }
        int i = 2;
        if (i < text.length() && (text.charAt(i) == '~' || text.charAt(i) == '-')) {
            i++;
        }
        if (i < text.length() && (text.charAt(i) == '"' || text.charAt(i) == '\'' || text.charAt(i) == '`')) {
            char quote = text.charAt(i++);
            // Prism has already recognized the string node. Quoted heredoc identifiers allow
            // any characters except the matching quote and a newline, including an empty id.
            while (i < text.length() && text.charAt(i) != quote &&
                   text.charAt(i) != '\r' && text.charAt(i) != '\n') {
                i++;
            }
            return i == text.length() - 1 && text.charAt(i) == quote;
        }
        int idStart = i;
        while (i < text.length() && (Character.isLetterOrDigit(text.charAt(i)) || text.charAt(i) == '_')) {
            i++;
        }
        if (i == idStart) {
            return false;
        }
        return i == text.length();
    }

    private Rb.Heredoc heredoc(Nodes.Node node) {
        Space prefix = prefix(node);
        String marker = text(node);
        cursor = charEnd(node);

        int i = 2;
        boolean squiggly = marker.charAt(i) == '~';
        boolean indentable = squiggly || marker.charAt(i) == '-';
        if (indentable) {
            i++;
        }
        String id = marker.substring(i);
        if (!id.isEmpty() && (id.charAt(0) == '"' || id.charAt(0) == '\'' || id.charAt(0) == '`')) {
            id = id.substring(1, id.length() - 1);
        }

        Rb.Heredoc placeholder = new Rb.Heredoc(randomId(), prefix, Markers.EMPTY, marker, id,
                new J.Literal(randomId(), EMPTY, Markers.EMPTY, "", "", null, JavaType.Primitive.String),
                EMPTY);
        Nodes.Node[] parts = node instanceof Nodes.InterpolatedStringNode ?
                ((Nodes.InterpolatedStringNode) node).parts : node instanceof Nodes.InterpolatedXStringNode ?
                ((Nodes.InterpolatedXStringNode) node).parts : new Nodes.Node[0];
        if (Arrays.stream(parts).allMatch(part -> part instanceof Nodes.StringNode)) {
            parts = new Nodes.Node[0];
        }
        pendingHeredocs.add(new PendingHeredoc(placeholder, id, squiggly, indentable, parts, localBindings.capture()));
        return placeholder;
    }

    @Override
    public J visitStringNode(Nodes.StringNode node) {
        if (isHeredocMarker(node)) {
            return heredoc(node);
        }
        return stringLiteral(node, str(node.unescaped));
    }

    private J.Literal stringLiteral(Nodes.Node node, String value) {
        Space prefix = prefix(node);
        String valueSource = text(node);
        cursor = charEnd(node);
        // `?A` is a one-character string whose source has no delimiters, which nothing else about
        // the literal records
        Markers markers = valueSource.startsWith("?") ?
                Markers.EMPTY.add(new CharacterLiteral(randomId())) : Markers.EMPTY;
        return new J.Literal(randomId(), prefix, markers, value, valueSource, null,
                JavaType.Primitive.String);
    }

    @Override
    public J visitInterpolatedStringNode(Nodes.InterpolatedStringNode node) {
        if (isHeredocMarker(node)) {
            return heredoc(node);
        }
        return interpolated(node, node.parts, emptyList());
    }

    @Override
    public J visitInterpolatedXStringNode(Nodes.InterpolatedXStringNode node) {
        if (isHeredocMarker(node)) {
            return heredoc(node);
        }
        return interpolated(node, node.parts, emptyList());
    }

    @Override
    public J visitXStringNode(Nodes.XStringNode node) {
        if (isHeredocMarker(node)) {
            return heredoc(node);
        }
        Space prefix = prefix(node);
        String delimiter = readDelimiter(charStart(node));
        String text = text(node);
        String inner = text.substring(delimiter.length(),
                text.length() - StringUtils.endDelimiter(delimiter).length());
        cursor = charEnd(node);
        return new Rb.ComplexString(
                randomId(),
                prefix,
                Markers.EMPTY,
                delimiter,
                JContainer.build(singletonList(padRight(new J.Literal(randomId(), EMPTY, Markers.EMPTY,
                        str(node.unescaped), inner, null, JavaType.Primitive.String), EMPTY))),
                emptyList()
        );
    }

    @Override
    public J visitRegularExpressionNode(Nodes.RegularExpressionNode node) {
        return regularExpression(node, str(node.unescaped), regexpOptions(node));
    }

    @Override
    public J visitMatchLastLineNode(Nodes.MatchLastLineNode node) {
        return regularExpression(node, str(node.unescaped), regexpOptions(node));
    }

    private J regularExpression(Nodes.Node node, String value, List<Rb.ComplexString.RegexpOptions> options) {
        Space prefix = prefix(node);
        String delimiter = readDelimiter(charStart(node));
        String text = text(node);
        String endDelimiter = StringUtils.endDelimiter(delimiter);
        String inner = text.substring(delimiter.length(),
                text.length() - options.size() - endDelimiter.length());
        cursor = charEnd(node);
        return new Rb.ComplexString(
                randomId(),
                prefix,
                Markers.EMPTY,
                delimiter,
                JContainer.build(singletonList(padRight(new J.Literal(randomId(), EMPTY, Markers.EMPTY,
                        value, inner, null, JavaType.Primitive.String), EMPTY))),
                options
        );
    }

    @Override
    public J visitInterpolatedRegularExpressionNode(Nodes.InterpolatedRegularExpressionNode node) {
        return interpolated(node, node.parts, regexpOptions(node));
    }

    @Override
    public J visitInterpolatedMatchLastLineNode(Nodes.InterpolatedMatchLastLineNode node) {
        return interpolated(node, node.parts, regexpOptions(node));
    }

    private List<Rb.ComplexString.RegexpOptions> regexpOptions(Nodes.RegularExpressionNode node) {
        return regexpOptions(node, node.isIgnoreCase(), node.isExtended(), node.isMultiLine(),
                node.isOnce(), node.isEucJp(), node.isAscii8bit(), node.isWindows31j(), node.isUtf8());
    }

    private List<Rb.ComplexString.RegexpOptions> regexpOptions(Nodes.MatchLastLineNode node) {
        return regexpOptions(node, node.isIgnoreCase(), node.isExtended(), node.isMultiLine(),
                node.isOnce(), node.isEucJp(), node.isAscii8bit(), node.isWindows31j(), node.isUtf8());
    }

    private List<Rb.ComplexString.RegexpOptions> regexpOptions(Nodes.InterpolatedRegularExpressionNode node) {
        return regexpOptions(node, node.isIgnoreCase(), node.isExtended(), node.isMultiLine(),
                node.isOnce(), node.isEucJp(), node.isAscii8bit(), node.isWindows31j(), node.isUtf8());
    }

    private List<Rb.ComplexString.RegexpOptions> regexpOptions(Nodes.InterpolatedMatchLastLineNode node) {
        return regexpOptions(node, node.isIgnoreCase(), node.isExtended(), node.isMultiLine(),
                node.isOnce(), node.isEucJp(), node.isAscii8bit(), node.isWindows31j(), node.isUtf8());
    }

    /**
     * The regexp option characters have no location in Prism, so only their count comes from the
     * flags; the characters themselves are read back from the tail of the node in source order.
     */
    private List<Rb.ComplexString.RegexpOptions> regexpOptions(Nodes.Node node, boolean... flags) {
        int count = 0;
        for (boolean flag : flags) {
            if (flag) {
                count++;
            }
        }
        if (count == 0) {
            return emptyList();
        }
        String options = source.substring(charEnd(node) - count, charEnd(node));
        List<Rb.ComplexString.RegexpOptions> mapped = new ArrayList<>(count);
        for (int i = 0; i < options.length(); i++) {
            switch (options.charAt(i)) {
                case 'x':
                    mapped.add(Rb.ComplexString.RegexpOptions.Extended);
                    break;
                case 'i':
                    mapped.add(Rb.ComplexString.RegexpOptions.IgnoreCase);
                    break;
                case 'm':
                    mapped.add(Rb.ComplexString.RegexpOptions.Multiline);
                    break;
                case 'j':
                    mapped.add(Rb.ComplexString.RegexpOptions.Java);
                    break;
                case 'o':
                    mapped.add(Rb.ComplexString.RegexpOptions.Once);
                    break;
                case 'n':
                    mapped.add(Rb.ComplexString.RegexpOptions.None);
                    break;
                case 'e':
                    mapped.add(Rb.ComplexString.RegexpOptions.EUCJPEncoding);
                    break;
                case 's':
                    mapped.add(Rb.ComplexString.RegexpOptions.SJISEncoding);
                    break;
                case 'u':
                    mapped.add(Rb.ComplexString.RegexpOptions.UTF8Encoding);
                    break;
                default:
                    throw new UnsupportedOperationException("Unknown regexp option " + options.charAt(i));
            }
        }
        return mapped;
    }

    /**
     * Reads the opening delimiter of a string-like literal at {@code at}: a single quote character,
     * or a percent literal such as {@code %r{} or {@code %[}.
     */
    private String readDelimiter(int at) {
        char c = source.charAt(at);
        if (c == '%') {
            char kind = source.charAt(at + 1);
            switch (kind) {
                case 'q':
                case 'Q':
                case 'w':
                case 'W':
                case 'i':
                case 'I':
                case 's':
                case 'x':
                case 'r':
                    return source.substring(at, at + 3);
                default:
                    return source.substring(at, at + 2);
            }
        }
        return source.substring(at, at + 1);
    }

    /**
     * Prism represents implicitly concatenated adjacent literals ({@code 'a' 'b'}) with the same
     * node type as a single interpolated literal. They are told apart by where the first part
     * starts: a concatenation's first part begins with its own opening delimiter, at the very start
     * of the parent, while an interpolation's first part begins after the parent's delimiter.
     */
    private J interpolated(Nodes.Node node, Nodes.Node[] parts,
                           List<Rb.ComplexString.RegexpOptions> options) {
        if (parts.length > 1 && charStart(parts[0]) == charStart(node)) {
            Space prefix = prefix(node);
            Expression combined = convertExpression(parts[0]);
            for (int i = 1; i < parts.length; i++) {
                Space beforeOperator = whitespace();
                combined = new Rb.Binary(
                        randomId(),
                        combined.getPrefix(),
                        Markers.EMPTY,
                        combined.withPrefix(EMPTY),
                        padLeft(beforeOperator, Rb.Binary.Type.ImplicitStringConcatenation),
                        convertExpression(parts[i]),
                        null
                );
            }
            return combined.withPrefix(prefix);
        }

        Space prefix = prefix(node);
        String delimiter = readDelimiter(cursor);
        skip(delimiter);
        List<JRightPadded<J>> converted = new ArrayList<>(parts.length);
        for (Nodes.Node part : parts) {
            converted.add(padRight(interpolatedPart(part), EMPTY));
        }
        skip(StringUtils.endDelimiter(delimiter));
        cursor = charEnd(node);
        return new Rb.ComplexString(randomId(), prefix, Markers.EMPTY, delimiter,
                JContainer.build(converted), options);
    }

    private J interpolatedPart(Nodes.Node part) {
        if (part instanceof Nodes.StringNode) {
            // The raw source slice preserves escapes exactly as written. It must not be scanned for
            // whitespace because a segment can legitimately begin with a newline.
            Space prefix = prefixTo(charStart(part));
            String valueSource = text(part);
            cursor = charEnd(part);
            return new J.Literal(randomId(), prefix, Markers.EMPTY,
                    str(((Nodes.StringNode) part).unescaped), valueSource, null,
                    JavaType.Primitive.String);
        }
        return convert(part);
    }

    @Override
    public J visitEmbeddedStatementsNode(Nodes.EmbeddedStatementsNode node) {
        prefixTo(charStart(node));
        skip("#{");
        J tree = node.statements == null ?
                new J.Empty(randomId(), EMPTY, Markers.EMPTY) :
                bodyStatement(node.statements);
        return new Rb.ComplexString.Value(randomId(), Markers.EMPTY, tree, sourceBefore("}"));
    }

    /**
     * The short interpolation form, which drops the braces around a variable: `"#@name"`, `"#$1"`.
     */
    @Override
    public J visitEmbeddedVariableNode(Nodes.EmbeddedVariableNode node) {
        prefixTo(charStart(node));
        skip("#");
        return new Rb.ComplexString.Value(randomId(), Markers.EMPTY.add(new OmitBraces(randomId())),
                convert(node.variable), EMPTY);
    }

    // ------------------------------------------------------------------ symbols

    @Override
    public J visitSymbolNode(Nodes.SymbolNode node) {
        return symbol(node, false);
    }

    /**
     * @param label {@code true} when this symbol is a hash key written as {@code foo:}, whose
     *              trailing colon belongs to the key/value separator rather than to the symbol.
     */
    private Rb.Symbol symbol(Nodes.SymbolNode node, boolean label) {
        Space prefix = prefix(node);
        int end = charEnd(node) - (label ? 1 : 0);
        String text = source.substring(cursor, end);

        String delimiter;
        String name;
        if (text.startsWith("%")) {
            delimiter = text.substring(0, 3);
            name = text.substring(3, text.length() - 1);
        } else if (text.startsWith(":\"") || text.startsWith(":'")) {
            delimiter = text.substring(0, 2);
            name = text.substring(2, text.length() - 1);
        } else if (text.startsWith(":")) {
            delimiter = ":";
            name = text.substring(1);
        } else if (text.startsWith("\"") || text.startsWith("'")) {
            delimiter = text.substring(0, 1);
            name = text.substring(1, text.length() - 1);
        } else {
            delimiter = "";
            name = text;
        }
        cursor = end;

        return new Rb.Symbol(randomId(), prefix, Markers.EMPTY, delimiter,
                new J.Identifier(randomId(), EMPTY, Markers.EMPTY, emptyList(), name, null, null),
                null);
    }

    @Override
    public J visitInterpolatedSymbolNode(Nodes.InterpolatedSymbolNode node) {
        return interpolatedSymbol(node, false);
    }

    /**
     * @param label {@code true} when this symbol is a hash key written as {@code "#{x}":}, whose
     *              trailing colon belongs to the key/value separator rather than to the symbol.
     */
    private Rb.Symbol interpolatedSymbol(Nodes.InterpolatedSymbolNode node, boolean label) {
        Space prefix = prefix(node);
        String delimiter = source.substring(cursor, charStart(node.parts[0]));
        cursor = charStart(node.parts[0]);
        Expression name;
        if (node.parts.length == 1) {
            name = convertExpression(node.parts[0]);
        } else {
            List<JRightPadded<J>> converted = new ArrayList<>(node.parts.length);
            for (Nodes.Node part : node.parts) {
                converted.add(padRight(interpolatedPart(part), EMPTY));
            }
            name = new Rb.ComplexString(randomId(), EMPTY, Markers.EMPTY, "",
                    JContainer.build(converted), emptyList());
        }
        cursor = charEnd(node) - (label ? 1 : 0);
        return new Rb.Symbol(randomId(), prefix, Markers.EMPTY, delimiter, name, null);
    }

    // ------------------------------------------------------------------ variable reads

    @Override
    public J visitLocalVariableReadNode(Nodes.LocalVariableReadNode node) {
        return identifier(node);
    }

    @Override
    public J visitLocalVariableTargetNode(Nodes.LocalVariableTargetNode node) {
        return identifier(node);
    }

    @Override
    public J visitInstanceVariableReadNode(Nodes.InstanceVariableReadNode node) {
        return identifier(node);
    }

    @Override
    public J visitInstanceVariableTargetNode(Nodes.InstanceVariableTargetNode node) {
        return identifier(node);
    }

    @Override
    public J visitClassVariableReadNode(Nodes.ClassVariableReadNode node) {
        return identifier(node);
    }

    @Override
    public J visitClassVariableTargetNode(Nodes.ClassVariableTargetNode node) {
        return identifier(node);
    }

    @Override
    public J visitGlobalVariableReadNode(Nodes.GlobalVariableReadNode node) {
        return identifier(node);
    }

    @Override
    public J visitGlobalVariableTargetNode(Nodes.GlobalVariableTargetNode node) {
        return identifier(node);
    }

    @Override
    public J visitConstantReadNode(Nodes.ConstantReadNode node) {
        return identifier(node);
    }

    @Override
    public J visitConstantTargetNode(Nodes.ConstantTargetNode node) {
        return identifier(node);
    }

    @Override
    public J visitConstantPathNode(Nodes.ConstantPathNode node) {
        return constantPath(node, node.parent, str(node.name));
    }

    @Override
    public J visitConstantPathTargetNode(Nodes.ConstantPathTargetNode node) {
        return constantPath(node, node.parent, str(node.name));
    }

    private J constantPath(Nodes.Node node, Nodes.@Nullable Node parent, String name) {
        Space prefix = prefix(node);
        Expression left = parent == null ?
                new J.Empty(randomId(), EMPTY, Markers.EMPTY) :
                convertExpression(parent);
        return new J.MemberReference(
                randomId(),
                prefix,
                Markers.EMPTY,
                padRight(left, sourceBefore("::")),
                null,
                padLeft(EMPTY, identifier(name)),
                null,
                null,
                null
        );
    }

    // ------------------------------------------------------------------ assignment

    @Override
    public J visitLocalVariableWriteNode(Nodes.LocalVariableWriteNode node) {
        return assignment(node, str(node.name), node.value);
    }

    @Override
    public J visitInstanceVariableWriteNode(Nodes.InstanceVariableWriteNode node) {
        return assignment(node, str(node.name), node.value);
    }

    @Override
    public J visitClassVariableWriteNode(Nodes.ClassVariableWriteNode node) {
        return assignment(node, str(node.name), node.value);
    }

    @Override
    public J visitGlobalVariableWriteNode(Nodes.GlobalVariableWriteNode node) {
        return assignment(node, str(node.name), node.value);
    }

    @Override
    public J visitConstantWriteNode(Nodes.ConstantWriteNode node) {
        return assignment(node, str(node.name), node.value);
    }

    private J assignment(Nodes.Node node, String name, Nodes.Node value) {
        Space prefix = prefix(node);
        J.Identifier variable = localBindings.bind(identifier(name), node);
        return new J.Assignment(randomId(), prefix, Markers.EMPTY, variable,
                padLeft(sourceBefore("="), convertExpression(value)), null);
    }

    @Override
    public J visitConstantPathWriteNode(Nodes.ConstantPathWriteNode node) {
        Space prefix = prefix(node);
        Expression target = convertExpression(node.target);
        return new J.Assignment(randomId(), prefix, Markers.EMPTY, target,
                padLeft(sourceBefore("="), convertExpression(node.value)), null);
    }

    @Override
    public J visitLocalVariableOperatorWriteNode(Nodes.LocalVariableOperatorWriteNode node) {
        return operatorWrite(node, str(node.name), str(node.binary_operator), node.value);
    }

    @Override
    public J visitInstanceVariableOperatorWriteNode(Nodes.InstanceVariableOperatorWriteNode node) {
        return operatorWrite(node, str(node.name), str(node.binary_operator), node.value);
    }

    @Override
    public J visitClassVariableOperatorWriteNode(Nodes.ClassVariableOperatorWriteNode node) {
        return operatorWrite(node, str(node.name), str(node.binary_operator), node.value);
    }

    @Override
    public J visitGlobalVariableOperatorWriteNode(Nodes.GlobalVariableOperatorWriteNode node) {
        return operatorWrite(node, str(node.name), str(node.binary_operator), node.value);
    }

    @Override
    public J visitConstantOperatorWriteNode(Nodes.ConstantOperatorWriteNode node) {
        return operatorWrite(node, str(node.name), str(node.binary_operator), node.value);
    }

    @Override
    public J visitLocalVariableAndWriteNode(Nodes.LocalVariableAndWriteNode node) {
        return operatorWrite(node, str(node.name), "&&", node.value);
    }

    @Override
    public J visitInstanceVariableAndWriteNode(Nodes.InstanceVariableAndWriteNode node) {
        return operatorWrite(node, str(node.name), "&&", node.value);
    }

    @Override
    public J visitClassVariableAndWriteNode(Nodes.ClassVariableAndWriteNode node) {
        return operatorWrite(node, str(node.name), "&&", node.value);
    }

    @Override
    public J visitGlobalVariableAndWriteNode(Nodes.GlobalVariableAndWriteNode node) {
        return operatorWrite(node, str(node.name), "&&", node.value);
    }

    @Override
    public J visitConstantAndWriteNode(Nodes.ConstantAndWriteNode node) {
        return operatorWrite(node, str(node.name), "&&", node.value);
    }

    @Override
    public J visitLocalVariableOrWriteNode(Nodes.LocalVariableOrWriteNode node) {
        return operatorWrite(node, str(node.name), "||", node.value);
    }

    @Override
    public J visitInstanceVariableOrWriteNode(Nodes.InstanceVariableOrWriteNode node) {
        return operatorWrite(node, str(node.name), "||", node.value);
    }

    @Override
    public J visitClassVariableOrWriteNode(Nodes.ClassVariableOrWriteNode node) {
        return operatorWrite(node, str(node.name), "||", node.value);
    }

    @Override
    public J visitGlobalVariableOrWriteNode(Nodes.GlobalVariableOrWriteNode node) {
        return operatorWrite(node, str(node.name), "||", node.value);
    }

    @Override
    public J visitConstantOrWriteNode(Nodes.ConstantOrWriteNode node) {
        return operatorWrite(node, str(node.name), "||", node.value);
    }

    private J operatorWrite(Nodes.Node node, String name, String operator, Nodes.Node value) {
        Space prefix = prefix(node);
        J.Identifier variable = localBindings.bind(identifier(name), node);
        return operatorAssignment(prefix, variable, operator, value);
    }

    private J operatorAssignment(Space prefix, Expression target, String operator, Nodes.Node value) {
        Object type = assignmentOperationType(operator);
        Space before = sourceBefore(operator + "=");
        if (type instanceof Rb.AssignmentOperation.Type) {
            return new Rb.AssignmentOperation(randomId(), prefix, Markers.EMPTY, target,
                    padLeft(before, (Rb.AssignmentOperation.Type) type), convertExpression(value), null);
        }
        return new J.AssignmentOperation(randomId(), prefix, Markers.EMPTY, target,
                padLeft(before, (J.AssignmentOperation.Type) type), convertExpression(value), null);
    }

    private Object assignmentOperationType(String operator) {
        switch (operator) {
            case "+":
                return J.AssignmentOperation.Type.Addition;
            case "-":
                return J.AssignmentOperation.Type.Subtraction;
            case "*":
                return J.AssignmentOperation.Type.Multiplication;
            case "/":
                return J.AssignmentOperation.Type.Division;
            case "%":
                return J.AssignmentOperation.Type.Modulo;
            case "**":
                return J.AssignmentOperation.Type.Exponentiation;
            case "&":
                return J.AssignmentOperation.Type.BitAnd;
            case "|":
                return J.AssignmentOperation.Type.BitOr;
            case "^":
                return J.AssignmentOperation.Type.BitXor;
            case "<<":
                return J.AssignmentOperation.Type.LeftShift;
            case ">>":
                return J.AssignmentOperation.Type.RightShift;
            case "&&":
                return Rb.AssignmentOperation.Type.And;
            case "||":
                return Rb.AssignmentOperation.Type.Or;
            default:
                throw new UnsupportedOperationException("Unsupported assignment operator " + operator);
        }
    }

    @Override
    public J visitCallOperatorWriteNode(Nodes.CallOperatorWriteNode node) {
        return callWrite(node, node.receiver, str(node.read_name), str(node.binary_operator), node.value,
                node.isSafeNavigation());
    }

    @Override
    public J visitCallAndWriteNode(Nodes.CallAndWriteNode node) {
        return callWrite(node, node.receiver, str(node.read_name), "&&", node.value, node.isSafeNavigation());
    }

    @Override
    public J visitCallOrWriteNode(Nodes.CallOrWriteNode node) {
        return callWrite(node, node.receiver, str(node.read_name), "||", node.value, node.isSafeNavigation());
    }

    private J callWrite(Nodes.Node node, Nodes.@Nullable Node receiver, String name, String operator,
                        Nodes.Node value, boolean safeNavigation) {
        Space prefix = prefix(node);
        if (receiver == null) {
            return operatorAssignment(prefix, identifier(name), operator, value);
        }
        Expression target = convertExpression(receiver);
        Space beforeDot = whitespace();
        Markers markers = safeNavigation ? Markers.EMPTY.add(new SafeNavigation(randomId())) : Markers.EMPTY;
        if (!safeNavigation && skip("::")) {
            markers = markers.add(new Colon2(randomId()));
        } else {
            skip(safeNavigation ? "&." : ".");
        }
        J.FieldAccess field = new J.FieldAccess(randomId(), EMPTY, markers,
                target, padLeft(beforeDot, identifier(name)), null);
        return operatorAssignment(prefix, field, operator, value);
    }

    @Override
    public J visitIndexOperatorWriteNode(Nodes.IndexOperatorWriteNode node) {
        return indexWrite(node, node.receiver, node.arguments, str(node.binary_operator), node.value);
    }

    @Override
    public J visitIndexAndWriteNode(Nodes.IndexAndWriteNode node) {
        return indexWrite(node, node.receiver, node.arguments, "&&", node.value);
    }

    @Override
    public J visitIndexOrWriteNode(Nodes.IndexOrWriteNode node) {
        return indexWrite(node, node.receiver, node.arguments, "||", node.value);
    }

    private J indexWrite(Nodes.Node node, Nodes.Node receiver, Nodes.@Nullable ArgumentsNode arguments,
                         String operator, Nodes.Node value) {
        Space prefix = prefix(node);
        J.ArrayAccess access = arrayAccess(EMPTY, receiver,
                arguments == null ? new Nodes.Node[0] : arguments.arguments);
        return operatorAssignment(prefix, access, operator, value);
    }

    /**
     * A nested destructuring target — `(b, c)` in `a, (b, c) = ...` or in a block parameter list —
     * is the same comma-separated target list as the top level, so it reuses {@link Rb.Array} with
     * its brackets omitted, wrapped in parentheses when the source writes them.
     */
    @Override
    public J visitMultiTargetNode(Nodes.MultiTargetNode node) {
        Space prefix = prefix(node);
        return targetGroup(prefix, multiTargets(node.lefts, node.rest, node.rights));
    }

    private Expression targetGroup(Space prefix, List<Nodes.Node> targets) {
        Nodes.Node[] elements = targets.toArray(new Nodes.Node[0]);
        // Parentheses starting at the first target belong to that child, not this group.
        if (targets.isEmpty() || cursor >= charStart(targets.get(0)) || !skip("(")) {
            return array(EMPTY, elements, false).withPrefix(prefix);
        }
        return new J.Parentheses<>(randomId(), prefix, Markers.EMPTY,
                padRight((Expression) array(EMPTY, elements, false), sourceBefore(")")));
    }

    private List<Nodes.Node> multiTargets(Nodes.Node[] lefts, Nodes.@Nullable Node rest,
                                          Nodes.Node[] rights) {
        List<Nodes.Node> targets = new ArrayList<>(lefts.length + rights.length + 1);
        addAll(targets, lefts);
        if (rest != null && !(rest instanceof Nodes.ImplicitRestNode)) {
            targets.add(rest);
        }
        addAll(targets, rights);
        return targets;
    }

    @Override
    public J visitMultiWriteNode(Nodes.MultiWriteNode node) {
        Space prefix = prefix(node);

        List<Nodes.Node> targets = multiTargets(node.lefts, node.rest, node.rights);

        AtomicReference<Markers> markers = new AtomicReference<>(Markers.EMPTY);
        List<JRightPadded<Expression>> assignments;
        // `(a, b) = pair` groups every target, like the nested `(b, c)` of `a, (b, c) = ...`. The
        // gap the `(` leaves before the first target is what tells it from `(a, b), c = ...`, where
        // the parentheses belong to that first target.
        if (!targets.isEmpty() && charStart(node) < charStart(targets.get(0))) {
            assignments = singletonList(padRight(targetGroup(EMPTY, targets), EMPTY));
        } else {
            assignments = new ArrayList<>(targets.size());
            for (int i = 0; i < targets.size(); i++) {
                Expression target = convertExpression(targets.get(i));
                assignments.add(padRight(target, i == targets.size() - 1 ?
                        maybeTrailingComma(markers, null) : sourceBefore(",")));
            }
        }

        Space initializerPrefix = sourceBefore("=");
        List<JRightPadded<Expression>> initializers;
        if (node.value instanceof Nodes.ArrayNode && !bracketed((Nodes.ArrayNode) node.value)) {
            Nodes.Node[] values = ((Nodes.ArrayNode) node.value).elements;
            initializers = new ArrayList<>(values.length);
            for (int i = 0; i < values.length; i++) {
                initializers.add(padRight(convertExpression(values[i]),
                        i == values.length - 1 ? EMPTY : sourceBefore(",")));
            }
        } else {
            initializers = singletonList(padRight(convertExpression(node.value), EMPTY));
        }

        return new Rb.MultipleAssignment(
                randomId(),
                prefix,
                Markers.EMPTY,
                JContainer.build(EMPTY, assignments, markers.get()),
                JContainer.build(initializerPrefix, initializers, Markers.EMPTY),
                null
        );
    }

    // ------------------------------------------------------------------ calls

    @Override
    public J visitCallNode(Nodes.CallNode node) {
        localBindings.observeCall(node);
        String name = str(node.name);

        // `x[i]` is an index, but `x&.[](i)` is an ordinary call to the same method
        if ("[]".equals(name) && node.receiver != null && written("[", node.receiver)) {
            Space prefix = prefix(node);
            if (node.block != null) {
                Expression receiver = convertExpression(node.receiver);
                return new J.MethodInvocation(randomId(), prefix, Markers.EMPTY.add(new BracketCall(randomId())),
                        padRight(receiver, EMPTY), null,
                        new J.Identifier(randomId(), EMPTY, Markers.EMPTY, emptyList(), name, null, null),
                        callArguments(node.arguments, node.block, true), null);
            }
            return arrayAccess(prefix, node.receiver,
                    node.arguments == null ? new Nodes.Node[0] : node.arguments.arguments);
        }
        if ("[]=".equals(name) && node.receiver != null && node.arguments != null && written("[", node.receiver)) {
            return indexAssignment(node);
        }
        if (node.isAttributeWrite() && node.receiver != null && name.endsWith("=") &&
            node.arguments != null && node.arguments.arguments.length == 1) {
            return attributeAssignment(node, name);
        }
        if (node.isVariableCall() && node.receiver == null && node.arguments == null && node.block == null) {
            return identifier(node);
        }
        if (node.receiver != null && node.arguments == null && node.block == null &&
            UNARY_OPERATORS.containsKey(name) && node.startOffset < node.receiver.startOffset) {
            return unary(node, name);
        }
        if (node.receiver != null && node.arguments != null && node.arguments.arguments.length == 1 &&
            node.block == null && isInfixOperator(node, name)) {
            return binary(node, name);
        }

        Space prefix = prefix(node);
        if (node.receiver == null) {
            J.Identifier methodName = identifier(name);
            return new J.MethodInvocation(randomId(), prefix, Markers.EMPTY, null, null, methodName,
                    callArguments(node.arguments, node.block), null);
        }

        Expression receiver = convertExpression(node.receiver);
        Space beforeDot = whitespace();
        Markers markers = Markers.EMPTY;
        if (skip("&")) {
            markers = markers.add(new SafeNavigation(randomId()));
        }
        if (skip("::")) {
            markers = markers.add(new Colon2(randomId()));
        } else {
            skip(".");
        }

        // `Foo.(a)` elides the `call` that Prism still reports as the name
        if (name.equals("call") && !peekKeywordAt("call", indexOfNextNonWhitespace(cursor))) {
            markers = markers.add(new ImplicitCall(randomId()));
        }

        J.Identifier methodName = identifier(name);
        if ("new".equals(name)) {
            return new J.NewClass(
                    randomId(),
                    prefix,
                    markers,
                    padRight(new J.Empty(randomId(), EMPTY, markers), beforeDot),
                    methodName.getPrefix(),
                    asTypeTree(receiver),
                    callArguments(node.arguments, node.block),
                    null,
                    null
            );
        }
        return new J.MethodInvocation(randomId(), prefix, markers, padRight(receiver, beforeDot),
                null, methodName, callArguments(node.arguments, node.block), null);
    }

    @Override
    public J visitCallTargetNode(Nodes.CallTargetNode node) {
        Space prefix = prefix(node);
        Expression receiver = convertExpression(node.receiver);
        Space beforeDot = whitespace();
        Markers markers = Markers.EMPTY;
        if (skip("&")) {
            markers = markers.add(new SafeNavigation(randomId()));
        }
        if (skip("::")) {
            markers = markers.add(new Colon2(randomId()));
        } else {
            skip(".");
        }
        String name = str(node.name);
        return new J.FieldAccess(randomId(), prefix, markers, receiver,
                padLeft(beforeDot, identifier(name.endsWith("=") ?
                        name.substring(0, name.length() - 1) : name)), null);
    }

    @Override
    public J visitIndexTargetNode(Nodes.IndexTargetNode node) {
        Space prefix = prefix(node);
        return arrayAccess(prefix, node.receiver,
                node.arguments == null ? new Nodes.Node[0] : node.arguments.arguments);
    }

    @Override
    public J visitMatchWriteNode(Nodes.MatchWriteNode node) {
        J expression = convert(node.call);
        // Named regexp groups write locals without printing separate variable names.
        for (Nodes.LocalVariableTargetNode target : node.targets) {
            expression = localBindings.bind(expression, target);
        }
        return expression;
    }

    private J.ArrayAccess arrayAccess(Space prefix, Nodes.Node receiverNode, Nodes.Node[] indexNodes) {
        Expression receiver = convertExpression(receiverNode);
        Space beforeBracket = sourceBefore("[");
        Expression index = index(indexNodes);
        // the `,` of `Hash['a': 1,]` closes the index, not any of the elements inside it
        AtomicReference<Markers> markers = new AtomicReference<>(Markers.EMPTY);
        Space afterIndex = maybeTrailingComma(markers, "]");
        return new J.ArrayAccess(
                randomId(),
                prefix,
                Markers.EMPTY,
                receiver,
                new J.ArrayDimension(randomId(), beforeBracket, Markers.EMPTY,
                        new JRightPadded<>(index, afterIndex, markers.get())),
                null
        );
    }

    private Expression index(Nodes.Node[] indexNodes) {
        if (indexNodes.length == 0) {
            return new J.Empty(randomId(), EMPTY, Markers.EMPTY);
        }
        if (indexNodes.length == 1) {
            return convertExpression(indexNodes[0]);
        }
        if (indexNodes.length == 2) {
            Expression start = convertExpression(indexNodes[0]);
            return new Rb.SubArrayIndex(randomId(), start.getPrefix(), Markers.EMPTY,
                    start.withPrefix(EMPTY),
                    padLeft(sourceBefore(","), convertExpression(indexNodes[1])));
        }
        List<JRightPadded<Expression>> elements = new ArrayList<>(indexNodes.length);
        for (int i = 0; i < indexNodes.length; i++) {
            elements.add(padRight(convertExpression(indexNodes[i]),
                    i == indexNodes.length - 1 ? EMPTY : sourceBefore(",")));
        }
        return new Rb.Array(randomId(), EMPTY, Markers.EMPTY,
                JContainer.build(EMPTY, elements, Markers.EMPTY.add(new OmitParentheses(randomId()))),
                null);
    }

    private J indexAssignment(Nodes.CallNode node) {
        Space prefix = prefix(node);
        Nodes.Node[] all = node.arguments.arguments;
        Nodes.Node[] indexes = Arrays.copyOf(all, all.length - 1);
        J.ArrayAccess access = arrayAccess(EMPTY, node.receiver, indexes);
        return new J.Assignment(randomId(), prefix, Markers.EMPTY, access,
                padLeft(sourceBefore("="), convertExpression(all[all.length - 1])), null);
    }

    private J attributeAssignment(Nodes.CallNode node, String name) {
        Space prefix = prefix(node);
        Expression receiver = convertExpression(node.receiver);
        Space beforeDot = whitespace();
        Markers markers = Markers.EMPTY;
        if (skip("&")) {
            markers = markers.add(new SafeNavigation(randomId()));
        }
        if (skip("::")) {
            markers = markers.add(new Colon2(randomId()));
        } else {
            skip(".");
        }
        J.FieldAccess field = new J.FieldAccess(randomId(), EMPTY, markers, receiver,
                padLeft(beforeDot, identifier(name.substring(0, name.length() - 1))), null);
        return new J.Assignment(randomId(), prefix, Markers.EMPTY, field,
                padLeft(sourceBefore("="), convertExpression(node.arguments.arguments[0])), null);
    }

    // ------------------------------------------------------------------ operators

    private static final Map<String, J.Unary.Type> UNARY_OPERATORS = new HashMap<>();

    static {
        UNARY_OPERATORS.put("!", J.Unary.Type.Not);
        UNARY_OPERATORS.put("~", J.Unary.Type.Complement);
        UNARY_OPERATORS.put("-@", J.Unary.Type.Negative);
        UNARY_OPERATORS.put("+@", J.Unary.Type.Positive);
    }

    private J unary(Nodes.CallNode node, String name) {
        Space prefix = prefix(node);
        String operator = name.endsWith("@") ? name.substring(0, name.length() - 1) : name;
        Markers markers = Markers.EMPTY;
        if ("!".equals(operator) && peekKeyword("not")) {
            operator = "not";
            markers = markers.add(new EnglishOperator(randomId()));
        }
        Space beforeOperator = sourceBefore(operator);
        Expression operand;
        // Prism omits a ParenthesesNode for `not(value)` but keeps one for `not (value)`.
        int next = indexOfNextNonWhitespace(cursor);
        if ("not".equals(operator) && next < charStart(node.receiver) && source.startsWith("(", next)) {
            Space beforeParentheses = sourceBefore("(");
            operand = new J.Parentheses<>(randomId(), beforeParentheses, Markers.EMPTY,
                    padRight(convertExpression(node.receiver), sourceBefore(")")));
        } else {
            operand = convertExpression(node.receiver);
        }
        return new J.Unary(randomId(), prefix, markers,
                padLeft(beforeOperator, UNARY_OPERATORS.get(name)), operand, null);
    }

    private boolean isInfixOperator(Nodes.CallNode node, String name) {
        // `a.+(b)` is a method call written with a dot, not an infix expression
        return (BINARY_OPERATORS.containsKey(name) || RUBY_BINARY_OPERATORS.containsKey(name)) &&
               written(name, node.receiver);
    }

    /**
     * Whether {@code token} is what the source actually writes after {@code receiver}, which is how
     * an operator or index written in call form (`a.+(b)`, `x&.[](i)`) is told from the infix and
     * index forms that share its Prism node.
     */
    private boolean written(String token, Nodes.Node receiver) {
        return source.startsWith(token, indexOfNextNonWhitespace(charEnd(receiver)));
    }

    private J binary(Nodes.CallNode node, String name) {
        Space prefix = prefix(node);
        Expression left = convertExpression(node.receiver);
        Space beforeOperator = sourceBefore(name);
        Nodes.Node right = node.arguments.arguments[0];
        J.Binary.Type javaType = BINARY_OPERATORS.get(name);
        if (javaType != null) {
            return new J.Binary(randomId(), prefix, Markers.EMPTY, left,
                    padLeft(beforeOperator, javaType), convertExpression(right), null);
        }
        return new Rb.Binary(randomId(), prefix, Markers.EMPTY, left,
                padLeft(beforeOperator, RUBY_BINARY_OPERATORS.get(name)), convertExpression(right), null);
    }

    private static final Map<String, J.Binary.Type> BINARY_OPERATORS = new HashMap<>();
    private static final Map<String, Rb.Binary.Type> RUBY_BINARY_OPERATORS = new HashMap<>();

    static {
        BINARY_OPERATORS.put("+", J.Binary.Type.Addition);
        BINARY_OPERATORS.put("-", J.Binary.Type.Subtraction);
        BINARY_OPERATORS.put("*", J.Binary.Type.Multiplication);
        BINARY_OPERATORS.put("/", J.Binary.Type.Division);
        BINARY_OPERATORS.put("%", J.Binary.Type.Modulo);
        BINARY_OPERATORS.put(">>", J.Binary.Type.RightShift);
        BINARY_OPERATORS.put("<<", J.Binary.Type.LeftShift);
        BINARY_OPERATORS.put("&", J.Binary.Type.BitAnd);
        BINARY_OPERATORS.put("|", J.Binary.Type.BitOr);
        BINARY_OPERATORS.put("^", J.Binary.Type.BitXor);
        BINARY_OPERATORS.put("==", J.Binary.Type.Equal);
        BINARY_OPERATORS.put("!=", J.Binary.Type.NotEqual);
        BINARY_OPERATORS.put("<", J.Binary.Type.LessThan);
        BINARY_OPERATORS.put("<=", J.Binary.Type.LessThanOrEqual);
        BINARY_OPERATORS.put(">", J.Binary.Type.GreaterThan);
        BINARY_OPERATORS.put(">=", J.Binary.Type.GreaterThanOrEqual);

        RUBY_BINARY_OPERATORS.put("**", Rb.Binary.Type.Exponentiation);
        RUBY_BINARY_OPERATORS.put("===", Rb.Binary.Type.Within);
        RUBY_BINARY_OPERATORS.put("<=>", Rb.Binary.Type.Comparison);
        RUBY_BINARY_OPERATORS.put("=~", Rb.Binary.Type.Match);
        RUBY_BINARY_OPERATORS.put("!~", Rb.Binary.Type.NotMatch);
    }

    @Override
    public J visitAndNode(Nodes.AndNode node) {
        return logical(node, node.left, node.right, J.Binary.Type.And, "&&", "and");
    }

    @Override
    public J visitOrNode(Nodes.OrNode node) {
        return logical(node, node.left, node.right, J.Binary.Type.Or, "||", "or");
    }

    private J logical(Nodes.Node node, Nodes.Node left, Nodes.Node right, J.Binary.Type type,
                      String symbolic, String english) {
        Space prefix = prefix(node);
        Expression leftExpr = convertExpression(left);
        Space beforeOperator = whitespace();
        boolean isEnglish = !source.startsWith(symbolic, cursor);
        skip(isEnglish ? english : symbolic);
        return new J.Binary(
                randomId(),
                prefix,
                isEnglish ? Markers.EMPTY.add(new EnglishOperator(randomId())) : Markers.EMPTY,
                leftExpr,
                padLeft(beforeOperator, type),
                convertExpression(right),
                null
        );
    }

    @Override
    public J visitRangeNode(Nodes.RangeNode node) {
        return range(node, node.left, node.right, node.isExcludeEnd() ?
                Rb.Binary.Type.RangeExclusive : Rb.Binary.Type.RangeInclusive);
    }

    @Override
    public J visitFlipFlopNode(Nodes.FlipFlopNode node) {
        return range(node, node.left, node.right, node.isExcludeEnd() ?
                Rb.Binary.Type.FlipFlopExclusive : Rb.Binary.Type.FlipFlopInclusive);
    }

    private J range(Nodes.Node node, Nodes.@Nullable Node left, Nodes.@Nullable Node right,
                    Rb.Binary.Type type) {
        Space prefix = prefix(node);
        Expression leftExpr = left == null ?
                new J.Empty(randomId(), EMPTY, Markers.EMPTY) : convertExpression(left);
        Space beforeOperator = whitespace();
        boolean exclusive = type == Rb.Binary.Type.RangeExclusive ||
                            type == Rb.Binary.Type.FlipFlopExclusive;
        skip(exclusive ? "..." : "..");
        Expression rightExpr = right == null ?
                new J.Empty(randomId(), EMPTY, Markers.EMPTY) : convertExpression(right);
        return new Rb.Binary(randomId(), prefix, Markers.EMPTY, leftExpr,
                padLeft(beforeOperator, type), rightExpr, null);
    }

    @Override
    public J visitDefinedNode(Nodes.DefinedNode node) {
        Space prefix = prefix(node);
        skip("defined?");
        // Parentheses containing a statement sequence already belong to the operand.
        Space beforeValue = whitespace();
        Expression value;
        if (cursor < charStart(node.value) && skip("(")) {
            value = new J.Parentheses<>(randomId(), beforeValue, Markers.EMPTY,
                    padRight(convertExpression(node.value), sourceBefore(")")));
        } else {
            value = convertExpression(node.value).withPrefix(beforeValue);
        }
        return new Rb.Unary(randomId(), prefix, Markers.EMPTY, Rb.Unary.Type.Defined, value);
    }

    @Override
    public J visitParenthesesNode(Nodes.ParenthesesNode node) {
        Space prefix = prefix(node);
        skip("(");
        J body = node.body == null ?
                new J.Empty(randomId(), EMPTY, Markers.EMPTY) :
                node.body instanceof Nodes.StatementsNode ?
                        bodyStatement((Nodes.StatementsNode) node.body) :
                        convert(node.body);
        return new J.Parentheses<>(randomId(), prefix, Markers.EMPTY, padRight(body, sourceBefore(")")));
    }

    // ------------------------------------------------------------------ argument lists

    /**
     * @param block Either a {@code BlockArgumentNode} ({@code &b}, printed inside the parentheses)
     *              or a {@code BlockNode} ({@code do...end} / <code>{...}</code>, printed after
     *              them). The printer pulls a trailing {@link Rb.Block} back out of the container.
     */
    private JContainer<Expression> callArguments(Nodes.@Nullable ArgumentsNode arguments,
                                                 Nodes.@Nullable Node block) {
        return callArguments(arguments, block, false);
    }

    private JContainer<Expression> callArguments(Nodes.@Nullable ArgumentsNode arguments,
                                                 Nodes.@Nullable Node block, boolean bracketed) {
        String closing = bracketed ? "]" : ")";
        List<Nodes.Node> args = new ArrayList<>();
        if (arguments != null) {
            addAll(args, arguments.arguments);
        }
        if (block instanceof Nodes.BlockArgumentNode) {
            args.add(block);
        }
        Nodes.Node trailingBlock = block instanceof Nodes.BlockNode ? block : null;

        AtomicReference<Markers> markers = new AtomicReference<>(Markers.EMPTY);
        AtomicReference<Boolean> parenthesized = new AtomicReference<>(Boolean.FALSE);
        int nameEnd = cursor;

        Optional<JContainer<Expression>> built = peekWhitespace(0, (n, prefix) -> {
            // A `(` that starts exactly where the arguments start belongs to the first argument
            // (`print ("x")`), not to the call. With no arguments at all, only a `(` on the same
            // line is an empty argument list; one on the next line starts its own expression.
            boolean parens = bracketed || source.startsWith("(", cursor) &&
                             (arguments == null ? sameLineAs(nameEnd) : cursor < charStart(arguments));
            if (parens) {
                skip(bracketed ? "[" : "(");
                parenthesized.set(Boolean.TRUE);
            } else {
                markers.set(markers.get().add(new OmitParentheses(randomId())));
            }

            List<JRightPadded<Expression>> mapped = new ArrayList<>(args.size());
            for (int i = 0; i < args.size(); i++) {
                Expression arg = convertExpression(args.get(i));
                mapped.add(padRight(arg, i == args.size() - 1 ?
                        maybeTrailingComma(markers, parens ? closing : null) : sourceBefore(",")));
            }

            if (mapped.isEmpty()) {
                if (!parens) {
                    if (trailingBlock == null) {
                        return null;
                    }
                } else {
                    mapped = new ArrayList<>(singletonList(padRight(
                            (Expression) new J.Empty(randomId(), EMPTY, Markers.EMPTY), sourceBefore(closing))));
                }
            }

            if (trailingBlock != null) {
                mapped.add(padRight((Expression) convert(trailingBlock), EMPTY));
            }

            return JContainer.build(prefix, mapped, markers.get());
        });

        return built.orElseGet(() -> JContainer.<Expression>empty().withMarkers(markers.get()));
    }

    @Override
    public J visitBlockArgumentNode(Nodes.BlockArgumentNode node) {
        Space prefix = prefix(node);
        skip("&");
        return new Rb.BlockArgument(randomId(), prefix, Markers.EMPTY,
                node.expression == null ?
                        new J.Empty(randomId(), EMPTY, Markers.EMPTY) :
                        convertExpression(node.expression));
    }

    @Override
    public J visitForwardingArgumentsNode(Nodes.ForwardingArgumentsNode node) {
        return identifier(node);
    }

    @Override
    public J visitBlockNode(Nodes.BlockNode node) {
        Space prefix = prefix(node);
        boolean inline = source.charAt(cursor) == '{';
        skip(inline ? "{" : "do");

        return inLocalScope(node.locals, LocalScope.Kind.Block, charStart(node), node.parameters, () -> {
            JContainer<J> parameters = writesParameters(node.parameters) ?
                    blockParameters(requireNonNull(node.parameters)) : null;
            J.Block body = new J.Block(randomId(), whitespace(), Markers.EMPTY, JRightPadded.build(false),
                    bodyStatements(node.body), sourceBefore(inline ? "}" : "end"));

            return new Rb.Block(randomId(), prefix, Markers.EMPTY, inline, parameters, body);
        });
    }

    /**
     * A block using `_1`/`_2` or `it` gets synthetic parameters that Prism spans over the whole
     * block, because the source writes no `|...|` for them. Such a block keeps a null parameter
     * list and its body refers to the names as ordinary identifiers.
     */
    private static boolean writesParameters(Nodes.@Nullable Node parameters) {
        return parameters != null &&
               !(parameters instanceof Nodes.NumberedParametersNode) &&
               !(parameters instanceof Nodes.ItParametersNode);
    }

    private JContainer<J> blockParameters(Nodes.Node parameters) {
        Space before = whitespace();
        String closing = skip("|") ? "|" : skip("(") ? ")" : null;
        List<Nodes.Node> params = new ArrayList<>();
        int firstLocal = -1;
        if (parameters instanceof Nodes.BlockParametersNode) {
            Nodes.BlockParametersNode block = (Nodes.BlockParametersNode) parameters;
            if (block.parameters != null) {
                collectParameters(block.parameters, params);
            }
            if (block.locals.length > 0) {
                firstLocal = params.size();
                addAll(params, block.locals);
            }
        } else if (parameters instanceof Nodes.ParametersNode) {
            collectParameters((Nodes.ParametersNode) parameters, params);
        } else {
            params.add(parameters);
        }

        AtomicReference<Markers> markers = new AtomicReference<>(Markers.EMPTY);
        List<JRightPadded<J>> mapped = new ArrayList<>(params.size());
        // `|; local|` has no argument before its local-variable separator. An
        // empty parameter retains that separator without inventing an argument.
        if (firstLocal == 0) {
            mapped.add(padRight((J) new J.Empty(randomId(), EMPTY, Markers.EMPTY), sourceBefore(";"))
                    .withMarkers(Markers.EMPTY.add(new Semicolon(randomId()))));
        }
        for (int i = 0; i < params.size(); i++) {
            J param = parameter(params.get(i));
            if (i + 1 == firstLocal) {
                mapped.add(padRight(param, sourceBefore(";"))
                        .withMarkers(Markers.EMPTY.add(new Semicolon(randomId()))));
            } else {
                mapped.add(padRight(param, i == params.size() - 1 ?
                        maybeTrailingComma(markers, closing) : sourceBefore(",")));
            }
        }
        if (mapped.isEmpty()) {
            mapped = singletonList(padRight((J) new J.Empty(randomId(), EMPTY, Markers.EMPTY),
                    closing == null ? EMPTY : sourceBefore(closing)));
        }
        return JContainer.build(before, mapped, markers.get());
    }

    @Override
    public J visitLambdaNode(Nodes.LambdaNode node) {
        Space prefix = prefix(node);
        skip("->");
        return inLocalScope(node.locals, LocalScope.Kind.Lambda, charStart(node), node.parameters, () -> {
            boolean writesParameters = writesParameters(node.parameters);
            // with no parameters there is nothing to hold the space before the body, so the body keeps it
            Space parametersPrefix = writesParameters ? whitespace() : EMPTY;
            boolean parenthesized = writesParameters && source.startsWith("(", cursor);
            List<JRightPadded<J>> params = writesParameters ?
                    blockParameters(requireNonNull(node.parameters)).getPadding().getElements() : emptyList();

            Space bodyPrefix = whitespace();
            boolean braces = source.startsWith("{", cursor);
            skip(braces ? "{" : "do");
            J.Block body = new J.Block(randomId(), bodyPrefix,
                    braces ? Markers.EMPTY : Markers.EMPTY.add(new ExplicitDo(randomId())),
                    JRightPadded.build(false), bodyStatements(node.body),
                    sourceBefore(braces ? "}" : "end"));

            return new J.Lambda(
                    randomId(),
                    prefix,
                    Markers.EMPTY,
                    new J.Lambda.Parameters(randomId(), parametersPrefix, Markers.EMPTY, parenthesized, params),
                    EMPTY,
                    body,
                    null
            );
        });
    }

    // ------------------------------------------------------------------ arrays and hashes

    @Override
    public J visitArrayNode(Nodes.ArrayNode node) {
        Space prefix = prefix(node);
        String delimiter = source.charAt(cursor) == '%' ? readDelimiter(cursor) : null;
        if (delimiter != null) {
            skip(delimiter);
            int closing = charEnd(node) - StringUtils.endDelimiter(delimiter).length();
            List<JRightPadded<Expression>> elements = new ArrayList<>(node.elements.length);
            for (int i = 0; i < node.elements.length; i++) {
                Expression element = delimitedArrayElement(node.elements[i]);
                elements.add(padRight(element, prefixTo(i == node.elements.length - 1 ?
                        closing : charStart(node.elements[i + 1]))));
            }
            cursor = charEnd(node);
            return new Rb.DelimitedArray(randomId(), prefix, Markers.EMPTY, delimiter,
                    JContainer.build(EMPTY, elements, Markers.EMPTY), null);
        }
        return array(prefix, node.elements, bracketed(node));
    }

    /**
     * Prism gives an array literal and an implicit array (`a, b = 1, 2`, `x = *y`) the same node
     * type and models no location for the brackets, so they are told apart by the gap the `[` leaves
     * between the array's own start and its first element.
     */
    private boolean bracketed(Nodes.ArrayNode node) {
        return node.elements.length == 0 || charStart(node) < charStart(node.elements[0]);
    }

    /**
     * A parameter name nested inside a destructured block parameter (`|(a, b)|`) is just a name;
     * the top-level parameter list reaches these through {@link #parameter(Nodes.Node)} instead.
     */
    @Override
    public J visitRequiredParameterNode(Nodes.RequiredParameterNode node) {
        return identifier(node);
    }

    /**
     * Inside {@code %w}/{@code %i} literals the elements have no delimiters of their own, so they
     * are read from their exact spans rather than by scanning for a delimiter.
     */
    private Expression delimitedArrayElement(Nodes.Node element) {
        Space prefix = prefixTo(charStart(element));
        if (element instanceof Nodes.StringNode) {
            String valueSource = text(element);
            cursor = charEnd(element);
            return new J.Literal(randomId(), prefix, Markers.EMPTY,
                    str(((Nodes.StringNode) element).unescaped), valueSource, null,
                    JavaType.Primitive.String);
        }
        if (element instanceof Nodes.SymbolNode) {
            String name = text(element);
            cursor = charEnd(element);
            return new J.Identifier(randomId(), prefix, Markers.EMPTY, emptyList(), name, null, null);
        }
        Nodes.Node[] parts = element instanceof Nodes.InterpolatedSymbolNode ?
                ((Nodes.InterpolatedSymbolNode) element).parts :
                element instanceof Nodes.InterpolatedStringNode ?
                        ((Nodes.InterpolatedStringNode) element).parts : null;
        if (parts != null) {
            List<JRightPadded<J>> converted = new ArrayList<>(parts.length);
            for (Nodes.Node part : parts) {
                converted.add(padRight(interpolatedPart(part), EMPTY));
            }
            cursor = charEnd(element);
            return new Rb.ComplexString(randomId(), prefix, Markers.EMPTY, "",
                    JContainer.build(converted), emptyList());
        }
        return convertExpression(element).withPrefix(prefix);
    }

    private Rb.Array array(Space prefix, Nodes.Node[] elements) {
        return array(prefix, elements, null);
    }

    private Rb.Array array(Space prefix, Nodes.Node[] elements, @Nullable Boolean bracketed) {
        AtomicReference<Markers> markers = new AtomicReference<>(Markers.EMPTY);
        Space before = whitespace();
        boolean brackets = bracketed == null ? source.startsWith("[", cursor) : bracketed;
        if (brackets) {
            skip("[");
        } else {
            markers.set(markers.get().add(new OmitParentheses(randomId())));
        }
        List<JRightPadded<Expression>> mapped = new ArrayList<>(elements.length);
        for (int i = 0; i < elements.length; i++) {
            mapped.add(padRight(convertExpression(elements[i]), i == elements.length - 1 ?
                    maybeTrailingComma(markers, brackets ? "]" : null) : sourceBefore(",")));
        }
        if (mapped.isEmpty() && brackets) {
            mapped = singletonList(padRight((Expression) new J.Empty(randomId(), EMPTY, Markers.EMPTY),
                    sourceBefore("]")));
        }
        return new Rb.Array(randomId(), prefix, Markers.EMPTY,
                JContainer.build(before, mapped, markers.get()), null);
    }

    @Override
    public J visitSplatNode(Nodes.SplatNode node) {
        Space prefix = prefix(node);
        skip("*");
        return new Rb.Splat(randomId(), prefix, Markers.EMPTY, Rb.Splat.Operator.Array,
                node.expression == null ?
                        new J.Empty(randomId(), EMPTY, Markers.EMPTY) :
                        convertExpression(node.expression));
    }

    @Override
    public J visitImplicitRestNode(Nodes.ImplicitRestNode node) {
        return new J.Empty(randomId(), EMPTY, Markers.EMPTY);
    }

    @Override
    public J visitImplicitNode(Nodes.ImplicitNode node) {
        // Prism places the semantic value on the label's source span, which has already been
        // consumed as the key and colon. Build it without advancing the source cursor again.
        Nodes.Node value = node.value;
        byte[] name;
        if (value instanceof Nodes.CallNode) {
            Nodes.CallNode call = (Nodes.CallNode) value;
            if (call.receiver != null || call.arguments != null || call.block != null) {
                throw new UnsupportedOperationException("Unexpected implicit call shape in " + sourcePath);
            }
            localBindings.observeCall(call);
            // Parentheses are latent while shorthand is omitted, and preserve call semantics if
            // a rewrite changes its name to one that also names a local in the surrounding scope.
            return new J.MethodInvocation(randomId(), EMPTY, Markers.EMPTY, null, null,
                    new J.Identifier(randomId(), EMPTY, Markers.EMPTY, emptyList(), str(call.name), null, null),
                    JContainer.build(singletonList(padRight(new J.Empty(randomId(), EMPTY, Markers.EMPTY), EMPTY))), null);
        } else if (value instanceof Nodes.LocalVariableReadNode) {
            name = ((Nodes.LocalVariableReadNode) value).name;
        } else if (value instanceof Nodes.LocalVariableTargetNode) {
            name = ((Nodes.LocalVariableTargetNode) value).name;
        } else if (value instanceof Nodes.ConstantReadNode) {
            name = ((Nodes.ConstantReadNode) value).name;
        } else {
            throw new UnsupportedOperationException("Unexpected implicit value " + value.getClass().getSimpleName());
        }
        return localBindings.bind(new J.Identifier(randomId(), EMPTY, Markers.EMPTY, emptyList(),
                str(name), null, null), value);
    }

    @Override
    public J visitHashNode(Nodes.HashNode node) {
        return hash(prefix(node), node.elements, null);
    }

    @Override
    public J visitKeywordHashNode(Nodes.KeywordHashNode node) {
        if (node.elements.length == 1 && node.elements[0] instanceof Nodes.AssocSplatNode) {
            return convert(node.elements[0]);
        }
        return hash(prefix(node), node.elements, null);
    }

    @Override
    public J visitAssocSplatNode(Nodes.AssocSplatNode node) {
        Space prefix = prefix(node);
        skip("**");
        return new Rb.Splat(randomId(), prefix, Markers.EMPTY, Rb.Splat.Operator.Hash,
                convertExpression(node.value));
    }

    private Rb.Hash hash(Space prefix, Nodes.Node[] elements, Nodes.@Nullable Node rest) {
        AtomicReference<Markers> markers = new AtomicReference<>(Markers.EMPTY);
        Space before = whitespace();

        List<Nodes.Node> all = new ArrayList<>(Arrays.asList(elements));
        if (rest != null) {
            all.add(rest);
        }

        // a brace-less hash whose first key is itself a hash (`eq({} => 0)`) also starts with `{`,
        // so the brace only belongs to this hash when it sits ahead of the first pair
        boolean braces = source.startsWith("{", cursor) &&
                         (all.isEmpty() || cursor < charStart(all.get(0)));
        Markers hashMarkers = Markers.EMPTY;
        if (braces) {
            skip("{");
        } else {
            hashMarkers = hashMarkers.add(new OmitParentheses(randomId()));
        }

        List<JRightPadded<Expression>> pairs = new ArrayList<>(all.size());
        for (int i = 0; i < all.size(); i++) {
            Expression pair = all.get(i) instanceof Nodes.AssocNode ?
                    keyValue((Nodes.AssocNode) all.get(i)) :
                    convertExpression(all.get(i));
            // a brace-less hash is the trailing keyword arguments of a call, so a `,` after its
            // last pair separates it from what follows (`f(a, b: 1, &block)`) and is not its own
            pairs.add(padRight(pair, i < all.size() - 1 ? sourceBefore(",") :
                    braces ? maybeTrailingComma(markers, "}") : EMPTY));
        }
        if (pairs.isEmpty()) {
            pairs = singletonList(padRight((Expression) new J.Empty(randomId(), EMPTY, Markers.EMPTY),
                    braces ? sourceBefore("}") : EMPTY));
        }

        return new Rb.Hash(randomId(), prefix, hashMarkers,
                JContainer.build(before, pairs, markers.get()), null);
    }

    private Rb.Hash.KeyValue keyValue(Nodes.AssocNode node) {
        Space prefix = prefix(node);
        // `a:`, `"a":` and `"#{a}":` all end at a colon that belongs to the separator rather than
        // to the key; the `:"..."` form of either instead ends at its closing delimiter
        boolean label = (node.key instanceof Nodes.SymbolNode ||
                         node.key instanceof Nodes.InterpolatedSymbolNode) &&
                        text(node.key).endsWith(":");
        Expression key;
        if (!label) {
            key = convertExpression(node.key);
        } else if (node.key instanceof Nodes.SymbolNode) {
            key = symbol((Nodes.SymbolNode) node.key, true);
        } else {
            key = interpolatedSymbol((Nodes.InterpolatedSymbolNode) node.key, true);
        }
        Space separatorPrefix = whitespace();
        Rb.Hash.KeyValue.Separator separator;
        if (label) {
            skip(":");
            separator = Rb.Hash.KeyValue.Separator.Colon;
        } else {
            skip("=>");
            separator = Rb.Hash.KeyValue.Separator.Rocket;
        }
        Markers markers = node.value instanceof Nodes.ImplicitNode ?
                Markers.EMPTY.add(new ImplicitValue(randomId(), str(((Nodes.SymbolNode) node.key).unescaped))) : Markers.EMPTY;
        return new Rb.Hash.KeyValue(randomId(), prefix, markers, key,
                padLeft(separatorPrefix, separator), convertExpression(node.value), null);
    }

    // ------------------------------------------------------------------ control flow

    @Override
    public J visitIfNode(Nodes.IfNode node) {
        Space prefix = whitespace();
        // A modifier's body can itself begin with `if`; use Prism's body location to
        // distinguish `if ... end if ...` from an ordinary conditional.
        if ((node.statements == null || charStart(node.statements) != charStart(node)) && peekKeyword("if")) {
            return conditional(node.predicate, node.statements, node.subsequent, "if", Markers.EMPTY)
                    .withPrefix(prefix);
        }
        if (node.subsequent instanceof Nodes.ElseNode) {
            return ternary(node).withPrefix(prefix);
        }
        return modifier(node.predicate, node.statements, "if", Markers.EMPTY).withPrefix(prefix);
    }

    @Override
    public J visitUnlessNode(Nodes.UnlessNode node) {
        Space prefix = whitespace();
        Markers markers = Markers.EMPTY.add(new Unless(randomId()));
        if ((node.statements == null || charStart(node.statements) != charStart(node)) && peekKeyword("unless")) {
            return conditional(node.predicate, node.statements, node.else_clause, "unless", markers)
                    .withPrefix(prefix);
        }
        return modifier(node.predicate, node.statements, "unless", markers).withPrefix(prefix);
    }

    private J.Ternary ternary(Nodes.IfNode node) {
        return new J.Ternary(
                randomId(),
                EMPTY,
                Markers.EMPTY,
                convertExpression(node.predicate),
                padLeft(sourceBefore("?"), bodyExpression(node.statements)),
                padLeft(sourceBefore(":"),
                        bodyExpression(((Nodes.ElseNode) node.subsequent).statements)),
                null
        );
    }

    private J.If modifier(Nodes.Node predicate, Nodes.@Nullable StatementsNode statements,
                          String keyword, Markers markers) {
        Statement then = bodyStatement(statements);
        JRightPadded<Statement> thenPart = padRight(then, whitespace());
        skip(keyword);
        Space conditionPrefix = whitespace();
        return new J.If(
                randomId(),
                EMPTY,
                markers.add(new IfModifier(randomId())),
                new J.ControlParentheses<>(randomId(), conditionPrefix, Markers.EMPTY,
                        padRight(convertExpression(predicate), EMPTY)),
                thenPart,
                null
        );
    }

    private J.If conditional(Nodes.Node predicate, Nodes.@Nullable StatementsNode statements,
                             Nodes.@Nullable Node subsequent, String keyword, Markers markers) {
        skip(keyword);
        Space conditionPrefix = whitespace();
        Expression condition = convertExpression(predicate);
        boolean explicitThen = source.startsWith("then", indexOfNextNonWhitespace(cursor));
        J.ControlParentheses<Expression> control = new J.ControlParentheses<>(
                randomId(),
                conditionPrefix,
                explicitThen ? Markers.EMPTY.add(new ExplicitThen(randomId())) : Markers.EMPTY,
                padRight(condition, explicitThen ? sourceBefore("then") : EMPTY)
        );

        Statement then = bodyStatement(statements);
        J.If.Else anElse = null;
        JRightPadded<Statement> thenPart;
        if (subsequent == null) {
            thenPart = padRight(then, sourceBefore("end"));
        } else {
            thenPart = padRight(then, EMPTY);
            Space elsePrefix = whitespace();
            if (subsequent instanceof Nodes.IfNode) {
                skip("els");
                anElse = new J.If.Else(randomId(), elsePrefix, Markers.EMPTY,
                        padRight(convertStatement(subsequent), EMPTY));
            } else {
                skip("else");
                Statement elseBody = bodyStatement(((Nodes.ElseNode) subsequent).statements);
                if (elseBody instanceof J.If) {
                    // The printer reads a bare `J.If` in the else part as an `elsif`, so an `else`
                    // whose whole body is a conditional has to be wrapped to stay distinguishable.
                    elseBody = new J.Block(randomId(), EMPTY, Markers.EMPTY, JRightPadded.build(false),
                            singletonList(padRight(elseBody, EMPTY)), EMPTY);
                }
                anElse = new J.If.Else(randomId(), elsePrefix, Markers.EMPTY,
                        padRight(elseBody, sourceBefore("end")));
            }
        }
        return new J.If(randomId(), EMPTY, markers, control, thenPart, anElse);
    }

    @Override
    public J visitWhileNode(Nodes.WhileNode node) {
        return loop(node, node.predicate, node.statements, Markers.EMPTY, "while");
    }

    @Override
    public J visitUntilNode(Nodes.UntilNode node) {
        return loop(node, node.predicate, node.statements, Markers.EMPTY.add(new Until(randomId())), "until");
    }

    private J loop(Nodes.Node node, Nodes.Node predicate, Nodes.@Nullable StatementsNode statements,
                   Markers markers, String keyword) {
        Space prefix = prefix(node);
        boolean isModifier = statements != null && charStart(statements) == charStart(node);
        if (!isModifier) {
            skip(keyword);
            Space conditionPrefix = whitespace();
            Expression condition = convertExpression(predicate);
            boolean explicitDo = peekKeywordAt("do", indexOfNextNonWhitespace(cursor));
            return new J.WhileLoop(
                    randomId(),
                    prefix,
                    markers,
                    new J.ControlParentheses<>(randomId(), conditionPrefix,
                            explicitDo ? Markers.EMPTY.add(new ExplicitDo(randomId())) : Markers.EMPTY,
                            padRight(condition, explicitDo ? sourceBefore("do") : EMPTY)),
                    padRight(bodyStatement(statements), sourceBefore("end"))
            );
        }
        JRightPadded<Statement> body = padRight(bodyStatement(statements), whitespace());
        skip(keyword);
        Space conditionPrefix = whitespace();
        return new J.WhileLoop(
                randomId(),
                prefix,
                markers.add(new WhileModifier(randomId())),
                new J.ControlParentheses<>(randomId(), conditionPrefix, Markers.EMPTY,
                        padRight(convertExpression(predicate), EMPTY)),
                body
        );
    }

    @Override
    public J visitForNode(Nodes.ForNode node) {
        Space prefix = prefix(node);
        skip("for");
        JRightPadded<Statement> variable = padRight(forVariables(node.index), sourceBefore("in"));
        JRightPadded<Expression> iterable = padRight(convertExpression(node.collection), whitespace());
        return new J.ForEachLoop(
                randomId(),
                prefix,
                Markers.EMPTY,
                new J.ForEachLoop.Control(randomId(), EMPTY, Markers.EMPTY, variable, iterable),
                padRight(bodyStatement(node.statements), sourceBefore("end"))
        );
    }

    /**
     * `for a, b in pairs` declares one variable per target, so the multiple targets become the
     * comma-separated names of a single declaration. Destructuring, rest targets and trailing
     * commas retain the same structured target tree used by multiple assignment.
     */
    private Statement forVariables(Nodes.Node index) {
        if (!(index instanceof Nodes.MultiTargetNode)) {
            return simpleForTarget(index) ? variableDeclaration(convertExpression(index)) : convertStatement(index);
        }
        Nodes.MultiTargetNode multi = (Nodes.MultiTargetNode) index;
        List<Nodes.Node> targets = multiTargets(multi.lefts, multi.rest, multi.rights);
        if (multi.rest != null || targets.isEmpty() || charStart(multi) < charStart(targets.get(0)) ||
                targets.stream().anyMatch(target -> !simpleForTarget(target))) {
            return convertStatement(multi);
        }
        Space prefix = prefix(multi);
        List<JRightPadded<J.VariableDeclarations.NamedVariable>> names = new ArrayList<>(targets.size());
        for (int i = 0; i < targets.size(); i++) {
            J target = convert(targets.get(i));
            if (!(target instanceof J.Identifier)) {
                throw new UnsupportedOperationException(String.format(
                        "A `for` loop variable of type %s is not yet implemented (%s at offset %d)",
                        targets.get(i).getClass().getSimpleName(), sourcePath, charStart(targets.get(i))));
            }
            names.add(padRight(new J.VariableDeclarations.NamedVariable(randomId(), target.getPrefix(),
                            Markers.EMPTY, ((J.Identifier) target).withPrefix(EMPTY), emptyList(), null, null),
                    i == targets.size() - 1 ? EMPTY : sourceBefore(",")));
        }
        return new J.VariableDeclarations(randomId(), prefix, Markers.EMPTY, emptyList(), emptyList(),
                null, null, names);
    }

    private boolean simpleForTarget(Nodes.Node target) {
        return target instanceof Nodes.LocalVariableTargetNode ||
                target instanceof Nodes.InstanceVariableTargetNode ||
                target instanceof Nodes.ClassVariableTargetNode ||
                target instanceof Nodes.GlobalVariableTargetNode ||
                target instanceof Nodes.ConstantTargetNode;
    }

    private J.VariableDeclarations variableDeclaration(Expression name) {
        return new J.VariableDeclarations(
                randomId(),
                name.getPrefix(),
                Markers.EMPTY,
                emptyList(),
                emptyList(),
                null,
                null,
                singletonList(padRight(new J.VariableDeclarations.NamedVariable(
                        randomId(), EMPTY, Markers.EMPTY, name.withPrefix(EMPTY), emptyList(), null, null
                ), EMPTY))
        );
    }

    @Override
    public J visitBreakNode(Nodes.BreakNode node) {
        Space prefix = prefix(node);
        skip("break");
        return new Rb.Break(randomId(), prefix, Markers.EMPTY,
                new J.Break(randomId(), EMPTY, Markers.EMPTY, null), argumentValue(node.arguments));
    }

    @Override
    public J visitNextNode(Nodes.NextNode node) {
        Space prefix = prefix(node);
        skip("next");
        return new Rb.Next(randomId(), prefix, Markers.EMPTY,
                new J.Continue(randomId(), EMPTY, Markers.EMPTY, null), argumentValue(node.arguments));
    }

    private Expression argumentValue(Nodes.@Nullable ArgumentsNode arguments) {
        if (arguments == null || arguments.arguments.length == 0) {
            return new J.Empty(randomId(), EMPTY, Markers.EMPTY);
        }
        if (arguments.arguments.length == 1) {
            return convertExpression(arguments.arguments[0]);
        }
        // Multiple control-flow values form an implicit array. A leading `[` belongs
        // to the first argument, not to the outer collection of returned values.
        return array(whitespace(), arguments.arguments, false);
    }

    @Override
    public J visitRedoNode(Nodes.RedoNode node) {
        Space prefix = prefix(node);
        skip("redo");
        return new Rb.Redo(randomId(), prefix, Markers.EMPTY);
    }

    @Override
    public J visitRetryNode(Nodes.RetryNode node) {
        Space prefix = prefix(node);
        skip("retry");
        return new Rb.Retry(randomId(), prefix, Markers.EMPTY);
    }

    @Override
    public J visitReturnNode(Nodes.ReturnNode node) {
        Space prefix = prefix(node);
        skip("return");
        return new J.Return(randomId(), prefix, Markers.EMPTY, argumentValue(node.arguments));
    }

    @Override
    public J visitYieldNode(Nodes.YieldNode node) {
        Space prefix = prefix(node);
        skip("yield");
        return new Rb.Yield(randomId(), prefix, Markers.EMPTY, callArguments(node.arguments, null));
    }

    @Override
    public J visitSuperNode(Nodes.SuperNode node) {
        Space prefix = prefix(node);
        J.Identifier name = identifier("super");
        return new J.MethodInvocation(randomId(), prefix, Markers.EMPTY, null, null, name,
                callArguments(node.arguments, node.block), null);
    }

    @Override
    public J visitForwardingSuperNode(Nodes.ForwardingSuperNode node) {
        Space prefix = prefix(node);
        J.Identifier name = identifier("super");
        return new J.MethodInvocation(randomId(), prefix, Markers.EMPTY, null, null, name,
                callArguments(null, node.block), null);
    }

    @Override
    public J visitPreExecutionNode(Nodes.PreExecutionNode node) {
        Space prefix = prefix(node);
        skip("BEGIN");
        return new Rb.PreExecution(randomId(), prefix, Markers.EMPTY, braceBlock(node.statements));
    }

    @Override
    public J visitPostExecutionNode(Nodes.PostExecutionNode node) {
        Space prefix = prefix(node);
        skip("END");
        return new Rb.PostExecution(randomId(), prefix, Markers.EMPTY, braceBlock(node.statements));
    }

    private J.Block braceBlock(Nodes.@Nullable StatementsNode statements) {
        Space prefix = sourceBefore("{");
        return new J.Block(randomId(), prefix, Markers.EMPTY, JRightPadded.build(false),
                statements(statements), sourceBefore("}"));
    }

    @Override
    public J visitBeginNode(Nodes.BeginNode node) {
        if (node.rescue_clause == null && node.else_clause == null && node.ensure_clause == null) {
            Space prefix = whitespace();
            skip("begin");
            return new Rb.Begin(randomId(), prefix, Markers.EMPTY,
                    new J.Block(randomId(), whitespace(), Markers.EMPTY, JRightPadded.build(false),
                            statements(node.statements), sourceBefore("end")));
        }
        return rescue(node);
    }

    private J rescue(Nodes.BeginNode node) {
        Space prefix = whitespace();
        // The implicit begin of a `def`, block or class body spans the whole construct, so only a
        // node that starts right at the cursor can be a `begin` of its own — the first statement of
        // an implicit body may itself be `begin`, which would otherwise be claimed here.
        boolean explicitBegin = cursor == charStart(node) && skip("begin");
        Space tryPrefix = whitespace();

        J.Block body = new J.Block(randomId(), EMPTY, Markers.EMPTY, JRightPadded.build(false),
                statements(node.statements), EMPTY);

        boolean expressionTarget = false;
        for (Nodes.RescueNode r = node.rescue_clause; r != null; r = r.subsequent) {
            expressionTarget |= r.reference != null &&
                    !(r.reference instanceof Nodes.LocalVariableTargetNode) &&
                    !(r.reference instanceof Nodes.InstanceVariableTargetNode) &&
                    !(r.reference instanceof Nodes.ClassVariableTargetNode) &&
                    !(r.reference instanceof Nodes.GlobalVariableTargetNode) &&
                    !(r.reference instanceof Nodes.ConstantTargetNode);
        }
        List<J.Try.Catch> catches = new ArrayList<>(2);
        List<Rb.RescueClause> clauses = expressionTarget ? new ArrayList<>() : null;
        for (Nodes.RescueNode r = node.rescue_clause; r != null; r = r.subsequent) {
            if (clauses == null) {
                catches.add(rescueClause(r));
            } else {
                clauses.add(expressionRescueClause(r));
            }
        }

        J.Block elseBlock = null;
        if (node.else_clause != null) {
            Space elsePrefix = sourceBefore("else");
            elseBlock = new J.Block(randomId(), elsePrefix, Markers.EMPTY, JRightPadded.build(false),
                    statements(node.else_clause.statements), EMPTY);
        }

        Space tail = whitespace();
        J.Block finallyBlock = null;
        if (node.ensure_clause != null) {
            skip("ensure");
            List<JRightPadded<Statement>> ensured = statements(node.ensure_clause.statements);
            Space beforeEnd = whitespace();
            if (explicitBegin) {
                skip("end");
            }
            finallyBlock = new J.Block(randomId(), tail, Markers.EMPTY, JRightPadded.build(false),
                    ensured, beforeEnd);
        } else {
            if (elseBlock != null) {
                elseBlock = elseBlock.withEnd(tail);
            } else if (clauses != null && !clauses.isEmpty()) {
                clauses = ListUtils.mapLast(clauses, c -> c.withBody(c.getBody().withEnd(tail)));
            } else if (!catches.isEmpty()) {
                catches = ListUtils.mapLast(catches, c -> c.withBody(c.getBody().withEnd(tail)));
            } else {
                body = body.withEnd(tail);
            }
            if (explicitBegin) {
                skip("end");
            }
        }

        return new Rb.Rescue(
                randomId(),
                prefix,
                explicitBegin ? Markers.EMPTY.add(new ExplicitBegin(randomId())) : Markers.EMPTY,
                new J.Try(randomId(), tryPrefix, Markers.EMPTY, JContainer.empty(), body, catches,
                        finallyBlock == null ? null : padLeft(EMPTY, finallyBlock)),
                elseBlock,
                clauses
        );
    }

    /**
     * `expr rescue fallback` is the same shape as a rescue clause with no exception types and a
     * one-statement body; the {@link RescueModifier} marker records that it was written inline.
     */
    @Override
    public J visitRescueModifierNode(Nodes.RescueModifierNode node) {
        Space prefix = prefix(node);
        J.Block body = new J.Block(randomId(), EMPTY, Markers.EMPTY, JRightPadded.build(false),
                singletonList(padRight(convertStatement(node.expression), EMPTY)), EMPTY);

        Space catchPrefix = sourceBefore("rescue");
        J.VariableDeclarations parameter = new J.VariableDeclarations(randomId(), EMPTY, Markers.EMPTY,
                emptyList(), emptyList(), new J.MultiCatch(randomId(), EMPTY, Markers.EMPTY, emptyList()),
                null, emptyList());
        J.Try.Catch handler = new J.Try.Catch(
                randomId(),
                catchPrefix,
                Markers.EMPTY,
                new J.ControlParentheses<>(randomId(), EMPTY, Markers.EMPTY, padRight(parameter, EMPTY)),
                new J.Block(randomId(), EMPTY, Markers.EMPTY, JRightPadded.build(false),
                        singletonList(padRight(convertStatement(node.rescue_expression), EMPTY)), EMPTY)
        );

        return new Rb.Rescue(
                randomId(),
                prefix,
                Markers.EMPTY.add(new RescueModifier(randomId())),
                new J.Try(randomId(), EMPTY, Markers.EMPTY, JContainer.empty(), body,
                        singletonList(handler), null),
                null
        );
    }

    private Rb.RescueClause expressionRescueClause(Nodes.RescueNode node) {
        Space prefix = sourceBefore("rescue");
        Space typesPrefix = whitespace();
        List<JRightPadded<NameTree>> types = new ArrayList<>(node.exceptions.length);
        for (int i = 0; i < node.exceptions.length; i++) {
            types.add(padRight(asTypeTree(convertExpression(node.exceptions[i])),
                    i == node.exceptions.length - 1 ? EMPTY : sourceBefore(",")));
        }
        TypeTree exceptionTypes = types.size() == 1 ? (TypeTree) types.get(0).getElement() :
                new J.MultiCatch(randomId(), EMPTY, Markers.EMPTY, types);
        Space beforeReference = whitespace();
        JLeftPadded<Expression> reference = null;
        Space bodyPrefix = beforeReference;
        if (skip("=>")) {
            reference = padLeft(beforeReference, convertExpression(node.reference));
            bodyPrefix = whitespace();
        }
        return new Rb.RescueClause(randomId(), prefix, Markers.EMPTY, typesPrefix, exceptionTypes,
                reference, rescueBody(bodyPrefix, node.statements));
    }

    private J.Try.Catch rescueClause(Nodes.RescueNode node) {
        Space prefix = sourceBefore("rescue");
        Space typesPrefix = whitespace();

        List<JRightPadded<NameTree>> exceptionTypes = new ArrayList<>(node.exceptions.length);
        for (int i = 0; i < node.exceptions.length; i++) {
            NameTree type = asTypeTree(convertExpression(node.exceptions[i]));
            exceptionTypes.add(padRight(type, i == node.exceptions.length - 1 ? EMPTY : sourceBefore(",")));
        }

        Space beforeName = whitespace();
        List<JRightPadded<J.VariableDeclarations.NamedVariable>> names = new ArrayList<>(1);
        Space bodyPrefix = beforeName;
        if (skip("=>")) {
            names.add(padRight(new J.VariableDeclarations.NamedVariable(randomId(), beforeName,
                    Markers.EMPTY, identifier(node.reference), emptyList(), null, null), EMPTY));
            bodyPrefix = whitespace();
        }

        TypeTree exceptionType = exceptionTypes.size() == 1 ?
                (TypeTree) exceptionTypes.get(0).getElement() :
                new J.MultiCatch(randomId(), EMPTY, Markers.EMPTY, exceptionTypes);

        return new J.Try.Catch(
                randomId(),
                prefix,
                Markers.EMPTY,
                new J.ControlParentheses<>(randomId(), EMPTY, Markers.EMPTY, padRight(
                        new J.VariableDeclarations(randomId(), typesPrefix, Markers.EMPTY, emptyList(),
                                emptyList(), exceptionType, null, names), EMPTY)),
                rescueBody(bodyPrefix, node.statements)
        );
    }

    private J.Block rescueBody(Space prefix, Nodes.@Nullable StatementsNode body) {
        boolean explicitThen = peekKeyword("then") && skip("then");
        return new J.Block(randomId(), prefix,
                explicitThen ? Markers.EMPTY.add(new ExplicitThen(randomId())) : Markers.EMPTY,
                JRightPadded.build(false), statements(body), EMPTY);
    }

    // ------------------------------------------------------------------ declarations

    @Override
    public J visitDefNode(Nodes.DefNode lazy) {
        Nodes.DefNode node = lazy.isLazy() ? lazy.getNonLazy() : lazy;
        Space prefix = whitespace();
        skip("def");

        Expression receiver = null;
        Space receiverSeparator = null;
        Markers receiverMarkers = Markers.EMPTY;
        if (node.receiver != null) {
            receiver = convertExpression(node.receiver);
            receiverSeparator = whitespace();
            if (skip("::")) {
                receiverMarkers = receiverMarkers.add(new Colon2(randomId()));
            } else {
                skip(".");
            }
        }

        J.MethodDeclaration.IdentifierWithAnnotations name =
                new J.MethodDeclaration.IdentifierWithAnnotations(identifier(str(node.name)), emptyList());

        Expression methodReceiver = receiver;
        Space methodReceiverSeparator = receiverSeparator;
        Markers methodReceiverMarkers = receiverMarkers;
        return inLocalScope(node.locals, LocalScope.Kind.Method, charStart(node), node.parameters, () -> {
            JContainer<Statement> parameters = methodParameters(node.parameters);

            J.Block body = endlessBody(node.body);
            if (body == null) {
                body = new J.Block(randomId(), EMPTY, Markers.EMPTY, JRightPadded.build(false),
                        implicitReturn(bodyStatements(node.body)), sourceBefore("end"));
            }

            //noinspection unchecked
            J.MethodDeclaration method = new J.MethodDeclaration(
                    randomId(),
                    prefix,
                    Markers.EMPTY,
                    emptyList(),
                    emptyList(),
                    null,
                    null,
                    name,
                    parameters,
                    emptyList(),
                    null,
                    body,
                    null,
                    null
            );

            if (methodReceiver != null) {
                return new Rb.ClassMethod(randomId(), method.getPrefix(), methodReceiverMarkers, methodReceiver,
                        padLeft(methodReceiverSeparator, method.withPrefix(EMPTY)));
            }
            return method;
        });
    }

    /**
     * A method evaluates to its last statement. Trailing `;` separators leave {@link J.Empty}
     * statements behind that one (`def x; a;; end`), so the value is the last one that is not empty.
     */
    private List<JRightPadded<Statement>> implicitReturn(List<JRightPadded<Statement>> statements) {
        int last = statements.size() - 1;
        while (last >= 0 && statements.get(last).getElement() instanceof J.Empty) {
            last--;
        }
        if (last < 0) {
            return statements;
        }
        int value = last;
        return ListUtils.map(statements, (i, statement) -> {
            J element = statement.getElement();
            if (i != value || element instanceof J.Return || !(element instanceof Expression)) {
                return statement;
            }
            return statement.withElement(new J.Return(randomId(), element.getPrefix(),
                    Markers.EMPTY.add(new ImplicitReturn(randomId())), ((Expression) element).withPrefix(EMPTY)));
        });
    }

    /**
     * An endless method (`def pi = 3.14`) has no `end`, so its body is a single-statement block
     * marked {@link OmitBraces}. The block prefix holds the space before the `=`. Prism exposes no
     * location for the `=`, so it is found by peeking past the parameter list.
     */
    private J.@Nullable Block endlessBody(Nodes.@Nullable Node body) {
        Optional<Space> equals = peekWhitespace(0, (n, before) ->
                source.startsWith("=", cursor) && !source.startsWith("==", cursor) ?
                        before : null);
        if (!equals.isPresent()) {
            return null;
        }
        skip("=");
        return new J.Block(randomId(), equals.get(), Markers.EMPTY.add(new OmitBraces(randomId())),
                JRightPadded.build(false), implicitReturn(bodyStatements(body)), EMPTY);
    }

    private JContainer<Statement> methodParameters(Nodes.@Nullable ParametersNode parameters) {
        List<Nodes.Node> params = new ArrayList<>();
        if (parameters != null) {
            collectParameters(parameters, params);
        }
        AtomicReference<Markers> markers = new AtomicReference<>(Markers.EMPTY);
        int nameEnd = cursor;
        Optional<JContainer<J>> built = peekWhitespace(0, (n, prefix) -> {
            boolean parens = source.startsWith("(", cursor) && sameLineAs(nameEnd);
            if (parens) {
                skip("(");
            } else {
                markers.set(markers.get().add(new OmitParentheses(randomId())));
            }
            List<JRightPadded<J>> mapped = new ArrayList<>(params.size());
            for (int i = 0; i < params.size(); i++) {
                J param = parameter(params.get(i));
                if (param instanceof J.Identifier) {
                    // `...` and other bare names still need to look like declarations
                    param = variableDeclaration((J.Identifier) param);
                }
                mapped.add(padRight(param, i == params.size() - 1 ?
                        maybeTrailingComma(markers, parens ? ")" : null) : sourceBefore(",")));
            }
            if (mapped.isEmpty()) {
                if (!parens) {
                    return null;
                }
                mapped = singletonList(padRight((J) new J.Empty(randomId(), EMPTY, Markers.EMPTY),
                        sourceBefore(")")));
            }
            return JContainer.build(prefix, mapped, markers.get());
        });
        //noinspection unchecked
        return (JContainer<Statement>) (JContainer<?>) built.orElseGet(
                () -> JContainer.<J>empty().withMarkers(markers.get()));
    }

    private void collectParameters(Nodes.ParametersNode parameters, List<Nodes.Node> into) {
        List<Nodes.Node> collected = new ArrayList<>();
        addAll(collected, parameters.requireds);
        addAll(collected, parameters.optionals);
        if (parameters.rest != null) {
            collected.add(parameters.rest);
        }
        addAll(collected, parameters.posts);
        addAll(collected, parameters.keywords);
        if (parameters.keyword_rest != null) {
            collected.add(parameters.keyword_rest);
        }
        if (parameters.block != null) {
            collected.add(parameters.block);
        }
        collected.removeIf(p -> p instanceof Nodes.ImplicitRestNode);
        collected.sort(Comparator.comparingInt(p -> p.startOffset));
        into.addAll(collected);
    }

    private J parameter(Nodes.Node node) {
        if (node instanceof Nodes.RequiredParameterNode) {
            return variableDeclaration(identifier(node));
        }
        if (node instanceof Nodes.OptionalParameterNode) {
            Nodes.OptionalParameterNode optional = (Nodes.OptionalParameterNode) node;
            Space prefix = prefix(node);
            J.Identifier name = localBindings.bind(identifier(str(optional.name)), node);
            return namedVariable(prefix, Markers.EMPTY, null, name,
                    padLeft(sourceBefore("="), convertExpression(optional.value)));
        }
        if (node instanceof Nodes.RestParameterNode) {
            Nodes.RestParameterNode rest = (Nodes.RestParameterNode) node;
            Space prefix = prefix(node);
            Space varargs = sourceBefore("*");
            J.Identifier name = localBindings.bind(identifier(rest.name == null ? "" : str(rest.name)), node);
            return namedVariable(prefix, Markers.EMPTY, varargs, name, null);
        }
        if (node instanceof Nodes.KeywordRestParameterNode) {
            Nodes.KeywordRestParameterNode rest = (Nodes.KeywordRestParameterNode) node;
            Space prefix = prefix(node);
            Space varargs = sourceBefore("**");
            J.Identifier name = localBindings.bind(identifier(rest.name == null ? "" : str(rest.name)), node);
            return namedVariable(prefix, Markers.EMPTY.add(new KeywordRestArgument(randomId())),
                    varargs, name, null);
        }
        if (node instanceof Nodes.RequiredKeywordParameterNode) {
            Nodes.RequiredKeywordParameterNode kw = (Nodes.RequiredKeywordParameterNode) node;
            Space prefix = prefix(node);
            J.Identifier name = localBindings.bind(identifier(str(kw.name)), node);
            return namedVariable(prefix, Markers.EMPTY.add(new KeywordArgument(randomId())), null, name,
                    padLeft(sourceBefore(":"), new J.Empty(randomId(), EMPTY, Markers.EMPTY)));
        }
        if (node instanceof Nodes.OptionalKeywordParameterNode) {
            Nodes.OptionalKeywordParameterNode kw = (Nodes.OptionalKeywordParameterNode) node;
            Space prefix = prefix(node);
            J.Identifier name = localBindings.bind(identifier(str(kw.name)), node);
            return namedVariable(prefix, Markers.EMPTY.add(new KeywordArgument(randomId())), null, name,
                    padLeft(sourceBefore(":"), convertExpression(kw.value)));
        }
        if (node instanceof Nodes.BlockParameterNode) {
            Nodes.BlockParameterNode block = (Nodes.BlockParameterNode) node;
            Space prefix = prefix(node);
            skip("&");
            return new Rb.BlockArgument(randomId(), prefix, Markers.EMPTY,
                    localBindings.bind(identifier(block.name == null ? "" : str(block.name)), node));
        }
        if (node instanceof Nodes.BlockLocalVariableNode) {
            return identifier(node);
        }
        if (node instanceof Nodes.ForwardingParameterNode) {
            return identifier(node);
        }
        return convert(node);
    }

    private J.VariableDeclarations namedVariable(Space prefix, Markers markers, @Nullable Space varargs,
                                                 J.Identifier name,
                                                 @Nullable JLeftPadded<Expression> initializer) {
        return new J.VariableDeclarations(
                randomId(),
                prefix,
                markers,
                emptyList(),
                emptyList(),
                null,
                varargs,
                singletonList(padRight(new J.VariableDeclarations.NamedVariable(
                        randomId(), EMPTY, Markers.EMPTY, name, emptyList(), initializer, null), EMPTY))
        );
    }

    @Override
    public J visitClassNode(Nodes.ClassNode node) {
        Space prefix = prefix(node);
        skip("class");
        Expression namespace = null;
        Space beforeColon2 = EMPTY;
        J.Identifier name;
        if (node.constant_path instanceof Nodes.ConstantPathNode) {
            Nodes.ConstantPathNode path = (Nodes.ConstantPathNode) node.constant_path;
            Space namePrefix = prefix(path);
            namespace = (path.parent == null ? new J.Empty(randomId(), EMPTY, Markers.EMPTY) :
                    convertExpression(path.parent)).withPrefix(namePrefix);
            beforeColon2 = sourceBefore("::");
            name = identifier(str(path.name));
        } else {
            name = identifier(node.constant_path);
        }

        JLeftPadded<TypeTree> extendings = null;
        if (node.superclass != null) {
            extendings = padLeft(sourceBefore("<"), convertTypeTree(node.superclass));
        }

        JLeftPadded<TypeTree> classExtends = extendings;
        Space declarationPrefix = namespace == null ? prefix : EMPTY;
        J.ClassDeclaration declaration = (J.ClassDeclaration) inLocalScope(node.locals, LocalScope.Kind.Class, charStart(node), null, () -> {
            return new J.ClassDeclaration(
                    randomId(),
                    declarationPrefix,
                    Markers.EMPTY,
                    emptyList(),
                    emptyList(),
                    new J.ClassDeclaration.Kind(randomId(), EMPTY, Markers.EMPTY, emptyList(),
                            J.ClassDeclaration.Kind.Type.Class),
                    name,
                    null,
                    null,
                    classExtends,
                    null,
                    null,
                    keywordBlock(node.body, "end"),
                    null
            );
        });
        return namespace == null ? declaration : new Rb.QualifiedClass(randomId(), prefix, Markers.EMPTY,
                namespace, beforeColon2, declaration);
    }

    @Override
    public J visitModuleNode(Nodes.ModuleNode node) {
        Space prefix = prefix(node);
        skip("module");
        Expression name = convertExpression(node.constant_path);
        return inLocalScope(node.locals, LocalScope.Kind.Module, charStart(node), null, () ->
                new Rb.Module(randomId(), prefix, Markers.EMPTY, name, keywordBlock(node.body, "end")));
    }

    @Override
    public J visitSingletonClassNode(Nodes.SingletonClassNode node) {
        Space prefix = prefix(node);
        skip("class");
        JLeftPadded<Expression> receiver = padLeft(sourceBefore("<<"), convertExpression(node.expression));
        return inLocalScope(node.locals, LocalScope.Kind.SingletonClass, charStart(node), null, () ->
                new Rb.OpenEigenclass(randomId(), prefix, Markers.EMPTY, receiver, keywordBlock(node.body, "end")));
    }

    @Override
    public J visitAliasMethodNode(Nodes.AliasMethodNode node) {
        Space prefix = prefix(node);
        skip("alias");
        return new Rb.Alias(randomId(), prefix, Markers.EMPTY,
                methodName(node.new_name), methodName(node.old_name));
    }

    @Override
    public J visitAliasGlobalVariableNode(Nodes.AliasGlobalVariableNode node) {
        Space prefix = prefix(node);
        skip("alias");
        return new Rb.Alias(randomId(), prefix, Markers.EMPTY,
                methodName(node.new_name), methodName(node.old_name));
    }

    /**
     * A `# shareable_constant_value:` magic comment makes Prism wrap each constant assignment that
     * follows it. The comment round-trips as an ordinary comment and the wrapper spans exactly its
     * assignment, so it contributes nothing of its own to the tree.
     */
    @Override
    public J visitShareableConstantNode(Nodes.ShareableConstantNode node) {
        return convert(node.write);
    }

    @Override
    public J visitUndefNode(Nodes.UndefNode node) {
        Space prefix = prefix(node);
        skip("undef");
        List<JRightPadded<Expression>> names = new ArrayList<>(node.names.length);
        for (int i = 0; i < node.names.length; i++) {
            names.add(padRight(methodName(node.names[i]),
                    i == node.names.length - 1 ? EMPTY : sourceBefore(",")));
        }
        return new Rb.Undef(randomId(), prefix, Markers.EMPTY,
                JContainer.build(EMPTY, names, Markers.EMPTY));
    }

    /**
     * The method named by an `alias` or `undef`. Prism gives a `SymbolNode` whether the source
     * writes the name bare or as `:sym`, and only the leading colon tells them apart.
     */
    private Expression methodName(Nodes.Node node) {
        if (!(node instanceof Nodes.SymbolNode)) {
            return convertExpression(node);
        }
        return source.charAt(charStart(node)) == ':' ?
                symbol((Nodes.SymbolNode) node, false) : identifier(node);
    }

    // ------------------------------------------------------------------ case / pattern matching

    @Override
    public J visitCaseNode(Nodes.CaseNode node) {
        Space prefix = prefix(node);
        skip("case");
        J.ControlParentheses<Expression> selector = new J.ControlParentheses<>(randomId(), EMPTY,
                Markers.EMPTY, padRight(convertExpression(node.predicate), EMPTY));

        List<JRightPadded<Statement>> cases = new ArrayList<>(node.conditions.length);
        emptySeparators(cases);
        for (Nodes.WhenNode when : node.conditions) {
            cases.add(padRight(caseClause(when, when.conditions, when.statements, false), EMPTY));
        }
        return switchStatement(prefix, selector, cases, node.else_clause);
    }

    @Override
    public J visitCaseMatchNode(Nodes.CaseMatchNode node) {
        Space prefix = prefix(node);
        skip("case");
        J.ControlParentheses<Expression> selector = new J.ControlParentheses<>(randomId(), EMPTY,
                Markers.EMPTY, padRight(convertExpression(node.predicate), EMPTY));

        List<JRightPadded<Statement>> cases = new ArrayList<>(node.conditions.length);
        emptySeparators(cases);
        for (Nodes.InNode in : node.conditions) {
            cases.add(padRight(caseClause(in, new Nodes.Node[]{in.pattern}, in.statements, true), EMPTY));
        }
        return switchStatement(prefix, selector, cases, node.else_clause);
    }

    private J.Switch switchStatement(Space prefix, J.ControlParentheses<Expression> selector,
                                     List<JRightPadded<Statement>> cases, Nodes.@Nullable ElseNode elseNode) {
        J.Block caseBlock;
        if (elseNode == null) {
            caseBlock = new J.Block(randomId(), EMPTY, Markers.EMPTY, JRightPadded.build(false),
                    cases, sourceBefore("end"));
        } else {
            Space elsePrefix = sourceBefore("else");
            JContainer<Statement> body = JContainer.build(whitespace(),
                    statements(elseNode.statements), Markers.EMPTY);
            cases = ListUtils.concat(cases, padRight((Statement) new J.Case(randomId(), elsePrefix,
                    Markers.EMPTY, J.Case.Type.Statement, null, null, JContainer.empty(), null, body,
                    null), EMPTY));
            caseBlock = new J.Block(randomId(), EMPTY, Markers.EMPTY, JRightPadded.build(false),
                    cases, sourceBefore("end"));
        }
        return new J.Switch(randomId(), prefix, Markers.EMPTY, selector, caseBlock);
    }

    private J.Case caseClause(Nodes.Node node, Nodes.Node[] labels, Nodes.@Nullable StatementsNode statements,
                              boolean pattern) {
        Space prefix = prefix(node);
        skip(pattern ? "in" : "when");
        JContainer<J> caseLabels = caseLabels(labels, pattern);
        Markers markers = pattern ?
                Markers.EMPTY.add(new PatternCase(randomId(), PatternCase.Operator.In)) : Markers.EMPTY;
        JContainer<Statement> body = JContainer.build(whitespace(), statements(statements), Markers.EMPTY);
        return new J.Case(randomId(), prefix, markers, J.Case.Type.Statement, null, null, caseLabels,
                null, body, null);
    }

    private JContainer<J> caseLabels(Nodes.Node[] labels, boolean pattern) {
        Space before = whitespace();
        List<JRightPadded<J>> mapped = new ArrayList<>(labels.length);
        for (int i = 0; i < labels.length; i++) {
            J label = pattern ? patternLabel(labels[i]) : convert(labels[i]);
            mapped.add(padRight(label, i == labels.length - 1 ? EMPTY : sourceBefore(",")));
        }
        JContainer<J> container = JContainer.build(before, mapped, Markers.EMPTY);
        return peekWhitespace(container, (c, beforeBody) -> {
            if (peekKeyword("then")) {
                skip("then");
                return c.withMarkers(c.getMarkers().add(new ExplicitThen(randomId())))
                        .getPadding().withElements(ListUtils.mapLast(c.getPadding().getElements(),
                                last -> last.withAfter(beforeBody)));
            }
            return null;
        }).orElse(container);
    }

    @Override
    public J visitMatchPredicateNode(Nodes.MatchPredicateNode node) {
        Space prefix = prefix(node);
        Expression left = convertExpression(node.value);
        return new Rb.BooleanCheck(randomId(), prefix, Markers.EMPTY, left,
                inlinePattern(node.pattern, "in", PatternCase.Operator.In), null);
    }

    @Override
    public J visitMatchRequiredNode(Nodes.MatchRequiredNode node) {
        Space prefix = prefix(node);
        Expression left = convertExpression(node.value);
        return new Rb.RightwardAssignment(randomId(), prefix, Markers.EMPTY, left,
                inlinePattern(node.pattern, "=>", PatternCase.Operator.Rightward), null);
    }

    private J.Case inlinePattern(Nodes.Node pattern, String keyword, PatternCase.Operator operator) {
        Space prefix = whitespace();
        skip(keyword);
        JContainer<J> labels = JContainer.build(whitespace(),
                singletonList(padRight(convert(pattern), EMPTY)), Markers.EMPTY);
        return new J.Case(randomId(), prefix, Markers.EMPTY.add(new PatternCase(randomId(), operator)),
                J.Case.Type.Statement, null, null, labels, null, JContainer.empty(), null);
    }

    /**
     * A guard (`in [x, y] if x > y`) reuses Prism's `if`/`unless` modifier node, with the pattern
     * standing where the modified statement normally would.
     */
    private J patternLabel(Nodes.Node label) {
        if (label instanceof Nodes.IfNode) {
            Nodes.IfNode iff = (Nodes.IfNode) label;
            return patternGuard(iff, iff.statements, iff.predicate, "if", Markers.EMPTY);
        } else if (label instanceof Nodes.UnlessNode) {
            Nodes.UnlessNode unless = (Nodes.UnlessNode) label;
            return patternGuard(unless, unless.statements, unless.predicate, "unless",
                    Markers.EMPTY.add(new Unless(randomId())));
        }
        return convert(label);
    }

    private J patternGuard(Nodes.Node node, Nodes.@Nullable StatementsNode pattern, Nodes.Node predicate,
                           String keyword, Markers markers) {
        Space prefix = prefix(node);
        Expression patternExpr = convertExpression(pattern == null || pattern.body.length == 0 ?
                null : pattern.body[0]);
        return new Rb.PatternGuard(randomId(), prefix, markers, patternExpr,
                padLeft(sourceBefore(keyword), convertExpression(predicate)));
    }

    @Override
    public J visitCapturePatternNode(Nodes.CapturePatternNode node) {
        Space prefix = prefix(node);
        Expression pattern = convertExpression(node.value);
        return new Rb.PatternBinding(randomId(), prefix, Markers.EMPTY, pattern,
                padLeft(sourceBefore("=>"), identifier(node.target)));
    }

    @Override
    public J visitAlternationPatternNode(Nodes.AlternationPatternNode node) {
        Space prefix = prefix(node);
        Expression left = convertExpression(node.left);
        return new Rb.Binary(randomId(), prefix, Markers.EMPTY, left,
                padLeft(sourceBefore("|"), Rb.Binary.Type.PatternOr), convertExpression(node.right),
                null);
    }

    @Override
    public J visitPinnedVariableNode(Nodes.PinnedVariableNode node) {
        Space prefix = prefix(node);
        skip("^");
        return new Rb.Unary(randomId(), prefix, Markers.EMPTY, Rb.Unary.Type.Pin,
                convertExpression(node.variable));
    }

    /**
     * The parentheses a pinned expression requires have no node of their own, so they are read back
     * off the source between the `^` and the expression's start.
     */
    @Override
    public J visitPinnedExpressionNode(Nodes.PinnedExpressionNode node) {
        Space prefix = prefix(node);
        skip("^");
        Space beforeParentheses = whitespace();
        skip("(");
        J.Parentheses<Expression> parenthesized = new J.Parentheses<>(randomId(), beforeParentheses,
                Markers.EMPTY, padRight(convertExpression(node.expression), sourceBefore(")")));
        return new Rb.Unary(randomId(), prefix, Markers.EMPTY, Rb.Unary.Type.Pin, parenthesized);
    }

    @Override
    public J visitArrayPatternNode(Nodes.ArrayPatternNode node) {
        List<Nodes.Node> elements = new ArrayList<>();
        addAll(elements, node.requireds);
        if (node.rest != null) {
            elements.add(node.rest);
        }
        addAll(elements, node.posts);
        return patternWithConstant(node, node.constant, elements.toArray(new Nodes.Node[0]), "[");
    }

    @Override
    public J visitFindPatternNode(Nodes.FindPatternNode node) {
        List<Nodes.Node> elements = new ArrayList<>();
        if (node.left != null) {
            elements.add(node.left);
        }
        addAll(elements, node.requireds);
        if (node.right != null) {
            elements.add(node.right);
        }
        return patternWithConstant(node, node.constant, elements.toArray(new Nodes.Node[0]), "[");
    }

    private J patternWithConstant(Nodes.Node node, Nodes.@Nullable Node constant, Nodes.Node[] elements,
                                  String defaultDelimiter) {
        Space prefix = prefix(node);
        if (constant == null) {
            return array(prefix, elements);
        }
        Expression constantExpr = convertExpression(constant);
        Space beforeDelimiter = whitespace();
        String delimiter = source.substring(cursor, cursor + 1);
        skip(delimiter);
        Rb.Array inner = new Rb.Array(randomId(), EMPTY, Markers.EMPTY, patternElements(elements), null);
        return new Rb.StructPattern(
                randomId(),
                prefix,
                Markers.EMPTY,
                constantExpr,
                delimiter,
                JContainer.build(beforeDelimiter,
                        singletonList(padRight((Expression) inner,
                                sourceBefore(StringUtils.endDelimiter(delimiter)))),
                        Markers.EMPTY)
        );
    }

    private JContainer<Expression> patternElements(Nodes.Node[] elements) {
        List<JRightPadded<Expression>> mapped = new ArrayList<>(elements.length);
        for (int i = 0; i < elements.length; i++) {
            mapped.add(padRight(convertExpression(elements[i]),
                    i == elements.length - 1 ? EMPTY : sourceBefore(",")));
        }
        if (mapped.isEmpty()) {
            mapped = singletonList(padRight((Expression) new J.Empty(randomId(), EMPTY, Markers.EMPTY), EMPTY));
        }
        return JContainer.build(EMPTY, mapped, Markers.EMPTY.add(new OmitParentheses(randomId())));
    }

    @Override
    public J visitHashPatternNode(Nodes.HashPatternNode node) {
        Space prefix = prefix(node);
        if (node.constant == null) {
            return hash(prefix, node.elements, node.rest);
        }
        Expression constantExpr = convertExpression(node.constant);
        Space beforeDelimiter = whitespace();
        String delimiter = source.substring(cursor, cursor + 1);
        skip(delimiter);
        Rb.Hash inner = hash(EMPTY, node.elements, node.rest);
        return new Rb.StructPattern(
                randomId(),
                prefix,
                Markers.EMPTY,
                constantExpr,
                delimiter,
                JContainer.build(beforeDelimiter,
                        singletonList(padRight((Expression) inner,
                                sourceBefore(StringUtils.endDelimiter(delimiter)))),
                        Markers.EMPTY)
        );
    }

    /**
     * `**nil` refuses keyword arguments. Prism gives it one node with no child, so the `nil` is read
     * back off the source as the identifier every other `nil` maps to.
     */
    @Override
    public J visitNoKeywordsParameterNode(Nodes.NoKeywordsParameterNode node) {
        Space prefix = prefix(node);
        skip("**");
        return new Rb.Splat(randomId(), prefix, Markers.EMPTY, Rb.Splat.Operator.Hash, identifier("nil"));
    }

    /**
     * {@code &nil} refuses a block, and is the same {@code &} + expression shape as any other block
     * argument.
     */
    @Override
    public J visitNoBlockParameterNode(Nodes.NoBlockParameterNode node) {
        Space prefix = prefix(node);
        skip("&");
        return new Rb.BlockArgument(randomId(), prefix, Markers.EMPTY, identifier("nil"));
    }
}
