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
package org.openrewrite.golang;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Parser;
import org.openrewrite.SourceFile;
import org.openrewrite.golang.internal.GoExecutor;
import org.openrewrite.golang.rpc.GoRewriteRpc;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * How much of a source the host build configuration excludes is attributed.
 * <p>
 * A build constraint decides which files belong to a package, and a parse can only type-check the
 * files one configuration selects. The others are still parsed, so a recipe reaches their syntax,
 * and this records how much type information it finds there — which is what decides whether a
 * type-directed recipe can act on the half of a repository the current configuration excludes.
 */
@EnabledIf("org.openrewrite.golang.BuildConstrainedAttributionTest#goIsAvailable")
class BuildConstrainedAttributionTest {

    private static final Path CASE = Paths.get(
            "src/test/resources/testdata/cross-package-conformance/build-constrained-declarations");

    @BeforeAll
    static void startEngine() throws Exception {
        BundledEngine.use();
    }

    @AfterAll
    static void stopEngine() {
        GoRewriteRpc.shutdownCurrent();
    }

    @SuppressWarnings("unused")
    static boolean goIsAvailable() {
        return GoExecutor.GO.find() != null;
    }

    @Test
    void aSourceTheConfigurationExcludesIsParsedWithNoTypeAtAll() throws IOException {
        String goMod = Files.readString(CASE.resolve("go.mod"));
        List<Parser.Input> inputs = new ArrayList<>();
        try (Stream<Path> listing = Files.list(CASE)) {
            for (Path file : listing.filter(p -> p.getFileName().toString().endsWith(".go"))
                    .sorted(Comparator.comparing(Path::toString)).toList()) {
                inputs.add(new Parser.Input(file, () -> read(file)));
            }
        }

        Map<String, String> attribution = new LinkedHashMap<>();
        GolangParser.builder()
                .module("example.com/shop")
                .goMod(goMod)
                .build()
                .parseInputs(inputs, CASE, new InMemoryExecutionContext())
                .forEach(sf -> attribution.put(sf.getSourcePath().getFileName().toString(), typed(sf)));

        assertThat(attribution.keySet())
                .as("every file is parsed, whichever configuration selects it")
                .contains("common.go", "backend_windows.go", "backend_other.go");

        // The constrained pair declares the same type two ways, so one of them is what this host's
        // configuration selected and the other is what a recipe reaches on a host that excludes it.
        String selected = System.getProperty("os.name").startsWith("Windows") ?
                "backend_windows.go" : "backend_other.go";
        String excluded = selected.equals("backend_windows.go") ?
                "backend_other.go" : "backend_windows.go";

        assertThat(typedCount(attribution.get(selected)))
                .as("the file the configuration selected is attributed: %s", attribution)
                .isGreaterThan(0);

        // The excluded source is reached by a recipe in full and carries nothing to act on: not a
        // wrong type for any of its identifiers, no type for any of them. A type-directed recipe
        // therefore passes over whichever half of a cross-platform package this host excludes, and
        // reports no reason for having done so.
        assertThat(typedCount(attribution.get(excluded)))
                .as("a source the configuration excludes carries no type at all"
                    + "%n  %-20s %s  (selected here)%n  %-20s %s  (excluded here)",
                        selected, attribution.get(selected), excluded, attribution.get(excluded))
                .isZero();
    }

    /**
     * @return How many of a source's identifiers carry a type, over how many there are.
     */
    private static String typed(SourceFile sf) {
        AtomicInteger withType = new AtomicInteger();
        AtomicInteger total = new AtomicInteger();
        new GolangVisitor<Integer>() {
            @Override
            public J visitIdentifier(J.Identifier ident, Integer p) {
                total.incrementAndGet();
                JavaType type = ident.getType();
                if (type != null && !(type instanceof JavaType.Unknown)) {
                    withType.incrementAndGet();
                }
                return super.visitIdentifier(ident, p);
            }
        }.visit(sf, 0);
        return withType.get() + "/" + total.get();
    }

    private static int typedCount(@org.jspecify.annotations.Nullable String ratio) {
        return ratio == null ? -1 : Integer.parseInt(ratio.substring(0, ratio.indexOf('/')));
    }

    private static InputStream read(Path path) {
        try {
            return Files.newInputStream(path);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
