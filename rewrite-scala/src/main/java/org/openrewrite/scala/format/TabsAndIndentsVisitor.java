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
package org.openrewrite.scala.format;

import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.Tree;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.style.TabsAndIndentsStyle;
import org.openrewrite.java.tree.*;
import org.openrewrite.scala.ScalaIsoVisitor;
import org.openrewrite.marker.Markers;
import org.openrewrite.scala.marker.AsInstanceOfPrefix;
import org.openrewrite.scala.marker.ChainedPackage;
import org.openrewrite.scala.marker.EndMarker;
import org.openrewrite.scala.marker.GivenWith;
import org.openrewrite.scala.marker.IndentedSyntax;
import org.openrewrite.scala.marker.MethodBodyEqualsPrefix;
import org.openrewrite.scala.marker.OmitBraces;
import org.openrewrite.scala.marker.PartialFunctionLiteral;
import org.openrewrite.scala.marker.TrailingComma;
import org.openrewrite.scala.marker.UsingArguments;
import org.openrewrite.scala.marker.ValVarKeyword;
import org.openrewrite.scala.tree.S;

import java.util.Iterator;
import java.util.List;

/**
 * Re-indents every line of Scala code according to its nesting, never adding or removing line breaks.
 * <p>
 * Each tree that starts a line records the indentation of that line as its {@code anchor}. Lines are
 * indented relative to the nearest enclosing anchor: block statements by the indent size, closing
 * delimiters and continuation keywords ({@code else}, {@code catch}, {@code finally}, {@code yield})
 * at the anchor itself, and any other wrapped element by the continuation indent. Whitespace whose
 * following token cannot be classified is left untouched, which matters for indentation-sensitive
 * Scala 3 syntax.
 */
public class TabsAndIndentsVisitor<P> extends ScalaIsoVisitor<P> {
    private static final String ANCHOR = "anchor";
    private static final String NEXT_STATEMENT_STARTS_LINE = "nextStatementStartsLine";
    private static final String BLOCK_BASE = "blockBase";

    private final TabsAndIndentsStyle style;

    @Nullable
    private final Tree stopAfter;

    public TabsAndIndentsVisitor(TabsAndIndentsStyle style, @Nullable Tree stopAfter) {
        this.style = style;
        this.stopAfter = stopAfter;
    }

    @Override
    public @Nullable J visit(@Nullable Tree tree, P p, Cursor parent) {
        setCursor(parent);
        Iterator<Cursor> ancestors = parent.getPathAsCursors();
        while (ancestors.hasNext()) {
            Cursor c = ancestors.next();
            if (c.getValue() instanceof J) {
                Integer indent = lineIndent(c);
                if (indent != null && c.getMessage(ANCHOR) == null) {
                    c.putMessage(ANCHOR, indent);
                }
            }
        }
        return visit(tree, p);
    }

    @Override
    public @Nullable J visit(@Nullable Tree tree, P p) {
        if (getCursor().getNearestMessage("stop") != null) {
            return (J) tree;
        }
        return super.visit(tree, p);
    }

    @Override
    public @Nullable J postVisit(J tree, P p) {
        if (stopAfter != null && stopAfter.isScope(tree)) {
            getCursor().putMessageOnFirstEnclosing(JavaSourceFile.class, "stop", true);
        }
        return super.postVisit(tree, p);
    }

    @Override
    public @Nullable J preVisit(J tree, P p) {
        if (tree instanceof JavaSourceFile) {
            getCursor().putMessage(ANCHOR, 0);
            return tree;
        }
        return indentMarkers(indentPrefix(tree));
    }

