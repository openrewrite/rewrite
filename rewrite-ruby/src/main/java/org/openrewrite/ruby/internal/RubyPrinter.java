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
package org.openrewrite.ruby.internal;

import org.openrewrite.Cursor;
import org.openrewrite.PrintOutputCapture;
import org.openrewrite.Tree;
import org.openrewrite.internal.ListUtils;
import org.jspecify.annotations.Nullable;
import org.openrewrite.java.JavaPrinter;
import org.openrewrite.java.marker.ImplicitReturn;
import org.openrewrite.java.marker.OmitBraces;
import org.openrewrite.java.marker.OmitParentheses;
import org.openrewrite.java.marker.Semicolon;
import org.openrewrite.java.marker.TrailingComma;
import org.openrewrite.java.tree.*;
import org.openrewrite.marker.Marker;
import org.openrewrite.marker.Markers;
import org.openrewrite.ruby.RubyVisitor;
import org.openrewrite.ruby.marker.*;
import org.openrewrite.ruby.tree.*;

import java.util.LinkedList;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

import static java.util.Objects.requireNonNull;

public class RubyPrinter<P> extends RubyVisitor<PrintOutputCapture<P>> {
    private static final UnaryOperator<String> MARKER_WRAPPER =
            out -> "~~" + out + (out.isEmpty() ? "" : "~~") + ">";

    private final RubyJavaPrinter delegate = new RubyJavaPrinter();

    private final Queue<Rb.Heredoc> openHeredocs = new LinkedList<>();

    private boolean omitImplicitValue;

    @Override
    public J visit(@Nullable Tree tree, PrintOutputCapture<P> p) {
        if (!(tree instanceof Rb)) {
            // re-route printing to the java printer
            Cursor delegateCursor = delegate.getCursor();
            try {
                return delegate.visit(tree, p, getCursor());
            } finally {
                // handing over the cursor overwrites the delegate's, which it never puts back
                delegate.setCursor(delegateCursor);
            }
        } else {
            return super.visit(tree, p);
        }
    }

    @Override
    public Rb visitCompilationUnit(Rb.CompilationUnit compilationUnit, PrintOutputCapture<P> p) {
        visitSpace(compilationUnit.getPrefix(), Space.Location.COMPILATION_UNIT_PREFIX, p);
        visitMarkers(compilationUnit.getMarkers(), p);
        for (JRightPadded<Statement> statement : compilationUnit.getPadding().getStatements()) {
            visit(statement.getElement(), p);
            visitSpace(statement.getAfter(), Space.Location.LANGUAGE_EXTENSION, p);
            visitMarkers(statement.getMarkers(), p);
        }
        visitSpace(compilationUnit.getEof(), Space.Location.COMPILATION_UNIT_EOF, p);
        // a heredoc whose body found no newline to follow (its statement was deleted, say) would
        // otherwise be dropped from the output entirely
        while (!openHeredocs.isEmpty()) {
            p.append('\n');
            appendHeredocBody(requireNonNull(openHeredocs.poll()), p);
        }
        visit(compilationUnit.getDataSection(), p);
        return compilationUnit;
    }

    @Override
    public J visitDataSection(Rb.DataSection dataSection, PrintOutputCapture<P> p) {
        beforeSyntax(dataSection, RubySpace.Location.DATA_SECTION_PREFIX, p);
        p.append(dataSection.getText());
        afterSyntax(dataSection, p);
        return dataSection;
    }

    @Override
    public J visitAlias(Rb.Alias alias, PrintOutputCapture<P> p) {
        beforeSyntax(alias, RubySpace.Location.ALIAS_PREFIX, p);
        p.append("alias");
        visit(alias.getNewName(), p);
        visit(alias.getExistingName(), p);
        afterSyntax(alias, p);
        return alias;
    }

    @Override
    public J visitArray(Rb.Array array, PrintOutputCapture<P> p) {
        beforeSyntax(array, RubySpace.Location.ARRAY_PREFIX, p);
        if (array.getPadding().getElements().getMarkers().findFirst(OmitParentheses.class).isPresent()) {
            visitContainer("", array.getPadding().getElements(), RubyContainer.Location.ARRAY_ELEMENTS,
                    ",", "", p);
        } else {
            visitContainer("[", array.getPadding().getElements(), RubyContainer.Location.ARRAY_ELEMENTS,
                    ",", "]", p);
        }
        afterSyntax(array, p);
        return array;
    }

    @Override
    public J visitAssignmentOperation(Rb.AssignmentOperation assignOp, PrintOutputCapture<P> p) {
        String keyword = "";
        switch (assignOp.getOperator()) {
            case And:
                keyword = "&&=";
                break;
            case Or:
                keyword = "||=";
                break;
        }
        beforeSyntax(assignOp, Space.Location.ASSIGNMENT_OPERATION_PREFIX, p);
        visit(assignOp.getVariable(), p);
        visitSpace(assignOp.getPadding().getOperator().getBefore(), Space.Location.ASSIGNMENT_OPERATION_OPERATOR, p);
        p.append(keyword);
        visit(assignOp.getAssignment(), p);
        afterSyntax(assignOp, p);
        return assignOp;
    }

    @Override
    public J visitPreExecution(Rb.PreExecution begin, PrintOutputCapture<P> p) {
        beforeSyntax(begin, RubySpace.Location.PRE_EXECUTION_PREFIX, p);
        p.append("BEGIN");
        visitSpace(begin.getBlock().getPrefix(), Space.Location.BLOCK_PREFIX, p);
        visitMarkers(begin.getBlock().getMarkers(), p);
        p.append("{");
        visitRightPadded(begin.getBlock().getPadding().getStatements(),
                RubyRightPadded.Location.BLOCK_PARAMETERS_SUFFIX, "", p);
        visitSpace(begin.getBlock().getEnd(), Space.Location.BLOCK_END, p);
        p.append("}");
        afterSyntax(begin, p);
        return begin;
    }

    @Override
    public J visitBegin(Rb.Begin begin, PrintOutputCapture<P> p) {
        beforeSyntax(begin, RubySpace.Location.BEGIN_PREFIX, p);
        p.append("begin");
        visit(begin.getBody(), p);
        p.append("end");
        afterSyntax(begin, p);
        return begin;
    }

    @Override
    public J visitBinary(Rb.Binary binary, PrintOutputCapture<P> p) {
        String keyword = "";
        switch (binary.getOperator()) {
            case Comparison:
                keyword = "<=>";
                break;
            case Exponentiation:
                keyword = "**";
                break;
            case FlipFlopInclusive:
            case RangeInclusive:
                keyword = "..";
                break;
            case FlipFlopExclusive:
            case RangeExclusive:
                keyword = "...";
                break;
            case ImplicitStringConcatenation:
                keyword = "";
                break;
            case Match:
                keyword = "=~";
                break;
            case NotMatch:
                keyword = "!~";
                break;
            case PatternOr:
                keyword = "|";
                break;
            case Within:
                keyword = "===";
                break;
        }
        beforeSyntax(binary, Space.Location.BINARY_PREFIX, p);
        visit(binary.getLeft(), p);
        visitSpace(binary.getPadding().getOperator().getBefore(), Space.Location.BINARY_OPERATOR, p);
        p.append(keyword);
        visit(binary.getRight(), p);
        afterSyntax(binary, p);
        return binary;
    }

    @Override
    public J visitBlock(Rb.Block block, PrintOutputCapture<P> p) {
        beforeSyntax(block, Space.Location.BLOCK_PREFIX, p);
        p.append(block.isInline() ? "{" : "do");
        visitContainer("|", block.getPadding().getParameters(), RubyContainer.Location.BLOCK_PARAMETERS, ",", "|", p);
        visit(block.getBody(), p);
        p.append(block.isInline() ? "}" : "end");
        afterSyntax(block, p);
        return block;
    }

    @Override
    public J visitBlockArgument(Rb.BlockArgument blockArgument, PrintOutputCapture<P> p) {
        beforeSyntax(blockArgument, RubySpace.Location.BLOCK_ARGUMENT_PREFIX, p);
        p.append("&");
        visit(blockArgument.getArgument(), p);
        afterSyntax(blockArgument, p);
        return blockArgument;
    }

