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
package org.openrewrite.java.search;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.java.style.Autodetect;
import org.openrewrite.java.style.ImportLayoutStyle;
import org.openrewrite.java.style.IntelliJ;
import org.openrewrite.java.style.TabsAndIndentsStyle;
import org.openrewrite.java.table.AutodetectedStyleVotes;
import org.openrewrite.java.tree.J;
import org.openrewrite.style.GeneralFormatStyle;
import org.openrewrite.style.NamedStyles;

import java.util.*;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonMap;
import static java.util.stream.Collectors.joining;

/// Explains [Autodetect] by sampling every Java source file on its own and comparing what each file would choose
/// with what the whole repository chooses. The per-file evidence is read from a detector's serialized statistics,
/// so this works against whichever `rewrite-java` the runtime supplies `Autodetect` from.
@Value
@EqualsAndHashCode(callSuper = false)
public class FindAutodetectedStyleVotes extends ScanningRecipe<FindAutodetectedStyleVotes.Accumulator> {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String YES = "yes";
    private static final String NO = "no";
    private static final String DEFAULT = "default";

    private static final String LINE_ENDINGS = "generalFormat.lineEndings";
    private static final String USE_TABS = "tabsAndIndents.useTabs";
    private static final String INDENT_SIZE = "tabsAndIndents.indentSize";
    private static final String CONTINUATION_INDENT = "tabsAndIndents.continuationIndentInIndents";
    private static final String IMPORT_LAYOUT = "imports.layout";
    private static final String CLASS_STAR_IMPORT = "imports.classCountToUseStarImport";
    private static final String NAME_STAR_IMPORT = "imports.nameCountToUseStarImport";
    private static final String ALIGN_MULTILINE = "wrapping.alignMultilineParameters";

    transient AutodetectedStyleVotes votes = new AutodetectedStyleVotes(this);

    String displayName = "Explain the autodetected Java style";

    String description = "For each setting `Autodetect` infers from Java sources, report the value it chooses, " +
                         "how the evidence splits by occurrence and by file, and how much of it comes from a single file.";