    private J indentMarkers(J tree) {
        Markers markers = tree.getMarkers();
        int anchor = anchor(getCursor());
        int continuation = anchor + style.getContinuationIndent();
        MethodBodyEqualsPrefix equals = markers.findFirst(MethodBodyEqualsPrefix.class).orElse(null);
        if (equals != null && hasLineBreak(equals.getPrefix())) {
            markers = markers.setByType(equals.withPrefix(indentTo(equals.getPrefix(), continuation, continuation)));
        }
        AsInstanceOfPrefix asInstanceOf = markers.findFirst(AsInstanceOfPrefix.class).orElse(null);
        if (asInstanceOf != null && hasLineBreak(asInstanceOf.getPrefix())) {
            markers = markers.setByType(asInstanceOf.withPrefix(indentTo(asInstanceOf.getPrefix(), continuation, continuation)));
        }
        ValVarKeyword valVar = markers.findFirst(ValVarKeyword.class).orElse(null);
        if (valVar != null && valVar.beforeKeyword().indexOf('\n') >= 0 && valVar.beforeKeyword().trim().isEmpty()) {
            markers = markers.setByType(valVar.copy(valVar.id(), reindent(valVar.beforeKeyword(), anchor)));
        }
        EndMarker end = markers.findFirst(EndMarker.class).orElse(null);
        if (end != null && hasLineBreak(end.getBeforeEnd())) {
            markers = markers.setByType(end.withBeforeEnd(indentTo(end.getBeforeEnd(), anchor + style.getIndentSize(), anchor)));
        }
        return markers == tree.getMarkers() ? tree : tree.withMarkers(markers);
    }

    private J indentPrefix(J tree) {
        Space prefix = tree.getPrefix();
        Cursor parent = getCursor().getParentOrThrow();
        if (!hasLineBreak(prefix) || isWrapper(tree)) {
            return tree;
        }
        J parentTree = parentTree(getCursor());
        int indent;
        if (tree instanceof J.Block && isBraceless((J.Block) tree)) {
            // The line break before a braceless body belongs to its first statement
            indent = anchor(parent) + style.getIndentSize();
            getCursor().putMessage(NEXT_STATEMENT_STARTS_LINE, true);
            return tree.withPrefix(indentTo(prefix, indent, indent));
        } else if (parentTree instanceof JavaSourceFile) {
            J.Package pkg = ((JavaSourceFile) parentTree).getPackageDeclaration();
            indent = pkg != null && tree != pkg && pkg.getMarkers().findFirst(IndentedSyntax.class).isPresent() ?
                    style.getIndentSize() : 0;
        } else if (parentTree instanceof J.Block && isStatementOf((J.Block) parentTree, getCursor())) {
            indent = blockBase(cursorOf(getCursor(), parentTree)) + style.getIndentSize();
        } else if (tree instanceof J.Block) {
            indent = bodyOfHeader((J.Block) tree, parentTree) ? anchor(parent) : anchor(parent) + style.getContinuationIndent();
        } else if (tree instanceof J.Lambda && tree.getMarkers().findFirst(PartialFunctionLiteral.class).isPresent()) {
            indent = anchor(parent) + style.getIndentSize();
        } else if (tree instanceof J.If.Else || tree instanceof J.Try.Catch ||
                   alignsWithDeclaration(tree, parentTree) && !isWithinPrimaryConstructor(getCursor())) {
            indent = anchor(parent);
        } else if (isCatchParameter(getCursor())) {
            Cursor catchCursor = getCursor().dropParentUntil(J.Try.Catch.class::isInstance);
            indent = anchor(catchCursor.getParentOrThrow()) + style.getIndentSize();
            catchCursor.putMessage(ANCHOR, indent);
        } else {
            indent = anchor(parent) + style.getContinuationIndent();
        }
        getCursor().putMessage(ANCHOR, indent);
        if (tree instanceof J.Block) {
            getCursor().putMessage(BLOCK_BASE, indent);
        }
        return tree.withPrefix(indentTo(prefix, indent, indent));
    }

