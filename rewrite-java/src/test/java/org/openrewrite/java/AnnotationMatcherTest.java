/*
 * Copyright 2025 the original author or authors.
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
package org.openrewrite.java;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JContainer;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.test.RewriteTest;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.openrewrite.java.Assertions.java;

class AnnotationMatcherTest implements RewriteTest {

    @Nested
    class Whitespace {
        @Test
        void spacesAroundEquals() {
            var matcher = new AnnotationMatcher("@java.lang.SuppressWarnings(value = \"foo\")");
            rewriteRun(
              java(
                """
                  class Test {
                      @SuppressWarnings(value = "foo")
                      void method() {
                      }
                  }
                  """,
                spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<Integer>() {
                    @Override
                    public J.Annotation visitAnnotation(J.Annotation annotation, Integer p) {
                        assertThat(matcher.matches(annotation)).isTrue();
                        return annotation;
                    }
                }.visit(cu, 0))
              )
            );
        }

        @Test
        void spacesAroundDots() {
            var matcher = new AnnotationMatcher("@ java .lang. SuppressWarnings");
            rewriteRun(
              java(
                """
                  class Test {
                      @SuppressWarnings("foo")
                      void method() {
                      }
                  }
                  """,
                spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<Integer>() {
                    @Override
                    public J.Annotation visitAnnotation(J.Annotation annotation, Integer p) {
                        assertThat(matcher.matches(annotation)).isTrue();
                        return annotation;
                    }
                }.visit(cu, 0))
              )
            );
        }
    }

    @Test
    void failsToParse() {
        assertThatThrownBy(() -> new AnnotationMatcher("@foo|bar"))
          .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void dotNetGenericAttributeIsNamedWithItsArity() {
        var matcher = new AnnotationMatcher("@N.GenAttribute`1");
        assertThat(matcher.getAnnotationName()).isEqualTo("N.GenAttribute`1");
        assertThat(matcher.matchesAnnotationOrMetaAnnotation(JavaType.ShallowClass.build("N.GenAttribute`1"))).isTrue();
        assertThat(matcher.matchesAnnotationOrMetaAnnotation(JavaType.ShallowClass.build("N.GenAttribute"))).isFalse();
        assertThat(new AnnotationMatcher("@N.GenAttribute")
          .matchesAnnotationOrMetaAnnotation(JavaType.ShallowClass.build("N.GenAttribute`1"))).isFalse();
    }

    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
      @Foo(value = "unused", name = "x")        | true
      @Foo(name = "x", value = "unused")        | true
      @Foo(name = "x", value = {"a", "unused"}) | true
      @Foo(name = "x", value = "other")         | false
      @Foo(name = "unused", value = "other")    | false
      @Foo(name = "unused")                     | false
      @Foo()                                    | false
      """)
    @ParameterizedTest
    void singleValuePatternChecksEveryArgument(String annotation, boolean expected) {
        assertThat(new AnnotationMatcher("@Foo(\"unused\")").matches(parseAnnotation(annotation))).isEqualTo(expected);
    }

    @Test
    void singleValuePatternMatchesAnnotationWithoutArguments() {
        var matcher = new AnnotationMatcher("@Foo(\"unused\")");
        J.Annotation annotation = parseAnnotation("@Foo");
        assertThat(annotation.getArguments()).isNull();
        assertThat(matcher.matches(annotation)).isTrue();

        J.Annotation emptyArguments = annotation.getPadding().withArguments(JContainer.empty());
        assertThat(emptyArguments.getArguments()).isEmpty();
        assertThat(matcher.matches(emptyArguments)).isTrue();
    }

    private J.Annotation parseAnnotation(String annotation) {
        List<J.Annotation> annotations = new ArrayList<>();
        rewriteRun(
          java(
            """
              @interface Foo {
                  String name() default "";
                  String[] value() default {};
              }
              """
          ),
          java(
            annotation + "\nclass Test {\n}\n",
            spec -> spec.afterRecipe(cu -> annotations.addAll(cu.getClasses().getFirst().getLeadingAnnotations()))
          )
        );
        return annotations.getFirst();
    }
}
