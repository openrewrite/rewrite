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
package org.openrewrite.json;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.ParseExceptionResult;
import org.openrewrite.Parser;
import org.openrewrite.SourceFile;
import org.openrewrite.Tree;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.json.format.AutoFormat;
import org.openrewrite.json.style.Autodetect;
import org.openrewrite.json.style.TabsAndIndentsStyle;
import org.openrewrite.json.style.WrappingAndBracesStyle;
import org.openrewrite.json.tree.Json;
import org.openrewrite.json.tree.JsonRightPadded;
import org.openrewrite.json.tree.JsonValue;
import org.openrewrite.json.tree.Space;
import org.openrewrite.style.GeneralFormatStyle;
import org.openrewrite.style.LineWrapSetting;
import org.openrewrite.style.NamedStyles;
import org.openrewrite.style.Style;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.tree.ParseError;

import java.nio.file.Paths;
import java.util.List;

import static java.util.Collections.emptySet;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.json.Assertions.json;

class JsonLinesTest implements RewriteTest {

    private static Json.Document parse(String source) {
        return parse("data.jsonl", source);
    }

    private static Json.Document parse(String fileName, String source) {
        SourceFile sf = new JsonParser().parseInputs(
          List.of(Parser.Input.fromString(Paths.get(fileName), source)), null,
          new InMemoryExecutionContext(t -> {
              throw new AssertionError(t);
          })).findFirst().orElseThrow();
        assertThat(sf).isInstanceOf(Json.Document.class);
        return (Json.Document) sf;
    }