    @Override
    public <T> @Nullable JRightPadded<T> visitRightPadded(@Nullable JRightPadded<T> right, JRightPadded.Location loc, P p) {
        if (right == null) {
            return null;
        }
        Cursor parent = getCursor();
        Object parentValue = parent.getValue();
        if (loc == JRightPadded.Location.BLOCK_STATEMENT && parentValue instanceof J.Block) {
            return visitBlockStatement(right, (J.Block) parentValue, p);
        }

        boolean startsUsingLine = startsUsingLine(parentValue, right);
        if (startsUsingLine) {
            parent.putMessage(ANCHOR, anchor(parent) + style.getContinuationIndent());
        }
        JRightPadded<T> r = super.visitRightPadded(right, loc, p);
        if (startsUsingLine) {
            parent.pollMessage(ANCHOR);
        }
        if (r == null) {
            return null;
        }
        if ((loc == JRightPadded.Location.METHOD_SELECT || loc == JRightPadded.Location.INSTANCEOF) && hasLineBreak(r.getAfter())) {
            int indent = anchor(parent) + style.getContinuationIndent();
            parent.putMessage(ANCHOR, indent);
            return r.withAfter(indentTo(r.getAfter(), indent, indent));
        }
        List<? extends JRightPadded<?>> elements = delimitedElements(parentValue);
        if (elements != null) {
            boolean last = elements.get(elements.size() - 1) == right;
            if (parentValue instanceof J.Lambda.Parameters && !((J.Lambda.Parameters) parentValue).isParenthesized()) {
                last = false;
            }
            int anchor = anchor(parent);
            int continuation = anchor + style.getContinuationIndent();
            TrailingComma trailingComma = r.getMarkers().findFirst(TrailingComma.class).orElse(null);
            if (trailingComma != null && hasLineBreak(trailingComma.getPrefix())) {
                r = r.withMarkers(r.getMarkers().setByType(trailingComma.withPrefix(indentTo(trailingComma.getPrefix(), continuation, continuation))));
            }
            if (hasLineBreak(r.getAfter())) {
                r = r.withAfter(indentTo(r.getAfter(), continuation, last && isDelimited(loc) ? anchor : continuation));
            }
        }
        return r;
    }

    private <T> @Nullable JRightPadded<T> visitBlockStatement(JRightPadded<T> right, J.Block block, P p) {
        Cursor blockCursor = getCursor();
        int statementIndent = blockBase(blockCursor) + style.getIndentSize();
        boolean startsLine = blockCursor.pollMessage(NEXT_STATEMENT_STARTS_LINE) != null ||
                             right.getElement() instanceof J && hasLineBreak(((J) right.getElement()).getPrefix());
        if (startsLine) {
            blockCursor.putMessage(ANCHOR, statementIndent);
        } else {
            blockCursor.pollMessage(ANCHOR);
        }
        JRightPadded<T> r = super.visitRightPadded(right, JRightPadded.Location.BLOCK_STATEMENT, p);
        blockCursor.pollMessage(ANCHOR);
        if (r == null || !hasLineBreak(r.getAfter())) {
            return r;
        }
        List<JRightPadded<Statement>> statements = block.getPadding().getStatements();
        if (statements.get(statements.size() - 1) != right) {
            blockCursor.putMessage(NEXT_STATEMENT_STARTS_LINE, true);
            return r.withAfter(indentTo(r.getAfter(), statementIndent, statementIndent));
        }
        if (!isBraceless(block) && block.getEnd().isEmpty()) {
            return r.withAfter(indentTo(r.getAfter(), statementIndent, statementIndent - style.getIndentSize()));
        }
        return r;
    }

    @Override
    public <T> @Nullable JLeftPadded<T> visitLeftPadded(@Nullable JLeftPadded<T> left, JLeftPadded.Location loc, P p) {
        if (left == null) {
            return null;
        }
        Cursor parent = getCursor();
        setCursor(new Cursor(parent, left));
        Space before = left.getBefore();
        if (hasLineBreak(before)) {
            boolean align = parent.getValue() instanceof S.Try || parent.getValue() instanceof J.Try ||
                            loc == JLeftPadded.Location.WHILE_CONDITION && parent.getValue() instanceof J.DoWhileLoop ||
                            parent.getValue() instanceof J.FieldAccess &&
                            parent.<J.FieldAccess>getValue().getMarkers().findFirst(ChainedPackage.class).isPresent();
            int indent = align ? anchor(parent) : anchor(parent) + style.getContinuationIndent();
            before = indentTo(before, indent, indent);
            getCursor().putMessage(ANCHOR, indent);
        }
        T t = left.getElement();
        if (t instanceof J) {
            //noinspection unchecked
            t = (T) visit((J) t, p);
        }
        setCursor(parent);
        if (t == null) {
            return null;
        }
        return t == left.getElement() && before == left.getBefore() ? left : new JLeftPadded<>(before, t, left.getMarkers());
    }

