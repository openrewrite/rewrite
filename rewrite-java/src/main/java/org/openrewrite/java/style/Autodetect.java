/*
 * Copyright 2021 the original author or authors.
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
package org.openrewrite.java.style;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonValue;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.SourceFile;
import org.openrewrite.Tree;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.marker.TrailingComma;
import org.openrewrite.java.tree.*;
import org.openrewrite.style.GeneralFormatStyle;
import org.openrewrite.style.LineWrapSetting;
import org.openrewrite.style.NamedStyles;
import org.openrewrite.style.Style;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BinaryOperator;

import static com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility.ANY;
import static com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility.NONE;
import static java.util.Collections.emptySet;
import static java.util.Collections.newSetFromMap;
import static java.util.stream.Collectors.*;
import static org.openrewrite.internal.StringUtils.hasLineBreak;
import static org.openrewrite.style.LineWrapSetting.DoNotWrap;
import static org.openrewrite.style.LineWrapSetting.WrapAlways;

public class Autodetect extends NamedStyles {
    @JsonCreator
    public Autodetect(UUID id, Collection<Style> styles) {
        super(id,
                "org.openrewrite.java.Autodetect",
                "Auto-detected",
                "Automatically detect styles from a repository's existing code.",
                emptySet(), styles);
    }

    public static Detector detector() {
        return new Detector();
    }

    /**
     * Accumulates formatting statistics from sampled source files. Its state is serializable with Jackson and
     * can be {@link #merge(Detector) merged}, so files sampled in separate processes produce the same styles
     * as if one detector had sampled them all.
     */
    @JsonAutoDetect(fieldVisibility = NONE, getterVisibility = NONE, isGetterVisibility = NONE, setterVisibility = NONE)
    public static class Detector {

        @JsonProperty
        private IndentStatistics indentStatistics = new IndentStatistics();

        @JsonProperty
        private SpacesStatistics spacesStatistics = new SpacesStatistics();

        @JsonProperty
        private WrappingAndBracesStatistics wrappingAndBracesStatistics = new WrappingAndBracesStatistics();

        @JsonProperty
        private GeneralFormatStatistics generalFormatStatistics = new GeneralFormatStatistics();

        @JsonProperty
        private ImportLayoutSamples importLayoutSamples = new ImportLayoutSamples();

        private final FindImportLayout findImportLayout = new FindImportLayout();
        private final FindIndentJavaVisitor findIndent = new FindIndentJavaVisitor();
        private final FindSpacesStyle findSpaces = new FindSpacesStyle();
        private final FindWrappingAndBracesStyle findWrappingAndBraces = new FindWrappingAndBracesStyle();
        private final FindLineFormatJavaVisitor findLineFormat = new FindLineFormatJavaVisitor();

        /**
         * Add another detector's statistics to this one. The result does not depend on the order detectors are merged in.
         *
         * @return this detector
         */
        public Detector merge(Detector other) {
            indentStatistics.merge(other.indentStatistics);
            spacesStatistics.merge(other.spacesStatistics);
            wrappingAndBracesStatistics.merge(other.wrappingAndBracesStatistics);
            generalFormatStatistics.merge(other.generalFormatStatistics);
            importLayoutSamples.merge(other.importLayoutSamples);
            return this;
        }

        public void sample(SourceFile cu) {
            // only sample Java sources; extending languages need their own `Autodetect.Detector`
            // and can call `sampleJava()` from their `sample()` method if that helps
            if (cu instanceof J.CompilationUnit) {
                sampleJava((JavaSourceFile) cu);
            }
        }

        public void sampleJava(JavaSourceFile cu) {
            findImportLayout.visitNonNull(cu, importLayoutSamples);
            findIndent.visitNonNull(cu, indentStatistics);
            findSpaces.visitNonNull(cu, spacesStatistics);
            findWrappingAndBraces.visitNonNull(cu, wrappingAndBracesStatistics);
            findLineFormat.visitNonNull(cu, generalFormatStatistics);
        }

        public Autodetect build() {
            return new Autodetect(Tree.randomId(), Arrays.asList(
                    indentStatistics.getTabsAndIndentsStyle(),
                    importLayoutSamples.aggregate().getImportLayoutStyle(),
                    spacesStatistics.getSpacesStyle(),
                    wrappingAndBracesStatistics.getWrappingAndBracesStyle(),
                    generalFormatStatistics.getFormatStyle()));
        }

        public TabsAndIndentsStyle getTabsAndIndentsStyle() {
            return indentStatistics.getTabsAndIndentsStyle();
        }

        public ImportLayoutStyle getImportLayoutStyle() {
            return importLayoutSamples.aggregate().getImportLayoutStyle();
        }

        public SpacesStyle getSpacesStyle() {
            return spacesStatistics.getSpacesStyle();
        }

        public WrappingAndBracesStyle getWrappingAndBracesStyle() {
            return wrappingAndBracesStatistics.getWrappingAndBracesStyle();
        }

        public GeneralFormatStyle getFormatStyle() {
            return generalFormatStatistics.getFormatStyle();
        }
    }

    @JsonAutoDetect(fieldVisibility = ANY, getterVisibility = NONE, isGetterVisibility = NONE, setterVisibility = NONE)
    private static class GeneralFormatStatistics {
        private int linesWithCRLFNewLines = 0;
        private int linesWithLFNewLines = 0;

        void merge(GeneralFormatStatistics other) {
            linesWithCRLFNewLines += other.linesWithCRLFNewLines;
            linesWithLFNewLines += other.linesWithLFNewLines;
        }

        public boolean isIndentedWithLFNewLines() {
            return linesWithLFNewLines >= linesWithCRLFNewLines;
        }

        public GeneralFormatStyle getFormatStyle() {
            boolean useCRLF = !isIndentedWithLFNewLines();

            return new GeneralFormatStyle(useCRLF);
        }
    }

    private static class IndentStatistic {
        @Value
        private static class DepthCoordinate {
            int indentDepth;
            int continuationDepth;
        }

        // depth -> count of whitespace char (4 spaces, 2 tabs, etc) -> count of occurrences
        Map<DepthCoordinate, Map<Integer, Long>> depthToSpaceIndentFrequencies = new ConcurrentHashMap<>();

        void merge(IndentStatistic other) {
            other.depthToSpaceIndentFrequencies.forEach((depth, frequencies) -> {
                Map<Integer, Long> merged = depthToSpaceIndentFrequencies.computeIfAbsent(depth, d -> new ConcurrentHashMap<>());
                frequencies.forEach((charCount, count) -> merged.merge(charCount, count, Long::sum));
            });
        }

        /**
         * Serialized as rows of {@code [indentDepth, continuationDepth, charCount, occurrences]}, since JSON object
         * keys can't be {@link DepthCoordinate}s.
         */
        @JsonValue
        List<long[]> toRows() {
            List<long[]> rows = new ArrayList<>();
            depthToSpaceIndentFrequencies.forEach((depth, frequencies) -> frequencies.forEach((charCount, count) ->
                    rows.add(new long[]{depth.getIndentDepth(), depth.getContinuationDepth(), charCount, count})));
            rows.sort(Comparator.<long[]>comparingLong(r -> r[0]).thenComparingLong(r -> r[1]).thenComparingLong(r -> r[2]));
            return rows;
        }

        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        static IndentStatistic fromRows(List<long[]> rows) {
            IndentStatistic statistic = new IndentStatistic();
            for (long[] row : rows) {
                statistic.depthToSpaceIndentFrequencies
                        .computeIfAbsent(new DepthCoordinate((int) row[0], (int) row[1]), d -> new ConcurrentHashMap<>())
                        .merge((int) row[2], row[3], Long::sum);
            }
            return statistic;
        }

        public void record(int indentDepth, int continuationDepth, int charCount) {
            record(new DepthCoordinate(indentDepth, continuationDepth), charCount);
        }

        public void record(DepthCoordinate depth, int charCount) {
            if (charCount <= 0) {
                return;
            }
            depthToSpaceIndentFrequencies.compute(depth, (n, map) -> {
                if (map == null) {
                    map = new ConcurrentHashMap<>();
                }
                map.compute(charCount, (m, count) -> {
                    if (count == null) {
                        count = 0L;
                    }
                    return count + 1;
                });
                return map;
            });
        }


        /**
         * Use the provided common indentation to interpret this IndentStatistic's contents as continuation indents.
         * Continuation indents are assumed to be offset by some constant number of characters from what their depth
         * would normally indicate.
         */
        public int continuationIndent(int commonIndent) {
            Map<Integer, Long> map = depthToSpaceIndentFrequencies.entrySet().stream()
                    .flatMap(it -> {
                        int depth = it.getKey().getIndentDepth();
                        int continuationDepth = it.getKey().getContinuationDepth();
                        return it.getValue().entrySet()
                                .stream()
                                .map(charsToOccurrence -> new AbstractMap.SimpleEntry<>(
                                        (charsToOccurrence.getKey() - (depth * commonIndent)) / continuationDepth,
                                        charsToOccurrence.getValue()));
                    })
                    .collect(toMap(AbstractMap.SimpleEntry::getKey, AbstractMap.SimpleEntry::getValue, Long::sum));

            return map.entrySet().stream().max(MOST_FREQUENT_THEN_SMALLEST)
                    .map(Map.Entry::getKey)
                    .orElse(commonIndent * 2);
        }
    }

    @JsonAutoDetect(fieldVisibility = ANY, getterVisibility = NONE, isGetterVisibility = NONE, setterVisibility = NONE)
    private static class IndentStatistics {
        private IndentStatistic spaceIndentFrequencies = new IndentStatistic();
        private IndentStatistic spaceContinuationIndentFrequencies = new IndentStatistic();
        private IndentStatistic tabIndentFrequencies = new IndentStatistic();
        private IndentStatistic tabContinuationIndentFrequencies = new IndentStatistic();
        private IndentStatistic deltaSpaceIndentFrequencies = new IndentStatistic();
        private long accumulateDepthCount = 0;

        // Position of the visitor within the file currently being sampled
        @Getter
        @JsonIgnore
        private int depth = 0;
        @Getter
        @JsonIgnore
        private int continuationDepth = 1;

        void merge(IndentStatistics other) {
            spaceIndentFrequencies.merge(other.spaceIndentFrequencies);
            spaceContinuationIndentFrequencies.merge(other.spaceContinuationIndentFrequencies);
            tabIndentFrequencies.merge(other.tabIndentFrequencies);
            tabContinuationIndentFrequencies.merge(other.tabContinuationIndentFrequencies);
            deltaSpaceIndentFrequencies.merge(other.deltaSpaceIndentFrequencies);
            accumulateDepthCount += other.accumulateDepthCount;
        }

        public void incrementDepth() {
            depth++;
        }

        public void decrementDepth() {
            depth--;
        }

        // Leave these unused methods in case we want to extend autodetection to method invocation argument lists
        @SuppressWarnings("unused")
        public void incrementContinuationDepth() {
            continuationDepth++;
        }

        @SuppressWarnings("unused")
        public void decrementContinuationDepth() {
            continuationDepth--;
        }

        public TabsAndIndentsStyle getTabsAndIndentsStyle() {
            /*
             * For each line, if the code follows an indentation style exactly,
             * Assume :
             *      nw = space count in prefix
             *      nt = tabs count in prefix
             *      d = block depth
             *      X = tabSize, which means space count per tab, unknown to be solved here.
             * So theoretically the formula is:
             *      d = nt + (nw / X)                                                                       (1)
             *      X = nw / (d - nt)                                                                       (2)
             * Because this is a linear equation, it also applies to the sum of multiple values, that is:
             *          d1 + d2 + .. + dn = (nt1 + nt2 + .. + ntn) + (nw1 +nw2 + ... + nwn) / X             (3)
             * So let's define:
             *      D = d1 + d2 + .. + dn, which is the total count of depth.
             *      NT = nt1 + nt2 + .. + ntn, which is the total count of tabs.
             *      NW = nw1 +nw2 + ... + nwn, which is the total count of spaces.
             * So
             *      D = NT + (NW / X)                                                                       (4)
             *      X = NW / (D - NT)                                                                       (5)
             * the more data (more lines of code), the more accuracy.
             *
             * (1) How to determine the `useTabs` boolean value?
             * From formula #4, D is composed of two parts, the Tabs part (NT) and the spaces part (NW / X).
             * so `useTabs` should be determined by which part is bigger (> 50%).
             * define:
             *      PT = (NT / D), which means the percentage of tabs.
             * So
             *      useTabs = PT > 0.5
             */
            if (this.accumulateDepthCount == 0) {
                return IntelliJ.tabsAndIndents();
            }

            long d = this.accumulateDepthCount;                     // D in above comments
            long nt = getTotalCharCount(tabIndentFrequencies);      // NT in above comments
            double pt = nt / (double) d;                            // PT in above comments
            boolean useTabs = pt >= 0.5;

            // Calculate tabSize based on the frequency, pick up the biggest frequency group.
            // Using frequency are less susceptible to outliers than means.
            // Space-indented lines in a tab-indented repository (often generated or vendored files)
            // say nothing about how wide its tabs are.
            int moreFrequentTabSize = useTabs ? 0 : getBiggestGroupOfTabSize(deltaSpaceIndentFrequencies);
            int tabSize = moreFrequentTabSize == 0 ? IntelliJ.tabsAndIndents().getTabSize() : moreFrequentTabSize;

            IndentStatistic continuationFrequencies = useTabs ? tabContinuationIndentFrequencies : spaceContinuationIndentFrequencies;
            int continuationIndent = continuationFrequencies.continuationIndent(useTabs ? 1 : tabSize) * (useTabs ? tabSize : 1);

            return new TabsAndIndentsStyle(
                    useTabs,
                    tabSize,
                    tabSize,
                    continuationIndent,
                    false
            );
        }
    }

    // Ties go to the smaller key, so the result doesn't depend on map iteration order
    private static final Comparator<Map.Entry<Integer, Long>> MOST_FREQUENT_THEN_SMALLEST =
            Map.Entry.<Integer, Long>comparingByValue()
                    .thenComparing(Map.Entry.<Integer, Long>comparingByKey().reversed());

    private static long getTotalCharCount(IndentStatistic indentStatistic) {
        return indentStatistic.depthToSpaceIndentFrequencies.entrySet()
                .stream()
                .flatMap(entry -> entry.getValue().entrySet().stream())
                .mapToLong(entry -> entry.getKey() * entry.getValue())
                .sum();
    }

    private static int getBiggestGroupOfTabSize(IndentStatistic deltaSpaces) {
        Map<Integer, Long> tabSizeToFrequencyMap = deltaSpaces.depthToSpaceIndentFrequencies.entrySet().stream()
                // A prefix with more tabs than its block depth has a negative delta, from which no tab size can be inferred
                .filter(entry -> entry.getKey().indentDepth > 0)
                .flatMap(entry -> entry.getValue().entrySet().stream()
                        .map(spaceCountToFrequency -> new AbstractMap.SimpleEntry<>(
                                (int) Math.round(spaceCountToFrequency.getKey() / (double) entry.getKey().indentDepth),
                                spaceCountToFrequency.getValue())))
                .collect(groupingBy(Map.Entry::getKey, summingLong(Map.Entry::getValue)));

        return tabSizeToFrequencyMap.entrySet().stream()
                .max(MOST_FREQUENT_THEN_SMALLEST)
                .map(Map.Entry::getKey)
                .orElse(0);
    }

    private static class FindLineFormatJavaVisitor extends JavaIsoVisitor<GeneralFormatStatistics> {

        @Override
        public @Nullable J visit(@Nullable Tree tree, GeneralFormatStatistics generalFormatStatistics) {
            try {
                super.visit(tree, generalFormatStatistics);
            } catch (Exception e) {
                // Suppress errors. A malformed element should not fail parsing overall.
            }
            return (J) tree;
        }

        @Override
        public Space visitSpace(Space space, Space.Location loc, GeneralFormatStatistics stats) {
            String prefix = space.getWhitespace();

            for (int i = 0; i < prefix.length(); i++) {
                char c = prefix.charAt(i);
                if (c == '\n') {
                    if (i == 0 || prefix.charAt(i - 1) != '\r') {
                        stats.linesWithLFNewLines++;
                    } else {
                        stats.linesWithCRLFNewLines++;
                    }
                }
            }
            return space;
        }
    }

    private static class FindIndentJavaVisitor extends JavaIsoVisitor<IndentStatistics> {

        @Override
        public @Nullable J visit(@Nullable Tree tree, IndentStatistics indentStatistics) {
            try {
                super.visit(tree, indentStatistics);
            } catch (Exception e) {
                // Suppress errors. A malformed element should not fail parsing overall.
            }
            return (J) tree;
        }

        @Override
        public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration cd, IndentStatistics stats) {
            // Only visit things we're interested in getting indentation from
            visitStatement(cd, stats);
            visit(cd.getBody(), stats);
            return cd;
        }

        @Override
        public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, IndentStatistics stats) {
            if (method.getParameters().size() > 1) {
                List<Statement> parameters = method.getParameters();
                for (int i = 1; i < parameters.size(); i++) {
                    if (parameters.get(i).getPrefix().getLastWhitespace().contains("\n")) {
                        countIndents(parameters.get(i).getPrefix().getWhitespace(), true, stats);
                    }
                }
            }
            // Visit only those parts of the declaration we're interested in getting indentation info from
            visitStatement(method, stats);
            method.getLeadingAnnotations().forEach(a -> visit(a, stats));
            visitContainer(method.getPadding().getParameters(), JContainer.Location.METHOD_DECLARATION_PARAMETERS, stats);
            visit(method.getBody(), stats);
            return method;
        }

        @Override
        public J.Block visitBlock(J.Block block, IndentStatistics stats) {
            stats.incrementDepth();
            for (Statement s : block.getStatements()) {
                if (s instanceof Expression) {
                    // Some statement types, like method invocations, are also expressions
                    // If an expression appears in a context where statements are expected, its indent is not a continuation
                    Set<Expression> statementExpressions = getCursor()
                            .getMessage("STATEMENT_EXPRESSION", newSetFromMap(
                                    new IdentityHashMap<>(block.getStatements().size())));
                    statementExpressions.add((Expression) s);
                    getCursor().putMessage("STATEMENT_EXPRESSION", statementExpressions);
                }
                visit(s, stats);
            }
            stats.decrementDepth();
            return block;
        }

        @Override
        public J.AnnotatedType visitAnnotatedType(J.AnnotatedType annotatedType, IndentStatistics indentStatistics) {
            return annotatedType;
        }

        @Override
        public J.VariableDeclarations visitVariableDeclarations(J.VariableDeclarations vd, IndentStatistics stats) {
            visitStatement(vd, stats);
            vd.getPadding().getVariables().forEach(t -> visitRightPadded(t, JRightPadded.Location.NAMED_VARIABLE, stats));
            return vd;
        }

        @Override
        public J.NewArray visitNewArray(J.NewArray na, IndentStatistics stats) {
            visitExpression(na, stats);
            return na;
        }

        @Override
        public Statement visitStatement(Statement statement, IndentStatistics stats) {
            boolean isInParentheses = getCursor().dropParentUntil(
                    p -> p instanceof J.Block ||
                         p instanceof JContainer ||
                         p instanceof SourceFile).getValue() instanceof JContainer;
            if (isInParentheses) {
                // ignore statements in parentheses.
                return statement;
            }

            countIndents(statement.getPrefix().getWhitespace(), false, stats);
            return statement;
        }

        @Override
        public Expression visitExpression(Expression expression, IndentStatistics stats) {
            super.visitExpression(expression, stats);
            Set<Expression> statementExpressions = getCursor().getNearestMessage("STATEMENT_EXPRESSION", emptySet());
            if (statementExpressions.contains(expression)) {
                return expression;
            }
            // (newline-separated) annotations on some common target are not continuations
            boolean isContinuation = !(expression instanceof J.Annotation && !(
                    // ...but annotations which are *arguments* to other annotations can be continuations
                    getCursor().getParentTreeCursor().getValue() instanceof J.Annotation ||
                    getCursor().getParentTreeCursor().getValue() instanceof J.NewArray
            ));
            countIndents(expression.getPrefix().getWhitespace(), isContinuation, stats);

            return expression;
        }

        @SuppressWarnings("CommentedOutCode")
        @Override
        public J.MethodInvocation visitMethodInvocation(J.MethodInvocation m, IndentStatistics stats) {
            for (Expression argument : m.getArguments()) {
                if (argument instanceof J.Lambda) {
                    visit((((J.Lambda) argument).getBody()), stats);
                }
            }

            Set<Expression> statementExpressions = getCursor().getNearestMessage("STATEMENT_EXPRESSION", emptySet());
            if (statementExpressions.contains(m)) {
                visitStatement(m, stats);
            } else {
                visitExpression(m, stats);
            }
            if (m.getPadding().getSelect() != null) {
                countIndents(m.getPadding().getSelect().getAfter().getWhitespace(), true, stats);
                visit(m.getSelect(), stats);
            }
            visitContainer(m.getPadding().getTypeParameters(), JContainer.Location.TYPE_PARAMETERS, stats);

            /*
             * The treatment of continuations in method argument lists is particularly head-hurting.
             * Some IDEs will do things like indent arguments differently if the current invocation is another invocation's select
             * For now avoid this source of confusion and inconsistency.
             */
//            stats.incrementContinuationDepth();
//            visitContainer(m.getPadding().getArguments(), JContainer.Location.METHOD_INVOCATION_ARGUMENTS, stats);
//            stats.decrementContinuationDepth();
            return m;
        }

        @Override
        public J.Literal visitLiteral(J.Literal literal, IndentStatistics stats) {
            if (literal.getValueSource() != null && literal.getValueSource().startsWith("\"\"\"") && literal.getValueSource().endsWith("\"\"\"")) {
                boolean onContinuationLine = literal.getPrefix().getWhitespace().contains("\n");
                if (onContinuationLine) {
                    countIndents(literal.getPrefix().getWhitespace(), true, stats);
                    stats.incrementContinuationDepth();
                }
                // Count indentation of text block content lines as continuation indents
                String[] lines = literal.getValueSource().split("\n", -1);
                for (int i = 1; i < lines.length; i++) {
                    String line = lines[i];
                    int nonWs = StringUtils.indexOfNonWhitespace(line);
                    if (!StringUtils.isBlank(line) && nonWs != -1) {
                        countIndents("\n" + line.substring(0, nonWs), true, stats);
                    }
                }
                if (onContinuationLine) {
                    stats.decrementContinuationDepth();
                }
                return literal;
            }
            return super.visitLiteral(literal, stats);
        }

        @Override
        public <T> JRightPadded<T> visitRightPadded(@Nullable JRightPadded<T> right, JRightPadded.Location loc, IndentStatistics indentStatistics) {
            return super.visitRightPadded(right, loc, indentStatistics);
        }

        private void countIndents(String space, boolean isContinuation, IndentStatistics stats) {
            int ni = space.lastIndexOf('\n');
            int depth = stats.getDepth();
            if (ni >= 0 && depth > 0) {
                int spaceIndent = 0;
                int tabIndent = 0;
                boolean mixed = false;
                for (int i = ni; i < space.length(); i++) {
                    char c = space.charAt(i);
                    if (c == ' ') {
                        if (tabIndent > 0) {
                            mixed = true;
                        }
                        spaceIndent++;
                    } else if (c == '\t') {
                        if (spaceIndent > 0) {
                            mixed = true;
                        }
                        tabIndent++;
                    }
                }
                if (spaceIndent > 0 || tabIndent > 0) {
                    if (!isContinuation) {
                        stats.spaceIndentFrequencies.record(depth, 0, spaceIndent);
                        stats.tabIndentFrequencies.record(depth, 0, tabIndent);
                        stats.deltaSpaceIndentFrequencies.record(depth - tabIndent, 0, spaceIndent);
                        stats.accumulateDepthCount += depth;
                    } else if (!mixed) {
                        stats.spaceContinuationIndentFrequencies.record(depth, stats.getContinuationDepth(), spaceIndent);
                        stats.tabContinuationIndentFrequencies.record(depth, stats.getContinuationDepth(), tabIndent);
                    }
                }
            }
        }
    }

    private static class ImportLayoutStatistics {
        Set<Candidate> candidates = new HashSet<>();
        Map<List<Integer>, Integer> filesByImportSequence = new HashMap<>();
        List<String> blockPatterns = new ArrayList<>();
        Map<String, Integer> blockPatternIds = new HashMap<>();
        Map<String, String> pkgToBlockPattern = new LinkedHashMap<>();
        int staticAtTopCount = 0;
        int staticAtBotCount = 0;
        int javaBeforeJavaxCount = 0;
        int javaxBeforeJavaCount = 0;
        int minimumFoldedImports = Integer.MAX_VALUE;
        int minimumFoldedStaticImports = Integer.MAX_VALUE;

        /// Records a file's imports by block pattern, merging neighbours that no layout could tell apart.
        void addImportSequence(int[] imports, String[] packageKeys) {
            if (imports.length == 0) {
                return;
            }
            List<Integer> sequence = new ArrayList<>(imports.length);
            int previous = -1;
            for (int anImport : imports) {
                int patternId = blockPatternId(pkgToBlockPattern.getOrDefault(packageKeys[ImportLayoutSamples.packageIndex(anImport)], ""));
                boolean blankLineBefore = ImportLayoutSamples.isBlankLineBefore(anImport);
                int element = ImportLayoutSamples.encode(patternId, ImportLayoutSamples.isStatic(anImport), blankLineBefore);
                if (previous < 0 || blankLineBefore || element >>> 1 != previous >>> 1) {
                    sequence.add(element);
                    previous = element;
                }
            }
            filesByImportSequence.merge(sequence, 1, Integer::sum);
        }

        private int blockPatternId(String pattern) {
            return blockPatternIds.computeIfAbsent(pattern, p -> {
                blockPatterns.add(p);
                return blockPatterns.size() - 1;
            });
        }

        public boolean isStaticImportsAtBot() {
            return staticAtBotCount >= staticAtTopCount;
        }

        public boolean isJavaxBeforeJava() {
            return javaxBeforeJavaCount >= javaBeforeJavaxCount;
        }

        enum BlockType {
            Import,
            ImportStatic
        }

        public ImportLayoutStyle getImportLayoutStyle() {
            if (candidates.isEmpty()) {
                return IntelliJ.importLayout();
            }
            boolean staticAtBot = isStaticImportsAtBot();
            boolean javaxBeforeJava = isJavaxBeforeJava();
            // candidates that build the same layout score the same, so each layout is scored once, for its best candidate
            Map<String, Candidate> candidateByLayout = new HashMap<>();
            Map<String, ImportLayoutStyle> layouts = new HashMap<>();
            for (Candidate candidate : candidates) {
                for (Candidate resolved : Arrays.asList(
                        candidate.resolve(staticAtBot, javaxBeforeJava),
                        new Candidate(candidate.blocks, staticAtBot, javaxBeforeJava))) {
                    ImportLayoutStyle layout = layoutFrom(resolved.blocks,
                            Boolean.TRUE.equals(resolved.staticAtBot), Boolean.TRUE.equals(resolved.javaxBeforeJava));
                    String key = layout.getLayout().toString();
                    layouts.putIfAbsent(key, layout);
                    candidateByLayout.merge(key, resolved, BinaryOperator.maxBy(CANDIDATE_ORDER));
                }
            }

            int[][] sequences = new int[filesByImportSequence.size()][];
            int[] fileCounts = new int[sequences.length];
            int i = 0;
            for (Map.Entry<List<Integer>, Integer> file : filesByImportSequence.entrySet()) {
                sequences[i] = file.getKey().stream().mapToInt(Integer::intValue).toArray();
                fileCounts[i++] = file.getValue();
            }

            String best = null;
            int bestFollowing = -1;
            for (Map.Entry<String, ImportLayoutStyle> layout : layouts.entrySet()) {
                int following = filesFollowing(layout.getValue(), sequences, fileCounts);
                if (best == null || following > bestFollowing || following == bestFollowing &&
                        CANDIDATE_ORDER.compare(candidateByLayout.get(layout.getKey()), candidateByLayout.get(best)) > 0) {
                    best = layout.getKey();
                    bestFollowing = following;
                }
            }
            return layouts.get(best);
        }

        private int filesFollowing(ImportLayoutStyle style, int[][] sequences, int[] fileCounts) {
            List<ImportLayoutStyle.Block> layout = style.getLayout();
            int[] section = new int[layout.size()];
            for (int i = 0, blankLines = 0; i < layout.size(); i++) {
                if (layout.get(i) instanceof ImportLayoutStyle.Block.BlankLines) {
                    blankLines++;
                }
                section[i] = blankLines;
            }
            int[] blockIndices = new int[blockPatterns.size() * 2];
            Arrays.fill(blockIndices, Integer.MIN_VALUE);

            int following = 0;
            for (int i = 0; i < sequences.length; i++) {
                if (follows(sequences[i], layout, section, blockIndices)) {
                    following += fileCounts[i];
                }
            }
            return following;
        }

        /// Whether a file's imports already sit in the layout's block order, with a blank line exactly where the
        /// layout separates two blocks. Within a block, patterns must come in sorted order, since a layout that
        /// merges two patterns into one block sorts them together. Sorting within a pattern is the same under every
        /// layout, so it is ignored.
        private boolean follows(int[] sequence, List<ImportLayoutStyle.Block> layout, int[] section, int[] blockIndices) {
            int previousBlock = -1;
            int previousPattern = -1;
            for (int anImport : sequence) {
                int pattern = ImportLayoutSamples.packageIndex(anImport);
                boolean statik = ImportLayoutSamples.isStatic(anImport);
                int key = pattern << 1 | (statik ? 1 : 0);
                if (blockIndices[key] == Integer.MIN_VALUE) {
                    blockIndices[key] = blockIndex(layout, blockPatterns.get(pattern), statik);
                }
                int block = blockIndices[key];
                if (block < 0 || block < previousBlock || block == previousBlock && pattern < previousPattern ||
                    previousBlock >= 0 && ImportLayoutSamples.isBlankLineBefore(anImport) != (section[block] != section[previousBlock])) {
                    return false;
                }
                previousBlock = block;
                previousPattern = pattern;
            }
            return true;
        }

        /// Imports that share a block pattern land in the same layout block, since every layout is built from
        /// those patterns. So a pattern stands in for its packages, as a type name in its package prefix.
        private static int blockIndex(List<ImportLayoutStyle.Block> layout, String blockPattern, boolean statik) {
            String typeName = (blockPattern.endsWith("*") ? blockPattern.substring(0, blockPattern.length() - 1) : blockPattern) + "T";
            for (int i = 0; i < layout.size(); i++) {
                ImportLayoutStyle.Block block = layout.get(i);
                if (block instanceof ImportLayoutStyle.Block.ImportPackage &&
                    ((ImportLayoutStyle.Block.ImportPackage) block).accepts(statik, typeName)) {
                    return i;
                }
            }
            return -1;
        }

        @SuppressWarnings("DuplicatedCode")
        private ImportLayoutStyle layoutFrom(List<Block> blocks, boolean staticAtBot, boolean javaxBeforeJava) {
            ImportLayoutStyle.Builder builder = ImportLayoutStyle.builder();
            boolean insertAllOthers = false;
            boolean insertStaticAllOthers = false;
            boolean containsJava = false;
            boolean containsJavax = false;

            int insertAllOtherAtIndex = 0;
            int insertStaticAllOtherAtIndex = 0;
            int nonStaticMaxCount = Integer.MIN_VALUE;
            int staticMaxCount = Integer.MIN_VALUE;
            int nonStaticCountPos = 0;
            int staticCountPos = 0;
            int nonStaticPos = 0;
            int staticPos = 0;

            List<Block> nonStaticBlocks = new ArrayList<>(); // Isolate static imports to add at top or bottom of layout.
            List<Block> staticBlocks = new ArrayList<>(); // Isolate static imports to add at top or bottom of layout.
            List<Integer> countOfBlocksInNonStaticGroups = new ArrayList<>();
            List<Boolean> nonStaticGroupStarts = new ArrayList<>();
            List<Integer> countOfBlocksInStaticGroups = new ArrayList<>();

            for (Block block : blocks) {
                if (BlockType.ImportStatic == block.type) {
                    staticBlocks.add(block);
                    countOfBlocksInStaticGroups.add(0);
                    countOfBlocksInStaticGroups.set(staticCountPos, countOfBlocksInStaticGroups.get(staticCountPos) + 1);
                    if (staticMaxCount < countOfBlocksInStaticGroups.get(staticCountPos)) {
                        staticMaxCount = countOfBlocksInStaticGroups.get(staticCountPos);
                        insertStaticAllOtherAtIndex = staticCountPos;
                        insertStaticAllOthers = true;
                    }

                    if (block.addBlankLine) {
                        staticCountPos = staticPos + 1;
                    }
                    staticPos++;
                } else {
                    if (!containsJava && "java.*".equals(block.pattern)) {
                        containsJava = true;
                    }

                    if (!containsJavax && "javax.*".equals(block.pattern)) {
                        containsJavax = true;
                    }

                    nonStaticBlocks.add(block);
                    countOfBlocksInNonStaticGroups.add(0);
                    nonStaticGroupStarts.add(nonStaticPos == nonStaticCountPos);
                    // java.* and javax.* keep blocks of their own, so they don't make a group the one for all other imports
                    if (!"java.*".equals(block.pattern) && !"javax.*".equals(block.pattern)) {
                        countOfBlocksInNonStaticGroups.set(nonStaticCountPos, countOfBlocksInNonStaticGroups.get(nonStaticCountPos) + 1);
                        if (nonStaticMaxCount < countOfBlocksInNonStaticGroups.get(nonStaticCountPos)) {
                            nonStaticMaxCount = countOfBlocksInNonStaticGroups.get(nonStaticCountPos);
                            insertAllOtherAtIndex = nonStaticCountPos;
                            insertAllOthers = true;
                        }
                    }

                    if (block.addBlankLine) {
                        nonStaticCountPos = nonStaticPos + 1;
                    }
                    nonStaticPos++;
                }
            }

            // Add static imports at the top if it's the standard.
            boolean addNewLine = false;
            if (!staticAtBot) {
                // There are no static imports, add an all other import block.
                if (!insertStaticAllOthers) {
                    builder = builder.importStaticAllOthers();
                }

                for (int i = 0; i < staticBlocks.size(); i++) {
                    // Insert the static all others block.
                    if (insertStaticAllOthers) {
                        if (i == insertStaticAllOtherAtIndex) {
                            if (addNewLine) {
                                builder = builder.blankLine();
                            }
                            builder = builder.importStaticAllOthers();
                            addNewLine = true;
                            continue;
                        } else if (i > insertStaticAllOtherAtIndex) {
                            if (countOfBlocksInStaticGroups.get(i) == 0) {
                                continue;
                            } else {
                                insertStaticAllOthers = false;
                            }
                        }
                    }

                    if (addNewLine) {
                        builder = builder.blankLine();
                        addNewLine = false;
                    }

                    Block block = staticBlocks.get(i);
                    builder.staticImportPackage(block.pattern);
                    if (block.addBlankLine && i != staticBlocks.size() - 1) {
                        addNewLine = true;
                    }
                }
            }
            addNewLine = !staticAtBot;

            // There are no non-static imports, add a block of all other import.
            if (!insertAllOthers) {
                if (addNewLine) {
                    builder = builder.blankLine();
                }

                builder = builder.importAllOthers();
                // Add java/javax if they're missing from the block that is being used as a template.
                if (!containsJava && !containsJavax) {
                    builder = builder.blankLine();
                    if (javaxBeforeJava) {
                        builder = builder.importPackage("javax.*");
                        builder = builder.importPackage("java.*");
                    } else {
                        builder = builder.importPackage("java.*");
                        builder = builder.importPackage("javax.*");
                    }
                }
                addNewLine = true;
            }

            boolean addJavaOrJavax = true; // Used to normalize the pos of java and javax imports.
            for (int i = 0; i < nonStaticBlocks.size(); i++) {
                if (insertAllOthers) {
                    // Insert the all others block.
                    if (i == insertAllOtherAtIndex) {
                        if (addNewLine) {
                            builder = builder.blankLine();
                            addNewLine = false;
                        }
                        builder = builder.importAllOthers();
                        // Add java/javax if they're missing from the block that is being used as a template.
                        if (!containsJava && !containsJavax) {
                            builder = builder.blankLine();
                            if (javaxBeforeJava) {
                                builder = builder.importPackage("javax.*");
                                builder = builder.importPackage("java.*");
                            } else {
                                builder = builder.importPackage("java.*");
                                builder = builder.importPackage("javax.*");
                            }
                        }
                        continue;
                    } else if (i > insertAllOtherAtIndex) {
                        if (!nonStaticGroupStarts.get(i)) {
                            continue;
                        } else {
                            insertAllOthers = false;
                            addNewLine = true;
                        }
                    }
                }

                Block block = nonStaticBlocks.get(i);
                if (addJavaOrJavax && "java.*".equals(block.pattern)) {
                    if (addNewLine) {
                        builder = builder.blankLine();
                        addNewLine = false;
                    }

                    if (!(i >= 1 && "javax.*".equals(nonStaticBlocks.get(i - 1).pattern) ||
                          i + 1 < nonStaticBlocks.size() && "javax.*".equals(nonStaticBlocks.get(i + 1).pattern))) {
                        if (javaxBeforeJava) {
                            builder = builder.importPackage("javax.*");
                            builder = builder.importPackage("java.*");
                        } else {
                            builder = builder.importPackage("java.*");
                            builder = builder.importPackage("javax.*");
                        }
                        addNewLine = true;
                        addJavaOrJavax = false;
                    } else {
                        builder = builder.importPackage(block.pattern);
                    }
                } else if (addJavaOrJavax && "javax.*".equals(block.pattern)) {
                    if (addNewLine) {
                        builder = builder.blankLine();
                        addNewLine = false;
                    }

                    if (!(i >= 1 && "java.*".equals(nonStaticBlocks.get(i - 1).pattern) ||
                          i + 1 < nonStaticBlocks.size() && "java.*".equals(nonStaticBlocks.get(i + 1).pattern))) {
                        if (javaxBeforeJava) {
                            builder = builder.importPackage("javax.*");
                            builder = builder.importPackage("java.*");
                        } else {
                            builder = builder.importPackage("java.*");
                            builder = builder.importPackage("javax.*");
                        }
                        addNewLine = true;
                        addJavaOrJavax = false;
                    } else {
                        builder = builder.importPackage(block.pattern);
                    }
                } else {
                    if (addNewLine) {
                        builder = builder.blankLine();
                        addNewLine = false;
                    }

                    builder = builder.importPackage(block.pattern);
                }
                if (block.addBlankLine && i != nonStaticBlocks.size() - 1) {
                    addNewLine = true;
                }
            }

            // Add statics at bottom.
            if (staticAtBot) {
                builder = builder.blankLine();
                addNewLine = false;

                // There are no static imports, add an all other import block.
                if (!insertStaticAllOthers) {
                    builder = builder.importStaticAllOthers();
                }

                for (int i = 0; i < staticBlocks.size(); i++) {
                    // Insert the static all others block.
                    if (insertStaticAllOthers) {
                        if (i == insertStaticAllOtherAtIndex) {
                            builder = builder.importStaticAllOthers();
                            continue;
                        } else if (i > insertStaticAllOtherAtIndex) {
                            if (countOfBlocksInStaticGroups.get(i) == 0) {
                                continue;
                            } else {
                                insertStaticAllOthers = false;
                                addNewLine = true;
                            }
                        }
                    }

                    Block block = staticBlocks.get(i);
                    if (addNewLine || i > 0 && staticBlocks.get(i - 1).addBlankLine) {
                        builder = builder.blankLine();
                        addNewLine = false;
                    }

                    builder = builder.staticImportPackage(block.pattern);
                }
            }

            // set lower limits in case type attribution is really messed up on the project
            // and we can't effectively count star imports
            builder.classCountToUseStarImport(Math.max(minimumFoldedImports, 5));
            builder.nameCountToUseStarImport(Math.max(minimumFoldedStaticImports, 3));

            return builder.build();
        }

        @EqualsAndHashCode
        static class Block {
            private final BlockType type;
            private final String pattern;
            private final boolean addBlankLine;

            Block(BlockType type, String pattern, boolean addBlankLine) {
                this.type = type;
                this.pattern = pattern;
                this.addBlankLine = addBlankLine;
            }
        }

        private static final Comparator<Block> BLOCK_ORDER = Comparator
                .<Block, BlockType>comparing(b -> b.type)
                .thenComparing(b -> b.pattern)
                .thenComparing(b -> b.addBlankLine);

        private static int compareBlockSequences(List<Block> a, List<Block> b) {
            for (int i = 0; i < Math.min(a.size(), b.size()); i++) {
                int c = BLOCK_ORDER.compare(a.get(i), b.get(i));
                if (c != 0) {
                    return c;
                }
            }
            return Integer.compare(a.size(), b.size());
        }

        /// A file's block sequence, and where it puts static imports and `javax.*`, or `null` where it doesn't say.
        @EqualsAndHashCode
        static class Candidate {
            private final List<Block> blocks;
            private final @Nullable Boolean staticAtBot;
            private final @Nullable Boolean javaxBeforeJava;

            Candidate(List<Block> blocks, @Nullable Boolean staticAtBot, @Nullable Boolean javaxBeforeJava) {
                this.blocks = blocks;
                this.staticAtBot = staticAtBot;
                this.javaxBeforeJava = javaxBeforeJava;
            }

            Candidate resolve(boolean defaultStaticAtBot, boolean defaultJavaxBeforeJava) {
                return new Candidate(blocks,
                        staticAtBot == null ? defaultStaticAtBot : staticAtBot,
                        javaxBeforeJava == null ? defaultJavaxBeforeJava : javaxBeforeJava);
            }
        }

        // a total order, so the choice doesn't depend on the order files were sampled in
        private static final Comparator<Candidate> CANDIDATE_ORDER = Comparator
                .<Candidate, Integer>comparing(c -> c.blocks.size())
                .thenComparing((a, b) -> compareBlockSequences(a.blocks, b.blocks))
                .thenComparing(c -> Boolean.TRUE.equals(c.staticAtBot))
                .thenComparing(c -> Boolean.TRUE.equals(c.javaxBeforeJava));

        /**
         * Maps the imported packages to patterns used to create Blocks in the ImportLayout.
         * Patterns are generated early to prevent block patterns that are too specific.
         * Ex. org.openrewrite.* vs. org.openrewrite.java.test.*
         */
        public void mapBlockPatterns(NavigableSet<String> importedPackages) {
            String longestCommonPrefix = null;
            String prevLCP = null;
            List<String> prevPackages = new ArrayList<>();

            for (String pkg : importedPackages) {
                longestCommonPrefix = longestCommonPrefix(pkg, longestCommonPrefix);
                if (!prevPackages.isEmpty() && longestCommonPrefix.chars().filter(c -> c == '.').count() <= 1 && !StringUtils.isNullOrEmpty(prevLCP)) {
                    for (String prev : prevPackages) {
                        if (prevLCP.startsWith("java.")) {
                            prevLCP = "java.";
                        } else if (prevLCP.startsWith("javax.")) {
                            prevLCP = "javax.";
                        }
                        this.pkgToBlockPattern.put(prev, prevLCP + "*");
                    }
                    longestCommonPrefix = pkg;
                    prevPackages.clear();
                }

                prevPackages.add(pkg);
                prevLCP = longestCommonPrefix;
            }

            for (String prev : prevPackages) {
                this.pkgToBlockPattern.put(prev, prevLCP + "*");
            }

            // patterns cover runs of sorted packages, so numbering them in this order makes ids sort like their imports
            pkgToBlockPattern.values().forEach(this::blockPatternId);
        }

        private String longestCommonPrefix(String pkg, @Nullable String lcp) {
            if (lcp == null) {
                return pkg;
            }

            int i = 0;
            for (; i < pkg.length() && i < lcp.length(); i++) {
                if (pkg.charAt(i) != lcp.charAt(i)) {
                    break;
                }
            }
            return lcp.substring(0, i);
        }
    }

    /**
     * Raw per-file import observations. Block patterns depend on the packages imported across every file,
     * so files can only be grouped into blocks once all samples are in.
     */
    @JsonAutoDetect(fieldVisibility = ANY, getterVisibility = NONE, isGetterVisibility = NONE, setterVisibility = NONE)
    private static class ImportLayoutSamples {
        // The only state that grows with the code base, so each import is packed into an int (see encode())
        // that refers to a package in this dictionary
        List<String> packages = new ArrayList<>();
        List<int[]> importsBySourceFile = new ArrayList<>();
        int minimumFoldedImports = Integer.MAX_VALUE;
        int minimumFoldedStaticImports = Integer.MAX_VALUE;

        @JsonIgnore
        private @Nullable Map<String, Integer> packageIndices;

        static int encode(int packageIndex, boolean isStatic, boolean blankLineBefore) {
            return packageIndex << 2 | (isStatic ? 2 : 0) | (blankLineBefore ? 1 : 0);
        }

        static int packageIndex(int anImport) {
            return anImport >>> 2;
        }

        static boolean isStatic(int anImport) {
            return (anImport & 2) != 0;
        }

        static boolean isBlankLineBefore(int anImport) {
            return (anImport & 1) != 0;
        }

        int indexOf(String packageName) {
            if (packageIndices == null) {
                packageIndices = new HashMap<>();
                for (int i = 0; i < packages.size(); i++) {
                    packageIndices.put(packages.get(i), i);
                }
            }
            return packageIndices.computeIfAbsent(packageName, p -> {
                packages.add(p);
                return packages.size() - 1;
            });
        }

        void merge(ImportLayoutSamples other) {
            int[] remapped = new int[other.packages.size()];
            for (int i = 0; i < remapped.length; i++) {
                remapped[i] = indexOf(other.packages.get(i));
            }
            for (int[] imports : other.importsBySourceFile) {
                int[] merged = new int[imports.length];
                for (int i = 0; i < imports.length; i++) {
                    merged[i] = encode(remapped[packageIndex(imports[i])], isStatic(imports[i]), isBlankLineBefore(imports[i]));
                }
                importsBySourceFile.add(merged);
            }
            minimumFoldedImports = Math.min(minimumFoldedImports, other.minimumFoldedImports);
            minimumFoldedStaticImports = Math.min(minimumFoldedStaticImports, other.minimumFoldedStaticImports);
        }

        ImportLayoutStatistics aggregate() {
            ImportLayoutStatistics importLayoutStatistics = new ImportLayoutStatistics();
            importLayoutStatistics.minimumFoldedImports = minimumFoldedImports;
            importLayoutStatistics.minimumFoldedStaticImports = minimumFoldedStaticImports;

            String[] packageKeys = new String[packages.size()];
            for (int i = 0; i < packageKeys.length; i++) {
                packageKeys[i] = packages.get(i) + ".";
            }
            NavigableSet<String> importedPackages = new TreeSet<>(Arrays.asList(packageKeys));
            // initializes importLayoutStatistics.pkgToBlockPattern which is used in the loop that follows
            importLayoutStatistics.mapBlockPatterns(importedPackages);

            for (int[] imports : importsBySourceFile) {
                Set<ImportLayoutStatistics.Block> blocks = new LinkedHashSet<>();

                importLayoutStatistics.staticAtBotCount += (imports.length > 0 &&
                                                            isStatic(imports[imports.length - 1])) ? 1 : 0;
                importLayoutStatistics.staticAtTopCount += (imports.length > 0 &&
                                                            isStatic(imports[0])) ? 1 : 0;

                boolean staticBlock = false;
                int blockStart = 0;
                int i = 0;
                String previousPkg = "";
                int previousPkgCount = 1;
                int javaPos = Integer.MAX_VALUE;
                int javaxPos = Integer.MAX_VALUE;
                Map<ImportLayoutStatistics.Block, Integer> referenceCount = new HashMap<>();
                for (int anImport : imports) {
                    String packageKey = packageKeys[packageIndex(anImport)];
                    previousPkgCount += previousPkg.equals(importLayoutStatistics.pkgToBlockPattern.get(packageKey)) ? 1 : 0;
                    boolean containsNewLine = isBlankLineBefore(anImport);
                    if (containsNewLine ||
                        i > 0 && importLayoutStatistics.pkgToBlockPattern.containsKey(packageKey) &&
                        !previousPkg.equals(importLayoutStatistics.pkgToBlockPattern.get(packageKey))) {
                        if (i > blockStart) {
                            ImportLayoutStatistics.Block block = new ImportLayoutStatistics.Block(
                                    staticBlock ?
                                            ImportLayoutStatistics.BlockType.ImportStatic :
                                            ImportLayoutStatistics.BlockType.Import,
                                    previousPkg,
                                    containsNewLine);

                            javaPos = "java.*".equals(block.pattern) && javaPos > blockStart ? blockStart : javaPos;
                            javaxPos = "javax.*".equals(block.pattern) && javaxPos > blockStart ? blockStart : javaxPos;

                            if (blocks.contains(block) && previousPkgCount > referenceCount.get(block)) {
                                blocks.remove(block);
                            }
                            blocks.add(block);
                            referenceCount.put(block, previousPkgCount + 1);
                            previousPkgCount = 1;
                        }

                        blockStart = i;
                    }

                    staticBlock = isStatic(anImport);
                    i++;
                    previousPkg = importLayoutStatistics.pkgToBlockPattern.getOrDefault(packageKey, "");
                }

                if (i > blockStart) {
                    ImportLayoutStatistics.Block block = new ImportLayoutStatistics.Block(
                            staticBlock ?
                                    ImportLayoutStatistics.BlockType.ImportStatic :
                                    ImportLayoutStatistics.BlockType.Import,
                            previousPkg,
                            false);

                    if (blocks.contains(block) && previousPkgCount > referenceCount.get(block)) {
                        blocks.remove(block);
                    }

                    javaPos = "java.*".equals(block.pattern) && javaPos > blockStart ? blockStart : javaPos;
                    javaxPos = "javax.*".equals(block.pattern) && javaxPos > blockStart ? blockStart : javaxPos;
                    blocks.add(block);
                }

                Boolean javaxBeforeJava = null;
                if (javaPos != Integer.MAX_VALUE && javaxPos != Integer.MAX_VALUE) {
                    importLayoutStatistics.javaBeforeJavaxCount += javaPos < javaxPos ? 1 : 0;
                    importLayoutStatistics.javaxBeforeJavaCount += javaxPos < javaPos ? 1 : 0;
                    javaxBeforeJava = javaxPos < javaPos;
                }

                Boolean staticAtBot = imports.length == 0 || isStatic(imports[0]) == isStatic(imports[imports.length - 1]) ?
                        null : isStatic(imports[imports.length - 1]);
                importLayoutStatistics.candidates.add(new ImportLayoutStatistics.Candidate(new ArrayList<>(blocks), staticAtBot, javaxBeforeJava));
                importLayoutStatistics.addImportSequence(imports, packageKeys);
            }

            return importLayoutStatistics;
        }
    }

    private static class FindImportLayout extends JavaIsoVisitor<ImportLayoutSamples> {
        @Override
        public J.CompilationUnit visitCompilationUnit(J.CompilationUnit cu, ImportLayoutSamples samples) {
            for (J.Import anImport : cu.getImports()) {
                if ("*".equals(anImport.getQualid().getSimpleName())) {
                    if (anImport.isStatic()) {
                        String importedTypeName = anImport.getTypeName();
                        Set<String> staticMembers = new HashSet<>();
                        for (JavaType.Variable variable : cu.getTypesInUse().getVariables()) {
                            JavaType.FullyQualified owner = TypeUtils.asFullyQualified(variable.getOwner());
                            if (variable.hasFlags(Flag.Static) &&
                                owner != null && importedTypeName.equals(owner.getFullyQualifiedName())) {
                                staticMembers.add(variable.getName());
                            }
                        }
                        for (JavaType.Method method : cu.getTypesInUse().getUsedMethods()) {
                            if (method.hasFlags(Flag.Static) &&
                                importedTypeName.equals(method.getDeclaringType().getFullyQualifiedName())) {
                                staticMembers.add(method.getName());
                            }
                        }

                        samples.minimumFoldedStaticImports = Math.min(
                                samples.minimumFoldedStaticImports,
                                staticMembers.size()
                        );
                    } else {
                        Set<String> fqns = new HashSet<>();
                        for (JavaType type : cu.getTypesInUse().getTypesInUse()) {
                            if (type instanceof JavaType.FullyQualified) {
                                JavaType.FullyQualified fq = (JavaType.FullyQualified) type;
                                if (anImport.getPackageName().equals(fq.getPackageName())) {
                                    // don't count directly, as JavaType.Parameterized can
                                    // CONTAIN a FullyQualified that matches a raw FullyQualified
                                    fqns.add(fq.getFullyQualifiedName());
                                }
                            }
                        }

                        samples.minimumFoldedImports = Math.min(
                                samples.minimumFoldedImports,
                                fqns.size()
                        );
                    }
                }
            }

            List<J.Import> imports = cu.getImports();
            int[] encoded = new int[imports.size()];
            for (int i = 0; i < encoded.length; i++) {
                J.Import anImport = imports.get(i);
                String prefix = anImport.getPrefix().getWhitespace();
                encoded[i] = ImportLayoutSamples.encode(samples.indexOf(anImport.getPackageName()), anImport.isStatic(),
                        prefix.contains("\n\n") || prefix.contains("\r\n\r\n"));
            }
            samples.importsBySourceFile.add(encoded);

            return cu;
        }
    }

    @JsonAutoDetect(fieldVisibility = ANY, getterVisibility = NONE, isGetterVisibility = NONE, setterVisibility = NONE)
    private static class SpacesStatistics {
        // Net votes: +1 for each occurrence with a space, -1 for each without
        int beforeIf;
        int beforeMethodCall;
        int beforeMethodDeclaration;
        int beforeFor;
        int beforeWhile;
        int beforeSwitch;
        int beforeTry;
        int beforeCatch;
        int beforeSynchronized;
        int beforeComma;
        int afterComma;
        int beforeColonInForEach;
        int beforeForSemiColon;
        int afterForSemiColon;
        int afterTypeCast;
        int withinMethodCallParentheses;
        int arrayInitializerLeftBrace;
        int withinArrayInitializerBraces;

        void merge(SpacesStatistics other) {
            beforeIf += other.beforeIf;
            beforeMethodCall += other.beforeMethodCall;
            beforeMethodDeclaration += other.beforeMethodDeclaration;
            beforeFor += other.beforeFor;
            beforeWhile += other.beforeWhile;
            beforeSwitch += other.beforeSwitch;
            beforeTry += other.beforeTry;
            beforeCatch += other.beforeCatch;
            beforeSynchronized += other.beforeSynchronized;
            beforeComma += other.beforeComma;
            afterComma += other.afterComma;
            beforeColonInForEach += other.beforeColonInForEach;
            beforeForSemiColon += other.beforeForSemiColon;
            afterForSemiColon += other.afterForSemiColon;
            afterTypeCast += other.afterTypeCast;
            withinMethodCallParentheses += other.withinMethodCallParentheses;
            arrayInitializerLeftBrace += other.arrayInitializerLeftBrace;
            withinArrayInitializerBraces += other.withinArrayInitializerBraces;
        }

        public SpacesStyle getSpacesStyle() {
            SpacesStyle spaces = IntelliJ.spaces();
            SpacesStyle.BeforeParentheses bp = spaces.getBeforeParentheses();
            SpacesStyle.Within within = spaces.getWithin();
            SpacesStyle.Other other = spaces.getOther();
            boolean forOrWhile = vote(beforeFor, bp.getForParentheses()) || vote(beforeWhile, bp.getWhileParentheses());
            boolean tryOrCatch = vote(beforeTry, bp.getTryParentheses()) || vote(beforeCatch, bp.getCatchParentheses());
            return spaces
                    .withBeforeParentheses(
                            new SpacesStyle.BeforeParentheses(
                                    vote(beforeMethodDeclaration, bp.getMethodDeclaration()),
                                    vote(beforeMethodCall, bp.getMethodCall()),
                                    vote(beforeIf, bp.getIfParentheses()),
                                    forOrWhile,
                                    forOrWhile,
                                    vote(beforeSwitch, bp.getSwitchParentheses()),
                                    tryOrCatch,
                                    tryOrCatch,
                                    vote(beforeSynchronized, bp.getSynchronizedParentheses()),
                                    false
                            )
                    )
                    .withBeforeLeftBrace(spaces.getBeforeLeftBrace().withArrayInitializerLeftBrace(
                            vote(arrayInitializerLeftBrace, spaces.getBeforeLeftBrace().getArrayInitializerLeftBrace())))
                    .withWithin(within
                            .withMethodCallParentheses(vote(withinMethodCallParentheses, within.getMethodCallParentheses()))
                            .withArrayInitializerBraces(vote(withinArrayInitializerBraces, within.getArrayInitializerBraces())))
                    .withOther(new SpacesStyle.Other(
                            vote(beforeComma, other.getBeforeComma()),
                            vote(afterComma, other.getAfterComma()),
                            vote(beforeForSemiColon, other.getBeforeForSemicolon()),
                            vote(afterForSemiColon, other.getAfterForSemicolon()),
                            vote(afterTypeCast, other.getAfterTypeCast()),
                            vote(beforeColonInForEach, other.getBeforeColonInForEach()),
                            false,
                            true
                    ));
        }
    }

    /**
     * Without a majority either way, fall back to the default.
     */
    private static boolean vote(int net, boolean defaultValue) {
        return net > 0 || net == 0 && defaultValue;
    }

    private static class FindSpacesStyle extends JavaIsoVisitor<SpacesStatistics> {

        @Override
        public @Nullable J visit(@Nullable Tree tree, SpacesStatistics spacesStatistics) {
            try {
                super.visit(tree, spacesStatistics);
            } catch (Exception e) {
                // Suppress errors. A malformed element should not fail parsing overall.
            }
            return (J) tree;
        }

        @Override
        public J.TypeCast visitTypeCast(J.TypeCast typeCast, SpacesStatistics stats) {
            stats.afterTypeCast += hasSpace(typeCast.getExpression().getPrefix());
            return super.visitTypeCast(typeCast, stats);
        }

        @Override
        public J.Try.Catch visitCatch(J.Try.Catch _catch, SpacesStatistics stats) {
            stats.beforeCatch += hasSpace(_catch.getParameter().getPrefix());
            return super.visitCatch(_catch, stats);
        }

        @Override
        public J.DoWhileLoop visitDoWhileLoop(J.DoWhileLoop doWhileLoop, SpacesStatistics stats) {
            stats.beforeWhile += hasSpace(doWhileLoop.getWhileCondition().getPrefix());
            return super.visitDoWhileLoop(doWhileLoop, stats);
        }

        @Override
        public J.ForEachLoop visitForEachLoop(J.ForEachLoop forLoop, SpacesStatistics stats) {
            stats.beforeFor += hasSpace(forLoop.getControl().getPrefix());
            stats.beforeColonInForEach += hasSpace(forLoop.getControl().getPadding().getVariable().getAfter());
            return super.visitForEachLoop(forLoop, stats);
        }

        @Override
        public J.ForLoop visitForLoop(J.ForLoop forLoop, SpacesStatistics stats) {
            stats.beforeFor += hasSpace(forLoop.getControl().getPrefix());
            J.ForLoop.Control control = forLoop.getControl();
            List<JRightPadded<Statement>> init = control.getPadding().getInit();
            JRightPadded<Statement> lastInit = init.get(init.size() - 1);
            JRightPadded<Expression> condition = control.getPadding().getCondition();
            List<JRightPadded<Statement>> update = control.getPadding().getUpdate();
            // `for (;;)` has empty placeholders, which carry no spacing information
            if (!(lastInit.getElement() instanceof J.Empty)) {
                stats.beforeForSemiColon += hasSpace(lastInit.getAfter());
            }
            if (!(condition.getElement() instanceof J.Empty)) {
                stats.beforeForSemiColon += hasSpace(condition.getAfter());
                // The space after the first semicolon precedes the condition
                stats.afterForSemiColon += hasSpace(condition.getElement().getPrefix());
            }
            // The space after the second semicolon precedes the first update expression
            if (!update.isEmpty() && !(update.get(0).getElement() instanceof J.Empty)) {
                stats.afterForSemiColon += hasSpace(update.get(0).getElement().getPrefix());
            }
            return super.visitForLoop(forLoop, stats);
        }

        @Override
        public J.If visitIf(J.If iff, SpacesStatistics stats) {
            stats.beforeIf += hasSpace(iff.getIfCondition().getPrefix());
            return super.visitIf(iff, stats);
        }

        @Override
        public J.Lambda visitLambda(J.Lambda lambda, SpacesStatistics stats) {
            List<J> parameters = lambda.getParameters().getParameters();
            if (parameters.size() > 1) {
                List<JRightPadded<J>> paddedParameters = lambda.getParameters().getPadding().getParameters();
                for (int i = 0; i < paddedParameters.size() - 1; i++) {
                    stats.beforeComma += hasSpace(paddedParameters.get(i).getAfter());
                }
                for (int i = 1; i < parameters.size(); i++) {
                    stats.afterComma += hasSpace(parameters.get(i).getPrefix());
                }
            }

            return super.visitLambda(lambda, stats);
        }

        @Override
        public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, SpacesStatistics stats) {
            stats.beforeMethodDeclaration += hasSpace(method.getPadding().getParameters().getBefore());

            List<Statement> parameters = method.getParameters();
            if (parameters.size() > 1) {
                List<JRightPadded<Statement>> paddedParameters = method.getPadding().getParameters().getPadding().getElements();
                for (int i = 0; i < paddedParameters.size() - 1; i++) {
                    stats.beforeComma += hasSpace(paddedParameters.get(i).getAfter());
                }
                for (int i = 1; i < parameters.size(); i++) {
                    stats.afterComma += hasSpace(parameters.get(i).getPrefix());
                }
            }
            return super.visitMethodDeclaration(method, stats);
        }

        @Override
        public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, SpacesStatistics stats) {
            stats.beforeMethodCall += hasSpace(method.getPadding().getArguments().getBefore());

            List<Expression> arguments = method.getArguments();
            if (arguments.size() > 1) {
                List<JRightPadded<Expression>> paddedArguments = method.getPadding().getArguments().getPadding().getElements();
                stats.withinMethodCallParentheses += hasSpace(paddedArguments.get(0).getElement().getPrefix());
                stats.withinMethodCallParentheses += hasSpace(paddedArguments.get(method.getArguments().size() - 1).getAfter());
                for (int i = 0; i < paddedArguments.size() - 1; i++) {
                    JRightPadded<Expression> elem = paddedArguments.get(i);
                    stats.beforeComma += hasSpace(elem.getAfter());
                }
                for (int i = 1; i < arguments.size(); i++) {
                    stats.afterComma += hasSpace(arguments.get(i).getPrefix());
                }
            }
            return super.visitMethodInvocation(method, stats);
        }

        @Override
        public J.NewArray visitNewArray(J.NewArray newArray, SpacesStatistics stats) {
            JContainer<Expression> initializer = newArray.getPadding().getInitializer();
            List<Expression> elements = newArray.getInitializer();
            if (elements != null && initializer != null && !elements.isEmpty()) {
                // In `int[] a = {1}` the space before the brace belongs to the `=`
                if (newArray.getTypeExpression() != null) {
                    stats.arrayInitializerLeftBrace += hasSpace(initializer.getBefore());
                }
                // `{}` is governed by the separate empty-initializer setting, and a brace
                // followed or preceded by a line break says nothing about brace padding
                if (!(elements.get(0) instanceof J.Empty)) {
                    Space afterOpen = elements.get(0).getPrefix();
                    JRightPadded<Expression> last = initializer.getPadding().getElements().get(elements.size() - 1);
                    // With a trailing comma, the space before the brace follows the comma
                    Space beforeClose = last.getMarkers().findFirst(TrailingComma.class)
                            .map(TrailingComma::getSuffix)
                            .orElse(last.getAfter());
                    if (!hasLineBreak(afterOpen.getWhitespace())) {
                        stats.withinArrayInitializerBraces += hasSpace(afterOpen);
                    }
                    if (!hasLineBreak(beforeClose.getWhitespace())) {
                        stats.withinArrayInitializerBraces += hasSpace(beforeClose);
                    }
                }
            }
            if (elements != null && initializer != null && elements.size() > 1) {
                List<JRightPadded<Expression>> paddedElements = initializer.getPadding().getElements();
                for (int i = 0; i < paddedElements.size() - 1; i++) {
                    stats.beforeComma += hasSpace(paddedElements.get(i).getAfter());
                }
                for (int i = 1; i < elements.size(); i++) {
                    stats.afterComma += hasSpace(elements.get(i).getPrefix());
                }
            }
            return super.visitNewArray(newArray, stats);
        }

        @Override
        public J.NewClass visitNewClass(J.NewClass newClass, SpacesStatistics stats) {
            stats.beforeMethodCall += hasSpace(newClass.getPadding().getArguments().getBefore());

            List<Expression> arguments = newClass.getArguments();
            if (arguments.size() > 1) {
                List<JRightPadded<Expression>> paddedArguments = newClass.getPadding().getArguments().getPadding().getElements();
                stats.withinMethodCallParentheses += hasSpace(paddedArguments.get(0).getElement().getPrefix());
                stats.withinMethodCallParentheses += hasSpace(paddedArguments.get(newClass.getArguments().size() - 1).getAfter());
                for (int i = 0; i < paddedArguments.size() - 1; i++) {
                    JRightPadded<Expression> elem = paddedArguments.get(i);
                    stats.beforeComma += hasSpace(elem.getAfter());
                }
                for (int i = 1; i < arguments.size(); i++) {
                    stats.afterComma += hasSpace(arguments.get(i).getPrefix());
                }
            }
            return super.visitNewClass(newClass, stats);
        }

        @Override
        public J.Switch visitSwitch(J.Switch _switch, SpacesStatistics stats) {
            stats.beforeSwitch += hasSpace(_switch.getSelector().getPrefix());
            return super.visitSwitch(_switch, stats);
        }

        @Override
        public J.Synchronized visitSynchronized(J.Synchronized _sync, SpacesStatistics stats) {
            stats.beforeSynchronized += hasSpace(_sync.getLock().getPrefix());
            return super.visitSynchronized(_sync, stats);
        }

        @Override
        public J.Try visitTry(J.Try _try, SpacesStatistics stats) {
            if (_try.getPadding().getResources() != null) {
                stats.beforeTry += hasSpace(_try.getPadding().getResources().getBefore());
            }
            return super.visitTry(_try, stats);
        }

        @Override
        public J.WhileLoop visitWhileLoop(J.WhileLoop whileLoop, SpacesStatistics stats) {
            stats.beforeWhile += hasSpace(whileLoop.getCondition().getPrefix());
            return super.visitWhileLoop(whileLoop, stats);
        }

        private int hasSpace(Space space) {
            return space.getWhitespace().contains(" ") ? 1 : -1;
        }
    }

    @JsonAutoDetect(fieldVisibility = ANY, getterVisibility = NONE, isGetterVisibility = NONE, setterVisibility = NONE)
    private static class WrappingAndBracesStatistics {
        int elseOnNewLine = 0;
        int classAnnotationsWrapped = 0;
        int methodAnnotationsWrapped = 0;
        int fieldAnnotationsWrapped = 0;
        int parameterAnnotationsWrapped = 0;
        int localVariableAnnotationsWrapped = 0;
        int enumFieldAnnotationsWrapped = 0;
        int multilineAlignedToFirstArgument = 0;
        int multilineNotAlignedToFirstArgument = 0;
        int simpleClassesInOneLine = 0;
        int simpleMethodsInOneLine = 0;
        int simpleLambdasInOneLine = 0;
        int simpleBlocksInOneLine = 0;

        void merge(WrappingAndBracesStatistics other) {
            elseOnNewLine += other.elseOnNewLine;
            classAnnotationsWrapped += other.classAnnotationsWrapped;
            methodAnnotationsWrapped += other.methodAnnotationsWrapped;
            fieldAnnotationsWrapped += other.fieldAnnotationsWrapped;
            parameterAnnotationsWrapped += other.parameterAnnotationsWrapped;
            localVariableAnnotationsWrapped += other.localVariableAnnotationsWrapped;
            enumFieldAnnotationsWrapped += other.enumFieldAnnotationsWrapped;
            multilineAlignedToFirstArgument += other.multilineAlignedToFirstArgument;
            multilineNotAlignedToFirstArgument += other.multilineNotAlignedToFirstArgument;
            simpleClassesInOneLine += other.simpleClassesInOneLine;
            simpleMethodsInOneLine += other.simpleMethodsInOneLine;
            simpleLambdasInOneLine += other.simpleLambdasInOneLine;
            simpleBlocksInOneLine += other.simpleBlocksInOneLine;
        }

        public WrappingAndBracesStyle getWrappingAndBracesStyle() {
            WrappingAndBracesStyle wrappingAndBracesStyle = IntelliJ.wrappingAndBraces();
            if (classAnnotationsWrapped != 0 && wrappingAndBracesStyle.getClassAnnotations() != null) {
                wrappingAndBracesStyle = wrappingAndBracesStyle.withClassAnnotations(
                        wrappingAndBracesStyle.getClassAnnotations()
                                .withWrap(determineWrapping(classAnnotationsWrapped, wrappingAndBracesStyle.getClassAnnotations().getWrap()))
                );
            }
            if (methodAnnotationsWrapped != 0 && wrappingAndBracesStyle.getMethodAnnotations() != null) {
                wrappingAndBracesStyle = wrappingAndBracesStyle.withMethodAnnotations(
                        wrappingAndBracesStyle.getMethodAnnotations()
                                .withWrap(determineWrapping(methodAnnotationsWrapped, wrappingAndBracesStyle.getMethodAnnotations().getWrap()))
                );
            }
            if (fieldAnnotationsWrapped != 0 && wrappingAndBracesStyle.getFieldAnnotations() != null) {
                wrappingAndBracesStyle = wrappingAndBracesStyle.withFieldAnnotations(
                        wrappingAndBracesStyle.getFieldAnnotations()
                                .withWrap(determineWrapping(fieldAnnotationsWrapped, wrappingAndBracesStyle.getFieldAnnotations().getWrap()))
                );
            }
            if (parameterAnnotationsWrapped != 0 && wrappingAndBracesStyle.getParameterAnnotations() != null) {
                wrappingAndBracesStyle = wrappingAndBracesStyle.withParameterAnnotations(
                        wrappingAndBracesStyle.getParameterAnnotations()
                                .withWrap(determineWrapping(parameterAnnotationsWrapped, wrappingAndBracesStyle.getParameterAnnotations().getWrap()))
                );
            }
            if (localVariableAnnotationsWrapped != 0 && wrappingAndBracesStyle.getLocalVariableAnnotations() != null) {
                wrappingAndBracesStyle = wrappingAndBracesStyle.withLocalVariableAnnotations(
                        wrappingAndBracesStyle.getLocalVariableAnnotations()
                                .withWrap(determineWrapping(localVariableAnnotationsWrapped, wrappingAndBracesStyle.getLocalVariableAnnotations().getWrap()))
                );
            }
            if (enumFieldAnnotationsWrapped != 0 && wrappingAndBracesStyle.getEnumFieldAnnotations() != null) {
                wrappingAndBracesStyle = wrappingAndBracesStyle.withEnumFieldAnnotations(
                        wrappingAndBracesStyle.getEnumFieldAnnotations()
                                .withWrap(determineWrapping(enumFieldAnnotationsWrapped, wrappingAndBracesStyle.getEnumFieldAnnotations().getWrap()))
                );
            }
            return wrappingAndBracesStyle
                    .withMethodDeclarationParameters(wrappingAndBracesStyle.getMethodDeclarationParameters().withAlignWhenMultiline(multilineAlignedToFirstArgument >= multilineNotAlignedToFirstArgument))
                    .withRecordComponents(wrappingAndBracesStyle.getRecordComponents().withAlignWhenMultiline(multilineAlignedToFirstArgument >= multilineNotAlignedToFirstArgument))
                    .withIfStatement(wrappingAndBracesStyle.getIfStatement().withElseOnNewLine(elseOnNewLine > 0))
                    .withKeepWhenFormatting(keepWhenFormatting(wrappingAndBracesStyle.getKeepWhenFormatting()));
        }

        private WrappingAndBracesStyle.KeepWhenFormatting keepWhenFormatting(WrappingAndBracesStyle.KeepWhenFormatting keep) {
            return keep
                    .withSimpleClassesInOneLine(vote(simpleClassesInOneLine, Boolean.TRUE.equals(keep.getSimpleClassesInOneLine())))
                    .withSimpleMethodsInOneLine(vote(simpleMethodsInOneLine, Boolean.TRUE.equals(keep.getSimpleMethodsInOneLine())))
                    .withSimpleLambdasInOneLine(vote(simpleLambdasInOneLine, Boolean.TRUE.equals(keep.getSimpleLambdasInOneLine())))
                    .withSimpleBlocksInOneLine(vote(simpleBlocksInOneLine, Boolean.TRUE.equals(keep.getSimpleBlocksInOneLine())));
        }

        private LineWrapSetting determineWrapping(int wrapsFound, LineWrapSetting defaultSetting) {
            if (wrapsFound > 0) {
                return WrapAlways;
            }
            if (wrapsFound < 0) {
                return DoNotWrap;
            }
            return defaultSetting;
        }
    }

    private static class FindWrappingAndBracesStyle extends JavaIsoVisitor<WrappingAndBracesStatistics> {
        @Override
        public J.Block visitBlock(J.Block block, WrappingAndBracesStatistics stats) {
            // Mirrors how WrappingAndBracesVisitor decides whether an empty body may stay on one line.
            // A comment in the body is not an "empty" `{}` and says nothing about the preference.
            if (block.getStatements().isEmpty() && block.getEnd().getComments().isEmpty()) {
                int oneLine = -hasNewLine(block.getEnd());
                Object parent = getCursor().getParentTreeCursor().getValue();
                if (parent instanceof J.ClassDeclaration) {
                    stats.simpleClassesInOneLine += oneLine;
                } else if (parent instanceof J.MethodDeclaration) {
                    stats.simpleMethodsInOneLine += oneLine;
                } else if (parent instanceof J.Lambda) {
                    stats.simpleLambdasInOneLine += oneLine;
                } else {
                    stats.simpleBlocksInOneLine += oneLine;
                }
            }
            return super.visitBlock(block, stats);
        }

        @Override
        public J.If.Else visitElse(J.If.Else else_, WrappingAndBracesStatistics stats) {
            stats.elseOnNewLine += hasNewLine(else_.getPrefix());
            return super.visitElse(else_, stats);
        }

        @Override
        public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, WrappingAndBracesStatistics wrappingAndBracesStatistics) {
            for (int i = 0; i < classDecl.getLeadingAnnotations().size(); i++) {
                J.Annotation ann = classDecl.getLeadingAnnotations().get(i);
                wrappingAndBracesStatistics.classAnnotationsWrapped += hasNewLine(ann.getPrefix());
            }
            if (!classDecl.getLeadingAnnotations().isEmpty()) {
                if (!classDecl.getModifiers().isEmpty()) {
                    wrappingAndBracesStatistics.classAnnotationsWrapped += hasNewLine(classDecl.getModifiers().get(0).getPrefix());
                } else {
                    wrappingAndBracesStatistics.classAnnotationsWrapped += hasNewLine(classDecl.getPadding().getKind().getPrefix());
                }
            }
            return super.visitClassDeclaration(classDecl, wrappingAndBracesStatistics);
        }

        @Override
        public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, WrappingAndBracesStatistics wrappingAndBracesStatistics) {
            for (int i = 0; i < method.getLeadingAnnotations().size(); i++) {
                J.Annotation ann = method.getLeadingAnnotations().get(i);
                wrappingAndBracesStatistics.methodAnnotationsWrapped += hasNewLine(ann.getPrefix());
            }
            if (!method.getLeadingAnnotations().isEmpty()) {
                if (!method.getModifiers().isEmpty()) {
                    wrappingAndBracesStatistics.methodAnnotationsWrapped += hasNewLine(method.getModifiers().get(0).getPrefix());
                } else if (method.getTypeParameters() != null) {
                    wrappingAndBracesStatistics.methodAnnotationsWrapped += hasNewLine(method.getTypeParameters().get(0).getPrefix());
                } else if (method.getReturnTypeExpression() != null) {
                    wrappingAndBracesStatistics.methodAnnotationsWrapped += hasNewLine(method.getReturnTypeExpression().getPrefix());
                } else {
                    wrappingAndBracesStatistics.methodAnnotationsWrapped += hasNewLine(method.getName().getPrefix());
                }
            }
            if (method.getParameters().size() > 1) {
                int alignTo;
                if (method.getParameters().get(0).getPrefix().getLastWhitespace().contains("\n")) {
                    // Compare to the prefix of the first arg.
                    alignTo = method.getParameters().get(0).getPrefix().getLastWhitespace().length() - 1;
                } else {
                    String source = method.print(getCursor().getParentOrThrow());
                    alignTo = source.indexOf(method.getParameters().get(0).print(getCursor())) - 1;
                }
                List<Statement> parameters = method.getParameters();
                for (int i = 1; i < parameters.size(); i++) {
                    if (parameters.get(i).getPrefix().getLastWhitespace().contains("\n")) {
                        if (alignTo == parameters.get(i).getPrefix().getLastWhitespace().length() - 1) {
                            wrappingAndBracesStatistics.multilineAlignedToFirstArgument++;
                        } else {
                            wrappingAndBracesStatistics.multilineNotAlignedToFirstArgument++;
                        }
                    }
                }
            }
            return super.visitMethodDeclaration(method, wrappingAndBracesStatistics);
        }

        @Override
        public J.VariableDeclarations visitVariableDeclarations(J.VariableDeclarations multiVariable, WrappingAndBracesStatistics wrappingAndBracesStatistics) {
            Cursor possiblyBlock = getCursor().dropParentUntil(J.class::isInstance);
            AnnotationType annotationType = null;
            if (possiblyBlock.getValue() instanceof J.Block) {
                if (possiblyBlock.getParent() != null && possiblyBlock.getParent().getValue() instanceof J.ClassDeclaration) {
                    annotationType = AnnotationType.field;
                    for (int i = 0; i < multiVariable.getLeadingAnnotations().size(); i++) {
                        J.Annotation ann = multiVariable.getLeadingAnnotations().get(i);
                        wrappingAndBracesStatistics.fieldAnnotationsWrapped += hasNewLine(ann.getPrefix());
                    }
                } else {
                    annotationType = AnnotationType.local;
                    for (int i = 0; i < multiVariable.getLeadingAnnotations().size(); i++) {
                        J.Annotation ann = multiVariable.getLeadingAnnotations().get(i);
                        wrappingAndBracesStatistics.localVariableAnnotationsWrapped += hasNewLine(ann.getPrefix());
                    }
                }
            } else if (getCursor().getParent(3) != null && (getCursor().getParent(3).getValue() instanceof J.ClassDeclaration || getCursor().getParent(3).getValue() instanceof J.MethodDeclaration)) {
                annotationType = AnnotationType.param;
                multiVariable.getLeadingAnnotations().forEach(ann -> wrappingAndBracesStatistics.parameterAnnotationsWrapped += hasNewLine(ann.getPrefix()));
            }
            if (!multiVariable.getLeadingAnnotations().isEmpty() && annotationType != null) {
                if (!multiVariable.getModifiers().isEmpty()) {
                    appendWrapping(wrappingAndBracesStatistics, annotationType, hasNewLine(multiVariable.getModifiers().get(0).getPrefix()));
                } else if (multiVariable.getTypeExpression() != null) {
                    appendWrapping(wrappingAndBracesStatistics, annotationType, hasNewLine(multiVariable.getTypeExpression().getPrefix()));
                } else {
                    appendWrapping(wrappingAndBracesStatistics, annotationType, hasNewLine(multiVariable.getVariables().get(0).getPrefix()));
                }
            }
            return super.visitVariableDeclarations(multiVariable, wrappingAndBracesStatistics);
        }

        private enum AnnotationType {
            field, local, param
        }

        private void appendWrapping(WrappingAndBracesStatistics wrappingAndBracesStatistics, AnnotationType annotationType, int value) {
            switch (annotationType) {
                case field:
                    wrappingAndBracesStatistics.fieldAnnotationsWrapped += value;
                    break;
                case local:
                    wrappingAndBracesStatistics.localVariableAnnotationsWrapped += value;
                    break;
                case param:
                    wrappingAndBracesStatistics.parameterAnnotationsWrapped += value;
                    break;
            }
        }

        @Override
        public J.EnumValue visitEnumValue(J.EnumValue _enum, WrappingAndBracesStatistics wrappingAndBracesStatistics) {
            _enum.getAnnotations().forEach(ann -> wrappingAndBracesStatistics.enumFieldAnnotationsWrapped += hasNewLine(ann.getPrefix()));
            if (!_enum.getAnnotations().isEmpty()) {
                wrappingAndBracesStatistics.enumFieldAnnotationsWrapped += hasNewLine(_enum.getName().getPrefix());
            }
            return super.visitEnumValue(_enum, wrappingAndBracesStatistics);
        }

        private int hasNewLine(Space space) {
            return hasLineBreak(space.getWhitespace()) ? 1 : -1;
        }
    }
}
