/*
 * Copyright 2020 the original author or authors.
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
package org.openrewrite.java.format;

import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.SourceFile;
import org.openrewrite.Tree;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.service.SourcePositionService;
import org.openrewrite.java.service.Span.ColSpan;
import org.openrewrite.java.style.IntelliJ;
import org.openrewrite.java.style.SpacesStyle;
import org.openrewrite.java.style.TabsAndIndentsStyle;
import org.openrewrite.java.style.WrappingAndBracesStyle;
import org.openrewrite.java.tree.*;
import org.openrewrite.style.NamedStyles;
import org.openrewrite.style.StyleHelper;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.function.Supplier;

public class TabsAndIndentsVisitor<P> extends JavaIsoVisitor<P> {
    @Nullable
    private final Tree stopAfter;

    private final TabsAndIndentsStyle style;
    private final WrappingAndBracesStyle wrappingStyle;

    public TabsAndIndentsVisitor(SourceFile sourceFile, @Nullable Tree stopAfter) {
        this(sourceFile.getMarkers().findAll(NamedStyles.class), stopAfter);
    }

    public TabsAndIndentsVisitor(List<NamedStyles> styles, @Nullable Tree stopAfter) {
        this(StyleHelper.getStyle(TabsAndIndentsStyle.class, styles, (Supplier<TabsAndIndentsStyle>) IntelliJ::tabsAndIndents),
                StyleHelper.getStyle(SpacesStyle.class, styles, (Supplier<SpacesStyle>) IntelliJ::spaces),
                StyleHelper.getStyle(WrappingAndBracesStyle.class, styles, (Supplier<WrappingAndBracesStyle>) IntelliJ::wrappingAndBraces),
                stopAfter);
    }

    @Deprecated
    public TabsAndIndentsVisitor(TabsAndIndentsStyle style, SpacesStyle spacesStyle, WrappingAndBracesStyle wrappingStyle) {
        this(style, spacesStyle, wrappingStyle, null);
    }

    public TabsAndIndentsVisitor(TabsAndIndentsStyle style, SpacesStyle spacesStyle, WrappingAndBracesStyle wrappingStyle, @Nullable Tree stopAfter) {
        // Indent math measures a tab as `tabSize` columns and divides by it, so only a positive width has meaning
        this.style = style.getTabSize() > 0 ? style : style.withTabSize(IntelliJ.tabsAndIndents().getTabSize());
        this.wrappingStyle = wrappingStyle;
        this.stopAfter = stopAfter;
    }

    @Override
    public @Nullable J visit(@Nullable Tree tree, P p, Cursor parent) {
        setCursor(parent);
        for (Cursor c = parent; c != null; c = c.getParent()) {
            Object v = c.getValue();
            Space space = null;
            if (v instanceof J) {
                space = ((J) v).getPrefix();
            } else if (v instanceof JRightPadded) {
                space = ((JRightPadded<?>) v).getAfter();
            } else if (v instanceof JLeftPadded) {
                space = ((JLeftPadded<?>) v).getBefore();
            } else if (v instanceof JContainer) {
                space = ((JContainer<?>) v).getBefore();
            }

            if (space != null && space.getLastWhitespace().contains("\n")) {
                int indent = findIndent(space);
                if (indent != 0) {
                    c.putMessage("lastIndent", indent);
                }
            }
        }
        Iterator<Object> itr = parent.getPath(J.class::isInstance);
        J next = (itr.hasNext()) ? (J) itr.next() : null;
        if (next != null) {
            preVisit(next, p);
        }

        return visit(tree, p);
    }

    private boolean isNestedInParentheses(Space.Location loc, Object value) {
        Cursor owner = getCursor().getParentTreeCursor();
        if (value instanceof J && owner.getValue() instanceof J.TypeCast) {
            // the operand of a cast
            return ((J.TypeCast) owner.getValue()).getExpression() == value &&
                   owner.getParentTreeCursor().getValue() instanceof J.Parentheses;
        }
        if (value instanceof J && owner.getValue() instanceof J.InstanceOf) {
            // the type tested for
            return ((J.InstanceOf) owner.getValue()).getClazz() == value &&
                   owner.getParentTreeCursor().getValue() instanceof J.Parentheses;
        }
        if (loc == Space.Location.INSTANCEOF_SUFFIX && owner.getValue() instanceof J.InstanceOf) {
            // the `instanceof` keyword
            return owner.getParentTreeCursor().getValue() instanceof J.Parentheses;
        }
        return false;
    }

    private static boolean isMethodParameter(Cursor variableDeclarations) {
        if (!(variableDeclarations.getValue() instanceof J.VariableDeclarations)) {
            return false;
        }
        Object method = variableDeclarations.getParentTreeCursor().getValue();
        return method instanceof J.MethodDeclaration && ((J.MethodDeclaration) method).getParameters().contains(variableDeclarations.<J>getValue());
    }

    @Override
    public @Nullable J preVisit(@Nullable J tree, P p) {
        if (tree instanceof JavaSourceFile ||
                tree instanceof J.Package ||
                tree instanceof J.Import ||
                tree instanceof J.Label ||
                tree instanceof J.DoWhileLoop ||
                tree instanceof J.ArrayDimension ||
                tree instanceof J.ClassDeclaration) {
            getCursor().putMessage("indentType", IndentType.ALIGN);
        } else if (tree instanceof J.Block ||
                tree instanceof J.If ||
                tree instanceof J.If.Else ||
                tree instanceof J.ForLoop ||
                tree instanceof J.ForEachLoop ||
                tree instanceof J.WhileLoop ||
                tree instanceof J.Case ||
                tree instanceof J.EnumValueSet) {
            getCursor().putMessage("indentType", IndentType.INDENT);
        } else {
            getCursor().putMessage("indentType", IndentType.CONTINUATION_INDENT);
        }

        return tree;
    }

    @Override
    public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, P p) {
        if (Boolean.TRUE.equals(style.getIndentChainStarterArgumentsFromChain()) && isStarterOfBrokenChain(method)) {
            indentArgumentsFromChain();
        }
        return super.visitMethodInvocation(method, p);
    }

    @Override
    public J.NewClass visitNewClass(J.NewClass newClass, P p) {
        if (Boolean.TRUE.equals(style.getIndentChainStarterArgumentsFromChain()) && isStarterOfBrokenChain(newClass)) {
            indentArgumentsFromChain();
        }
        return super.visitNewClass(newClass, p);
    }

    /**
     * Arguments of the first call of a chain that continues on following lines are indented from
     * the chained calls, one continuation indent beyond where the chain's own `.` lines sit.
     */
    private void indentArgumentsFromChain() {
        int indent = getCursor().getNearestMessage("lastIndent", 0);
        getCursor().putMessage("lastIndent", indent + style.getContinuationIndent());
    }

    /**
     * @return whether the expression is the first call of a method chain, one that starts on the same line as its
     * receiver, if any, and of which a later call starts on a new line; or the operand of a binary operator or the
     * condition of a ternary that starts a new line.
     */
    private boolean isStarterOfBrokenChain(J expression) {
        if (expression instanceof J.MethodInvocation) {
            J.MethodInvocation method = (J.MethodInvocation) expression;
            if (method.getSelect() instanceof J.MethodInvocation ||
                method.getPadding().getSelect() != null && method.getPadding().getSelect().getAfter().getLastWhitespace().contains("\n")) {
                // a later call of the chain, not its first
                return false;
            }
        }
        J current = expression;
        Cursor cursor = getCursor();
        while (true) {
            cursor = cursor.getParentTreeCursor();
            Object parent = cursor.getValue();
            if (parent instanceof J.MethodInvocation && ((J.MethodInvocation) parent).getSelect() == current) {
                J.MethodInvocation chained = (J.MethodInvocation) parent;
                if (chained.getPadding().getSelect().getAfter().getLastWhitespace().contains("\n")) {
                    return true;
                }
                current = chained;
            } else if (parent instanceof J.Binary && ((J.Binary) parent).getLeft() == current) {
                J.Binary binary = (J.Binary) parent;
                if (binary.getPadding().getOperator().getBefore().getLastWhitespace().contains("\n")) {
                    return true;
                }
                current = binary;
            } else {
                return false;
            }
        }
    }

    @Override
    public J.EnumValue visitEnumValue(J.EnumValue enum_, P p) {
        if (enum_.getPrefix().isEmpty() && !enum_.getAnnotations().isEmpty()) {
            Cursor enumValueSetCursor = getCursor().getParentTreeCursor();
            if (enumValueSetCursor.getValue() instanceof J.EnumValueSet) {
                J.EnumValueSet evs = enumValueSetCursor.getValue();
                if (evs.getEnums().get(0) == enum_ && evs.getPrefix().getWhitespace().contains("\n")) {
                    getCursor().putMessage("lastIndent", findIndent(evs.getPrefix()));
                }
            }
        }
        return super.visitEnumValue(enum_, p);
    }

    @Override
    public Space visitSpace(Space space, Space.Location loc, P p) {
        getCursor().putMessage("lastLocation", loc);
        boolean alignToAnnotation = false;
        Cursor parent = getCursor().getParent();
        if (parent != null && parent.getValue() instanceof J.Annotation) {
            parent.getParentOrThrow().putMessage("afterAnnotation", true);
        } else if (parent != null && !getCursor().getParentOrThrow().getPath(J.Annotation.class::isInstance).hasNext()) {
            // when annotations are on their own line, other parts of the declaration that follow are aligned left to it
            alignToAnnotation = getCursor().pollNearestMessage("afterAnnotation") != null &&
                    !(getCursor().getParentOrThrow().getValue() instanceof J.Annotation);
        }

        if (space.getComments().isEmpty() && !space.getLastWhitespace().contains("\n") || parent == null) {
            return space;
        }

        if (loc == Space.Location.METHOD_SELECT_SUFFIX) {
            Integer chainedIndent = getCursor().getParentTreeCursor().getMessage("chainedIndent");
            if (chainedIndent != null) {
                getCursor().getParentTreeCursor().putMessage("lastIndent", chainedIndent);
                return indentTo(space, chainedIndent, loc);
            }
        }

        if (loc == Space.Location.ANNOTATION_PREFIX) {
            Cursor annotatedCursor = getCursor().getParentTreeCursor();
            J annotated = annotatedCursor.getValue();
            List<J.Annotation> annotations = null;
            if (annotated instanceof J.VariableDeclarations) {
                annotations = ((J.VariableDeclarations) annotated).getLeadingAnnotations();
            } else if (annotated instanceof J.MethodDeclaration) {
                annotations = ((J.MethodDeclaration) annotated).getLeadingAnnotations();
            } else if (annotated instanceof J.ClassDeclaration) {
                annotations = ((J.ClassDeclaration) annotated).getLeadingAnnotations();
            } else if (annotated instanceof J.EnumValue) {
                annotations = ((J.EnumValue) annotated).getAnnotations();
            }
            if (annotations != null && !annotations.isEmpty()) {
                J.Annotation firstAnnotation = annotations.get(0);
                if (!firstAnnotation.getPrefix().getLastWhitespace().contains("\n") && !annotated.getPrefix().getLastWhitespace().contains("\n")) {
                    try {
                        JavaSourceFile sourceFile = getCursor().firstEnclosing(JavaSourceFile.class);
                        if (sourceFile != null) {
                            int alignTo = getCursor().firstEnclosing(JavaSourceFile.class).service(SourcePositionService.class).positionOf(annotatedCursor, annotated).getColSpan().getStartColumn() - 1;
                            getCursor().getParentTreeCursor().putMessage("lastIndent", alignTo);
                            return indentTo(space, alignTo, loc);
                        }
                    } catch (UnsupportedOperationException ignored) {}
                }
            }
        }

        int indent = getCursor().getNearestMessage("lastIndent", 0);

        IndentType indentType = getCursor().getParentOrThrow().getNearestMessage("indentType", IndentType.ALIGN);

        // block spaces are always aligned to their parent
        Object value = getCursor().getValue();
        boolean alignBlockPrefixToParent = loc == Space.Location.BLOCK_PREFIX && space.getWhitespace().contains("\n") &&
                // ignore init blocks.
                (value instanceof J.Block && !(getCursor().getParentTreeCursor().getValue() instanceof J.Block));

        boolean alignBlockToParent = loc == Space.Location.BLOCK_END ||
                loc == Space.Location.NEW_ARRAY_INITIALIZER_SUFFIX ||
                loc == Space.Location.CATCH_PREFIX ||
                loc == Space.Location.TRY_FINALLY ||
                loc == Space.Location.ELSE_PREFIX;

        if ((loc == Space.Location.EXTENDS && space.getWhitespace().contains("\n")) ||
                Space.Location.EXTENDS == getCursor().getParent().getMessage("lastLocation")) {
            indentType = IndentType.CONTINUATION_INDENT;
        }

        if (alignBlockPrefixToParent || alignBlockToParent || alignToAnnotation) {
            indentType = IndentType.ALIGN;
        }

        switch (loc) {
            case TYPE_PARAMETERS_PREFIX:
            case MODIFIER_PREFIX:
            case IDENTIFIER_PREFIX:
            case PRIMITIVE_PREFIX:
                Object parentValue = parent.getValue();
                if (parentValue instanceof J.VariableDeclarations || parentValue instanceof J.MethodDeclaration || parentValue instanceof J.ClassDeclaration) {
                    // only align when it's the return type or variable type or class name.
                    indentType = IndentType.ALIGN;
                    if (loc == Space.Location.IDENTIFIER_PREFIX && parentValue instanceof J.MethodDeclaration &&
                        ((J.MethodDeclaration) parentValue).getName() == getCursor().getValue() &&
                        ((J.MethodDeclaration) parentValue).getReturnTypeExpression() != null &&
                        space.getLastWhitespace().contains("\n") &&
                        Boolean.TRUE.equals(style.getIndentNestedExpressionsFromLine())) {
                        // a method name that did not fit on the line of its wrapped return type
                        indentType = IndentType.CONTINUATION_INDENT;
                    }
                }
                break;
        }

        boolean nestedFromLine = Boolean.TRUE.equals(style.getIndentNestedExpressionsFromLine());
        if (nestedFromLine && alignToAnnotation && isMethodParameter(parent)) {
            // the type of a parameter is a nested part of the wrapped parameter list, so it is indented from the annotation
            indentType = IndentType.CONTINUATION_INDENT;
        }
        if (nestedFromLine) {
            if (loc == Space.Location.TERNARY_FALSE) {
                // `?` and `:` of one ternary are in line with each other
                Integer ternaryBase = getCursor().getParentTreeCursor().getMessage("ternaryBase");
                if (ternaryBase != null) {
                    indent = ternaryBase;
                }
            }
        }
        int baseIndent = indent;

        switch (indentType) {
            case ALIGN:
                break;
            case INDENT:
                indent += style.getIndentSize();
                break;
            case CONTINUATION_INDENT:
                indent += style.getContinuationIndent();
                break;
        }

        if (nestedFromLine && indentType == IndentType.CONTINUATION_INDENT && isNestedInParentheses(loc, value)) {
            // such a part is nested in the parentheses as well as in the construct they hold
            indent += style.getContinuationIndent();
        }

        Space s = indentTo(space, indent, loc);
        if (value instanceof J && !(value instanceof J.EnumValueSet)) {
            getCursor().putMessage("lastIndent", indent);
        } else if (loc == Space.Location.METHOD_SELECT_SUFFIX) {
            getCursor().getParentTreeCursor().putMessage("lastIndent", indent);
        } else if (nestedFromLine && s.getLastWhitespace().contains("\n")) {
            // what follows an operator that starts a line, such as a nested expression, is indented from that line
            Cursor operation = getCursor().getParentTreeCursor();
            if (loc == Space.Location.BINARY_OPERATOR) {
                operation.putMessage("lastIndent", indent);
            } else if (loc == Space.Location.TERNARY_TRUE || loc == Space.Location.TERNARY_FALSE) {
                if (loc == Space.Location.TERNARY_TRUE) {
                    operation.putMessage("ternaryBase", baseIndent);
                }
                operation.putMessage("lastIndent", indent);
            }
        }

        return s;
    }

    @Override
    public <T> @Nullable JRightPadded<T> visitRightPadded(@Nullable JRightPadded<T> right, JRightPadded.Location loc, P p) {
        if (right == null) {
            //noinspection ConstantConditions
            return null;
        }

        setCursor(new Cursor(getCursor(), right));

        T t = right.getElement();
        Space after;

        int indent = getCursor().getNearestMessage("lastIndent", 0);
        JavaSourceFile sourceFile;
        SourcePositionService positionService;
        if (right.getElement() instanceof J) {
            J elem = (J) right.getElement();
            if (right.getAfter().getLastWhitespace().contains("\n") ||
                    elem.getPrefix().getLastWhitespace().contains("\n") ||
                    (elem.getPrefix().getWhitespace().contains("\n") && elem.getPrefix().getComments().stream().noneMatch(c -> c.getSuffix().contains("\n")))) {
                switch (loc) {
                    case FOR_CONDITION:
                    case FOR_UPDATE:
                        J.ForLoop.Control control = getCursor().getParentOrThrow().getValue();
                        if (!Space.firstPrefix(control.getInit()).getLastWhitespace().contains("\n") && evaluate(() -> wrappingStyle.getForStatement().getAlignWhenMultiline(), false)) {
                            sourceFile = getCursor().firstEnclosing(JavaSourceFile.class);
                            positionService = sourceFile.service(SourcePositionService.class);
                            // JavaPrinter prints a loop's control directly, so replace the containing loop,
                            // not just a Control cursor whose parent may still hold the old initializer.
                            Cursor loopCursor = getCursor().dropParentUntil(J.ForLoop.class::isInstance);
                            J.ForLoop currentLoop = ((J.ForLoop) loopCursor.getValue()).withControl(control);
                            ColSpan colSpan = positionService.columnsOf(loopCursor.withValue(currentLoop), control.getInit().get(0));
                            getCursor().putMessage("lastIndent", colSpan.getStartColumn() - colSpan.getIndent() - 1 + indent);
                            getCursor().putMessage("indentType", IndentType.ALIGN);
                        }
                        elem = visitAndCast(elem, p);
                        int maybeLastUpdate = control.getUpdate().indexOf(((JRightPadded<Statement>)getCursor().getValue()).getElement());
                        if (maybeLastUpdate == control.getUpdate().size() - 1) {
                            getCursor().putMessage("lastIndent", indent - style.getContinuationIndent());
                        }
                        after = visitSpace(right.getAfter(), loc.getAfterLocation(), p);
                        break;
                    case NEW_CLASS_ARGUMENTS:
                    case METHOD_INVOCATION_ARGUMENT:
                        if (!elem.getPrefix().getLastWhitespace().contains("\n")) {
                            if (elem instanceof J.Lambda) {
                                J body = ((J.Lambda) elem).getBody();
                                // Binary and ternary bodies introduce their own continuation indent
                                // for their operands, so avoid double-indenting them here.
                                if (!(body instanceof J.Binary) && !(body instanceof J.Ternary)) {
                                    if (!body.getPrefix().getLastWhitespace().contains("\n")) {
                                        getCursor().getParentOrThrow().putMessage("lastIndent", indent + style.getContinuationIndent());
                                    }
                                }
                            }
                        }
                        elem = visitAndCast(elem, p);
                        after = indentTo(right.getAfter(), indent, loc.getAfterLocation());
                        if (!after.getComments().isEmpty() || after.getLastWhitespace().contains("\n")) {
                            Cursor parent = getCursor().getParentTreeCursor();
                            Cursor grandparent = parent.getParentTreeCursor();
                            // propagate indentation up in the method chain hierarchy
                            if (grandparent.getValue() instanceof J.MethodInvocation && ((J.MethodInvocation) grandparent.getValue()).getSelect() == parent.getValue()) {
                                grandparent.putMessage("lastIndent", indent);
                                grandparent.putMessage("chainedIndent", indent);
                            }
                        }
                        break;
                    case METHOD_SELECT:
                        if (evaluate(() -> wrappingStyle.getChainedMethodCalls().getAlignWhenMultiline(), false)) {
                            Integer chainedIndent = getCursor().getParent() == null ? null : getCursor().getParent().getMessage("chainedIndent");
                            if (chainedIndent == null) {
                                sourceFile = getCursor().firstEnclosing(JavaSourceFile.class);
                                positionService = sourceFile.service(SourcePositionService.class);
                                ColSpan colSpan = positionService.columnsOf(getCursor().getParentTreeCursor(), getChainStarterSelect((JRightPadded<Expression>) right).getElement());
                                getCursor().getParentTreeCursor().putMessage("chainedIndent", colSpan.getEndColumn() - colSpan.getIndent() - 1 + indent);
                            } else {
                                getCursor().getParentTreeCursor().putMessage("chainedIndent", chainedIndent);
                            }
                        }
                        elem = visitAndCast(elem, p);
                        after = visitSpace(right.getAfter(), loc.getAfterLocation(), p);
                        break;
                    case METHOD_DECLARATION_PARAMETER:
                    case RECORD_STATE_VECTOR:
                    case ARRAY_INDEX:
                    case FOREACH_ITERABLE:
                    case PARENTHESES:
                    case TYPE_PARAMETER: {
                        elem = visitAndCast(elem, p);
                        after = indentTo(right.getAfter(), indent, loc.getAfterLocation());
                        break;
                    }
                    case ANNOTATION_ARGUMENT:
                        JContainer<J> args = getCursor().getParentOrThrow().getValue();
                        elem = visitAndCast(elem, p);

                        // the end parentheses on an annotation is aligned to the annotation
                        if (args.getPadding().getElements().get(args.getElements().size() - 1) == right) {
                            getCursor().getParentOrThrow().putMessage("indentType", IndentType.ALIGN);
                        }

                        after = visitSpace(right.getAfter(), loc.getAfterLocation(), p);
                        break;
                    case FOREACH_VARIABLE:
                        elem = visitForEachVariable(elem, indent, p);
                        after = visitSpace(right.getAfter(), loc.getAfterLocation(), p);
                        break;
                    default:
                        elem = visitAndCast(elem, p);
                        after = visitSpace(right.getAfter(), loc.getAfterLocation(), p);
                }
            } else {
                switch (loc) {
                    case NEW_CLASS_ARGUMENTS:
                    case METHOD_INVOCATION_ARGUMENT:
                    case RECORD_STATE_VECTOR:
                    case METHOD_DECLARATION_PARAMETER:
                        if (!elem.getPrefix().getLastWhitespace().contains("\n")) {
                            JContainer<J> args = getCursor().getParentOrThrow().getValue();
                            boolean anyOtherArgOnOwnLine = false;
                            for (JRightPadded<J> arg : args.getPadding().getElements()) {
                                if (arg == getCursor().getValue()) {
                                    continue;
                                }
                                if (arg.getElement().getPrefix().getLastWhitespace().contains("\n")) {
                                    anyOtherArgOnOwnLine = true;
                                    break;
                                }
                            }
                            if (!anyOtherArgOnOwnLine) {
                                elem = visitAndCast(elem, p);
                                after = indentTo(right.getAfter(), indent, loc.getAfterLocation());
                                break;
                            }
                        }
                        if (!(elem instanceof J.Binary)) {
                            if (!(elem instanceof J.MethodInvocation)) {
                                getCursor().putMessage("lastIndent", indent + style.getContinuationIndent());
                            } else if (elem.getPrefix().getLastWhitespace().contains("\n")) {
                                getCursor().putMessage("lastIndent", indent + style.getContinuationIndent());
                            } else {
                                J.MethodInvocation methodInvocation = (J.MethodInvocation) elem;
                                Expression select = methodInvocation.getSelect();
                                if (select instanceof J.FieldAccess || select instanceof J.Identifier || select instanceof J.MethodInvocation) {
                                    getCursor().putMessage("lastIndent", indent + style.getContinuationIndent());
                                }
                            }
                        }
                        elem = visitAndCast(elem, p);
                        after = visitSpace(right.getAfter(), loc.getAfterLocation(), p);
                        break;
                    case FOREACH_VARIABLE:
                        elem = visitForEachVariable(elem, indent, p);
                        after = visitSpace(right.getAfter(), loc.getAfterLocation(), p);
                        break;
                    default:
                        elem = visitAndCast(elem, p);
                        after = visitSpace(right.getAfter(), loc.getAfterLocation(), p);
                }
            }

            //noinspection unchecked
            t = (T) elem;
        } else {
            after = visitSpace(right.getAfter(), loc.getAfterLocation(), p);
        }

        setCursor(getCursor().getParent());
        return (after == right.getAfter() && t == right.getElement()) ? right : new JRightPadded<>(t, after, right.getMarkers());
    }

    @Override
    public <J2 extends J> @Nullable JContainer<J2> visitContainer(@Nullable JContainer<J2> container, JContainer.Location loc, P p) {
        if (container == null || container.getElements().isEmpty() || container.getElements().stream().allMatch(J.Empty.class::isInstance)) {
            return super.visitContainer(container, loc, p);
        }

        setCursor(new Cursor(getCursor(), container));

        Space before = container.getBefore();
        List<JRightPadded<J2>> js;

        int indent = getCursor().getNearestMessage("lastIndent", 0);
        if (container.getBefore().getLastWhitespace().contains("\n")) {
            switch (loc) {
                case THROWS:
                    if (!evaluate(() -> wrappingStyle.getThrowsList().getAlignThrowsToMethodStart(), false)) {
                        before = indentTo(container.getBefore(), indent + style.getContinuationIndent(), loc.getBeforeLocation());
                        if (Boolean.TRUE.equals(style.getIndentNestedExpressionsFromLine())) {
                            // the names that follow are indented from the keyword's line
                            getCursor().putMessage("lastIndent", indent + style.getContinuationIndent());
                        }
                    } else {
                        before = indentTo(container.getBefore(), indent, loc.getBeforeLocation());
                    }
                    break;
                case IMPLEMENTS:
                case PERMITS:
                    before = indentTo(container.getBefore(), indent + style.getContinuationIndent(), loc.getBeforeLocation());
                    if (Boolean.TRUE.equals(style.getIndentNestedExpressionsFromLine())) {
                        // the names that follow are indented from the keyword's line
                        getCursor().putMessage("lastIndent", indent + style.getContinuationIndent());
                    }
                    break;
                default:
                    before = indentTo(container.getBefore(), indent + style.getContinuationIndent(), loc.getBeforeLocation());
                    getCursor().putMessage("lastIndent", indent + style.getContinuationIndent());
                    break;
            }
        }

        if (loc == JContainer.Location.METHOD_DECLARATION_PARAMETERS && Boolean.TRUE.equals(style.getIndentNestedExpressionsFromLine()) &&
            getCursor().getParentTreeCursor().getValue() instanceof J.MethodDeclaration) {
            J.MethodDeclaration method = getCursor().getParentTreeCursor().getValue();
            if (method.getReturnTypeExpression() != null && method.getName().getPrefix().getLastWhitespace().contains("\n")) {
                // the parameters are indented from the name, which is on a line of its own
                getCursor().putMessage("lastIndent", indent + style.getContinuationIndent());
            }
        }

        if (alignWhenMultiline(loc)) {
            JavaSourceFile sourceFile = getCursor().firstEnclosing(JavaSourceFile.class);
            SourcePositionService positionService = sourceFile.service(SourcePositionService.class);
            J alignWith;
            ColSpan colSpan;
            switch (loc) {
                case THROWS:
                    if (!container.getBefore().getLastWhitespace().contains("\n")) {
                        colSpan = positionService.columnsOf(getCursor().getParentTreeCursor(), ((J.MethodDeclaration) getCursor().getParentTreeCursor().getValue()).getPadding().getParameters());
                        getCursor().putMessage("indentType", IndentType.ALIGN);
                        getCursor().putMessage("lastIndent", indent + colSpan.getEndColumn() - colSpan.getIndent() + 1);
                    } else {
                        getCursor().putMessage("indentType", IndentType.CONTINUATION_INDENT);
                    }
                    break;
                default:
                    alignWith = container.getElements().get(0);
                    if (!alignWith.getPrefix().getLastWhitespace().contains("\n")) {
                        colSpan = positionService.columnsOf(getCursor(), alignWith);
                        getCursor().putMessage("indentType", IndentType.ALIGN);
                        getCursor().putMessage("lastIndent", indent + colSpan.getStartColumn() - colSpan.getIndent() - 1);
                    } else {
                        getCursor().putMessage("indentType", IndentType.CONTINUATION_INDENT);
                    }
                    break;

            }
        } else {
            switch (loc) {
                case IMPLEMENTS:
                case PERMITS:
                case THROWS:
                case METHOD_INVOCATION_ARGUMENTS:
                case NEW_CLASS_ARGUMENTS:
                case TYPE_PARAMETERS:
                case NEW_ARRAY_INITIALIZER:
                case ANNOTATION_ARGUMENTS:
                    getCursor().putMessage("indentType", IndentType.CONTINUATION_INDENT);
                    break;
            }
        }

        if (loc == JContainer.Location.NEW_ARRAY_INITIALIZER && Boolean.TRUE.equals(style.getIndentArrayInitializerElementsByIndentSize())) {
            getCursor().putMessage("indentType", IndentType.INDENT);
        }

        int lastElementIndex = container.getElements().size() - 1;
        List<JRightPadded<J2>> originalElements = container.getPadding().getElements();
        List<JRightPadded<J2>> newElements = new ArrayList<>(originalElements);
        boolean changed = false;

        for (int index = 0; index < originalElements.size(); index++) {
            JRightPadded<J2> original = originalElements.get(index);
            JRightPadded<J2> t = visitRightPadded(original, loc.getElementLocation(), p);
            if (index == lastElementIndex && t != null && t.getAfter().getLastWhitespace().contains("\n")) {
                t = t.withAfter(indentTo(t.getAfter(), indent, loc.getElementLocation().getAfterLocation()));
            }

            if (t != original && t != null) {
                changed = true;
                newElements.set(index, t);
                // Update cursor so SourcePositionService calculates correct positions for subsequent elements
                JContainer<J2> updatedContainer = JContainer.build(before, newElements, container.getMarkers());

                setCursor(getCursor().withValue(updatedContainer));
            }
        }

        js = changed ? newElements : originalElements;

        setCursor(getCursor().getParent());
        return js == container.getPadding().getElements() && before == container.getBefore() ?
                container :
                JContainer.build(before, js, container.getMarkers());
    }

    @Override
    public J.Literal visitLiteral(J.Literal literal, P p) {
        literal = super.visitLiteral(literal, p);
        if (TypeUtils.asPrimitive(literal.getType()) == JavaType.Primitive.String) {
            if (literal.getValueSource().startsWith("\"\"\"") && literal.getValueSource().endsWith("\"\"\"")) {
                JavaSourceFile sourceFile = getCursor().firstEnclosing(JavaSourceFile.class);
                SourcePositionService positionService = sourceFile.service(SourcePositionService.class);
                String content = literal.getValueSource().substring(4);
                String finalContent = content; //TODO remove this assignment together with the next evaluate invocation as it is no longer needed.
                int currentIndent = evaluate(() -> StringUtils.minCommonIndentLevel(finalContent, style.getTabSize()), StringUtils.minCommonIndentLevel(content));
                content = StringUtils.trimIndent(content);
                String[] lines = content.split("\n", -1);
                int indent = getCursor().getNearestMessage("lastIndent", 0);
                if (evaluate(() -> wrappingStyle.getTextBlocks().getAlignWhenMultiline(), false)) {
                    if (!literal.getPrefix().getLastWhitespace().contains("\n")) {
                        if (getCursor().getParent() != null && getCursor().getParent(2) != null && getCursor().getParent().getValue() instanceof JRightPadded) {
                            indent = positionService.columnsOf(getCursor().getParent(2), literal).getStartColumn() - 1 + literal.getPrefix().getIndent().length(); // since position is index-1-based
                        } else {
                            ColSpan colSpan = positionService.columnsOf(getCursor(), literal);
                            indent += colSpan.getStartColumn() - colSpan.getIndent() - 1; // since position is index-1-based
                        }
                    }
                } else {
                    if (getCursor().getParent() != null && getCursor().getParent(2) != null && getCursor().getParent().getValue() instanceof JRightPadded) {
                        indent = getCursor().getParent(2).getNearestMessage("lastIndent", 0);
                        if (literal.getPrefix().getLastWhitespace().contains("\n")) {
                            indent += style.getContinuationIndent();
                        }
                    }
                    indent += style.getContinuationIndent();
                }
                if (currentIndent != indent) {
                    StringBuilder builder = new StringBuilder().append("\"\"\"");
                    for (String line : lines) {
                        builder.append('\n');
                        if (!line.isEmpty()) {
                            shift(builder, indent);
                            builder.append(line);
                        }
                    }
                    // every line moves by the same amount, which leaves the text block's value as it was
                    literal = literal.withValueSource(builder.toString());
                }
            }
        }
        return literal;
    }

    private J visitForEachVariable(J variable, int indent, P p) {
        if (!variable.getPrefix().getLastWhitespace().contains("\n")) {
            getCursor().putMessage("lastIndent", indent + style.getContinuationIndent());
        }
        J v = visitAndCast(variable, p);
        getCursor().putMessage("lastIndent", indent);
        return v;
    }

    private Space indentTo(Space space, int column, Space.Location spaceLocation) {
        Space s = space;
        String whitespace = s.getWhitespace();

        if (spaceLocation == Space.Location.COMPILATION_UNIT_PREFIX && !StringUtils.isNullOrEmpty(whitespace)) {
            s = s.withWhitespace("");
        } else if (s.getComments().isEmpty() && !s.getLastWhitespace().contains("\n")) {
            return s;
        }

        if (s.getComments().isEmpty()) {
            int indent = findIndent(s);
            if (indent != column) {
                int shift = column - indent;
                s = s.withWhitespace(indent(whitespace, shift));
            }
        } else {
            boolean hasFileLeadingComment = !space.getComments().isEmpty() && (
                    spaceLocation == Space.Location.COMPILATION_UNIT_PREFIX ||
                            (spaceLocation == Space.Location.CLASS_DECLARATION_PREFIX && space.getComments().get(0).isMultiline())
            );

            int finalColumn = spaceLocation == Space.Location.BLOCK_END ?
                    column + style.getIndentSize() : column;
            String lastIndent = space.getWhitespace().substring(space.getWhitespace().lastIndexOf('\n') + 1);
            int indent = getLengthOfWhitespace(StringUtils.indent(lastIndent));

            if (hasFileLeadingComment || indent != finalColumn) {
                if (hasFileLeadingComment || whitespace.contains("\n") &&
                        // Do not shift single line comments at col 0.
                        !(!s.getComments().isEmpty() && s.getComments().get(0) instanceof TextComment &&
                        !s.getComments().get(0).isMultiline() && getLengthOfWhitespace(s.getWhitespace()) == 0)) {
                    int shift = finalColumn - indent;
                    s = s.withWhitespace(whitespace.substring(0, whitespace.lastIndexOf('\n') + 1) +
                            indent(lastIndent, shift));
                }
            }
            Space finalSpace = s;
            int lastCommentPos = s.getComments().size() - 1;
            s = s.withComments(ListUtils.map(s.getComments(), (i, c) -> {
                if (c instanceof TextComment && !c.isMultiline()) {
                    // Do not shift single line comments at col 0.
                    if ((i != lastCommentPos) && getLengthOfWhitespace(c.getSuffix()) == 0) {
                        return c;
                    }
                }
                String priorSuffix = i == 0 ?
                        space.getWhitespace() :
                        finalSpace.getComments().get(i - 1).getSuffix();

                int toColumn = spaceLocation == Space.Location.BLOCK_END && (i == 0 || i != finalSpace.getComments().size() - 1) ?
                        column + style.getIndentSize() :
                        column;

                Comment c2 = c;
                if (priorSuffix.contains("\n") || hasFileLeadingComment) {
                    c2 = indentComment(c, priorSuffix, toColumn);
                }

                if (c2.getSuffix().contains("\n")) {
                    int suffixIndent = getLengthOfWhitespace(c2.getSuffix());
                    int shift = (i == lastCommentPos ? column : toColumn) - suffixIndent;
                    c2 = c2.withSuffix(indent(c2.getSuffix(), shift));
                }

                return c2;
            }));
        }

        return s;
    }

    private Comment indentComment(Comment comment, String priorSuffix, int column) {
        if (comment instanceof TextComment) {
            TextComment textComment = (TextComment) comment;
            String text = textComment.getText();
            if (!text.contains("\n")) {
                return comment;
            }

            // the margin is the baseline for how much we should shift left or right
            String margin = StringUtils.commonMargin(null, priorSuffix);

            int indent = getLengthOfWhitespace(margin);
            int shift = column - indent;

            if (shift > 0) {
                String newMargin = indent(margin, shift);
                if (textComment.isMultiline()) {
                    StringBuilder multiline = new StringBuilder();
                    for (int i = 0; i < text.length(); i++) {
                        char c = text.charAt(i);
                        if (c == '\n') {
                            multiline.append(c).append(newMargin);
                            i += margin.length();
                        } else {
                            multiline.append(c);
                        }
                    }
                    return textComment.withText(multiline.toString());
                }
            } else if (shift < 0) {
                if (textComment.isMultiline()) {
                    StringBuilder multiline = new StringBuilder();
                    for (int i = 0; i < text.length(); i++) {
                        char c = text.charAt(i);
                        if (c == '\n') {
                            multiline.append(c);
                            for (int j = 0; j < Math.abs(shift) && i+j+1 < text.length() && (text.charAt(j + i + 1) == ' ' || text.charAt(j + i + 1) == '\t'); j++) {
                                i++;
                            }
                        } else {
                            multiline.append(c);
                        }
                    }
                    return textComment.withText(multiline.toString());
                }
            } else {
                return textComment;
            }
        } else if (comment instanceof Javadoc.DocComment) {
            final Javadoc.DocComment docComment = (Javadoc.DocComment) comment;
            return docComment.withBody(ListUtils.map(docComment.getBody(), (i, jdoc) -> {
                if(!(jdoc instanceof Javadoc.LineBreak)) {
                    return jdoc;
                }
                Javadoc.LineBreak lineBreak = (Javadoc.LineBreak) jdoc;
                String linebreak;
                if(lineBreak.getMargin().charAt(0) == '\r') {
                    linebreak = "\r\n";
                } else {
                    linebreak = "\n";
                }
                return lineBreak.withMargin(lineBreak.getMargin().replaceAll("^\\s+", indent(linebreak, column + 1)));
            }));
        }

        return comment;
    }

    private String indent(String whitespace, int shift) {
        StringBuilder newWhitespace = new StringBuilder(whitespace);
        shift(newWhitespace, shift);
        return newWhitespace.toString();
    }

    private void shift(StringBuilder text, int shift) {
        int tabIndent = style.getTabSize();
        if (!style.getUseTabCharacter()) {
            tabIndent = Integer.MAX_VALUE;
        }

        if (shift > 0) {
            for (int i = 0; i < shift / tabIndent; i++) {
                text.append('\t');
            }

            for (int i = 0; i < shift % tabIndent; i++) {
                text.append(' ');
            }
        } else {
            int len;
            if (style.getUseTabCharacter()) {
                len = text.length() + (shift / tabIndent);
            } else {
                len = text.length() + shift;
            }
            if (len >= 0 && len < text.length()) {
                text.delete(len, text.length());
            }
        }
    }

    private int findIndent(Space space) {
        String indent = space.getIndent();
        return getLengthOfWhitespace(indent);
    }

    private int getLengthOfWhitespace(@Nullable String whitespace) {
        if (whitespace == null) {
            return 0;
        }

        int size = 0;
        for (int i = 0; i < whitespace.length(); i++) {
            char c = whitespace.charAt(i);
            size += c == '\t' ? style.getTabSize() : 1;
            if (c == '\n' || c == '\r') {
                size = 0;
            }
        }
        return size;
    }

    @Override
    public @Nullable J postVisit(J tree, P p) {
        if (stopAfter != null && stopAfter.isScope(tree)) {
            getCursor().putMessageOnFirstEnclosing(JavaSourceFile.class, "stop", true);
        }
        return super.postVisit(tree, p);
    }

    @Override
    public @Nullable J visit(@Nullable Tree tree, P p) {
        if (getCursor().getNearestMessage("stop") != null) {
            return (J) tree;
        }
        return super.visit(tree, p);
    }

    private enum IndentType {
        ALIGN,
        INDENT,
        CONTINUATION_INDENT
    }

    private JRightPadded<Expression> getChainStarterSelect(JRightPadded<Expression> method) {
        if (!(method.getElement() instanceof J.MethodInvocation)) {
            return method;
        }
        J.MethodInvocation methodInvocation = (J.MethodInvocation) method.getElement();
        if (methodInvocation.getSelect() == null || (methodInvocation.getSelect() instanceof J.MethodInvocation && ((J.MethodInvocation) methodInvocation.getSelect()).getSelect() == null)) {
            return method;
        }
        if (methodInvocation.getSelect() instanceof MethodCall) {
            return getChainStarterSelect(methodInvocation.getPadding().getSelect());
        }
        return methodInvocation.getPadding().getSelect();
    }

    private Cursor getChainedMethodCursor(Cursor cursor) {
        Cursor methodCursor = null;
        if (cursor.getValue() instanceof J.MethodInvocation) {
            methodCursor = cursor;
        } else if (cursor.getValue() instanceof JRightPadded) {
            if (cursor.getParent() != null && cursor.getParent().getValue() instanceof J.MethodInvocation) {
                methodCursor = cursor.getParent();
            }
        }
        if (methodCursor == null) {
            throw new IllegalStateException("Can only calculate the chained method parent for methodInvocation cursors or their RightPadded wrappers.");
        }

        Cursor parent = methodCursor.getParent(2);
        while (parent != null && parent.getValue() instanceof J.MethodInvocation) {
            methodCursor = parent;
            parent = parent.getParent(2);
        }

        return methodCursor;
    }


    private boolean alignWhenMultiline(JContainer.Location location) {
        switch (location) {
            case METHOD_DECLARATION_PARAMETERS:
                return evaluate(() -> wrappingStyle.getMethodDeclarationParameters().getAlignWhenMultiline(), true);
            case METHOD_INVOCATION_ARGUMENTS:
            case NEW_CLASS_ARGUMENTS:
                return evaluate(() -> wrappingStyle.getMethodCallArguments().getAlignWhenMultiline(), false);
            case RECORD_STATE_VECTOR:
                return evaluate(() -> wrappingStyle.getRecordComponents().getAlignWhenMultiline(), true);
            case IMPLEMENTS:
            case PERMITS:
                return evaluate(() -> wrappingStyle.getExtendsImplementsPermitsList().getAlignWhenMultiline(), false);
            case TRY_RESOURCES:
                return evaluate(() -> wrappingStyle.getTryWithResources().getAlignWhenMultiline(), true);
            case THROWS:
                return evaluate(() -> wrappingStyle.getThrowsList().getAlignWhenMultiline(), false);
            case NEW_ARRAY_INITIALIZER:
                return evaluate(() -> wrappingStyle.getArrayInitializer().getAlignWhenMultiline(), false);
            case ANNOTATION_ARGUMENTS:
                return evaluate(() -> wrappingStyle.getAnnotationParameters().getAlignWhenMultiline(), false);
        }
        return false;
    }

    private <T> T evaluate(Supplier<T> supplier, T defaultValue) {
        try {
            return supplier.get();
        } catch (NoSuchMethodError | NoSuchFieldError e) {
            // Handle newly introduced method calls on style that are not part of lst yet
            return defaultValue;
        }
    }
}