    @Override
    public <J2 extends J> @Nullable JContainer<J2> visitContainer(@Nullable JContainer<J2> container, JContainer.Location loc, P p) {
        JContainer<J2> c = super.visitContainer(container, loc, p);
        if (c == null) {
            return null;
        }
        int indent = anchor(getCursor()) + style.getContinuationIndent();
        UsingArguments using = c.getMarkers().findFirst(UsingArguments.class).orElse(null);
        if (using != null && hasLineBreak(using.getPrefix())) {
            c = c.withMarkers(c.getMarkers().setByType(using.withPrefix(indentTo(using.getPrefix(), indent, indent))));
        }
        if (!hasLineBreak(c.getBefore())) {
            return c;
        }
        return c.withBefore(indentTo(c.getBefore(), indent, indent));
    }

    /** Whether {@code element} is an argument that shares its line with the {@code using} that starts that line. */
    private static boolean startsUsingLine(Object parentValue, JRightPadded<?> element) {
        if (!(parentValue instanceof JContainer)) {
            return false;
        }
        JContainer<?> container = (JContainer<?>) parentValue;
        return container.getPadding().getElements().get(0) == element &&
               !hasLineBreak(((J) element.getElement()).getPrefix()) &&
               container.getMarkers().findFirst(UsingArguments.class)
                       .filter(using -> hasLineBreak(using.getPrefix()))
                       .isPresent();
    }

    @Override
    public Space visitSpace(@Nullable Space space, Space.Location loc, P p) {
        if (space == null) {
            return Space.EMPTY;
        }
        if (loc == Space.Location.BLOCK_END && hasLineBreak(space) && getCursor().getValue() instanceof J.Block) {
            J.Block block = getCursor().getValue();
            if (!isBraceless(block)) {
                int indent = blockBase(getCursor());
                return indentTo(space, indent + style.getIndentSize(), indent);
            }
            Cursor parent = getCursor().getParentOrThrow();
            J parentTree = parentTree(getCursor());
            if (parentTree != null && parentTree.getMarkers().findFirst(EndMarker.class).isPresent()) {
                int indent = anchor(parent);
                return indentTo(space, indent + style.getIndentSize(), indent);
            }
            if (parent.getValue() instanceof J.Try.Catch) {
                Cursor tryCursor = parent.dropParentUntil(J.Try.class::isInstance);
                int indent = anchor(tryCursor);
                return indentTo(space, indent + style.getIndentSize(), indent);
            }
        }
        return space;
    }

    @Override
    public J visitFor(S.For forLoop, P p) {
        S.For f = (S.For) super.visitFor(forLoop, p);
        if (hasLineBreak(f.getBeforeBody())) {
            int indent = anchor(getCursor());
            f = f.withBeforeBody(indentTo(f.getBeforeBody(), indent, indent));
        }
        return f;
    }

    private static int blockBase(Cursor blockCursor) {
        Integer base = blockCursor.getMessage(BLOCK_BASE);
        if (base != null) {
            return base;
        }
        Cursor parent = blockCursor.getParentOrThrow();
        if (parent.getValue() instanceof J.Lambda &&
            ((J.Lambda) parent.getValue()).getMarkers().findFirst(PartialFunctionLiteral.class).isPresent()) {
            return anchor(parent.getParentOrThrow());
        }
        return anchor(parent);
    }

