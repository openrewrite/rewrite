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
import org.openrewrite.Tree;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.style.BlankLinesStyle;
import org.openrewrite.java.tree.*;
import org.openrewrite.scala.ScalaIsoVisitor;
import org.openrewrite.scala.marker.OmitBraces;
import org.openrewrite.scala.tree.S;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Keeps the number of blank lines between statements within the configured bounds. Only gaps that
 * already contain a line break are adjusted, so statements sharing a line stay that way.
 */
public class BlankLinesVisitor<P> extends ScalaIsoVisitor<P> {
    private final BlankLinesStyle style;

    @Nullable
    private final Tree stopAfter;

    public BlankLinesVisitor(BlankLinesStyle style, @Nullable Tree stopAfter) {
        this.style = style;
        this.stopAfter = stopAfter;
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
    public S.CompilationUnit visitCompilationUnit(S.CompilationUnit cu, P p) {
        S.CompilationUnit c = super.visitCompilationUnit(cu, p);
        boolean hasPackage = c.getPackageDeclaration() != null;
        List<JRightPadded<Statement>> statements = c.getPadding().getStatements();
        int lastAdjusted = lastStatementBeforeStop(statements);
        List<JRightPadded<Statement>> adjusted = new ArrayList<>(statements.size());
        for (int i = 0; i < statements.size(); i++) {
            JRightPadded<Statement> statement = statements.get(i);
            if (i > lastAdjusted) {
                adjusted.add(statement);
                continue;
            }
            Statement current = unwrap(statement.getElement());
            int min;
            if (i == 0) {
                min = hasPackage ? Math.max(style.getMinimum().getAfterPackage(),
                        current instanceof J.Import || current instanceof S.Import ? style.getMinimum().getBeforeImports() : 0) : 0;
            } else {
                Statement previous = unwrap(statements.get(i - 1).getElement());
                if (isImport(previous) && isImport(current)) {
                    min = 0;
                } else if (isImport(previous)) {
                    min = style.getMinimum().getAfterImports();
                } else {
                    min = Math.max(minimumAround(previous), minimumAround(current));
                }
            }
            if (i == 0 && !hasPackage) {
                adjusted.add(statement);
            } else {
                adjusted.add(statement.withElement(statement.getElement().withPrefix(
                        adjust(statement.getElement().getPrefix(), min, style.getKeepMaximum().getInDeclarations()))));
            }
        }
        return c.getPadding().withStatements(ListUtils.map(statements, (i, s) -> adjusted.get(i)));
    }

    @Override
    public J.Block visitBlock(J.Block block, P p) {
        J.Block b = super.visitBlock(block, p);
        Object parent = getCursor().getParentTreeCursor().getValue();
        boolean declarations = parent instanceof J.ClassDeclaration || parent instanceof J.NewClass ||
                               parent instanceof S.PackageDeclaration || parent instanceof S.ExtensionMethods;
        int keepMaximum = declarations ? style.getKeepMaximum().getInDeclarations() : style.getKeepMaximum().getInCode();
        List<JRightPadded<Statement>> statements = b.getPadding().getStatements();
        int lastAdjusted = lastStatementBeforeStop(statements);
        List<JRightPadded<Statement>> adjusted = new ArrayList<>(statements);
        for (int i = 0; i <= lastAdjusted; i++) {
            JRightPadded<Statement> statement = adjusted.get(i);
            int min = 0;
            if (declarations && i > 0) {
                min = Math.max(minimumAround(unwrap(adjusted.get(i - 1).getElement())), minimumAround(unwrap(statement.getElement())));
            }
            if (i > 0 && hasLineBreak(adjusted.get(i - 1).getAfter().getWhitespace())) {
                JRightPadded<Statement> previous = adjusted.get(i - 1);
                if (previous.getAfter().getComments().isEmpty() && !hasLineBreak(statement.getElement().getPrefix().getWhitespace())) {
                    adjusted.set(i - 1, previous.withAfter(adjust(previous.getAfter(), min, keepMaximum)));
                }
            } else if (i > 0 || !(b.getMarkers().findFirst(OmitBraces.class).isPresent())) {
                int max = i == 0 ? Math.min(keepMaximum, style.getKeepMaximum().getInDeclarations()) : keepMaximum;
                adjusted.set(i, statement.withElement(statement.getElement().withPrefix(
                        adjust(statement.getElement().getPrefix(), i == 0 ? 0 : min, max))));
            }
        }
        boolean stopped = lastAdjusted < adjusted.size() - 1 || isStopped();
        if (!adjusted.isEmpty() && !stopped) {
            JRightPadded<Statement> last = adjusted.get(adjusted.size() - 1);
            if (last.getAfter().getComments().isEmpty() && hasLineBreak(last.getAfter().getWhitespace())) {
                adjusted.set(adjusted.size() - 1, last.withAfter(adjust(last.getAfter(), 0, style.getKeepMaximum().getBeforeEndOfBlock())));
            }
        }
        b = b.getPadding().withStatements(ListUtils.map(statements, (i, s) -> adjusted.get(i)));
        return stopped ? b : b.withEnd(adjust(b.getEnd(), 0, style.getKeepMaximum().getBeforeEndOfBlock()));
    }

    private boolean isStopped() {
        return stopAfter != null && getCursor().getNearestMessage("stop") != null;
    }

    /**
     * The index of the last statement whose surrounding blank lines may still be adjusted: the one
     * containing {@code stopAfter} once formatting has stopped within these statements, else the last.
     */
    private int lastStatementBeforeStop(List<JRightPadded<Statement>> statements) {
        if (isStopped()) {
            for (int i = 0; i < statements.size(); i++) {
                if (contains(statements.get(i).getElement())) {
                    return i;
                }
            }
        }
        return statements.size() - 1;
    }

    private boolean contains(J tree) {
        Tree target = stopAfter;
        if (target == null) {
            return false;
        }
        AtomicBoolean found = new AtomicBoolean();
        new ScalaIsoVisitor<AtomicBoolean>() {
            @Override
            public @Nullable J visit(@Nullable Tree t, AtomicBoolean f) {
                if (t == null || f.get()) {
                    return (J) t;
                }
                if (target.isScope(t)) {
                    f.set(true);
                    return (J) t;
                }
                return super.visit(t, f);
            }
        }.visit(tree, found);
        return found.get();
    }

    private int minimumAround(Statement statement) {
        if (statement instanceof J.ClassDeclaration) {
            return style.getMinimum().getAroundClass();
        } else if (statement instanceof J.MethodDeclaration && hasBody((J.MethodDeclaration) statement)) {
            return style.getMinimum().getAroundMethod();
        }
        return style.getMinimum().getAroundField();
    }

    private static boolean hasBody(J.MethodDeclaration method) {
        J.Block body = method.getBody();
        return body != null && !(body.getStatements().isEmpty() && body.getMarkers().findFirst(OmitBraces.class).isPresent());
    }

    private static boolean isImport(Statement statement) {
        return statement instanceof J.Import || statement instanceof S.Import;
    }

    private static Statement unwrap(Statement statement) {
        if (statement instanceof S.ExpressionStatement) {
            Expression expression = ((S.ExpressionStatement) statement).getExpression();
            return expression instanceof Statement ? (Statement) expression : statement;
        }
        return statement;
    }

    private static boolean hasLineBreak(String whitespace) {
        return whitespace.indexOf('\n') >= 0;
    }

    /**
     * Brings the number of blank lines at the start of {@code space}, before any comment, within
     * {@code [min, max]}. Spaces without a line break are left alone.
     */
    private static Space adjust(Space space, int min, int max) {
        String whitespace = space.getWhitespace();
        int lastNewline = whitespace.lastIndexOf('\n');
        if (lastNewline < 0 || !whitespace.trim().isEmpty()) {
            return space;
        }
        int newlines = 0;
        for (int i = 0; i < whitespace.length(); i++) {
            if (whitespace.charAt(i) == '\n') {
                newlines++;
            }
        }
        int blankLines = newlines - 1;
        int target = Math.max(min, Math.min(max, blankLines));
        if (target == blankLines) {
            return space;
        }
        String lineBreak = whitespace.contains("\r\n") ? "\r\n" : "\n";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i <= target; i++) {
            sb.append(lineBreak);
        }
        return space.withWhitespace(sb + whitespace.substring(lastNewline + 1));
    }
}
