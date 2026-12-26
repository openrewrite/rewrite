/*
 * Copyright 2023 the original author or authors.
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
package org.openrewrite.kotlin;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openrewrite.java.AnnotationMatcher;
import org.openrewrite.java.tree.J;
import org.openrewrite.test.RewriteTest;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.kotlin.Assertions.kotlin;

class AnnotationMatcherTest implements RewriteTest {

    @Test
    void matchAnnotation() {
        rewriteRun(
          kotlin(
            """
              @Deprecated("")
              class A
              """,
                spec -> spec.afterRecipe(cu -> {
                    var found = new AtomicBoolean(false);
                    var matcher = new AnnotationMatcher("@kotlin.Deprecated");
                    new KotlinIsoVisitor<AtomicBoolean>() {
                        @Override
                        public J.Annotation visitAnnotation(J.Annotation annotation, AtomicBoolean atomicBoolean) {
                            if (matcher.matches(annotation)) {
                                found.set(true);
                            }
                            return super.visitAnnotation(annotation, atomicBoolean);
                        }
                    }.visit(cu, found);
                    assertThat(found.get()).isTrue();
                })
          )
        );
    }

    @Test
    void matchClassArgumentWithKotlinSyntax() {
        rewriteRun(
          spec -> spec.parser(KotlinParser.builder().classpath("junit-jupiter-api")),
          kotlin(
            """
              import org.junit.jupiter.api.extension.ExtendWith

              class MyExtension : org.junit.jupiter.api.extension.Extension

              @ExtendWith(MyExtension::class)
              class A
              """,
            spec -> spec.afterRecipe(cu -> {
                var javaStyleMatcher = new AnnotationMatcher("@org.junit.jupiter.api.extension.ExtendWith(MyExtension.class)");
                var foundJavaStyle = getMatcherVisitor(javaStyleMatcher).reduce(cu, new AtomicBoolean(false));
                assertThat(foundJavaStyle.get()).isTrue();

                var kotlinStyleMatcher = new AnnotationMatcher("@org.junit.jupiter.api.extension.ExtendWith(MyExtension::class)");
                var foundKotlinStyle = getMatcherVisitor(kotlinStyleMatcher).reduce(cu, new AtomicBoolean(false));
                assertThat(foundKotlinStyle.get()).isTrue();
            })
          )
        );
    }

    @Test
    void matchJavaClassArgumentWithKotlinSyntax() {
        rewriteRun(
          spec -> spec.parser(KotlinParser.builder().classpath("junit-jupiter-api")),
          kotlin(
            """
              import org.junit.jupiter.api.extension.ExtendWith
              import org.junit.jupiter.api.extension.Extension

              @ExtendWith(Extension::class.java)
              class A
              """,
            spec -> spec.afterRecipe(cu -> {
                var javaStyleMatcher = new AnnotationMatcher("@org.junit.jupiter.api.extension.ExtendWith(org.junit.jupiter.api.extension.Extension.class)");
                var foundJavaStyle = getMatcherVisitor(javaStyleMatcher).reduce(cu, new AtomicBoolean(false));
                assertThat(foundJavaStyle.get()).isTrue();

                var kotlinStyleMatcher = new AnnotationMatcher("@org.junit.jupiter.api.extension.ExtendWith(org.junit.jupiter.api.extension.Extension::class.java)");
                var foundKotlinStyle = getMatcherVisitor(kotlinStyleMatcher).reduce(cu, new AtomicBoolean(false));
                assertThat(foundKotlinStyle.get()).isTrue();
            })
          )
        );
    }

    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
      @Suppress("unused")                     | true
      @Suppress("unused", "UNCHECKED_CAST")   | true
      @Suppress("UNCHECKED_CAST", "unused")   | true
      @Suppress("UNCHECKED_CAST", "RAWTYPES") | false
      @Suppress()                             | false
      """)
    @ParameterizedTest
    void singleValuePatternChecksEveryVarargArgument(String annotation, boolean expected) {
        rewriteRun(
          kotlin(
            annotation + "\nclass A\n",
            spec -> spec.afterRecipe(cu -> {
                var matcher = new AnnotationMatcher("@kotlin.Suppress(\"unused\")");
                var found = getMatcherVisitor(matcher).reduce(cu, new AtomicBoolean(false));
                assertThat(found.get()).isEqualTo(expected);
            })
          )
        );
    }

    @Test
    void singleValuePatternChecksEveryVarargArgumentOfJavaAnnotation() {
        rewriteRun(
          kotlin(
            """
              @SuppressWarnings("rawtypes", "unused")
              class A
              """,
            spec -> spec.afterRecipe(cu -> {
                var matcher = new AnnotationMatcher("@java.lang.SuppressWarnings(\"unused\")");
                var found = getMatcherVisitor(matcher).reduce(cu, new AtomicBoolean(false));
                assertThat(found.get()).isTrue();
            })
          )
        );
    }

    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
      @Foo("unused", "other")                 | true
      @Foo("other", "unused")                 | false
      @Foo("other", name = "unused")          | false
      @Foo(name = "other", value = "unused")  | true
      """)
    @ParameterizedTest
    void singleValuePatternIgnoresOtherPositionalArguments(String annotation, boolean expected) {
        rewriteRun(
          kotlin("annotation class Foo(val value: String, val name: String)"),
          kotlin(
            annotation + "\nclass A\n",
            spec -> spec.afterRecipe(cu -> {
                var matcher = new AnnotationMatcher("@Foo(\"unused\")");
                var found = getMatcherVisitor(matcher).reduce(cu, new AtomicBoolean(false));
                assertThat(found.get()).isEqualTo(expected);
            })
          )
        );
    }

    private KotlinVisitor<AtomicBoolean> getMatcherVisitor(AnnotationMatcher matcher) {
        return new KotlinIsoVisitor<>() {
            @Override
            public J.Annotation visitAnnotation(J.Annotation annotation, AtomicBoolean found) {
                if (matcher.matches(annotation)) {
                    found.set(true);
                }
                return super.visitAnnotation(annotation, found);
            }
        };
    }
}
