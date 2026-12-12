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
package org.openrewrite.xml;

import org.junit.jupiter.api.Test;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.xml.tree.Xml;

import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.xml.Assertions.html;
import static org.openrewrite.xml.Assertions.xml;

@SuppressWarnings("CheckTagEmptyBody")
class SemanticallyEqualTest implements RewriteTest {

    @Test
    void attributeOrderDoesntAffectSemanticEquality() {
        rewriteRun(
          semanticallyEqual(true),
          xml("<foo fizz='fizz' buzz=\"buzz\"></foo>"),
          xml("<foo buzz=\"buzz\" fizz=\"fizz\"></foo>")
        );
    }

    @Test
    void tagContentsAreConsidered() {
        rewriteRun(
          semanticallyEqual(false),
          xml("<foo>foo</foo>"),
          xml("<foo>bar</foo>")
        );
    }

    @Test
    void attributesWithDifferentValuesAreNotEqual() {
        rewriteRun(
          semanticallyEqual(false),
          xml("<foo fizz='fizz' buzz=\"bang\"></foo>"),
          xml("<foo fizz=\"fizz\" buzz=\"buzz\" ></foo>")
        );
    }

    @Test
    void selfClosingTagIsEquivalentToEmptyTag() {
        rewriteRun(
          semanticallyEqual(true),
          xml("<foo></foo>"),
          xml("<foo/>")
        );
    }

    @Test
    void nestedTagsAreConsideredForEqualityAndFormattingDoesntMatter() {
        rewriteRun(
          semanticallyEqual(true),
          xml(
            """
              <foo>
                  <bar>
                      <baz>hello</baz>
                      <bing/>
                  </bar>
              </foo>
              """
          ),
          xml(
            """
              <foo><bar>
                      <baz>hello</baz>
                      <bing/>
                  </bar></foo>
              """
          )
        );
    }

    @Test
    void commentsInOrAroundTagsDontMatter() {
        rewriteRun(
          semanticallyEqual(true),
          xml(
            """
              <foo>
                  <bar>bing</bar>
              </foo>
              """
          ),
          xml(
            """
              <!-- foo -->
              <foo>
                  <!-- bar -->
                  <bar><!-- bing -->bing<!-- bing --></bar>
              </foo>
              """
          )
        );
    }

    @Test
    void differentTagsSameContent() {
        rewriteRun(
          semanticallyEqual(false),
          xml(
            """
              <tasks>
                <delete file="erewhon" />
              </tasks>
              """
          ),
          xml(
            """
              <target>
                <delete file="erewhon" />
              </target>
              """
          )
        );
    }

    @Test
    void differentChildTagSameContent() {
        rewriteRun(
          semanticallyEqual(false),
          xml(
            """
              <configuration>
                <tasks>
                  <delete file="erewhon" />
                </tasks>
              </configuration>
              """
          ),
          xml(
            """
              <configuration>
                <target>
                  <delete file="erewhon" />
                </target>
              </configuration>
              """
          )
        );
    }

    @Test
    void nullIsNotEqualToNonNull() {
        rewriteRun(
          spec -> spec.beforeRecipe(sources -> {
              Xml xml = (Xml) sources.getFirst();
              assertThat(SemanticallyEqual.areEqual(null, xml)).isFalse();
              assertThat(SemanticallyEqual.areEqual(xml, null)).isFalse();
          }),
          xml("<foo></foo>")
        );
    }

    @Test
    void nullIsEqualToNull() {
        assertThat(SemanticallyEqual.areEqual(null, null)).isTrue();
    }

    @Test
    void elementsBeforeTheRootOfAPageAreConsidered() {
        rewriteRun(
          semanticallyEqual(false),
          html("<b>A</b><i>B</i>"),
          html("<b>C</b><i>B</i>")
        );
    }

    @Test
    void commentsBeforeTheRootOfAPageAreIgnored() {
        rewriteRun(
          semanticallyEqual(true),
          html("<b>A</b><!-- one --><i>B</i>"),
          html("<b>A</b><i>B</i>")
        );
    }

    private static Consumer<RecipeSpec> semanticallyEqual(boolean isEqual) {
        return spec -> spec.beforeRecipe(sources ->
          assertThat(SemanticallyEqual.areEqual((Xml) sources.getFirst(), (Xml) sources.get(1))).isEqualTo(isEqual));
    }
}