    private static NamedStyles styles(Style... styles) {
        return new NamedStyles(Tree.randomId(), "test", "test", "test", emptySet(), List.of(styles));
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "{\"a\":1}\n{\"a\":2}\n",
      "{\"a\":1}\r\n{\"a\":2}\r\n",
      "{\"a\":1}\n{\"a\":2}",
      "\n\n{\"a\":1}\n\n\n{\"a\":2}\n\n",
      "{\"a\":1} // first\n/* between */\n// whole line\n{\"a\":2} /* trailing */\r\n",
      "[1, 2]\n\"s\"\nnull\n-3\n{}\n",
      "",
      "{\"a\":1} // c\r{\"a\":2}\n",
      "\n// only a comment",
      "{\"a\":1} /* a line break\n */ {\"a\":2}\n"
    })
    void printsBackItsInput(String source) {
        assertThat(parse(source).printAll()).isEqualTo(source);
    }

    @ParameterizedTest
    @ValueSource(strings = {"a.jsonl", "a.ndjson", "a.jsonlines", "a.ldjson", "a.json"})
    void severalValuesParseAsRecords(String fileName) {
        assertThat(new JsonParser().accept(Paths.get(fileName))).isTrue();
        assertThat(parse(fileName, "{}\n{}\n").getValue()).isInstanceOf(Json.Lines.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"a.json", "a.json5", "a.jsonc"})
    void jsonExtensionsParseAsOneValue(String fileName) {
        assertThat(new JsonParser().accept(Paths.get(fileName))).isTrue();
        assertThat(parse(fileName, "// c\n{a: 1,}\n").getValue()).isInstanceOf(Json.JsonObject.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"a.jsonl", "a.json"})
    void recordsStartOnTheirOwnLine(String fileName) {
        SourceFile sf = new JsonParser().parseInputs(
          List.of(Parser.Input.fromString(Paths.get(fileName), "{\"a\":1}\n{\"a\":2} /* c */ {\"a\":3}\n")), null,
          new InMemoryExecutionContext()).findFirst().orElseThrow();
        assertThat(sf).isInstanceOf(ParseError.class);
        assertThat(sf.getMarkers().findFirst(ParseExceptionResult.class).orElseThrow().getMessage())
          .contains("at line 2:16");
    }

    @Test
    void recordAfterEndsWithItsLineBreak() {
        Json.Document doc = parse("{\"a\":1} // c\r\n\r\n[2]\n3");
        assertThat(doc.getValue()).isInstanceOf(Json.Lines.class);
        List<JsonRightPadded<JsonValue>> records = ((Json.Lines) doc.getValue()).getPadding().getRecords();
        assertThat(records.get(0).getAfter().getComments().get(0).getSuffix()).isEqualTo("\r\n");
        assertThat(records.get(1).getElement().getPrefix().getWhitespace()).isEqualTo("\r\n");
        assertThat(records.get(1).getAfter().getWhitespace()).isEqualTo("\n");
        assertThat(records.get(2).getAfter()).isSameAs(Space.EMPTY);

        List<JsonRightPadded<JsonValue>> loneCr = ((Json.Lines) parse("1\r2 // c\r3").getValue()).getPadding().getRecords();
        assertThat(loneCr.get(0).getAfter().getWhitespace()).isEqualTo("\r");
        assertThat(loneCr.get(1).getAfter().getComments().get(0).getSuffix()).isEqualTo("\r");
    }

    @Test
    void addedRecordsGetTheirOwnLine() {
        Json.Document doc = parse("{\"id\": 1} // one\n{\"id\": 2}");
        Json.Document after = (Json.Document) new JsonIsoVisitor<Integer>() {
            @Override
            public Json.Lines visitLines(Json.Lines lines, Integer p) {
                JsonValue added = ((Json.Lines) parse("{\"id\": 0}").getValue()).getRecords().get(0);
                List<JsonValue> records = ListUtils.insert(lines.getRecords(), added, 1);
                return lines.withRecords(ListUtils.concat(records, (JsonValue) added.withId(Tree.randomId())));
            }
        }.visitNonNull(doc, 0);
        assertThat(after.printAll()).isEqualTo("{\"id\": 1} // one\n{\"id\": 0}\n{\"id\": 2}\n{\"id\": 0}\n");
    }

    @Test
    void reorderedRecordsKeepTheirOwnLines() {
        Json.Document doc = parse("{\"id\": 1}\r\n{\"id\": 2}");
        Json.Document after = (Json.Document) new JsonIsoVisitor<Integer>() {
            @Override
            public Json.Lines visitLines(Json.Lines lines, Integer p) {
                return lines.withRecords(List.of(lines.getRecords().get(1), lines.getRecords().get(0)));
            }
        }.visitNonNull(doc, 0);
        assertThat(after.printAll()).isEqualTo("{\"id\": 2}\r\n{\"id\": 1}\r\n");
    }

    @Test
    void changeValueAppliesToEveryRecord() {
        rewriteRun(
          spec -> spec.recipe(new ChangeValue("$.status", "\"done\"")),
          json(
            """
              {"id": 1, "status": "open"}
              {"id": 2, "nested": {"status": "open"}}
              {"id": 3, "status": "open"}
              """,
            """
              {"id": 1, "status": "done"}
              {"id": 2, "nested": {"status": "open"}}
              {"id": 3, "status": "done"}
              """,
            spec -> spec.path("events.jsonl")
          )
        );
    }

    @Test
    void addKeyValueKeepsRecordsOnOneLine() {
        // the missing space after the comma is how AddKeyValue treats any single-line object, in .json files too
        rewriteRun(
          spec -> spec.recipe(new AddKeyValue("$", "v", "{\"x\": [1, 2]}", false)),
          json(
            """
              {"id": 1}
              {"id": 2, "tags": ["a"]}
              """,
            """
              {"id": 1,"v": {"x": [1, 2]}}
              {"id": 2, "tags": ["a"],"v": {"x": [1, 2]}}
              """,
            spec -> spec.path("events.ndjson").markers(styles(WrappingAndBracesStyle.DEFAULT))
          )
        );
    }

    @Test
    void autoFormatLeavesJsonLinesAloneWhateverTheStyle() {
        rewriteRun(
          spec -> spec.recipe(new AutoFormat()),
          json(
            """
              {"id":1,"tags":["a"]}

              {
              "id": 2
              }
              """,
            spec -> spec.path("events.jsonl").markers(styles(
              WrappingAndBracesStyle.DEFAULT, TabsAndIndentsStyle.DEFAULT, new GeneralFormatStyle(true)))
          )
        );
    }

    @Test
    void styleDetectionSkipsJsonLines() {
        Autodetect detected = Autodetect.detector()
          .sample(parse("{\"a\": 1}\n{\"a\": 2}\n{\"a\": 3}\n"))
          .sample(parse("a.json", "{\n  \"a\": 1\n}\n"))
          .build();
        assertThat(detected.getStyle(WrappingAndBracesStyle.class).getWrapObjects()).isEqualTo(LineWrapSetting.WrapAlways);
    }

    @Test
    void recursiveDescentMatchesInEveryRecord() {
        // the space left after the brace is how DeleteKey treats any single-line object, in .json files too
        rewriteRun(
          spec -> spec.recipe(new DeleteKey("$..secret")),
          json(
            """
              {"id": 1, "secret": "x"}
              {"id": 2, "inner": {"secret": "y", "k": 1}}
              """,
            """
              {"id": 1}
              {"id": 2, "inner": { "k": 1}}
              """,
            spec -> spec.path("events.jsonl")
          )
        );
    }

    @Test
    void removingARecordRemovesItsLine() {
        Json.Document doc = parse("{\"id\": 1}\n{\"id\": 2}\n{\"id\": 3}");
        assertThat(dropRecord(doc, "1").printAll()).isEqualTo("{\"id\": 2}\n{\"id\": 3}");
        assertThat(dropRecord(doc, "3").printAll()).isEqualTo("{\"id\": 1}\n{\"id\": 2}\n");
    }

    private static Json.Document dropRecord(Json.Document doc, String id) {
        return (Json.Document) new JsonIsoVisitor<Integer>() {
            @Override
            public Json.Lines visitLines(Json.Lines lines, Integer p) {
                return lines.withRecords(ListUtils.map(lines.getRecords(), r ->
                  r.printTrimmed(getCursor()).equals("{\"id\": " + id + "}") ? null : r));
            }
        }.visitNonNull(doc, 0);
    }
}