    @Override
    public J visitBooleanCheck(Rb.BooleanCheck booleanCheck, PrintOutputCapture<P> p) {
        beforeSyntax(booleanCheck, RubySpace.Location.BOOLEAN_CHECK_PREFIX, p);
        visit(booleanCheck.getLeft(), p);
        visit(booleanCheck.getPattern(), p);
        afterSyntax(booleanCheck, p);
        return booleanCheck;
    }

    @Override
    public J visitBreak(Rb.Break aBreak, PrintOutputCapture<P> p) {
        beforeSyntax(aBreak, RubySpace.Location.BREAK_PREFIX, p);
        visit(aBreak.getBreak(), p);
        visit(aBreak.getValue(), p);
        afterSyntax(aBreak, p);
        return aBreak;
    }

    @Override
    public J visitQualifiedClass(Rb.QualifiedClass qualifiedClass, PrintOutputCapture<P> p) {
        beforeSyntax(qualifiedClass, RubySpace.Location.QUALIFIED_CLASS_PREFIX, p);
        visit(qualifiedClass.getDeclaration(), p);
        afterSyntax(qualifiedClass, p);
        return qualifiedClass;
    }

    @Override
    public J visitClassMethod(Rb.ClassMethod method, PrintOutputCapture<P> p) {
        beforeSyntax(method, RubySpace.Location.CLASS_METHOD_PREFIX, p);
        p.append("def");
        visit(method.getReceiver(), p);
        visitSpace(method.getPadding().getMethod().getBefore(), RubySpace.Location.CLASS_METHOD_NAME_PREFIX, p);
        visitMarkers(method.getPadding().getMethod().getMarkers(), p);
        p.append(method.getMarkers().findFirst(Colon2.class).isPresent() ? "::" : ".");
        visit(method.getMethod().getName(), p);
        boolean omitParentheses = method.getMethod().getPadding().getParameters()
                .getMarkers().findFirst(OmitParentheses.class).isPresent();
        visitContainer(omitParentheses ? "" : "(", method.getMethod().getPadding().getParameters(),
                RubyContainer.Location.CLASS_METHOD_DECLARATION_PARAMETERS, ",",
                omitParentheses ? "" : ")", p);
        visit(method.getMethod().getBody(), p);
        if (!isEndlessBody(method.getMethod().getBody())) {
            p.append("end");
        }
        afterSyntax(method, p);
        return method;
    }

    /**
     * An endless method (`def pi = 3.14`) prints its body after an `=` and has no `end`.
     */
    private static boolean isEndlessBody(J.@Nullable Block body) {
        return body != null && body.getMarkers().findFirst(OmitBraces.class).isPresent();
    }

    @Override
    public J visitDelimitedArray(Rb.DelimitedArray delimitedArray, PrintOutputCapture<P> p) {
        beforeSyntax(delimitedArray, RubySpace.Location.DELIMITED_ARRAY_PREFIX, p);
        p.append(delimitedArray.getDelimiter());
        visitContainer("", delimitedArray.getPadding().getElements(), RubyContainer.Location.DELIMITED_ARRAY_ELEMENTS,
                "", "", p);
        p.append(StringUtils.endDelimiter(delimitedArray.getDelimiter()));
        afterSyntax(delimitedArray, p);
        return delimitedArray;
    }

    @Override
    public J visitComplexString(Rb.ComplexString cString, PrintOutputCapture<P> p) {
        beforeSyntax(cString, RubySpace.Location.COMPLEX_STRING_VALUE_PREFIX, p);
        p.append(cString.getDelimiter());
        visitContainer(cString.getPadding().getStrings(), RubyContainer.Location.COMPLEX_STRING_STRINGS, p);
        p.append(StringUtils.endDelimiter(cString.getDelimiter()));
        for (Rb.ComplexString.RegexpOptions regexpOption : cString.getRegexpOptions()) {
            switch (regexpOption) {
                case IgnoreCase:
                    p.append('i');
                    break;
                case Java:
                    p.append('j');
                    break;
                case Multiline:
                    p.append('m');
                    break;
                case Extended:
                    p.append('x');
                    break;
                case Once:
                    p.append('o');
                    break;
                case None:
                    p.append('n');
                    break;
                case EUCJPEncoding:
                    p.append('e');
                    break;
                case SJISEncoding:
                    p.append('s');
                    break;
                case UTF8Encoding:
                    p.append('u');
                    break;
                default:
                    throw new IllegalStateException("Unexpected regexp option " + regexpOption);
            }
        }
        afterSyntax(cString, p);
        return cString;
    }

    @Override
    public J visitComplexStringValue(Rb.ComplexString.Value value, PrintOutputCapture<P> p) {
        beforeSyntax(value, RubySpace.Location.COMPLEX_STRING_VALUE_PREFIX, p);
        // the short form `#@name` / `#$1` interpolates a variable without braces
        boolean braces = !value.getMarkers().findFirst(OmitBraces.class).isPresent();
        p.append(braces ? "#{" : "#");
        visit(value.getTree(), p);
        visitSpace(value.getAfter(), RubySpace.Location.COMPLEX_STRING_VALUE_SUFFIX, p);
        if (braces) {
            p.append('}');
        }
        afterSyntax(value, p);
        return value;
    }

    @Override
    public J visitPostExecution(Rb.PostExecution end, PrintOutputCapture<P> p) {
        beforeSyntax(end, RubySpace.Location.POST_EXECUTION_PREFIX, p);
        p.append("END");
        visitSpace(end.getBlock().getPrefix(), Space.Location.BLOCK_PREFIX, p);
        visitMarkers(end.getBlock().getMarkers(), p);
        p.append("{");
        visitRightPadded(end.getBlock().getPadding().getStatements(),
                RubyRightPadded.Location.BLOCK_PARAMETERS_SUFFIX, "", p);
        visitSpace(end.getBlock().getEnd(), Space.Location.BLOCK_END, p);
        p.append("}");
        afterSyntax(end, p);
        return end;
    }

    @Override
    public J visitExpressionTypeTree(Rb.ExpressionTypeTree expressionTypeTree, PrintOutputCapture<P> p) {
        beforeSyntax(expressionTypeTree, RubySpace.Location.EXPRESSION_TYPE_TREE_PREFIX, p);
        visit(expressionTypeTree.getReference(), p);
        afterSyntax(expressionTypeTree, p);
        return expressionTypeTree;
    }

    @Override
    public J visitHash(Rb.Hash hash, PrintOutputCapture<P> p) {
        beforeSyntax(hash, RubySpace.Location.HASH_PREFIX, p);
        if (hash.getMarkers().findFirst(OmitParentheses.class).isPresent()) {
            visitContainer("", hash.getPadding().getPairs(), RubyContainer.Location.HASH_ELEMENTS, ",", "", p);
        } else {
            visitContainer("{", hash.getPadding().getPairs(), RubyContainer.Location.HASH_ELEMENTS, ",", "}", p);
        }
        afterSyntax(hash, p);
        return hash;
    }

    /**
     * Only the {@code <<~ID} marker prints here; the body is emitted by
     * {@link RubyJavaPrinter#visitSpace} at the next newline, which is where Ruby puts it.
     */
    @Override
    public J visitHeredoc(Rb.Heredoc heredoc, PrintOutputCapture<P> p) {
        beforeSyntax(heredoc, RubySpace.Location.HEREDOC_PREFIX, p);
        p.append(heredoc.getOpener());
        openHeredocs.add(heredoc);
        afterSyntax(heredoc, p);
        return heredoc;
    }

    private void appendHeredocBody(Rb.Heredoc heredoc, PrintOutputCapture<P> p) {
        String body;
        if (heredoc.getParts() == null) {
            J.Literal value = heredoc.getValue();
            body = value.getValueSource();
            if (body == null) {
                body = value.getValue() == null ? "" : value.getValue().toString();
            }
            p.append(body);
        } else {
            int start = p.getOut().length();
            Cursor previous = getCursor();
            setCursor(new Cursor(previous, heredoc));
            try {
                for (J part : heredoc.getParts()) {
                    visit(part, p);
                }
            } finally {
                setCursor(previous);
            }
            body = p.getOut().substring(start);
        }
        if (!endsWithBlankLine(body)) {
            // a recipe rewrote the body without a trailing newline; the terminator still needs one
            p.append('\n');
        }
        p.append(heredoc.getDelimiter());
        visitSpace(heredoc.getEnd(), Space.Location.LANGUAGE_EXTENSION, p);
    }

