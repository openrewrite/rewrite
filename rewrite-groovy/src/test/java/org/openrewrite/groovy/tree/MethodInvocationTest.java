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
package org.openrewrite.groovy.tree;

import org.junit.jupiter.api.Test;
import org.junitpioneer.jupiter.ExpectedToFail;
import org.openrewrite.Issue;
import org.openrewrite.java.marker.OmitParentheses;
import org.openrewrite.java.tree.J;
import org.openrewrite.test.RewriteTest;

import java.util.ArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.groovy.Assertions.groovy;

class MethodInvocationTest implements RewriteTest {
    @Test
    void gradle() {
        rewriteRun(
          groovy(
            """
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation 'org.hibernate:hibernate-core:3.6.7.Final'
                  api 'com.google.guava:guava:23.0'
                  testImplementation 'junit:junit:4.+'
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4615")
    @Test
    void gradleWithParentheses() {
        rewriteRun(
          groovy(
            """
              plugins {
                  id 'java-library'
              }
              def version = (rootProject.jobName.startsWith('a')) ? "latest.release" : "3.0"
              """
          )
        );
    }

    @Test
    void emptyArgsWithParens() {
        rewriteRun(
          groovy("mavenCentral()")
        );
    }

    @Test
    void closureArgumentOnNumericLiteralReceiver() {
        rewriteRun(
          groovy("50.times { 1 }")
        );
    }

    @Test
    void noParentheses() {
        rewriteRun(
          groovy(
            """
              class SomeObject {}
              def foo(String a, int b, SomeObject c, String d) {}
              foo "a", 3, new SomeObject(), "d"
              """
          )
        );
    }

    @SuppressWarnings("GroovyVariableNotAssigned")
    @Test
    void nullSafeDereference() {
        rewriteRun(
          groovy(
            """
              Map m
              m?.clear()
              """
          )
        );
    }

    @Test
    void mapLiteralFirstArgument() {
        rewriteRun(
          groovy(
            """
              foo(["foo" : "bar"])
              """
          )
        );
    }

    @Test
    void namedArgumentsInDeclaredOrder() {
        rewriteRun(
          groovy(
            """
              def acceptsNamedArguments (Map a, int i) { }
              acceptsNamedArguments(foo: "bar", 1)
              """
          )
        );
    }

    @Test
    void namedArgumentsAfterPositionalArguments() {
        rewriteRun(
          groovy(
            """
              def acceptsNamedArguments (Map a, int i) { }
              acceptsNamedArguments(1, foo: "bar")
              """
          )
        );
    }

    @Test
    void namedArgumentBeforeClosure() {
        rewriteRun(
          groovy(
            """
              def acceptsNamedArguments(Map a, int i, Closure c) {}
              acceptsNamedArguments(1, foo: "bar") { }
              """
          )
        );
    }

    @Test
    void namedArgumentsBeforeClosure() {
        rewriteRun(
          groovy(
            """
              def acceptsNamedArguments(Map a, Closure c) {}
              acceptsNamedArguments(foo: "bar", bar: "baz") { }
              """
          )
        );
    }

    @Test
    void namedArgumentsBetweenPositionalArguments() {
        rewriteRun(
          groovy(
            """
              def acceptsNamedArguments(Map a, int n, int m) { }
              acceptsNamedArguments(1, foo: "bar", 2)
              """
          )
        );
    }

    @Test
    void namedArgumentsAllOverThePlace() {
        rewriteRun(
          groovy(
            """
              def acceptsNamedArguments(Map a, int n, int m) { }
              acceptsNamedArguments(1, foo: "bar", 2, bar: "baz")
              """
          )
        );
    }

    @Test
    void useClassAsArgument() {
        rewriteRun(
          groovy(
            """
              foo(String)
              """
          )
        );
    }

    @Test
    void useClassAsArgumentJavaStyle() {
        rewriteRun(
          groovy(
            """
              foo(String    .class)
              """
          )
        );
    }

    @Test
    void dynamicMethodInvocation() {
        rewriteRun(
          groovy(
            """
              def xMethod() {}
              def prefix = "x"
              "${prefix}Method"()
              """
          )
        );
    }

    @Test
    void tripleQuotedMethodName() {
        rewriteRun(
          groovy(
            """
              def 'foo bar'(int i) { i }
              '''foo bar'''(1)
              """
          )
        );
    }

    @Test
    void staticMethodPointer() {
        rewriteRun(
          groovy(
            """
              Integer.&parseInt
              """
          )
        );
    }

    @Test
    void staticMethodReference() {
        rewriteRun(
          groovy(
            """
              Integer::parseInt
              """
          )
        );
    }

    @Test
    void instanceMethodPointer() {
        rewriteRun(
          groovy(
            """
              ["a", "b", "c"].forEach(System.out.&println)
              """
          )
        );
    }

    @Test
    void instanceMethodReference() {
        rewriteRun(
          groovy(
            """
              ["a", "b", "c"].forEach(System.out::println)
              """
          )
        );
    }

    @Test
    void constructorMethodPointer() {
        rewriteRun(
          groovy(
            """
              ArrayList.&new
              """
          )
        );
    }

    @Test
    void constructorMethodReference() {
        rewriteRun(
          groovy(
            """
              ArrayList::new
              """
          )
        );
    }

    @Test
    void arrayConstructorMethodReference() {
        rewriteRun(
          groovy(
            """
              [1, 2, 3].stream().toArray(Integer[]::new)
              """
          )
        );
    }

    @SuppressWarnings("GroovyAssignabilityCheck")
    @Test
    void closureWithImplicitParameter() {
        rewriteRun(
          groovy(
            """
              def acceptsClosure(Closure cl) {}
              acceptsClosure {
                  println(it)
              }
              """
          )
        );
    }

    @Test
    void closureInObjectInObject() {
        rewriteRun(
          groovy(
            """
              class Test {
                Test child = new Test()
                def acceptsClosure(Closure cl) {}
              }

              new Test().child.acceptsClosure {}
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4116")
    @Test
    void closureWithGString() {
        rewriteRun(
          groovy(
            """
            { x -> "${x.y}" }
            """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4766")
    @Test
    void gradleFileWithMultipleClosuresWithoutParentheses() {
        rewriteRun(
          groovy(
            """
              copySpec {
                  from { 'src/main/webapp' } { exclude "**/*.jpg" }
                  rename '(.+)-staging(.+)', '$1$2'
              }
              """
          )
        );
    }

    @Test
    void multipleClosureArgumentsWithoutParentheses() {
        rewriteRun(
          groovy(
            """
              def foo(Closure a, Closure b, Closure c) {}
              foo {     }    {        } {
              }
              """
          )
        );
    }

    @Test
    void multipleClosureArgumentsWithParentheses() {
        rewriteRun(
          groovy(
            """
              def foo(Closure a, Closure b, Closure c) {}
              foo({ }, { }, {
              })
              """
          )
        );
    }

    @Test
    void multipleArgumentsWithClosuresAndNonClosuresWithoutParentheses() {
        rewriteRun(
          groovy(
            """
              def foo(String a, Closure b, Closure c, String d) {}
              foo "a", { },            {
              }, "d"
              """
          )
        );
    }

    @Test
    void trailingClosures() {
        rewriteRun(
          groovy(
            """
              def foo(String a, int b, String c, Closure d, Closure e, Closure f) {}
              foo("bar", 3, "baz") {       }           { } {}
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1236")
    @SuppressWarnings("GroovyAssignabilityCheck")
    @Test
    void closureWithNamedParameter() {
        rewriteRun(
          groovy(
            """
              def acceptsClosure(Closure cl) {}
              acceptsClosure { foo ->
                  println(foo)
              }
              """
          )
        );
    }

    @Test
    void closureWithNamedParameterAndType() {
        rewriteRun(
          groovy(
            """
              def acceptsClosure(Closure cl) {}
              acceptsClosure { String foo ->
                  println(foo)
              }
              """
          )
        );
    }

    @Test
    void closureArgumentInParens() {
        rewriteRun(
          groovy(
            """
              def acceptsClosure(Closure cl) {}
              acceptsClosure({})
              """
          )
        );
    }

    @Test
    void closureArgumentAfterEmptyParens() {
        rewriteRun(
          groovy(
            """
              def acceptsClosure(Closure cl) {}
              acceptsClosure ( /* () */ ) { /* {} */ }
              """
          )
        );
    }

    @Test
    void closureReturn() {
        rewriteRun(
          groovy(
            """
              foo {
                  return
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4055")
    @Test
    void chainOfMethodInvocations() {
        rewriteRun(
          groovy(
            """
              Micronaut.build(args)
                      .banner(false)
                      .propertySources(PropertySource.of("my-config", [name: "MyApp"]))
                      .environments("prod") // Only prod
                      .overrideConfig("custom-config.yml") // Load custom config
                      .packages("com.company")
                      .mainClass(Application)
                      .start()
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2552")
    @Test
    void closureInvocation() {
        rewriteRun(
          groovy(
            """
              def closure = {}
              closure()
              closure.call()
              """
          )
        );
    }

    @Test
    void staticMethodInvocation() {
        rewriteRun(
          groovy(
            """
              class StringUtils {
                static boolean isEmpty(String value) {
                  return value == null || value.isEmpty()
                }

                static void main(String[] args) {
                  isEmpty("")
                }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4703")
    @Test
    void insideParenthesesSimple() {
        rewriteRun(
          groovy(
            """
              ((a.invoke "b" ))
              """
          )
        );
    }

    @Test
    void lotOfSpacesAroundConstantWithParentheses() {
        rewriteRun(
          groovy(
            """
              (  ( (    "x"         )        ).toString()       )
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4703")
    @Test
    void insideParentheses() {
        rewriteRun(
          groovy(
            """
              static def foo(Map map) {
                  ((map.containsKey("foo"))
                      && ((map.get("foo")).equals("bar")))
              }
              """
          )
        );
    }

    @Test
    void topLevelCallWithoutReceiver() {
        rewriteRun(
          groovy(
            """
              from('timer:groovy?period=1000')
                  .setBody()
                      .constant('Hello Camel K')
                  .setBody()
                      .simple('body - header.RandomValue')
              """
          )
        );
    }

    @Test
    void insideParenthesesWithNewline() {
        rewriteRun(
          groovy(
            """
              static def foo(Map map) {
                  ((
                  map.containsKey("foo"))
                      && ((map.get("foo")).equals("bar")))
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4703")
    @Test
    void insideParenthesesWithoutNewLineAndEscapedMethodName() {
        rewriteRun(
          groovy(
            """
              static def foo(Map someMap) {((((((someMap.get("(bar")))) ).'equals' "baz" )   )      }
              """
          )
        );
    }

    @Test
    void insideFourParenthesesAndEnters() {
        rewriteRun(
          groovy(
            """
              ((((
                something(a)
              ))))
              """
          )
        );
    }

    @Test
    void insideFourParenthesesAndEntersWithCommentWithParentheses() {
        rewriteRun(
          groovy(
            """
              ((/* comment :-) ((
              */((
                // :-((
                /*)*/something(a)
              ))))
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/5729")
    @Test
    void closureChainedCall() {
        rewriteRun(
          groovy(
            """
              foo { }()
              """
          )
        );
    }

    @Test
    void closureCallWithArgs() {
        rewriteRun(
          groovy(
            """
              def bar(closure) {
                  return { x -> println x }
              }
              bar { }("hello")
              """
          )
        );
    }

    @Test
    void multipleChainedCalls() {
        rewriteRun(
          groovy(
            """
              def chain() {
                  return { { println "nested" } }
              }
              chain()()
              """
          )
        );
    }

    @Test
    void closureWithParamCall() {
        rewriteRun(
          groovy(
            """
              def create(x) {
                  return { y -> println '$x $y' }
              }
              create("hello") { }("world")
              """
          )
        );
    }

    @Test
    void nestedMethodClosureCall() {
        rewriteRun(
          groovy(
            """
              def outer() {
                  return { inner() }
              }
              def inner() {
                  return { println "inner" }
              }
              outer()()
              """
          )
        );
    }

    @Test
    void variableClosureCall() {
        rewriteRun(
          groovy(
            """
              def factory() {
                  return { x -> x * 2 }
              }
              def closure = factory()
              closure(5)
              """
          )
        );
    }

    @Test
    void closureComplexArgs() {
        rewriteRun(
          groovy(
            """
              def builder(closure) {
                  return { a, b -> closure(a + b) }
              }
              builder { println it }(10, 20)
              """
          )
        );
    }

    @Test
    void safeNavigationClosureCall() {
        rewriteRun(
          groovy(
            """
              def maybe() {
                  return Math.random() > 0.5 ? { println "yes" } : null
              }
              maybe()?.call()
              """
          )
        );
    }

    @Test
    void generics() {
        rewriteRun(
          groovy(
            """
              class Util {
                  static <T> boolean compare(T t1, T t2) {
                      return t1 == t2
                  }
              }
              Util.<String>compare("A", "B")
              """
          )
        );
    }

    @Test
    void methodNameStartingWithClassKeyword() {
        rewriteRun(
          groovy(
            """
              Object.className("foo")
              """
          )
        );
    }

    @Test
    void commandExpressionWithParenthesizedArgument() {
        rewriteRun(
          groovy(
            """
              def x
              x foo(c)
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9864")
    @Test
    void aClosureArgumentHoldingAGstringThenTwoCalls() {
        rewriteRun(
          groovy(
            """
              def m() {
                p.t({ "${d}" }).f().g()
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9864")
    @Test
    void theSameInsideAReactorStylePipeline() {
        rewriteRun(
          groovy(
            """
              def m() {
                run({ ->
                  p.timeout(d,
                    Mono.error { new E("after ${d.toMillis()}ms", null) },
                    S.parallel())
                    .doOnError(a.&f)
                    .block()
                } as Supplier<T>)
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9864")
    @Test
    void anEscapedQuoteAndAParenthesisInTheString() {
        rewriteRun(
          groovy(
            """
              def m() {
                p.t({ "a \\" ( b" }).f().g()
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9864")
    @Test
    void aListAndAMapHoldingAGstring() {
        rewriteRun(
          groovy(
            """
              def m() {
                p.t([a: "${x}", b: [1, 2]]).f().g()
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9864")
    @Test
    void realParenthesesAroundTheCall() {
        rewriteRun(
          groovy(
            """
              def m() {
                (p.t({ "${d}" })).f().g()
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9267")
    @Test
    void aPropertyReadAtTheEndOfACommandChain() {
        rewriteRun(
          groovy(
            """
              library('my-shared-lib') _

              foo()
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9267")
    @Test
    void withALaterDotInTheFile() {
        rewriteRun(
          groovy(
            """
              library('my-shared-lib') _

              foo.bar()
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9267")
    @Test
    void withTheLibrarySVersion() {
        rewriteRun(
          groovy(
            """
              library('my-shared-lib@1.0') _

              pipeline {
                agent any
              }
              """
          )
        );
    }

    @Test
    void commandExpressionAsParenthesizedArgument() {
        rewriteRun(
          groovy("foo(bar 1)")
        );
    }

    @Test
    void commandExpressionAsParenthesizedArgumentAfterSpace() {
        rewriteRun(
          groovy("api (platform \"g:p:1\")")
        );
    }

    @Test
    void commandExpressionWithTwoArgumentsAsParenthesizedArgument() {
        rewriteRun(
          groovy("foo(bar 1, 2)")
        );
    }

    @Test
    void commandExpressionAsParenthesizedArgumentInsideClosure() {
        rewriteRun(
          groovy(
            """
              dependencies {
                  api (platform "org.springframework.boot:spring-boot-dependencies:$springBootVersion")
                  api(platform "g:p:1")
                  api( platform "g:p:1" )
              }
              """
          )
        );
    }

    @Test
    void commandExpressionAsParenthesizedArgumentVariants() {
        rewriteRun(
          groovy(
            """
              foo(a.bar 1)
              foo(bar baz 1)
              foo(bar 1 baz 2)
              foo(bar(baz 1))
              foo(bar x: 1)
              foo(bar "${x}")
              foo(new A().bar 1)
              def x = foo(bar 1)
              if (foo(bar 1)) { }
              foo( /* a */ bar 1 /* b */ )
              foo(
                  bar 1,
                  2
              )
              """
          )
        );
    }

    @Test
    void commandExpressionAsParenthesizedArgumentIsNotWrappedInParentheses() {
        rewriteRun(
          groovy(
            "foo(bar 1)",
            spec -> spec.afterRecipe(cu -> {
                J.MethodInvocation foo = (J.MethodInvocation) cu.getStatements().getFirst();
                assertThat(foo.getArguments()).singleElement().isInstanceOfSatisfying(J.MethodInvocation.class, bar -> {
                    assertThat(bar.getMarkers().findFirst(OmitParentheses.class)).isEmpty();
                    assertThat(bar.getArguments()).singleElement().satisfies(one ->
                      assertThat(one.getMarkers().findFirst(OmitParentheses.class)).isPresent());
                });
            })
          )
        );
    }

    @Test
    void parenthesesAroundTheCommandExpressionArgument() {
        rewriteRun(
          groovy(
            """
              foo((bar 1))
              foo ((bar 1))
              foo((bar 1), 2)
              """
          )
        );
    }

    @Test
    void parenthesesOfTheFirstArgumentAreNotThoseOfTheArgumentList() {
        rewriteRun(
          groovy(
            "foo (bar 1), 2",
            spec -> spec.afterRecipe(cu -> {
                J.MethodInvocation foo = (J.MethodInvocation) cu.getStatements().getFirst();
                assertThat(foo.getArguments()).hasSize(2).allSatisfy(arg ->
                  assertThat(arg.getMarkers().findFirst(OmitParentheses.class)).isPresent());
                assertThat(foo.getArguments().getFirst()).isInstanceOfSatisfying(J.Parentheses.class, parens ->
                  assertThat(parens.getTree()).isInstanceOf(J.MethodInvocation.class));
            })
          ),
          groovy(
            "foo(bar 1).baz",
            spec -> spec.afterRecipe(cu -> {
                J.MethodInvocation foo = (J.MethodInvocation) cu.getStatements().getFirst();
                assertThat(foo.getSimpleName()).isEqualTo("foo");
                assertThat(foo.getArguments()).singleElement().isInstanceOfSatisfying(J.FieldAccess.class, baz ->
                  assertThat(baz.getTarget()).isInstanceOf(J.Parentheses.class));
            })
          )
        );
    }

    @Test
    void commandExpressionWhoseFirstArgumentStartsWithParentheses() {
        rewriteRun(
          groovy(
            """
              foo (1), 2
              foo (bar 1), 2
              foo (bar 1) + 2
              foo(bar 1).baz
              a.foo(bar 1).baz()
              foo(bar 1) ? a : b
              """
          )
        );
    }

    @Test
    void nestedCallAfterSupplementaryCharacter() {
        rewriteRun(
          groovy("foo('🎉', bar('ok'))")
        );
    }

    @Test
    void argumentsAfterSupplementaryCharacterAreNotWhitespace() {
        rewriteRun(
          groovy(
            "/*🎉*/foo(1)",
            spec -> spec.afterRecipe(cu -> {
                J.MethodInvocation foo = (J.MethodInvocation) cu.getStatements().getFirst();
                assertThat(foo.getArguments()).singleElement().satisfies(one ->
                  assertThat(one.getMarkers().findFirst(OmitParentheses.class)).isEmpty());
                assertThat(cu.getEof().getWhitespace()).isEmpty();
            })
          )
        );
    }

    @Test
    void commandExpressionAsParenthesizedArgumentAfterSupplementaryCharacter() {
        rewriteRun(
          groovy("/*🎉*/foo(bar 1)"),
          groovy("/*🎉*/foo (bar 1), 2"),
          groovy("/*🎉*/foo(a -> a)")
        );
    }

    @ExpectedToFail("Groovy passes the closure to the inner call, whose other arguments are inside the parentheses the closure follows")
    @Test
    void closureAfterCommandExpressionAsParenthesizedArgument() {
        rewriteRun(
          groovy(
            """
              dependencies {
                  api(platform "g:a:1") { because 'x' }
              }
              """
          )
        );
    }

    @ExpectedToFail("A command expression on a unary operator is a call() on its operand, with or without parentheses around it")
    @Test
    void commandExpressionStartingWithUnaryOperator() {
        rewriteRun(
          groovy("-bar 1")
        );
    }
}