    private static boolean bodyOfHeader(J.Block block, @Nullable J parentTree) {
        if (block.getMarkers().findFirst(GivenWith.class).isPresent()) {
            return false;
        }
        return parentTree instanceof J.ClassDeclaration ||
               // A block can also be an argument of the constructor
               parentTree instanceof J.NewClass && ((J.NewClass) parentTree).getBody() == block ||
               parentTree instanceof J.If ||
               parentTree instanceof J.If.Else ||
               parentTree instanceof J.WhileLoop ||
               parentTree instanceof J.DoWhileLoop ||
               parentTree instanceof J.ForLoop ||
               parentTree instanceof J.ForEachLoop ||
               parentTree instanceof J.Try ||
               parentTree instanceof J.Try.Catch ||
               parentTree instanceof J.Switch ||
               parentTree instanceof S.PackageDeclaration;
    }

    private static @Nullable List<? extends JRightPadded<?>> delimitedElements(Object parentValue) {
        if (parentValue instanceof JContainer) {
            return ((JContainer<?>) parentValue).getPadding().getElements();
        } else if (parentValue instanceof J.Lambda.Parameters) {
            return ((J.Lambda.Parameters) parentValue).getPadding().getParameters();
        } else if (parentValue instanceof J.TypeParameters) {
            return ((J.TypeParameters) parentValue).getPadding().getTypeParameters();
        }
        return null;
    }

    private static boolean isDelimited(JRightPadded.Location loc) {
        switch (loc) {
            case ANNOTATION_ARGUMENT:
            case DECONSTRUCTION_PATTERN_NESTED:
            case LAMBDA_PARAM:
            case LANGUAGE_EXTENSION:
            case METHOD_DECLARATION_PARAMETER:
            case METHOD_INVOCATION_ARGUMENT:
            case NEW_ARRAY_INITIALIZER:
            case NEW_CLASS_ARGUMENTS:
            case RECORD_STATE_VECTOR:
            case TYPE_PARAMETER:
                return true;
            default:
                return false;
        }
    }

    private static boolean isCatchParameter(Cursor cursor) {
        Cursor parent = cursor.getParentTreeCursor();
        return cursor.getValue() instanceof J.VariableDeclarations &&
               parent.getValue() instanceof J.ControlParentheses &&
               parent.getParentTreeCursor().getValue() instanceof J.Try.Catch;
    }

    private static boolean isWrapper(@Nullable Object value) {
        return value instanceof S.ExpressionStatement || value instanceof S.StatementExpression;
    }

    private static boolean alignsWithDeclaration(J tree, @Nullable J parentTree) {
        if (!(tree instanceof J.Modifier || tree instanceof J.Annotation || tree instanceof J.ClassDeclaration.Kind)) {
            return false;
        }
        return parentTree instanceof J.MethodDeclaration ||
               parentTree instanceof J.ClassDeclaration ||
               parentTree instanceof J.VariableDeclarations ||
               parentTree instanceof S.TypeAlias ||
               parentTree instanceof S.AnonymousGiven ||
               parentTree instanceof S.PatternDefinition;
    }

    /** Whether the parent is a primary constructor, which continues the line of the class that holds it. */
    private static boolean isWithinPrimaryConstructor(Cursor cursor) {
        Cursor parent = cursor.getParentTreeCursor();
        return parent.getValue() instanceof J.MethodDeclaration &&
               parent.getParentTreeCursor().getValue() instanceof J.ClassDeclaration;
    }

    private static boolean isBraceless(J.Block block) {
        return block.getMarkers().findFirst(OmitBraces.class).isPresent() ||
               block.getMarkers().findFirst(IndentedSyntax.class).isPresent();
    }

    private static boolean isStatementOf(J.Block block, Cursor cursor) {
        for (Cursor c = cursor.getParentOrThrow(); c != null; c = c.getParent()) {
            Object v = c.getValue();
            if (v == block) {
                return true;
            }
            if (v instanceof J && !isWrapper(v)) {
                return false;
            }
        }
        return false;
    }

    private static @Nullable J parentTree(Cursor cursor) {
        for (Cursor c = cursor.getParent(); c != null; c = c.getParent()) {
            Object v = c.getValue();
            if (isWrapper(v)) {
                continue;
            }
            if (v instanceof J) {
                return (J) v;
            }
        }
        return null;
    }

