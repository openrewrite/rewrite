/*
 * Copyright 2025 the original author or authors.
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
package org.openrewrite.scala.internal;

import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.ParseWarning;
import org.openrewrite.Parser;
import org.openrewrite.Tree;
import org.openrewrite.scala.ScalaParser;
import org.openrewrite.scheduling.WorkingDirectoryExecutionContextView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;

import java.util.List;

/**
 * Manages the Scala 3 compiler context and provides methods to parse Scala source files.
 * This class delegates to the Scala bridge for compiler interaction.
 */
public class ScalaCompilerContext {
    private static final Logger logger = LoggerFactory.getLogger(ScalaParser.class);

    private final ScalaCompilerBridge bridge;
    private final ExecutionContext executionContext;
    private final boolean logCompilationWarningsAndErrors;
    private final boolean typeAttribution;
    private final List<String> classpathStrings;

    public ScalaCompilerContext(@Nullable Collection<Path> classpath,
                                boolean logCompilationWarningsAndErrors,
                                ExecutionContext executionContext) {
        this(classpath, logCompilationWarningsAndErrors, executionContext, null, true);
    }

    /**
     * @param compilers where {@link #compileAll} takes its compiler from and {@link #release} returns it to,
     *                  or null to compile with a new compiler
     */
    public ScalaCompilerContext(@Nullable Collection<Path> classpath,
                                boolean logCompilationWarningsAndErrors,
                                ExecutionContext executionContext,
                                @Nullable ScalaCompilerCache compilers) {
        this(classpath, logCompilationWarningsAndErrors, executionContext, compilers, true);
    }

    public ScalaCompilerContext(@Nullable Collection<Path> classpath,
                                boolean logCompilationWarningsAndErrors,
                                ExecutionContext executionContext,
                                @Nullable ScalaCompilerCache compilers,
                                boolean typeAttribution) {
        this.executionContext = executionContext;
        this.logCompilationWarningsAndErrors = logCompilationWarningsAndErrors;
        this.typeAttribution = typeAttribution;
        this.bridge = new ScalaCompilerBridge(compilers);

        // Convert classpath paths to strings for the Scala bridge
        if (classpath != null && !classpath.isEmpty()) {
            this.classpathStrings = classpath.stream()
                    .map(Path::toString)
                    .collect(Collectors.toList());
        } else {
            this.classpathStrings = Collections.emptyList();
        }
    }

    /**
     * Parses a single Scala source file and returns its parse result (parse-only, no type checking).
     */
    public ParseResult parse(Parser.Input input) {
        String content = input.getSource(executionContext).readFully();
        String path = input.getPath().toString();

        ScalaParseResult result = bridge.parse(path, content);

        List<ParseWarning> warnings = new ArrayList<>();
        for (int i = 0; i < result.warnings().size(); i++) {
            ScalaWarning w = result.warnings().get(i);
            String formatted = input.getPath() + " at line " + w.line() + ":" + w.column() + " " + w.message();
            warnings.add(new ParseWarning(Tree.randomId(), formatted));
            if (logCompilationWarningsAndErrors) {
                logger.warn(formatted);
            }
        }

        return new ParseResult(result, warnings);
    }

    /**
     * Batch-compiles multiple Scala source files with type checking.
     * Returns a map from path string to ParseResult.
     */
    public Map<String, ParseResult> compileAll(List<Parser.Input> inputs) {
        // Build source entries
        List<SourceEntry> entries = new ArrayList<>();
        Map<String, Parser.Input> inputsByPath = new LinkedHashMap<>();

        for (Parser.Input input : inputs) {
            String content = input.getSource(executionContext).readFully();
            String path = input.getPath().toString();
            entries.add(new SourceEntry(path, content));
            inputsByPath.put(path, input);
        }

        // Convert to Java lists for the bridge
        List<SourceEntry> sourceList = new ArrayList<>(entries);
        List<String> cpList = new ArrayList<>(classpathStrings);

        // Get a working directory for compiler output (.class/.tasty files) only when type-checking.
        String outputDir = null;
        Path ownedTempDir = null;
        if (typeAttribution) {
            try {
                Path root = executionContext.getMessage(WorkingDirectoryExecutionContextView.WORKING_DIRECTORY_ROOT);
                if (root == null) {
                    root = ownedTempDir = Files.createTempDirectory("rewrite-scala");
                }
                outputDir = Files.createDirectories(root.resolve("scala-compiler")).toString();
            } catch (IOException e) {
                outputDir = System.getProperty("java.io.tmpdir");
            }
        }

        try {
            // Batch parse (and optionally type-check)
            Map<String, ScalaParseResult> compiled = bridge.compileAll(sourceList, cpList, outputDir, typeAttribution);

            // Convert to ParseResult map
            Map<String, ParseResult> results = new LinkedHashMap<>();
            for (Map.Entry<String, ScalaParseResult> entry : compiled.entrySet()) {
                String path = entry.getKey();
                ScalaParseResult result = entry.getValue();

                List<ParseWarning> warnings = new ArrayList<>();
                for (int i = 0; i < result.warnings().size(); i++) {
                    ScalaWarning w = result.warnings().get(i);
                    Parser.Input input = inputsByPath.get(path);
                    String location = (input != null ? input.getPath().toString() : path);
                    String formatted = location + " at line " + w.line() + ":" + w.column() + " " + w.message();
                    warnings.add(new ParseWarning(Tree.randomId(), formatted));
                    if (logCompilationWarningsAndErrors) {
                        logger.warn(formatted);
                    }
                }

                results.put(path, new ParseResult(result, warnings));
            }

            return results;
        } finally {
            if (ownedTempDir != null) {
                deleteRecursively(ownedTempDir);
            }
        }
    }

    /**
     * Returns the compiler of {@link #compileAll} for reuse, once no result of it is used any more.
     */
    public void release() {
        bridge.release();
    }

    private static void deleteRecursively(Path path) {
        try {
            if (Files.isDirectory(path)) {
                try (java.util.stream.Stream<Path> children = Files.list(path)) {
                    children.forEach(ScalaCompilerContext::deleteRecursively);
                }
            }
            Files.delete(path);
        } catch (IOException ignore) {
        }
    }

    /**
     * Result of parsing a Scala source file.
     */
    public static class ParseResult {
        private final ScalaParseResult parseResult;
        private final List<ParseWarning> warnings;

        public ParseResult(ScalaParseResult parseResult, List<ParseWarning> warnings) {
            this.parseResult = parseResult;
            this.warnings = warnings;
        }

        public ScalaParseResult getParseResult() {
            return parseResult;
        }

        public List<ParseWarning> getWarnings() {
            return warnings;
        }
    }
}