    private static boolean endsWithBlankLine(String body) {
        for (int i = body.length() - 1; i >= 0; i--) {
            char c = body.charAt(i);
            if (c == '\n') {
                return true;
            } else if (c != ' ' && c != '\t' && c != '\r') {
                return false;
            }
        }
        return true;
    }

    @Override
    public J visitKeyValue(Rb.Hash.KeyValue keyValue, PrintOutputCapture<P> p) {
        beforeSyntax(keyValue, RubySpace.Location.KEY_VALUE_PREFIX, p);
        visit(keyValue.getKey(), p);

        JLeftPadded<Rb.Hash.KeyValue.Separator> separator = keyValue.getPadding().getSeparator();
        beforeSyntax(separator.getBefore(), separator.getMarkers(), RubyLeftPadded.Location.KEY_VALUE_SEPARATOR_PREFIX.getBeforeLocation(), p);
        p.append(keyValue.getSeparator() == Rb.Hash.KeyValue.Separator.Rocket ? "=>" : ":");
        afterSyntax(separator.getMarkers(), p);

        Expression value = keyValue.getValue();
        if (keyValue.getMarkers().findFirst(ImplicitValue.class).isPresent()) {
            if (canOmitValue(keyValue)) {
                // Visit the whole semantic subtree, including search markers, without printing
                // the identifier or latent call parentheses that the source omitted.
                boolean previous = omitImplicitValue;
                omitImplicitValue = true;
                try {
                    visit(value, p);
                } finally {
                    omitImplicitValue = previous;
                }
            } else {
                visit(value.getPrefix().isEmpty() ? value.withPrefix(Space.SINGLE_SPACE) : value, p);
            }
        } else {
            visit(value, p);
        }
        afterSyntax(keyValue, p);
        return keyValue;
    }

    private boolean canOmitValue(Rb.Hash.KeyValue pair) {
        if (pair.getSeparator() != Rb.Hash.KeyValue.Separator.Colon ||
            !(pair.getKey() instanceof Rb.Symbol) ||
            !(((Rb.Symbol) pair.getKey()).getName() instanceof J.Identifier)) {
            return false;
        }
        Rb.Symbol symbol = (Rb.Symbol) pair.getKey();
        String key = ((J.Identifier) symbol.getName()).getSimpleName();
        Expression value = pair.getValue();
        if (!value.getPrefix().isEmpty()) {
            return false;
        }
        if (!symbol.getDelimiter().isEmpty()) {
            ImplicitValue implicit = pair.getMarkers().findFirst(ImplicitValue.class).get();
            // Only the original quoted pattern key can omit its decoded target. A recipe that
            // quotes an ordinary hash key must still print a value, since {"a":} is invalid Ruby.
            return ("\"".equals(symbol.getDelimiter()) || "'".equals(symbol.getDelimiter())) &&
                   implicit.getKeySource() != null &&
                   implicit.getKeySource().equals(symbol.getDelimiter() + key + StringUtils.endDelimiter(symbol.getDelimiter())) &&
                   value instanceof J.Identifier &&
                   implicit.getName().equals(((J.Identifier) value).getSimpleName());
        }
        if (value instanceof J.Identifier) {
            return key.equals(((J.Identifier) value).getSimpleName());
        }
        if (!(value instanceof J.MethodInvocation)) {
            return false;
        }
        J.MethodInvocation call = (J.MethodInvocation) value;
        return call.getSelect() == null && key.equals(call.getSimpleName()) &&
               pair.getMarkers().findFirst(ImplicitValue.class).get().getName().equals(call.getSimpleName()) &&
               call.getName().getPrefix().isEmpty() &&
               (call.getTypeParameters() == null || call.getTypeParameters().isEmpty()) &&
               call.getPadding().getArguments().getBefore().isEmpty() &&
               call.getPadding().getArguments().getPadding().getElements().stream()
                       .allMatch(arg -> arg.getElement() instanceof J.Empty &&
                                        arg.getElement().getPrefix().isEmpty() && arg.getAfter().isEmpty());
    }

    @Override
    public J visitModule(Rb.Module module, PrintOutputCapture<P> p) {
        beforeSyntax(module, RubySpace.Location.MODULE_PREFIX, p);
        p.append("module");
        visit(module.getName(), p);
        visit(module.getBlock(), p);
        p.append("end");
        afterSyntax(module, p);
        return module;
    }

    @Override
    public J visitMultipleAssignment(Rb.MultipleAssignment multipleAssignment, PrintOutputCapture<P> p) {
        beforeSyntax(multipleAssignment, RubySpace.Location.ARRAY_PREFIX, p);
        visitContainer("", multipleAssignment.getPadding().getAssignments(), RubyContainer.Location.MULTIPLE_ASSIGNMENT_ASSIGNMENTS,
                ",", "", p);
        visitContainer("=", multipleAssignment.getPadding().getInitializers(), RubyContainer.Location.MULTIPLE_ASSIGNMENT_INITIALIZERS,
                ",", "", p);
        afterSyntax(multipleAssignment, p);
        return multipleAssignment;
    }

    @Override
    public J visitNext(Rb.Next next, PrintOutputCapture<P> p) {
        beforeSyntax(next, RubySpace.Location.NEXT_PREFIX, p);
        visit(next.getNext(), p);
        visit(next.getValue(), p);
        afterSyntax(next, p);
        return next;
    }

    @Override
    public J visitNumericDomain(Rb.NumericDomain numericDomain, PrintOutputCapture<P> p) {
        beforeSyntax(numericDomain, RubySpace.Location.NUMERIC_DOMAIN_PREFIX, p);
        visitRightPadded(
                numericDomain.getPadding().getValue(),
                RubyRightPadded.Location.NUMERIC_VALUE_SUFFIX,
                numericDomain.getDomain() == Rb.NumericDomain.Domain.Rational ? "r" : "i",
                p
        );
        afterSyntax(numericDomain, p);
        return numericDomain;
    }

    @Override
    public J visitOpenEigenclass(Rb.OpenEigenclass openEigenclass, PrintOutputCapture<P> p) {
        beforeSyntax(openEigenclass, RubySpace.Location.OPEN_EIGENCLASS_PREFIX, p);
        p.append("class");
        visitLeftPadded("<<", openEigenclass.getPadding().getEigenclass(), RubyLeftPadded.Location.OPEN_EIGENCLASS_IDENTIFIER, p);
        visit(openEigenclass.getBody(), p);
        p.append("end");
        afterSyntax(openEigenclass, p);
        return openEigenclass;
    }

    @Override
    public J visitPatternBinding(Rb.PatternBinding patternBinding, PrintOutputCapture<P> p) {
        beforeSyntax(patternBinding, RubySpace.Location.PATTERN_BINDING_PREFIX, p);
        visit(patternBinding.getPattern(), p);
        visitLeftPadded("=>", patternBinding.getPadding().getName(),
                RubyLeftPadded.Location.PATTERN_BINDING_NAME, p);
        afterSyntax(patternBinding, p);
        return patternBinding;
    }

    @Override
    public J visitPatternGuard(Rb.PatternGuard patternGuard, PrintOutputCapture<P> p) {
        beforeSyntax(patternGuard, RubySpace.Location.PATTERN_GUARD_PREFIX, p);
        visit(patternGuard.getPattern(), p);
        visitLeftPadded(patternGuard.getMarkers().findFirst(Unless.class).isPresent() ? "unless" : "if",
                patternGuard.getPadding().getCondition(), RubyLeftPadded.Location.PATTERN_GUARD_CONDITION, p);
        afterSyntax(patternGuard, p);
        return patternGuard;
    }

    @Override
    public J visitRedo(Rb.Redo redo, PrintOutputCapture<P> p) {
        beforeSyntax(redo, RubySpace.Location.REDO_PREFIX, p);
        p.append("redo");
        afterSyntax(redo, p);
        return redo;
    }