    private static Cursor cursorOf(Cursor from, J tree) {
        for (Cursor c = from; c != null; c = c.getParent()) {
            if (c.getValue() == tree) {
                return c;
            }
        }
        throw new IllegalStateException("Expected " + tree.getClass().getSimpleName() + " on the cursor path");
    }

    private static int anchor(Cursor cursor) {
        return cursor.getNearestMessage(ANCHOR, 0);
    }

    private @Nullable Integer lineIndent(Cursor cursor) {
        Space prefix = ((J) cursor.getValue()).getPrefix();
        if (!hasLineBreak(prefix)) {
            return null;
        }
        String whitespace = prefix.getComments().isEmpty() ?
                prefix.getWhitespace() :
                prefix.getComments().get(prefix.getComments().size() - 1).getSuffix();
        int column = 0;
        for (int i = whitespace.lastIndexOf('\n') + 1; i < whitespace.length(); i++) {
            column = whitespace.charAt(i) == '\t' ? (column / style.getTabSize() + 1) * style.getTabSize() : column + 1;
        }
        return column;
    }

    private static boolean hasLineBreak(Space space) {
        if (space.getWhitespace().indexOf('\n') >= 0) {
            return true;
        }
        for (Comment comment : space.getComments()) {
            if (comment.getSuffix().indexOf('\n') >= 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Indents every line in {@code space}: comments that start a line to {@code commentIndent} and the
     * token following the space, when it starts a line, to {@code lastIndent}.
     */
    private Space indentTo(Space space, int commentIndent, int lastIndent) {
        List<Comment> comments = space.getComments();
        if (comments.isEmpty()) {
            return space.withWhitespace(reindent(space.getWhitespace(), lastIndent));
        }
        Space s = space.withWhitespace(reindent(space.getWhitespace(), commentIndent));
        String precedingWhitespace = space.getWhitespace();
        List<Comment> indented = ListUtils.map(comments, (i, comment) -> {
            int target = i == comments.size() - 1 ? lastIndent : commentIndent;
            Comment c = comment.withSuffix(reindent(comment.getSuffix(), target));
            return c;
        });
        indented = ListUtils.map(indented, (i, comment) -> {
            String before = i == 0 ? precedingWhitespace : comments.get(i - 1).getSuffix();
            if (comment.isMultiline() && comment instanceof TextComment && before.indexOf('\n') >= 0) {
                int oldColumn = before.length() - before.lastIndexOf('\n') - 1;
                return shiftMultilineComment((TextComment) comment, commentIndent - oldColumn);
            }
            return comment;
        });
        return s.withComments(indented);
    }

    private String reindent(String whitespace, int indent) {
        int lastNewline = whitespace.lastIndexOf('\n');
        if (lastNewline < 0 || !whitespace.trim().isEmpty()) {
            return whitespace;
        }
        String target = indentation(indent);
        if (whitespace.length() - lastNewline - 1 == target.length() && whitespace.endsWith(target)) {
            return whitespace;
        }
        return whitespace.substring(0, lastNewline + 1) + target;
    }

    private String indentation(int indent) {
        if (!style.getUseTabCharacter()) {
            return spaces(indent);
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < indent / style.getTabSize(); i++) {
            sb.append('\t');
        }
        return sb.append(spaces(indent % style.getTabSize())).toString();
    }

    private static String spaces(int n) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) {
            sb.append(' ');
        }
        return sb.toString();
    }

    private static TextComment shiftMultilineComment(TextComment comment, int shift) {
        if (shift == 0 || comment.getText().indexOf('\n') < 0) {
            return comment;
        }
        String[] lines = comment.getText().split("\n", -1);
        StringBuilder sb = new StringBuilder(lines[0]);
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            sb.append('\n');
            if (shift > 0) {
                sb.append(spaces(shift)).append(line);
            } else {
                int leading = 0;
                while (leading < line.length() && leading < -shift && line.charAt(leading) == ' ') {
                    leading++;
                }
                sb.append(line.substring(leading));
            }
        }
        return comment.withText(sb.toString());
    }
}
