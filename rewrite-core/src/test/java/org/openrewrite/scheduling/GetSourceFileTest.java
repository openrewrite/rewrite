/*
 * Copyright 2027 the original author or authors.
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
package org.openrewrite.scheduling;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.openrewrite.*;
import org.openrewrite.internal.InMemoryLargeSourceSet;
import org.openrewrite.text.PlainText;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;

class GetSourceFileTest {

    @Test
    void readsAnotherFileInEveryPhase() {
        assertThat(run(1, "a.txt", "b.txt")).containsExactly(
          "1 scan a.txt: a.txt=a b.txt=b new.txt=null",
          "1 scan b.txt: a.txt=a b.txt=b new.txt=null",
          "1 generate: a.txt=a b.txt=b new.txt=null",
          // By now a.txt has been edited and new.txt generated
          "1 edit a.txt: a.txt=a b.txt=b new.txt=null",
          "1 edit b.txt: a.txt=a b.txt=b new.txt=null",
          "1 edit new.txt: a.txt=a b.txt=b new.txt=null"
        );
    }

    @Test
    void readsWhatEarlierCyclesLeft() {
        assertThat(run(2, "a.txt", "b.txt"))
          .filteredOn(read -> read.startsWith("2 edit"))
          .containsExactly(
            "2 edit a.txt: a.txt=a1 b.txt=b1 new.txt=new1",
            "2 edit b.txt: a.txt=a1 b.txt=b1 new.txt=new1",
            "2 edit new.txt: a.txt=a1 b.txt=b1 new.txt=new1"
          );
    }

    @Test
    void noFileThatAnEarlierCycleDeleted() {
        assertThat(run(2, "a.txt", "delete.txt", "b.txt"))
          .filteredOn(read -> read.startsWith("2 generate") || read.startsWith("1 edit b"))
          .containsExactly(
            "1 edit b.txt: a.txt=a b.txt=b delete.txt=delete new.txt=null",
            "2 generate: a.txt=a1 b.txt=b1 delete.txt=null new.txt=new1"
          );
    }

    private static List<String> run(int cycles, String... paths) {
        List<SourceFile> files = new ArrayList<>();
        for (String path : paths) {
            files.add(PlainText.builder().sourcePath(Paths.get(path)).text(path.replace(".txt", "")).build());
        }
        List<Path> asked = new ArrayList<>(files.stream().map(SourceFile::getSourcePath).sorted().toList());
        asked.add(Paths.get("new.txt"));
        List<String> reads = new ArrayList<>();
        InMemoryExecutionContext ctx = new InMemoryExecutionContext(t -> {
            throw new AssertionError(t);
        });
        new ReadsOthers(asked, reads).run(new InMemoryLargeSourceSet(files), ctx, cycles, cycles);
        return reads;
    }

    @EqualsAndHashCode(callSuper = false)
    @Value
    private static class ReadsOthers extends ScanningRecipe<List<String>> {
        @Getter
        String displayName = "Read other files";

        @Getter
        String description = "Records what it reads, then edits, generates and deletes files.";

        List<Path> asked;
        List<String> reads;

        @Override
        public List<String> getInitialValue(ExecutionContext ctx) {
            return reads;
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getScanner(List<String> acc) {
            return new TreeVisitor<>() {
                @Override
                public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                    if (tree instanceof SourceFile file) {
                        read("scan " + file.getSourcePath(), ctx);
                    }
                    return tree;
                }
            };
        }

        @Override
        public Collection<? extends SourceFile> generate(List<String> acc, ExecutionContext ctx) {
            read("generate", ctx);
            return ctx.getCycle() > 1 ? List.of() : singletonList(PlainText.builder().sourcePath(Paths.get("new.txt")).text("new").build());
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor(List<String> acc) {
            return new TreeVisitor<>() {
                @Override
                public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                    if (!(tree instanceof PlainText file)) {
                        return tree;
                    }
                    read("edit " + file.getSourcePath(), ctx);
                    return file.getSourcePath().endsWith("delete.txt") ? null : file.withText(file.getText() + ctx.getCycle());
                }
            };
        }

        private void read(String phase, ExecutionContext ctx) {
            StringBuilder line = new StringBuilder(ctx.getCycle() + " " + phase + ":");
            for (Path path : asked) {
                SourceFile file = ctx.getCycleDetails().getSourceFile(path);
                line.append(' ').append(path).append('=').append(file == null ? null : file.printAll());
            }
            reads.add(line.toString());
        }
    }
}