    @Override
    public Accumulator getInitialValue(ExecutionContext ctx) {
        return new Accumulator();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(Accumulator acc) {
        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (tree instanceof J.CompilationUnit) {
                    acc.sample((J.CompilationUnit) tree);
                }
                return tree;
            }
        };
    }

    @Override
    public Collection<? extends SourceFile> generate(Accumulator acc, ExecutionContext ctx) {
        if (acc.sampledFiles == 0) {
            return emptyList();
        }
        JsonNode repository = MAPPER.valueToTree(acc.repository);
        Autodetect chosen = acc.repository.build();
        acc.tallies.forEach((setting, tally) -> votes.insertRow(ctx, tally.toRow(
                setting,
                chosenValue(setting, chosen, repository),
                acc.ingested == null ? null : styleValue(setting, acc.ingested))));
        ImportLayoutStyle chosenLayout = NamedStyles.merge(ImportLayoutStyle.class, Collections.singletonList(chosen));
        if (chosenLayout != null) {
            AutodetectedStyleVotes.Row layout = importLayoutRow(repository.path("importLayoutSamples"), chosenLayout,
                    acc.ingested == null ? null : styleValue(IMPORT_LAYOUT, acc.ingested));
            if (layout != null) {
                votes.insertRow(ctx, layout);
            }
        }
        return emptyList();
    }

    /// Import layouts are compared by how many files already follow each candidate, block by block, since a file
    /// importing from fewer packages has a shorter layout of its own that a longer one can still agree with.
    private static AutodetectedStyleVotes.@Nullable Row importLayoutRow(JsonNode samples, ImportLayoutStyle chosen,
                                                                        @Nullable String ingested) {
        JsonNode packageNodes = samples.path("packages");
        List<String> packages = new ArrayList<>();
        for (JsonNode packageNode : packageNodes) {
            packages.add(packageNode.asText());
        }

        List<int[]> files = new ArrayList<>();
        Map<String, ImportLayoutStyle> ownLayouts = new HashMap<>();
        Map<String, String> ownLayoutByImports = new HashMap<>();
        Map<String, Integer> filesByOwnLayout = new HashMap<>();
        for (JsonNode imports : samples.path("importsBySourceFile")) {
            if (imports.size() == 0) {
                continue;
            }
            int[] encoded = new int[imports.size()];
            for (int i = 0; i < encoded.length; i++) {
                encoded[i] = imports.get(i).asInt();
            }
            files.add(encoded);
            String own = ownLayoutByImports.computeIfAbsent(imports.toString(), k -> {
                ImportLayoutStyle style = layoutOf(packageNodes, imports);
                if (style == null) {
                    return "";
                }
                String signature = layoutSignature(style);
                ownLayouts.putIfAbsent(signature, style);
                return signature;
            });
            if (!own.isEmpty()) {
                filesByOwnLayout.merge(own, 1, Integer::sum);
            }
        }
        if (files.isEmpty()) {
            return null;
        }

        String chosenSignature = layoutSignature(chosen);
        ImportLayoutStyle intelliJ = IntelliJ.importLayout();
        String intelliJSignature = layoutSignature(intelliJ);
        Map<String, ImportLayoutStyle> candidates = new LinkedHashMap<>();
        candidates.put(chosenSignature, chosen);
        candidates.putIfAbsent(intelliJSignature, intelliJ);
        filesByOwnLayout.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .limit(10)
                .forEach(e -> candidates.putIfAbsent(e.getKey(), ownLayouts.get(e.getKey())));

        Map<String, Integer> conforming = new LinkedHashMap<>();
        candidates.forEach((signature, style) -> {
            LayoutConformance conformance = new LayoutConformance(style.getLayout(), packages);
            int count = 0;
            for (int[] imports : files) {
                if (conformance.conforms(imports)) {
                    count++;
                }
            }
            conforming.put(signature, count);
        });

        List<Map.Entry<String, Integer>> ranked = new ArrayList<>(conforming.entrySet());
        ranked.sort(Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()));
        Map.Entry<String, Integer> best = ranked.get(0);
        String distribution = ranked.stream()
                .limit(6)
                .map(e -> e.getKey() + (e.getKey().equals(chosenSignature) ? " [chosen]" : "") +
                          (e.getKey().equals(intelliJSignature) ? " [IntelliJ]" : "") + ": " + e.getValue() + " files")
                .collect(joining("; "));
        return new AutodetectedStyleVotes.Row(
                IMPORT_LAYOUT,
                chosenSignature,
                ingested,
                Tally.percent(conforming.get(chosenSignature), files.size()),
                files.size(),
                conforming.get(chosenSignature),
                best.getKey(),
                Tally.percent(best.getValue(), files.size()),
                null,
                0,
                distribution);
    }

    private static @Nullable ImportLayoutStyle layoutOf(JsonNode packages, JsonNode imports) {
        ObjectNode samples = MAPPER.createObjectNode();
        samples.set("packages", packages);
        samples.set("importsBySourceFile", MAPPER.createArrayNode().add(imports));
        ObjectNode detector = MAPPER.createObjectNode();
        detector.set("importLayoutSamples", samples);
        try {
            return MAPPER.treeToValue(detector, Autodetect.Detector.class).getImportLayoutStyle();
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    /// Whether a file's imports already sit in a layout's block order, with a blank line exactly where the layout
    /// separates two blocks. Sorting within a block is the same under every layout, so it is not compared.
    private static class LayoutConformance {
        private final List<ImportLayoutStyle.Block> layout;
        private final List<String> packages;
        private final Map<Integer, Integer> blockByPackageAndStatic = new HashMap<>();

        LayoutConformance(List<ImportLayoutStyle.Block> layout, List<String> packages) {
            this.layout = layout;
            this.packages = packages;
        }

        boolean conforms(int[] imports) {
            int previous = -1;
            for (int i = 0; i < imports.length; i++) {
                int block = blockOf(imports[i] >>> 1);
                if (block < 0 || block < previous) {
                    return false;
                }
                if (i > 0) {
                    boolean blankLineBefore = (imports[i] & 1) != 0;
                    if (blankLineBefore != (block != previous && blankLineBetween(previous, block))) {
                        return false;
                    }
                }
                previous = block;
            }
            return true;
        }

        private int blockOf(int packageAndStatic) {
            return blockByPackageAndStatic.computeIfAbsent(packageAndStatic, key -> {
                String typeName = packages.get(key >>> 1) + ".T";
                boolean statik = (key & 1) != 0;
                for (int i = 0; i < layout.size(); i++) {
                    ImportLayoutStyle.Block block = layout.get(i);
                    if (block instanceof ImportLayoutStyle.Block.ImportPackage &&
                        !(block instanceof ImportLayoutStyle.Block.AllOthers)) {
                        ImportLayoutStyle.Block.ImportPackage importPackage = (ImportLayoutStyle.Block.ImportPackage) block;
                        if (importPackage.isStatic() == statik && importPackage.getPackageWildcard().matcher(typeName).matches()) {
                            return i;
                        }
                    }
                }
                for (int i = 0; i < layout.size(); i++) {
                    ImportLayoutStyle.Block block = layout.get(i);
                    if (block instanceof ImportLayoutStyle.Block.AllOthers) {
                        ImportLayoutStyle.Block.AllOthers allOthers = (ImportLayoutStyle.Block.AllOthers) block;
                        if (allOthers.isInflow() || allOthers.isStatic() == statik) {
                            return i;
                        }
                    }
                }
                return -1;
            });
        }

        private boolean blankLineBetween(int from, int to) {
            for (int i = from + 1; i < to; i++) {
                if (layout.get(i) instanceof ImportLayoutStyle.Block.BlankLines) {
                    return true;
                }
            }
            return false;
        }
    }

    private static String chosenValue(String setting, Autodetect chosen, JsonNode repository) {
        String fromStyle = styleValue(setting, chosen);
        if (fromStyle != null) {
            return fromStyle;
        }
        if (ALIGN_MULTILINE.equals(setting)) {
            JsonNode wrapping = repository.path("wrappingAndBracesStatistics");
            return wrapping.path("multilineAlignedToFirstArgument").asLong() >=
                   wrapping.path("multilineNotAlignedToFirstArgument").asLong() ? YES : NO;
        }
        String[] statistic = setting.split("\\.", 2);
        long net = repository.path("spaces".equals(statistic[0]) ? "spacesStatistics" : "wrappingAndBracesStatistics")
                .path(statistic[1]).asLong();
        return net > 0 ? YES : net < 0 ? NO : DEFAULT;
    }

    private static @Nullable String styleValue(String setting, NamedStyles styles) {
        switch (setting) {
            case LINE_ENDINGS: {
                GeneralFormatStyle style = NamedStyles.merge(GeneralFormatStyle.class, Collections.singletonList(styles));
                return style == null ? null : style.isUseCRLFNewLines() ? "CRLF" : "LF";
            }
            case USE_TABS:
            case INDENT_SIZE:
            case CONTINUATION_INDENT: {
                TabsAndIndentsStyle style = NamedStyles.merge(TabsAndIndentsStyle.class, Collections.singletonList(styles));
                if (style == null) {
                    return null;
                }
                return USE_TABS.equals(setting) ? (style.getUseTabCharacter() ? YES : NO) :
                        INDENT_SIZE.equals(setting) ? String.valueOf(style.getIndentSize()) : continuationInIndents(style);
            }
            case IMPORT_LAYOUT:
            case CLASS_STAR_IMPORT:
            case NAME_STAR_IMPORT: {
                ImportLayoutStyle style = NamedStyles.merge(ImportLayoutStyle.class, Collections.singletonList(styles));
                if (style == null) {
                    return null;
                }
                return IMPORT_LAYOUT.equals(setting) ? layoutSignature(style) :
                        String.valueOf(CLASS_STAR_IMPORT.equals(setting) ?
                                style.getClassCountToUseStarImport() : style.getNameCountToUseStarImport());
            }
            default:
                return null;
        }
    }

    /// Continuation indents are counted in columns at the detected tab size, so they are compared as a multiple of
    /// the indent: 8 columns at an indent of 4 and 4 columns at an indent of 2 both continue by two tabs.
    private static String continuationInIndents(TabsAndIndentsStyle style) {
        double indents = style.getContinuationIndent() / (double) Math.max(1, style.getIndentSize());
        return indents == Math.rint(indents) ? String.valueOf((long) indents) : String.valueOf(Math.round(indents * 10) / 10.0);
    }

    private static String layoutSignature(ImportLayoutStyle style) {
        return style.getLayout().stream().map(Object::toString).collect(joining(" | "));
    }

    public static class Accumulator {
        private final Autodetect.Detector repository = Autodetect.detector();
        private int sampledFiles;
        private final Map<String, Tally> tallies = new TreeMap<>();
        private @Nullable Autodetect ingested;

        void sample(J.CompilationUnit cu) {
            Autodetect.Detector file = Autodetect.detector();
            file.sample(cu);
            repository.merge(file);
            String path = cu.getSourcePath().toString();
            sampledFiles++;
            if (ingested == null) {
                ingested = cu.getMarkers().findFirst(Autodetect.class).orElse(null);
            }

            JsonNode statistics = MAPPER.valueToTree(file);
            tallyLineEndings(path, statistics.path("generalFormatStatistics"));
            tallyNetVotes(path, "spaces.", statistics.path("spacesStatistics"));
            tallyNetVotes(path, "wrapping.", statistics.path("wrappingAndBracesStatistics"));
            tallyAlignment(path, statistics.path("wrappingAndBracesStatistics"));
            tallyIndentation(path, statistics.path("indentStatistics"), file);
            tallyStarImports(path, statistics.path("importLayoutSamples"));
        }

        private Tally tally(String setting) {
            return tallies.computeIfAbsent(setting, s -> new Tally());
        }

        private void tallyLineEndings(String path, JsonNode general) {
            long lf = general.path("linesWithLFNewLines").asLong();
            long crlf = general.path("linesWithCRLFNewLines").asLong();
            tally(LINE_ENDINGS).add(path, occurrences("LF", lf, "CRLF", crlf), crlf > lf ? "CRLF" : "LF");
        }

        private void tallyNetVotes(String path, String prefix, JsonNode statistics) {
            Iterator<Map.Entry<String, JsonNode>> fields = statistics.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (!field.getValue().isNumber() || field.getKey().startsWith("multiline")) {
                    continue;
                }
                long net = field.getValue().asLong();
                if (net != 0) {
                    String vote = net > 0 ? YES : NO;
                    tally(prefix + field.getKey()).add(path, singletonMap(vote, Math.abs(net)), vote);
                }
            }
        }

        private void tallyAlignment(String path, JsonNode wrapping) {
            long aligned = wrapping.path("multilineAlignedToFirstArgument").asLong();
            long notAligned = wrapping.path("multilineNotAlignedToFirstArgument").asLong();
            tally(ALIGN_MULTILINE).add(path, occurrences(YES, aligned, NO, notAligned), aligned >= notAligned ? YES : NO);
        }

        private void tallyIndentation(String path, JsonNode indent, Autodetect.Detector file) {
            long depth = indent.path("accumulateDepthCount").asLong();
            long tabs = 0;
            for (JsonNode row : indent.path("tabIndentFrequencies")) {
                tabs += row.get(2).asLong() * row.get(3).asLong();
            }
            if (depth > 0) {
                tally(USE_TABS).add(path, occurrences(YES, tabs, NO, Math.max(0, depth - tabs)),
                        tabs / (double) depth >= 0.5 ? YES : NO);
            }

            Map<Integer, Long> sizes = new HashMap<>();
            for (JsonNode row : indent.path("deltaSpaceIndentFrequencies")) {
                long rowDepth = row.get(0).asLong();
                if (rowDepth > 0) {
                    sizes.merge((int) Math.round(row.get(2).asLong() / (double) rowDepth), row.get(3).asLong(), Long::sum);
                }
            }
            if (!sizes.isEmpty()) {
                Map<String, Long> bySize = new HashMap<>();
                sizes.forEach((size, count) -> bySize.put(String.valueOf(size), count));
                tally(INDENT_SIZE).add(path, bySize, String.valueOf(mostFrequentThenSmallest(sizes)));
            }

            long continuations = 0;
            for (String statistic : Arrays.asList("spaceContinuationIndentFrequencies", "tabContinuationIndentFrequencies")) {
                for (JsonNode row : indent.path(statistic)) {
                    continuations += row.get(3).asLong();
                }
            }
            if (continuations > 0) {
                String continuationIndent = continuationInIndents(file.getTabsAndIndentsStyle());
                tally(CONTINUATION_INDENT).add(path, singletonMap(continuationIndent, continuations), continuationIndent);
            }
        }

        private void tallyStarImports(String path, JsonNode imports) {
            int classes = imports.path("minimumFoldedImports").asInt(Integer.MAX_VALUE);
            if (classes != Integer.MAX_VALUE) {
                String threshold = String.valueOf(Math.max(classes, 5));
                tally(CLASS_STAR_IMPORT).onePerFile().add(path, singletonMap(threshold, 1L), threshold);
            }
            int names = imports.path("minimumFoldedStaticImports").asInt(Integer.MAX_VALUE);
            if (names != Integer.MAX_VALUE) {
                String threshold = String.valueOf(Math.max(names, 3));
                tally(NAME_STAR_IMPORT).onePerFile().add(path, singletonMap(threshold, 1L), threshold);
            }
        }

        private static Map<String, Long> occurrences(String first, long firstCount, String second, long secondCount) {
            Map<String, Long> occurrences = new LinkedHashMap<>();
            occurrences.put(first, firstCount);
            occurrences.put(second, secondCount);
            return occurrences;
        }

        private static int mostFrequentThenSmallest(Map<Integer, Long> counts) {
            return counts.entrySet().stream()
                    .max(Map.Entry.<Integer, Long>comparingByValue()
                            .thenComparing(Map.Entry.<Integer, Long>comparingByKey().reversed()))
                    .map(Map.Entry::getKey)
                    .orElseThrow(IllegalStateException::new);
        }
    }

    private static class Tally {
        private final Map<String, Long> occurrences = new HashMap<>();
        private final Map<String, Integer> files = new HashMap<>();
        private long total;
        private int filesWithEvidence;
        private @Nullable String topFile;
        private long topFileOccurrences;
        private boolean onePerFile;

        Tally onePerFile() {
            onePerFile = true;
            return this;
        }

        void add(String path, Map<String, Long> fileOccurrences, String fileChoice) {
            long fileTotal = 0;
            for (Map.Entry<String, Long> entry : fileOccurrences.entrySet()) {
                if (entry.getValue() > 0) {
                    occurrences.merge(entry.getKey(), entry.getValue(), Long::sum);
                    fileTotal += entry.getValue();
                }
            }
            if (fileTotal == 0) {
                return;
            }
            total += fileTotal;
            filesWithEvidence++;
            files.merge(fileChoice, 1, Integer::sum);
            if (fileTotal > topFileOccurrences) {
                topFile = path;
                topFileOccurrences = fileTotal;
            }
        }

        AutodetectedStyleVotes.Row toRow(String setting, String chosen, @Nullable String ingested) {
            String fileMajority = files.entrySet().stream()
                    .max(Map.Entry.<String, Integer>comparingByValue()
                            .thenComparing(Map.Entry.<String, Integer>comparingByKey().reversed()))
                    .map(Map.Entry::getKey)
                    .orElse(null);
            String distribution = occurrences.entrySet().stream()
                    .sorted(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                    .limit(6)
                    .map(e -> e.getKey() + ": " + e.getValue() + " (" + files.getOrDefault(e.getKey(), 0) + " files)")
                    .collect(joining("; "));
            return new AutodetectedStyleVotes.Row(
                    setting,
                    chosen,
                    ingested,
                    percent(occurrences.getOrDefault(chosen, 0L), total),
                    filesWithEvidence,
                    files.getOrDefault(chosen, 0),
                    fileMajority,
                    fileMajority == null ? 0 : percent(files.get(fileMajority), filesWithEvidence),
                    onePerFile ? null : topFile,
                    onePerFile ? 0 : percent(topFileOccurrences, total),
                    distribution);
        }

        static double percent(long part, long whole) {
            return whole == 0 ? 0 : Math.round(1000.0 * part / whole) / 10.0;
        }
    }
}