    @Override
    public J visitRescue(Rb.Rescue rescue, PrintOutputCapture<P> p) {
        beforeSyntax(rescue, RubySpace.Location.RESCUE_PREFIX, p);

        // A rescue attached directly to a `def`, block or class body borrows that construct's
        // `end` and has no `begin` of its own.
        boolean noBegin = !rescue.getMarkers().findFirst(ExplicitBegin.class).isPresent();
        if (!noBegin) {
            p.append("begin");
        }

        J.Try aTry = rescue.getGuardedTry();
        visitSpace(aTry.getPrefix(), Space.Location.TRY_PREFIX, p);
        visitMarkers(aTry.getMarkers(), p);
        visit(aTry.getBody(), p);

        if (rescue.getClauses() != null) {
            visit(rescue.getClauses(), p);
        }
        for (J.Try.Catch aCatch : aTry.getCatches()) {
            visitSpace(aCatch.getPrefix(), Space.Location.CATCH_PREFIX, p);
            visitMarkers(aCatch.getMarkers(), p);
            p.append("rescue");

            J.VariableDeclarations param = aCatch.getParameter().getTree();
            visitSpace(param.getPrefix(), Space.Location.CONTROL_PARENTHESES_PREFIX, p);
            visitMarkers(param.getMarkers(), p);

            TypeTree types = param.getTypeExpression();
            if (types instanceof J.MultiCatch) {
                J.MultiCatch multiCatch = (J.MultiCatch) types;
                visitRightPadded(multiCatch.getPadding().getAlternatives(), RubyRightPadded.Location.RESCUE_TYPE_SUFFIX, ",", p);
            } else {
                visit(types, p);
            }

            List<J.VariableDeclarations.NamedVariable> variables = param.getVariables();
            if (variables.size() > 1) {
                throw new IllegalArgumentException("Expected at most one variable name in rescue");
            }
            for (J.VariableDeclarations.NamedVariable exceptionName : variables) {
                visitSpace(exceptionName.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p);
                visitMarkers(exceptionName.getMarkers(), p);
                p.append("=>");
                visit(exceptionName.getName(), p);
            }

            visit(aCatch.getBody(), p);
        }

        if (rescue.getElse() != null) {
            visitSpace(rescue.getElse().getPrefix(), Space.Location.BLOCK_PREFIX, p);
            p.append("else");
            visit(rescue.getElse().withPrefix(Space.EMPTY), p);
        }

        if (aTry.getFinally() != null) {
            visitSpace(aTry.getFinally().getPrefix(), Space.Location.BLOCK_PREFIX, p);
            p.append("ensure");
            visit(aTry.getFinally().withPrefix(Space.EMPTY), p);
        }

        if (!noBegin) {
            // the def has its own "end", so we don't duplicate it
            p.append("end");
        }

        afterSyntax(rescue, p);
        return rescue;
    }

    @Override
    public J visitRescueClause(Rb.RescueClause clause, PrintOutputCapture<P> p) {
        beforeSyntax(clause, RubySpace.Location.RESCUE_CLAUSE_PREFIX, p);
        p.append("rescue");
        visitSpace(clause.getTypesPrefix(), RubySpace.Location.RESCUE_TYPES_PREFIX, p);
        visit(clause.getExceptionTypes(), p);
        visitLeftPadded("=>", clause.getPadding().getReference(), RubyLeftPadded.Location.RESCUE_REFERENCE, p);
        visit(clause.getBody(), p);
        afterSyntax(clause, p);
        return clause;
    }

    @Override
    public J visitRetry(Rb.Retry retry, PrintOutputCapture<P> p) {
        beforeSyntax(retry, RubySpace.Location.RETRY_PREFIX, p);
        p.append("retry");
        afterSyntax(retry, p);
        return retry;
    }

    @Override
    public J visitRightwardAssignment(Rb.RightwardAssignment rightwardAssignment, PrintOutputCapture<P> p) {
        beforeSyntax(rightwardAssignment, RubySpace.Location.RIGHTWARD_ASSIGNMENT_PREFIX, p);
        visit(rightwardAssignment.getLeft(), p);
        visit(rightwardAssignment.getPattern(), p);
        afterSyntax(rightwardAssignment, p);
        return rightwardAssignment;
    }

    @Override
    public J visitSplat(Rb.Splat splat, PrintOutputCapture<P> p) {
        beforeSyntax(splat, RubySpace.Location.SPLAT_PREFIX, p);
        p.append(splat.getOperator() == Rb.Splat.Operator.Hash ? "**" : "*");
        visit(splat.getValue(), p);
        afterSyntax(splat, p);
        return splat;
    }

    @Override
    public J visitStructPattern(Rb.StructPattern structPattern, PrintOutputCapture<P> p) {
        beforeSyntax(structPattern, RubySpace.Location.STRUCT_PATTERN_PREFIX, p);
        visit(structPattern.getConstant(), p);
        visitContainer(structPattern.getDelimiter(), structPattern.getPadding().getPattern(),
                RubyContainer.Location.STRUCT_PATTERN_ELEMENT, "",
                StringUtils.endDelimiter(structPattern.getDelimiter()), p);
        afterSyntax(structPattern, p);
        return structPattern;
    }

    @Override
    public J visitSubArrayIndex(Rb.SubArrayIndex subArrayIndex, PrintOutputCapture<P> p) {
        beforeSyntax(subArrayIndex, RubySpace.Location.SYMBOL_PREFIX, p);
        visit(subArrayIndex.getStartIndex(), p);
        visitLeftPadded(",", subArrayIndex.getPadding().getLength(), RubyLeftPadded.Location.SUB_ARRAY_LENGTH_PREFIX, p);
        afterSyntax(subArrayIndex, p);
        return subArrayIndex;
    }

    @Override
    public J visitSymbol(Rb.Symbol symbol, PrintOutputCapture<P> p) {
        beforeSyntax(symbol, RubySpace.Location.SYMBOL_PREFIX, p);
        p.append(symbol.getDelimiter());
        visit(symbol.getName(), p);
        p.append(StringUtils.endSymbol(symbol.getDelimiter()));
        afterSyntax(symbol, p);
        return symbol;
    }

    @Override
    public J visitUndef(Rb.Undef undef, PrintOutputCapture<P> p) {
        beforeSyntax(undef, RubySpace.Location.UNDEF_PREFIX, p);
        p.append("undef");
        visitContainer("", undef.getPadding().getNames(), RubyContainer.Location.UNDEF_NAMES, ",", "", p);
        afterSyntax(undef, p);
        return undef;
    }

    @Override
    public J visitUnary(Rb.Unary unary, PrintOutputCapture<P> p) {
        beforeSyntax(unary, Space.Location.UNARY_PREFIX, p);
        p.append(unary.getOperator() == Rb.Unary.Type.Pin ? "^" : "defined?");
        visit(unary.getExpression(), p);
        afterSyntax(unary, p);
        return unary;
    }

    @Override
    public J visitYield(Rb.Yield yield, PrintOutputCapture<P> p) {
        beforeSyntax(yield, RubySpace.Location.YIELD_DATA, p);
        p.append("yield");
        JContainer<Expression> args = yield.getPadding().getData();
        if (args.getMarkers().findFirst(OmitParentheses.class).isPresent()) {
            visitContainer("", args, RubyContainer.Location.YIELD_DATA, ",", "", p);
        } else {
            visitContainer("(", args, RubyContainer.Location.YIELD_DATA, ",", ")", p);
        }
        afterSyntax(yield, p);
        return yield;
    }

    /**
     * A `;` statement separator rides on the right padding of the statement it follows, so it
     * prints from the padding's markers rather than from the statement itself.
     */
    @Override
    public <M extends Marker> M visitMarker(Marker marker, PrintOutputCapture<P> p) {
        if (marker instanceof Semicolon) {
            p.append(';');
        }
        //noinspection unchecked
        return (M) marker;
    }

    protected void beforeSyntax(J j, RubySpace.Location loc, PrintOutputCapture<P> p) {
        beforeSyntax(j.getPrefix(), j.getMarkers(), loc, p);
    }

    protected void beforeSyntax(J j, Space.Location loc, PrintOutputCapture<P> p) {
        beforeSyntax(j.getPrefix(), j.getMarkers(), loc, p);
    }

