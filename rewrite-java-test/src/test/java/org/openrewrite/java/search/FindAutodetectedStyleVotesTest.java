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

import org.junit.jupiter.api.Test;
import org.openrewrite.java.table.AutodetectedStyleVotes.Row;
import org.openrewrite.test.RecipeQualityValidation;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import java.util.List;

import static java.util.stream.Collectors.joining;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.java;

class FindAutodetectedStyleVotesTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new FindAutodetectedStyleVotes())
          // the accumulator keeps one Autodetect.Detector per repository, as the CLI does; its visitors keep no trees
          .recipeQualityValidation(RecipeQualityValidation.builder().lightweightAccumulators(false).build());
    }

    private static Row row(List<Row> rows, String setting) {
        return rows.stream().filter(r -> r.getSetting().equals(setting)).findFirst().orElseThrow();
    }

    @Test
    void oneLargeFileOutvotesSeveralSmallOnes() {
        String bigBody = "  void m() {\n" +
                         "    int a = 0;\n".repeat(20) +
                         "  }\n";
        rewriteRun(
          spec -> spec.dataTable(Row.class, rows -> {
              Row indentSize = row(rows, "tabsAndIndents.indentSize");
              assertThat(indentSize.getChosen()).isEqualTo("2");
              assertThat(indentSize.getFileMajority()).isEqualTo("4");
              assertThat(indentSize.getFilesWithEvidence()).isEqualTo(4);
              assertThat(indentSize.getFilesForChosen()).isEqualTo(1);
              assertThat(indentSize.getTopFile()).isEqualTo("Big.java");
              assertThat(indentSize.getDistribution()).isEqualTo("2: 21 (1 files); 4: 3 (3 files)");
          }),
          java("class Big {\n" + bigBody + "}\n", spec -> spec.path("Big.java")),
          java(
            """
              class A {
                  void m() {
                  }
              }
              """
          ),
          java(
            """
              class B {
                  void m() {
                  }
              }
              """
          ),
          java(
            """
              class C {
                  void m() {
                  }
              }
              """
          )
        );
    }

    @Test
    void importLayoutComesFromTheFileWithTheMostBlocks() {
        rewriteRun(
          spec -> spec.dataTable(Row.class, rows -> {
              Row layout = row(rows, "imports.layout");
              assertThat(layout.getFilesWithEvidence()).isEqualTo(3);
              assertThat(layout.getFilesForChosen()).isEqualTo(1);
              assertThat(layout.getFileMajorityShare()).isEqualTo(66.7);
              assertThat(layout.getChosen()).isNotEqualTo(layout.getFileMajority());
          }),
          java(
            """
              import java.util.List;
              import java.util.Map;

              import javax.annotation.processing.Generated;

              import static java.util.Collections.emptyList;

              class A {
              }
              """
          ),
          java(
            """
              import javax.annotation.processing.Generated;
              import java.util.List;

              class B {
              }
              """
          ),
          java(
            """
              import javax.annotation.processing.Generated;
              import java.util.Set;

              class C {
              }
              """
          )
        );
    }

    @Test
    void reportsEverySettingWithEvidence() {
        rewriteRun(
          spec -> spec.dataTable(Row.class, rows -> assertThat(rows.stream().map(Row::getSetting).collect(joining("\n")))
            .contains("generalFormat.lineEndings", "tabsAndIndents.useTabs", "spaces.beforeIf", "spaces.afterComma")),
          java(
            """
              class A {
                  void m(int a, int b) {
                      if (a > b) {
                          m(a, b);
                      }
                  }
              }
              """
          )
        );
    }
}