    protected void beforeSyntax(Space prefix, Markers markers, RubySpace.Location location, PrintOutputCapture<P> p) {
        for (Marker marker : markers.getMarkers()) {
            p.append(p.getMarkerPrinter().beforePrefix(marker, new Cursor(getCursor(), marker), MARKER_WRAPPER));
        }
        visitSpace(prefix, location, p);
        visitMarkers(markers, p);
        for (Marker marker : markers.getMarkers()) {
            p.append(p.getMarkerPrinter().beforeSyntax(marker, new Cursor(getCursor(), marker), MARKER_WRAPPER));
        }
    }

    protected void beforeSyntax(Space prefix, Markers markers, Space.Location location, PrintOutputCapture<P> p) {
        for (Marker marker : markers.getMarkers()) {
            p.append(p.getMarkerPrinter().beforePrefix(marker, new Cursor(getCursor(), marker), MARKER_WRAPPER));
        }
        visitSpace(prefix, location, p);
        visitMarkers(markers, p);
        for (Marker marker : markers.getMarkers()) {
            p.append(p.getMarkerPrinter().beforeSyntax(marker, new Cursor(getCursor(), marker), MARKER_WRAPPER));
        }
    }

    protected void afterSyntax(J t, PrintOutputCapture<P> p) {
        afterSyntax(t.getMarkers(), p);
    }

    protected void afterSyntax(Markers markers, PrintOutputCapture<P> p) {
        for (Marker marker : markers.getMarkers()) {
            p.append(p.getMarkerPrinter().afterSyntax(marker, new Cursor(getCursor(), marker), MARKER_WRAPPER));
        }
    }

    public Space visitSpace(Space space, RubySpace.Location loc, PrintOutputCapture<P> p) {
        return delegate.visitSpace(space, Space.Location.LANGUAGE_EXTENSION, p);
    }

    @Override
    public Space visitSpace(Space space, Space.Location loc, PrintOutputCapture<P> p) {
        return delegate.visitSpace(space, loc, p);
    }

    @SuppressWarnings("SameParameterValue")
    protected void visitContainer(String before, @Nullable JContainer<? extends J> container, RubyContainer.Location location,
                                  String suffixBetween, @Nullable String after, PrintOutputCapture<P> p) {
        if (container == null) {
            return;
        }
        visitSpace(container.getBefore(), location.getBeforeLocation(), p);
        p.append(before);
        visitRightPadded(container.getPadding().getElements(), location.getElementLocation(), suffixBetween, p);
        container.getMarkers().findFirst(TrailingComma.class).ifPresent(comma -> {
            p.append(",");
            visitSpace(comma.getSuffix(), Space.Location.LANGUAGE_EXTENSION, p);
        });
        p.append(after == null ? "" : after);
    }

    public void visitLeftPadded(@Nullable String prefix, @Nullable JLeftPadded<? extends J> leftPadded,
                                RubyLeftPadded.Location location, PrintOutputCapture<P> p) {
        if (leftPadded != null) {
            beforeSyntax(leftPadded.getBefore(), leftPadded.getMarkers(), location.getBeforeLocation(), p);
            if (prefix != null) {
                p.append(prefix);
            }
            visit(leftPadded.getElement(), p);
            afterSyntax(leftPadded.getMarkers(), p);
        }
    }

    protected void visitRightPadded(@Nullable JRightPadded<? extends J> rightPadded,
                                    @SuppressWarnings("SameParameterValue") RubyRightPadded.Location location,
                                    @Nullable String suffix, PrintOutputCapture<P> p) {
        if (rightPadded != null) {
            //noinspection DataFlowIssue
            beforeSyntax(Space.EMPTY, rightPadded.getMarkers(), (RubySpace.Location) null, p);
            visit(rightPadded.getElement(), p);
            afterSyntax(rightPadded.getMarkers(), p);
            visitSpace(rightPadded.getAfter(), location.getAfterLocation(), p);
            if (suffix != null) {
                p.append(suffix);
            }
        }
    }

    protected void visitRightPadded(List<? extends JRightPadded<? extends J>> nodes, RubyRightPadded.Location location, String suffixBetween, PrintOutputCapture<P> p) {
        for (int i = 0; i < nodes.size(); i++) {
            JRightPadded<? extends J> node = nodes.get(i);
            visit(node.getElement(), p);
            visitSpace(node.getAfter(), location.getAfterLocation(), p);
            visitMarkers(node.getMarkers(), p);
            if (i < nodes.size() - 1 && !node.getMarkers().findFirst(Semicolon.class).isPresent()) {
                p.append(suffixBetween);
            } else {
                for (Marker m : node.getMarkers().getMarkers()) {
                    if (m instanceof TrailingComma) {
                        p.append(suffixBetween);
                        visitSpace(((TrailingComma) m).getSuffix(), Space.Location.LANGUAGE_EXTENSION, p);
                        break;
                    }
                }
            }
        }
    }

    private class RubyJavaPrinter extends JavaPrinter<P> {

        @Override
        public J visit(@Nullable Tree tree, PrintOutputCapture<P> p) {
            if (tree instanceof Rb) {
                // re-route printing back up to ruby
                Cursor rubyCursor = RubyPrinter.this.getCursor();
                try {
                    return RubyPrinter.this.visit(tree, p, getCursor());
                } finally {
                    // without this the outer printer is left inside the subtree just printed, and
                    // whatever it prints next reads the wrong ancestors (`visitCase`, `visitVariable`)
                    RubyPrinter.this.setCursor(rubyCursor);
                }
            } else {
                return super.visit(tree, p);
            }
        }

        /**
         * The bodies of the heredocs opened on a line follow the newline that ends it, whichever
         * {@link Space} happens to hold that newline — matching on the identity of the space the
         * parser split would break as soon as a recipe rebuilt it.
         */
        @Override
        public Space visitSpace(Space space, Space.Location loc, PrintOutputCapture<P> p) {
            if (!openHeredocs.isEmpty()) {
                PrintOutputCapture<P> p2 = new PrintOutputCapture<>(p.getContext(), p.getMarkerPrinter());
                super.visitSpace(space, loc, p2);
                String printed = p2.getOut();

                appendWithHeredocs(printed, p);
                return space;
            }
            return super.visitSpace(space, loc, p);
        }

        @Override
        public J visitLiteral(J.Literal literal, PrintOutputCapture<P> p) {
            if (!openHeredocs.isEmpty() && getCursor().getParentTreeCursor().getValue() instanceof Rb.Heredoc) {
                PrintOutputCapture<P> p2 = new PrintOutputCapture<>(p.getContext(), p.getMarkerPrinter());
                super.visitLiteral(literal, p2);
                appendWithHeredocs(p2.getOut(), p);
                return literal;
            }
            return super.visitLiteral(literal, p);
        }

        private void appendWithHeredocs(String printed, PrintOutputCapture<P> p) {
            if (printed.indexOf('\n') >= 0) {
                Queue<Rb.Heredoc> flushing = new LinkedList<>(openHeredocs);
                openHeredocs.clear();
                while (!flushing.isEmpty()) {
                    int nextNewline = printed.indexOf('\n');
                    p.append(printed.substring(0, nextNewline + 1));
                    printed = printed.substring(nextNewline + 1);
                    appendHeredocBody(requireNonNull(flushing.poll()), p);
                }
            }
            p.append(printed);
        }

        @Override
        public void visitStatements(List<JRightPadded<Statement>> statements, JRightPadded.Location location, PrintOutputCapture<P> p) {
            super.visitStatements(statements, location, p);
        }

        @Override
        protected void visitStatement(@Nullable JRightPadded<Statement> paddedStat, JRightPadded.Location location, PrintOutputCapture<P> p) {
            if (paddedStat != null) {
                visit(paddedStat.getElement(), p);
                visitSpace(paddedStat.getAfter(), location.getAfterLocation(), p);
                visitMarkers(paddedStat.getMarkers(), p);
            }
        }

        @Override
        public <M extends Marker> M visitMarker(Marker marker, PrintOutputCapture<P> p) {
            if (marker instanceof Semicolon) {
                p.append(';');
            }
            return super.visitMarker(marker, p);
        }

        /**
         * A trailing comma belongs after the elements, where Ruby writes it; {@link JavaPrinter}
         * would print it from the container's markers ahead of the opening delimiter.
         */
        @Override
        protected void visitContainer(String before, @Nullable JContainer<? extends J> container,
                                      JContainer.Location location, String suffixBetween,
                                      @Nullable String after, PrintOutputCapture<P> p) {
            if (container == null) {
                return;
            }
            visitSpace(container.getBefore(), location.getBeforeLocation(), p);
            p.append(before);
            visitRightPadded(container.getPadding().getElements(), location.getElementLocation(),
                    suffixBetween, p);
            container.getMarkers().findFirst(TrailingComma.class).ifPresent(comma -> {
                p.append(',');
                visitSpace(comma.getSuffix(), Space.Location.TRAILING_COMMA_SUFFIX, p);
            });
            p.append(after == null ? "" : after);
        }

        /**
         * Ruby allows a trailing comma inside `[]`, which {@link JavaPrinter} would not print.
         */
        @Override
        public J visitArrayDimension(J.ArrayDimension arrayDimension, PrintOutputCapture<P> p) {
            beforeSyntax(arrayDimension, Space.Location.DIMENSION_PREFIX, p);
            p.append('[');
            JRightPadded<Expression> index = arrayDimension.getPadding().getIndex();
            visit(index.getElement(), p);
            visitSpace(index.getAfter(), Space.Location.ARRAY_INDEX_SUFFIX, p);
            index.getMarkers().findFirst(TrailingComma.class).ifPresent(comma -> {
                p.append(',');
                visitSpace(comma.getSuffix(), Space.Location.TRAILING_COMMA_SUFFIX, p);
            });
            p.append(']');
            afterSyntax(arrayDimension, p);
            return arrayDimension;
        }

        @Override
        public J visitAssignmentOperation(J.AssignmentOperation assignOp, PrintOutputCapture<P> p) {
            String keyword = "";
            switch (assignOp.getOperator()) {
                case Addition:
                    keyword = "+=";
                    break;
                case Subtraction:
                    keyword = "-=";
                    break;
                case Multiplication:
                    keyword = "*=";
                    break;
                case Division:
                    keyword = "/=";
                    break;
                case Modulo:
                    keyword = "%=";
                    break;
                case Exponentiation:
                    keyword = "**=";
                    break;
                case BitAnd:
                    keyword = "&=";
                    break;
                case BitOr:
                    keyword = "|=";
                    break;
                case BitXor:
                    keyword = "^=";
                    break;
                case LeftShift:
                    keyword = "<<=";
                    break;
                case RightShift:
                    keyword = ">>=";
                    break;
            }
            beforeSyntax(assignOp, Space.Location.ASSIGNMENT_OPERATION_PREFIX, p);
            visit(assignOp.getVariable(), p);
            visitSpace(assignOp.getPadding().getOperator().getBefore(), Space.Location.ASSIGNMENT_OPERATION_OPERATOR, p);
            p.append(keyword);
            visit(assignOp.getAssignment(), p);
            afterSyntax(assignOp, p);
            return assignOp;
        }

        @Override
        public J visitBinary(J.Binary binary, PrintOutputCapture<P> p) {
            String keyword = "";
            switch (binary.getOperator()) {
                case Addition:
                    keyword = "+";
                    break;
                case Subtraction:
                    keyword = "-";
                    break;
                case Multiplication:
                    keyword = "*";
                    break;
                case Division:
                    keyword = "/";
                    break;
                case Modulo:
                    keyword = "%";
                    break;
                case LessThan:
                    keyword = "<";
                    break;
                case GreaterThan:
                    keyword = ">";
                    break;
                case LessThanOrEqual:
                    keyword = "<=";
                    break;
                case GreaterThanOrEqual:
                    keyword = ">=";
                    break;
                case Equal:
                    keyword = "==";
                    break;
                case NotEqual:
                    keyword = "!=";
                    break;
                case BitAnd:
                    keyword = "&";
                    break;
                case BitOr:
                    keyword = "|";
                    break;
                case BitXor:
                    keyword = "^";
                    break;
                case LeftShift:
                    keyword = "<<";
                    break;
                case RightShift:
                    keyword = ">>";
                    break;
                case UnsignedRightShift:
                    keyword = ">>>";
                    break;
                case Or:
                    keyword = "||";
                    if (binary.getMarkers().findFirst(EnglishOperator.class).isPresent()) {
                        keyword = "or";
                    }
                    break;
                case And:
                    keyword = "&&";
                    if (binary.getMarkers().findFirst(EnglishOperator.class).isPresent()) {
                        keyword = "and";
                    }
                    break;
            }
            beforeSyntax(binary, Space.Location.BINARY_PREFIX, p);
            visit(binary.getLeft(), p);
            visitSpace(binary.getPadding().getOperator().getBefore(), Space.Location.BINARY_OPERATOR, p);
            p.append(keyword);
            visit(binary.getRight(), p);
            afterSyntax(binary, p);
            return binary;
        }

        @Override
        public J visitBlock(J.Block block, PrintOutputCapture<P> p) {
            beforeSyntax(block, Space.Location.BLOCK_PREFIX, p);
            if (isEndlessBody(block)) {
                p.append("=");
            }
            if (block.getMarkers().findFirst(ExplicitThen.class).isPresent()) {
                p.append("then");
            }
            visitStatements(block.getPadding().getStatements(), JRightPadded.Location.BLOCK_STATEMENT, p);
            visitSpace(block.getEnd(), Space.Location.BLOCK_END, p);
            afterSyntax(block, p);
            return block;
        }

        @Override
        public J visitCase(J.Case aCase, PrintOutputCapture<P> p) {
            beforeSyntax(aCase, Space.Location.CASE_PREFIX, p);
            if (aCase.getCaseLabels().isEmpty()) {
                p.append("else");
            } else {
                // the keyword is a property of the case, not of whatever parent it currently sits in
                Optional<PatternCase> patternCase = aCase.getMarkers().findFirst(PatternCase.class);
                if (!patternCase.isPresent()) {
                    p.append("when");
                } else {
                    p.append(patternCase.get().getOperator() == PatternCase.Operator.Rightward ? "=>" : "in");
                }
                visitContainer("", aCase.getPadding().getCaseLabels(), JContainer.Location.CASE_LABEL,
                        ",", "", p);
                if (aCase.getPadding().getCaseLabels().getMarkers().findFirst(ExplicitThen.class).isPresent()) {
                    p.append("then");
                }
            }

            visitContainer("", aCase.getPadding().getStatements(), JContainer.Location.CASE,
                    "", "", p);
            afterSyntax(aCase, p);
            return aCase;
        }

        @Override
        public J visitClassDeclaration(J.ClassDeclaration classDecl, PrintOutputCapture<P> p) {
            beforeSyntax(classDecl, Space.Location.CLASS_DECLARATION_PREFIX, p);
            p.append("class");
            Rb.QualifiedClass qualified = getCursor().firstEnclosing(Rb.QualifiedClass.class);
            if (qualified != null && qualified.getDeclaration().getId().equals(classDecl.getId())) {
                RubyPrinter.this.visit(qualified.getNamespace(), p);
                RubyPrinter.this.visitSpace(qualified.getBeforeColon2(), RubySpace.Location.QUALIFIED_CLASS_NAMESPACE_SUFFIX, p);
                p.append("::");
            }
            visit(classDecl.getName(), p);
            visitLeftPadded("<", classDecl.getPadding().getExtends(), JLeftPadded.Location.EXTENDS, p);
            visit(classDecl.getBody(), p);
            p.append("end");
            afterSyntax(classDecl, p);
            return classDecl;
        }

        @Override
        public J visitContinue(J.Continue continueStatement, PrintOutputCapture<P> p) {
            beforeSyntax(continueStatement, Space.Location.CONTINUE_PREFIX, p);
            p.append("next");
            visit(continueStatement.getLabel(), p);
            afterSyntax(continueStatement, p);
            return continueStatement;
        }

        @Override
        public <T extends J> J visitControlParentheses(J.ControlParentheses<T> controlParens, PrintOutputCapture<P> p) {
            beforeSyntax(controlParens, Space.Location.CONTROL_PARENTHESES_PREFIX, p);
            visitRightPadded(controlParens.getPadding().getTree(), JRightPadded.Location.PARENTHESES, p);
            if (controlParens.getMarkers().findFirst(ExplicitThen.class).isPresent()) {
                p.append("then");
            } else if (controlParens.getMarkers().findFirst(ExplicitDo.class).isPresent()) {
                p.append("do");
            }
            afterSyntax(controlParens, p);
            return controlParens;
        }

        @Override
        public J visitElse(J.If.Else anElse, PrintOutputCapture<P> p) {
            beforeSyntax(anElse, Space.Location.ELSE_PREFIX, p);
            // An `unless` keeps its body in the then part, so an else part always stands for a
            // literal `else` regardless of which keyword opened the conditional.
            if (anElse.getBody() instanceof J.If) {
                p.append("els"); // the nested `J.If` will print the remaining `if`
            } else {
                p.append("else");
            }
            visitStatement(anElse.getPadding().getBody(), JRightPadded.Location.IF_ELSE, p);
            if (!(anElse.getBody() instanceof J.If)) {
                p.append("end");
            }
            afterSyntax(anElse, p);
            return anElse;
        }

        @Override
        public J visitForEachLoop(J.ForEachLoop forEachLoop, PrintOutputCapture<P> p) {
            beforeSyntax(forEachLoop, Space.Location.FOR_EACH_LOOP_PREFIX, p);
            p.append("for");
            J.ForEachLoop.Control ctrl = forEachLoop.getControl();
            visitSpace(ctrl.getPrefix(), Space.Location.FOR_EACH_CONTROL_PREFIX, p);
            visitRightPadded(ctrl.getPadding().getVariable(), JRightPadded.Location.FOREACH_VARIABLE, "in", p);
            visitRightPadded(ctrl.getPadding().getIterable(), JRightPadded.Location.FOREACH_ITERABLE, "", p);
            visitStatement(forEachLoop.getPadding().getBody(), JRightPadded.Location.FOR_BODY, p);
            p.append("end");
            afterSyntax(forEachLoop, p);
            return forEachLoop;
        }

        @Override
        public J visitIdentifier(J.Identifier ident, PrintOutputCapture<P> p) {
            visit(ident.getAnnotations(), p);
            beforeSyntax(ident, Space.Location.IDENTIFIER_PREFIX, p);
            if (ident.getMarkers().findFirst(KeywordRestArgument.class).isPresent()) {
                p.append("**");
            }
            if (!omitImplicitValue) {
                p.append(ident.getSimpleName());
            }
            afterSyntax(ident, p);
            return ident;
        }

        @Override
        public J visitIf(J.If iff, PrintOutputCapture<P> p) {
            beforeSyntax(iff, Space.Location.IF_PREFIX, p);

            String keyword = iff.getMarkers().findFirst(Unless.class).isPresent() ? "unless" : "if";
            Optional<IfModifier> ifModifier = iff.getMarkers().findFirst(IfModifier.class);
            if (ifModifier.isPresent()) {
                if (iff.getElsePart() != null) {
                    throw new UnsupportedOperationException("A modifier `if` cannot have an else part; " +
                                                            "remove the IfModifier marker to print the expanded form.");
                }
                visitStatement(iff.getPadding().getThenPart(), JRightPadded.Location.IF_THEN, p);
                p.append(keyword);
                visit(iff.getIfCondition(), p);
            } else {
                p.append(keyword);
                visit(iff.getIfCondition(), p);
                visitStatement(iff.getPadding().getThenPart(), JRightPadded.Location.IF_THEN, p);
                if (iff.getElsePart() == null) {
                    p.append("end");
                } else {
                    visit(iff.getElsePart(), p);
                }
            }

            afterSyntax(iff, p);
            return iff;
        }

        @Override
        public J visitLambda(J.Lambda lambda, PrintOutputCapture<P> p) {
            beforeSyntax(lambda, Space.Location.LAMBDA_PREFIX, p);
            p.append("->");
            if (!lambda.getParameters().getParameters().isEmpty()) {
                beforeSyntax(lambda.getParameters(), Space.Location.LAMBDA_PARAMETERS_PREFIX, p);
                if (lambda.getParameters().isParenthesized()) {
                    p.append("(");
                }
                List<JRightPadded<J>> params = lambda.getParameters().getPadding().getParams();
                for (int i = 0; i < params.size(); i++) {
                    JRightPadded<J> param = params.get(i);
                    visit(param.getElement(), p);
                    visitSpace(param.getAfter(), JRightPadded.Location.LAMBDA_PARAM.getAfterLocation(), p);
                    visitMarkers(param.getMarkers(), p);
                    if (i < params.size() - 1 && !param.getMarkers().findFirst(Semicolon.class).isPresent()) {
                        p.append(',');
                    }
                }
                if (lambda.getParameters().isParenthesized()) {
                    p.append(")");
                }
                afterSyntax(lambda.getParameters(), p);
            }
            J.Block body = (J.Block) lambda.getBody();
            boolean explicitDo = body.getMarkers().findFirst(ExplicitDo.class).isPresent();
            visitSpace(body.getPrefix(), Space.Location.BLOCK_PREFIX, p);
            p.append(explicitDo ? "do" : "{");
            visitRightPadded(body.getPadding().getStatements(), JRightPadded.Location.BLOCK_STATEMENT, "", p);
            visitSpace(body.getEnd(), Space.Location.BLOCK_END, p);
            p.append(explicitDo ? "end" : "}");
            afterSyntax(lambda, p);
            return lambda;
        }

        @Override
        public J visitMethodDeclaration(J.MethodDeclaration method, PrintOutputCapture<P> p) {
            beforeSyntax(method, Space.Location.METHOD_DECLARATION_PREFIX, p);
            p.append("def");
            visit(method.getAnnotations().getName().getAnnotations(), p);
            visit(method.getName(), p);
            boolean omitParentheses = method.getPadding().getParameters()
                    .getMarkers().findFirst(OmitParentheses.class).isPresent();
            visitContainer(omitParentheses ? "" : "(", method.getPadding().getParameters(),
                    JContainer.Location.METHOD_DECLARATION_PARAMETERS, ",",
                    omitParentheses ? "" : ")", p);
            visit(method.getBody(), p);
            if (!isEndlessBody(method.getBody())) {
                p.append("end");
            }
            afterSyntax(method, p);
            return method;
        }

        @Override
        public J visitMethodInvocation(J.MethodInvocation method, PrintOutputCapture<P> p) {
            beforeSyntax(method, Space.Location.METHOD_INVOCATION_PREFIX, p);
            boolean bracketed = method.getSelect() != null && "[]".equals(method.getSimpleName()) &&
                    method.getMarkers().findFirst(BracketCall.class).isPresent() &&
                    method.getMarkers().findFirst(SafeNavigation.class).isEmpty() &&
                    method.getMarkers().findFirst(Colon2.class).isEmpty();
            String suffix = bracketed ? "" : (method.getMarkers().findFirst(SafeNavigation.class).isPresent() ? "&" : "") +
                            (method.getMarkers().findFirst(Colon2.class).isPresent() ? "::" : ".");
            visitRightPadded(method.getPadding().getSelect(),
                    JRightPadded.Location.METHOD_SELECT, suffix, p);
            // `Foo.()` writes no message, but a recipe that renamed it has to write the new one
            if (!bracketed && (!method.getMarkers().findFirst(ImplicitCall.class).isPresent() ||
                !"call".equals(method.getSimpleName()))) {
                visit(method.getName(), p);
            }

            JContainer<Expression> args = method.getPadding().getArguments();
            AtomicReference<Rb.Block> blockArg = new AtomicReference<>();
            args = withoutBlock(args, blockArg);
            if (bracketed) {
                visitContainer("[", args, JContainer.Location.METHOD_INVOCATION_ARGUMENTS, ",", "]", p);
            } else if (omitImplicitValue || args.getMarkers().findFirst(OmitParentheses.class).isPresent()) {
                visitContainer("", args, JContainer.Location.METHOD_INVOCATION_ARGUMENTS, ",", "", p);
            } else {
                visitContainer("(", args, JContainer.Location.METHOD_INVOCATION_ARGUMENTS, ",", ")", p);
            }
            if (blockArg.get() != null) {
                visit(blockArg.get(), p);
            }

            afterSyntax(method, p);
            return method;
        }

        /**
         * A `do ... end` or <code>{ ... }</code> block rides in the argument container but prints
         * after the closing parenthesis, so it is taken back out before the arguments are printed.
         * A recipe that appends an argument leaves it in the middle, hence the whole-list scan.
         */
        private JContainer<Expression> withoutBlock(JContainer<Expression> args,
                                                    AtomicReference<Rb.Block> blockArg) {
            return JContainer.withElements(args, ListUtils.map(args.getElements(), arg -> {
                if (arg instanceof Rb.Block) {
                    blockArg.set((Rb.Block) arg);
                    return null;
                }
                return arg;
            }));
        }

        @Override
        public J visitSwitch(J.Switch aSwitch, PrintOutputCapture<P> p) {
            beforeSyntax(aSwitch, Space.Location.SWITCH_PREFIX, p);
            p.append("case");
            visit(aSwitch.getSelector(), p);
            visitRightPadded(aSwitch.getCases().getPadding().getStatements(),
                    JRightPadded.Location.BLOCK_STATEMENT, "", p);
            visitSpace(aSwitch.getCases().getEnd(), Space.Location.BLOCK_END, p);
            p.append("end");
            afterSyntax(aSwitch, p);
            return aSwitch;
        }

        @Override
        public J visitVariableDeclarations(J.VariableDeclarations multiVariable, PrintOutputCapture<P> p) {
            beforeSyntax(multiVariable, Space.Location.VARIABLE_DECLARATIONS_PREFIX, p);
            for (J.Modifier m : multiVariable.getModifiers()) {
                visitModifier(m, p);
            }
            visit(multiVariable.getTypeExpression(), p);
            if (multiVariable.getVarargs() != null) {
                visitSpace(multiVariable.getVarargs(), Space.Location.VARARGS, p);
                p.append("*");
                if (multiVariable.getMarkers().findFirst(KeywordRestArgument.class).isPresent()) {
                    p.append("*");
                }
            }
            visitRightPadded(multiVariable.getPadding().getVariables(), JRightPadded.Location.NAMED_VARIABLE, ",", p);
            afterSyntax(multiVariable, p);
            return multiVariable;
        }

        @Override
        public J visitVariable(J.VariableDeclarations.NamedVariable variable, PrintOutputCapture<P> p) {
            beforeSyntax(variable, Space.Location.VARIABLE_PREFIX, p);
            visit(variable.getName(), p);
            visitLeftPadded(
                    getCursor().firstEnclosingOrThrow(J.VariableDeclarations.class)
                            .getMarkers().findFirst(KeywordArgument.class).isPresent() ? ":" : "=",
                    variable.getPadding().getInitializer(), JLeftPadded.Location.VARIABLE_INITIALIZER,
                    p
            );
            afterSyntax(variable, p);
            return variable;
        }

        @Override
        public J visitNewClass(J.NewClass newClass, PrintOutputCapture<P> p) {
            beforeSyntax(newClass, Space.Location.NEW_CLASS_PREFIX, p);
            visit(newClass.getClazz(), p);
            visitSpace(requireNonNull(newClass.getPadding().getEnclosing()).getAfter(), Space.Location.NEW_CLASS_ENCLOSING_SUFFIX, p);
            p.append((newClass.getMarkers().findFirst(SafeNavigation.class).isPresent() ? "&" : "") +
                     (newClass.getMarkers().findFirst(Colon2.class).isPresent() ? "::" : "."));
            visitSpace(newClass.getNew(), Space.Location.NEW_PREFIX, p);
            p.append("new");
            JContainer<Expression> args = newClass.getPadding().getArguments();
            AtomicReference<Rb.Block> blockArg = new AtomicReference<>();
            args = withoutBlock(args, blockArg);
            if (args.getMarkers().findFirst(OmitParentheses.class).isPresent()) {
                visitContainer("", args, JContainer.Location.NEW_CLASS_ARGUMENTS, ",", "", p);
            } else {
                visitContainer("(", args, JContainer.Location.NEW_CLASS_ARGUMENTS, ",", ")", p);
            }
            if (blockArg.get() != null) {
                visit(blockArg.get(), p);
            }
            afterSyntax(newClass, p);
            return newClass;
        }

        @Override
        public J visitMultiCatch(J.MultiCatch multiCatch, PrintOutputCapture<P> p) {
            beforeSyntax(multiCatch, Space.Location.LANGUAGE_EXTENSION, p);
            RubyPrinter.this.visitRightPadded(multiCatch.getPadding().getAlternatives(),
                    RubyRightPadded.Location.RESCUE_TYPE_SUFFIX, ",", p);
            afterSyntax(multiCatch, p);
            return multiCatch;
        }

        @Override
        public J visitFieldAccess(J.FieldAccess fieldAccess, PrintOutputCapture<P> p) {
            beforeSyntax(fieldAccess, Space.Location.FIELD_ACCESS_PREFIX, p);
            visit(fieldAccess.getTarget(), p);
            visitLeftPadded(fieldAccess.getMarkers().findFirst(SafeNavigation.class).isPresent() ? "&." :
                    fieldAccess.getMarkers().findFirst(Colon2.class).isPresent() ? "::" : ".",
                    fieldAccess.getPadding().getName(), JLeftPadded.Location.FIELD_ACCESS_NAME, p);
            afterSyntax(fieldAccess, p);
            return fieldAccess;
        }

        @Override
        public J visitReturn(J.Return aReturn, PrintOutputCapture<P> p) {
            beforeSyntax(aReturn, Space.Location.RETURN_PREFIX, p);
            if (!aReturn.getMarkers().findFirst(ImplicitReturn.class).isPresent()) {
                p.append("return");
            }
            visit(aReturn.getExpression(), p);
            afterSyntax(aReturn, p);
            return aReturn;
        }

        @Override
        public J visitTry(J.Try tryable, PrintOutputCapture<P> p) {
            throw new UnsupportedOperationException("A try statement is not supported in Ruby without being " +
                                                    "wrapped in a Rescue object.");
        }

        @Override
        public J visitUnary(J.Unary unary, PrintOutputCapture<P> p) {
            beforeSyntax(unary, Space.Location.UNARY_PREFIX, p);
            switch (unary.getOperator()) {
                case PreIncrement:
                    p.append("++");
                    visit(unary.getExpression(), p);
                    break;
                case PreDecrement:
                    p.append("--");
                    visit(unary.getExpression(), p);
                    break;
                case PostIncrement:
                    visit(unary.getExpression(), p);
                    visitSpace(unary.getPadding().getOperator().getBefore(), Space.Location.UNARY_OPERATOR, p);
                    p.append("++");
                    break;
                case PostDecrement:
                    visit(unary.getExpression(), p);
                    visitSpace(unary.getPadding().getOperator().getBefore(), Space.Location.UNARY_OPERATOR, p);
                    p.append("--");
                    break;
                case Positive:
                    p.append('+');
                    visit(unary.getExpression(), p);
                    break;
                case Negative:
                    p.append('-');
                    visit(unary.getExpression(), p);
                    break;
                case Complement:
                    p.append('~');
                    visit(unary.getExpression(), p);
                    break;
                case Not:
                default:
                    if (unary.getMarkers().findFirst(EnglishOperator.class).isPresent()) {
                        p.append("not");
                    } else {
                        p.append('!');
                    }
                    visit(unary.getExpression(), p);
            }
            afterSyntax(unary, p);
            return unary;
        }

        @Override
        public J visitWhileLoop(J.WhileLoop whileLoop, PrintOutputCapture<P> p) {
            beforeSyntax(whileLoop, Space.Location.WHILE_PREFIX, p);

            boolean until = whileLoop.getMarkers().findFirst(Until.class).isPresent();
            if (whileLoop.getMarkers().findFirst(WhileModifier.class).isPresent()) {
                visitStatement(whileLoop.getPadding().getBody(), JRightPadded.Location.WHILE_BODY, p);
                p.append(until ? "until" : "while");
                visit(whileLoop.getCondition(), p);
            } else {
                p.append(until ? "until" : "while");
                visit(whileLoop.getCondition(), p);
                visitStatement(whileLoop.getPadding().getBody(), JRightPadded.Location.WHILE_BODY, p);
                p.append("end");
            }

            afterSyntax(whileLoop, p);
            return whileLoop;
        }
    }
}
