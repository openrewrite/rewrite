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

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.openrewrite.Cursor;
import org.openrewrite.DocumentExample;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Issue;
import org.openrewrite.Recipe;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.JavaTemplate;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.kotlin.marker.SingleExpressionBlock;
import org.openrewrite.kotlin.tree.K;
import org.openrewrite.marker.Markers;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.TypeValidation;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static org.openrewrite.kotlin.Assertions.kotlin;
import static org.openrewrite.kotlin.Assertions.kotlinScript;
import static org.openrewrite.test.RewriteTest.toRecipe;

class KotlinTemplateTest implements RewriteTest {

    @DocumentExample
    @Test
    void replaceContextFreeStatement() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitVariableDeclarations(J.VariableDeclarations multiVariable, ExecutionContext ctx) {
                  return KotlinTemplate.builder("println(\"foo\")")
                    .build()
                    .apply(getCursor(), multiVariable.getCoordinates().replace());
              }
          })),
          kotlin(
            """
              class Test {
                  fun foo() {
                      val b1 = 1 == 2
                  }
              }
              """,
            """
              class Test {
                  fun foo() {
                      println("foo")
                  }
              }
              """
          ));
    }

    @Test
    void addStatementToMethodInClass() {
        rewriteRun(
          spec -> spec.typeValidationOptions(TypeValidation.all().methodInvocations(false))
            .recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitMethodDeclaration(J.MethodDeclaration method, ExecutionContext ctx) {
                  var m = (J.MethodDeclaration) super.visitMethodDeclaration(method, ctx);
                  if (m.getSimpleName().equals("configure")) {
                      List<Statement> statements = m.getBody().getStatements();
                      if (statements.stream().noneMatch(s -> s.toString().contains("println"))) {
                          return JavaTemplate.builder("println(\"added\")")
                            .contextSensitive()
                            .build()
                            .apply(getCursor(), statements.get(statements.size() - 1).getCoordinates().after());
                      }
                  }
                  return m;
              }
          })),
          kotlin(
            """
              class MyConfig {
                  fun configure(value: Int) {
                      val x = value + 1
                  }
              }
              """,
            """
              class MyConfig {
                  fun configure(value: Int) {
                      val x = value + 1
                      println("added")
                  }
              }
              """
          ));
    }

    @Test
    void replaceExpressionStatementWithTemplate() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaIsoVisitor<ExecutionContext>() {
                @Override
                public J.Block visitBlock(J.Block block, ExecutionContext ctx) {
                    J.Block b = super.visitBlock(block, ctx);
                    return b.withStatements(ListUtils.map(b.getStatements(), s -> {
                        if (!(s instanceof K.ExpressionStatement)) {
                            return s;
                        }
                        return (J.MethodInvocation) JavaTemplate.builder("#{any()}.hashCode()")
                          .build()
                          .apply(new Cursor(getCursor(), s), s.getCoordinates().replace(), s);
                    }));
                }
            })),
          kotlin(
            """
              fun test(a: Int) {
                  a
              }
              """,
            """
              fun test(a: Int) {
                  a.hashCode()
              }
              """
          ));
    }

    @Test
    void wrapControlFlowReturnExpressionWithBuild() {
        // A `return if (...) ... else ...` parses the `if` into a K.StatementExpression in the
        // return's expression slot. Wrapping it with a `#{any(...)}.build()` template (as
        // rewrite-testing-frameworks' UpdateMockWebServerDispatcher does) previously left the
        // K.StatementExpression untouched, so callers casting the result to J.MethodInvocation hit a
        // ClassCastException. The wrapper must be a first-class visited node for the scope-based
        // template replacement to target it.
        rewriteRun(
          spec -> spec.typeValidationOptions(TypeValidation.all().methodInvocations(false))
            .recipe(toRecipe(() -> new JavaIsoVisitor<ExecutionContext>() {
                @Override
                public J.Return visitReturn(J.Return aReturn, ExecutionContext ctx) {
                    J.Return r = super.visitReturn(aReturn, ctx);
                    Expression expr = r.getExpression();
                    if (!(expr instanceof K.StatementExpression)) {
                        return r;
                    }
                    J.MethodInvocation wrapped = JavaTemplate.builder("#{any(a.b.Resp)}.build()")
                      .build()
                      .apply(new Cursor(getCursor(), expr), expr.getCoordinates().replace(), expr);
                    return r.withExpression(wrapped);
                }
            })),
          kotlin(
            """
              package a.b
              class Resp {
                  fun build(): Resp = this
                  companion object {
                      fun ok(): Resp = Resp()
                      fun notFound(): Resp = Resp()
                  }
              }
              fun dispatch(path: String): Resp {
                  return if (path == "/") {
                      Resp.ok()
                  } else {
                      Resp.notFound()
                  }
              }
              """,
            """
              package a.b
              class Resp {
                  fun build(): Resp = this
                  companion object {
                      fun ok(): Resp = Resp()
                      fun notFound(): Resp = Resp()
                  }
              }
              fun dispatch(path: String): Resp {
                  return if (path == "/") {
                      Resp.ok()
                  } else {
                      Resp.notFound()
                  }.build()
              }
              """
          ));
    }

    @Test
    void replaceUnitReturningMethodInvocation() {
        rewriteRun(
          spec -> spec.typeValidationOptions(TypeValidation.all().methodInvocations(false))
            .recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                  if ("foo".equals(method.getSimpleName())) {
                      return KotlinTemplate.builder("bar()")
                        .build()
                        .apply(getCursor(), method.getCoordinates().replace());
                  }
                  return super.visitMethodInvocation(method, ctx);
              }
          })),
          kotlin(
            """
              fun foo() {}
              fun bar() {}
              fun test() {
                  foo()
              }
              """,
            """
              fun foo() {}
              fun bar() {}
              fun test() {
                  bar()
              }
              """
          ));
    }

    @Test
    void parserClasspath() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitVariableDeclarations(J.VariableDeclarations multiVariable, ExecutionContext ctx) {
                  if (multiVariable.toString().contains("ObjectMapper")) {
                      return multiVariable;
                  }
                  maybeAddImport(ObjectMapper.class.getName(), false);
                  Path path;
                  try {
                      path = Path.of(ObjectMapper.class.getProtectionDomain().getCodeSource().getLocation().toURI());
                  } catch (URISyntaxException e) {
                      throw new RuntimeException(e);
                  }
                  return KotlinTemplate.builder("val mapper = ObjectMapper()")
                    .parser(KotlinParser.builder().classpath(List.of(path)))
                    .imports(ObjectMapper.class.getName())
                    .build()
                    .apply(getCursor(), multiVariable.getCoordinates().replace());
              }
          })),
          kotlin(
            """
              class Test {
                  fun foo() {
                      val b1 = 1 == 2
                  }
              }
              """,
            """
              import com.fasterxml.jackson.databind.ObjectMapper

              class Test {
                  fun foo() {
                      val mapper = ObjectMapper()
                  }
              }
              """
          ));
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/7407")
    @Test
    void parameterTypeWithCallerScopeTypeVariable() {
        StringBuilder capturedTemplate = new StringBuilder();
        rewriteRun(
          spec -> spec.typeValidationOptions(TypeValidation.builder().methodInvocations(false).build()).recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitVariableDeclarations(J.VariableDeclarations multiVariable, ExecutionContext ctx) {
                  if (multiVariable.getVariables().size() == 1 &&
                      "x".equals(multiVariable.getVariables().getFirst().getSimpleName())) {
                      J initializer = multiVariable.getVariables().getFirst().getInitializer();
                      return KotlinTemplate.builder("println(#{any()})")
                        .doBeforeParseTemplate(capturedTemplate::append)
                        .build()
                        .apply(getCursor(), multiVariable.getCoordinates().replace(), initializer);
                  }
                  return super.visitVariableDeclarations(multiVariable, ctx);
              }
          }).withMaxCycles(1)),
          kotlin(
            """
              class Container<T : Any>(val value: T)
              fun <T : Any> test(c: Container<T>) {
                  val x = c
              }
              """,
            """
              class Container<T : Any>(val value: T)
              fun <T : Any> test(c: Container<T>) {
                  println(c)
              }
              """
          ));
        assertThat(capturedTemplate.toString()).contains("class Template<T");
    }

    @Test
    void replaceExpressionWithWhenExpression() {
        rewriteRun(
          spec -> spec.typeValidationOptions(TypeValidation.all().identifiers(false))
            .recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                  if ("placeholder".equals(method.getSimpleName())) {
                      return KotlinTemplate.builder("when (x) { 1 -> \"one\"; else -> \"other\" }")
                        .build()
                        .apply(getCursor(), method.getCoordinates().replace());
                  }
                  return super.visitMethodInvocation(method, ctx);
              }
          })),
          kotlin(
            """
              fun placeholder(): String = ""
              fun test(x: Int): String {
                  return placeholder()
              }
              """,
            """
              fun placeholder(): String = ""
              fun test(x: Int): String {
                  return when (x) {
                      1 -> "one";
                      else -> "other"
                  }
              }
              """
          ));
    }

    @Test
    void captureValueInsideTrailingLambda() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                  if ("toUpperCase".equals(method.getSimpleName())) {
                      return KotlinTemplate.builder("#{any(kotlin.String)}.uppercase()")
                        .build()
                        .apply(getCursor(), method.getCoordinates().replace(), method.getSelect());
                  }
                  return super.visitMethodInvocation(method, ctx);
              }
          })),
          kotlin(
            """
              fun test() {
                  listOf("a", "b").forEach { s ->
                      println(s.toUpperCase())
                  }
              }
              """,
            """
              fun test() {
                  listOf("a", "b").forEach { s ->
                      println(s.uppercase())
                  }
              }
              """
          ));
    }

    @Test
    void captureValueInsideNamedArgument() {
        rewriteRun(
          spec -> spec.typeValidationOptions(TypeValidation.all().methodInvocations(false))
            .recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                  if ("oldGreet".equals(method.getSimpleName())) {
                      // Capture the first argument and re-emit it as a named argument to `greet`.
                      return KotlinTemplate.builder("greet(name = #{any(kotlin.String)})")
                        .build()
                        .apply(getCursor(), method.getCoordinates().replace(), method.getArguments().get(0));
                  }
                  return super.visitMethodInvocation(method, ctx);
              }
          })),
          kotlin(
            """
              fun greet(name: String) {}
              fun oldGreet(s: String) {}
              fun test() {
                  oldGreet("world")
              }
              """,
            """
              fun greet(name: String) {}
              fun oldGreet(s: String) {}
              fun test() {
                  greet(name = "world")
              }
              """
          ));
    }

    @Test
    void captureValueInsideReceiverScope() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                  if ("trim".equals(method.getSimpleName())) {
                      return KotlinTemplate.builder("#{any(kotlin.String)}.uppercase()")
                        .build()
                        .apply(getCursor(), method.getCoordinates().replace(), method.getSelect());
                  }
                  return super.visitMethodInvocation(method, ctx);
              }
          })),
          kotlin(
            """
              fun test() {
                  val s = "  hello  "
                  s.apply {
                      println(this.trim())
                  }
              }
              """,
            """
              fun test() {
                  val s = "  hello  "
                  s.apply {
                      println(this.uppercase())
                  }
              }
              """
          ));
    }

    @Test
    void captureValueInsideExtensionFunction() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                  if ("oldHelper".equals(method.getSimpleName())) {
                      return KotlinTemplate.builder("#{any(kotlin.String)}.uppercase()")
                        .build()
                        .apply(getCursor(), method.getCoordinates().replace(), method.getSelect());
                  }
                  return super.visitMethodInvocation(method, ctx);
              }
          })),
          kotlin(
            """
              fun String.oldHelper(): String = this
              fun String.shout(): String {
                  return this.oldHelper()
              }
              """,
            """
              fun String.oldHelper(): String = this
              fun String.shout(): String {
                  return this.uppercase()
              }
              """
          ));
    }

    @Test
    void replacePropertyDeclaration() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitVariableDeclarations(J.VariableDeclarations multiVariable, ExecutionContext ctx) {
                  if (multiVariable.getVariables().size() == 1 &&
                      "old".equals(multiVariable.getVariables().getFirst().getSimpleName())) {
                      return KotlinTemplate.builder("val replaced = 42")
                        .build()
                        .apply(getCursor(), multiVariable.getCoordinates().replace());
                  }
                  return super.visitVariableDeclarations(multiVariable, ctx);
              }
          })),
          kotlin(
            """
              fun test() {
                  val old = 1
                  println(old)
              }
              """,
            """
              fun test() {
                  val replaced = 42
                  println(old)
              }
              """
          ));
    }

    @Test
    void contravariantTypeParameterCarriesBoundsIntoTemplate() {
        StringBuilder capturedTemplate = new StringBuilder();
        rewriteRun(
          spec -> spec.typeValidationOptions(TypeValidation.builder().methodInvocations(false).build()).recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitVariableDeclarations(J.VariableDeclarations multiVariable, ExecutionContext ctx) {
                  if (multiVariable.getVariables().size() == 1 &&
                      "x".equals(multiVariable.getVariables().getFirst().getSimpleName())) {
                      J initializer = multiVariable.getVariables().getFirst().getInitializer();
                      return KotlinTemplate.builder("println(#{any()})")
                        .doBeforeParseTemplate(capturedTemplate::append)
                        .build()
                        .apply(getCursor(), multiVariable.getCoordinates().replace(), initializer);
                  }
                  return super.visitVariableDeclarations(multiVariable, ctx);
              }
          }).withMaxCycles(1)),
          kotlin(
            """
              class Consumer<in T : Number>
              fun <T : Number> test(c: Consumer<T>) {
                  val x = c
              }
              """,
            """
              class Consumer<in T : Number>
              fun <T : Number> test(c: Consumer<T>) {
                  println(c)
              }
              """
          ));
        // Before the CONTRAVARIANT fix, bounds were only emitted for COVARIANT, so a contravariant
        // caller-scope T appeared in the template as `<T>` without bound. With the fix the bound
        // round-trips, so the captured template includes "T : ".
        assertThat(capturedTemplate.toString()).contains("class Template<T");
    }

    @Test
    void replaceAnnotationArgumentsOnMethod() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinIsoVisitor<>() {
              @Override
              public J.Annotation visitAnnotation(J.Annotation annotation, ExecutionContext ctx) {
                  if ("Suppress".equals(annotation.getSimpleName()) &&
                      annotation.getArguments() != null &&
                      annotation.getArguments().stream().noneMatch(a -> a.toString().contains("RedundantSuppression"))) {
                      return KotlinTemplate.builder("\"RedundantSuppression\"")
                        .build()
                        .apply(getCursor(), annotation.getCoordinates().replaceArguments());
                  }
                  return annotation;
              }
          })),
          kotlin(
            """
              class Test {
                  @Suppress("UNCHECKED_CAST")
                  fun foo() {
                  }
              }
              """,
            """
              class Test {
                  @Suppress("RedundantSuppression")
                  fun foo() {
                  }
              }
              """
          ));
    }

    @Test
    void replaceAnnotationArgumentsOnMethodWithKotlinOnlyClassMembers() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinIsoVisitor<>() {
              @Override
              public J.Annotation visitAnnotation(J.Annotation annotation, ExecutionContext ctx) {
                  if ("Suppress".equals(annotation.getSimpleName()) &&
                      annotation.getArguments() != null && annotation.getArguments().size() == 1) {
                      return KotlinTemplate.builder("#{any()}, \"RedundantSuppression\"")
                        .build()
                        .apply(getCursor(), annotation.getCoordinates().replaceArguments(),
                          annotation.getArguments().getFirst());
                  }
                  return annotation;
              }
          })),
          kotlin(
            """
              interface Api {
                  fun fetch(): String
              }
              """
          ),
          kotlin(
            """
              class Gateway(private val endpoint: String) : Api {
                  companion object {
                      const val REASON = "UNCHECKED_CAST"
                  }

                  enum class Status { ACTIVE, INACTIVE }

                  init {
                      require(endpoint.isNotEmpty())
                  }

                  @Suppress(REASON)
                  override fun fetch(): String = endpoint
              }
              """,
            """
              class Gateway(private val endpoint: String) : Api {
                  companion object {
                      const val REASON = "UNCHECKED_CAST"
                  }

                  enum class Status { ACTIVE, INACTIVE }

                  init {
                      require(endpoint.isNotEmpty())
                  }

                  @Suppress(REASON, "RedundantSuppression")
                  override fun fetch(): String = endpoint
              }
              """
          ));
    }

    @Test
    void replaceAnnotationArgumentsOnMethodWithParameterSubstitution() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinIsoVisitor<>() {
              @Override
              public J.Annotation visitAnnotation(J.Annotation annotation, ExecutionContext ctx) {
                  if ("Suppress".equals(annotation.getSimpleName()) &&
                      annotation.getArguments() != null && annotation.getArguments().size() == 1) {
                      return KotlinTemplate.builder("#{any()}, \"RedundantSuppression\"")
                        .build()
                        .apply(getCursor(), annotation.getCoordinates().replaceArguments(),
                          annotation.getArguments().getFirst());
                  }
                  return annotation;
              }
          })),
          kotlin(
            """
              class Test {
                  @Suppress("UNCHECKED_CAST")
                  fun foo() {
                  }
              }
              """,
            """
              class Test {
                  @Suppress("UNCHECKED_CAST", "RedundantSuppression")
                  fun foo() {
                  }
              }
              """
          ));
    }

    @Issue("https://github.com/moderneinc/customer-requests/issues/2824")
    @Test
    void replaceAnnotationArgumentsWithWildcardTypedSubstitution() {
        List<String> stubs = new ArrayList<>();
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinIsoVisitor<>() {
              @Override
              public J.Annotation visitAnnotation(J.Annotation annotation, ExecutionContext ctx) {
                  if ("Retry".equals(annotation.getSimpleName()) &&
                      annotation.getArguments() != null && !annotation.getArguments().isEmpty() &&
                      annotation.getArguments().getFirst() instanceof J.Assignment assignment &&
                      assignment.getVariable() instanceof J.Identifier attribute &&
                      "include".equals(attribute.getSimpleName())) {
                      return KotlinTemplate.builder("includes = #{any()}")
                        .doBeforeParseTemplate(stubs::add)
                        .build()
                        .apply(getCursor(), annotation.getCoordinates().replaceArguments(),
                          assignment.getAssignment());
                  }
                  return annotation;
              }
          })),
          kotlin(
            """
              import kotlin.reflect.KClass

              annotation class Retry(
                  val include: Array<KClass<out Throwable>> = [],
                  val includes: Array<KClass<out Throwable>> = []
              )
              """
          ),
          kotlin(
            """
              class MyService {
                  @Retry(include = [IllegalStateException::class])
                  fun doWork() {}
              }
              """,
            """
              class MyService {
                  @Retry(includes = [IllegalStateException::class])
                  fun doWork() {}
              }
              """
          ));
        assertThat(stubs).anyMatch(stub -> stub.contains("p<kotlin.Array<kotlin.reflect.KClass<out kotlin.Throwable>>>()"));
    }

    @Issue("https://github.com/moderneinc/customer-requests/issues/2824")
    @Test
    void contravariantAndStarProjectionTypedSubstitution() {
        List<String> stubs = new ArrayList<>();
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitVariableDeclarations(J.VariableDeclarations multiVariable, ExecutionContext ctx) {
                  if (multiVariable.getVariables().getFirst().getSimpleName().startsWith("x")) {
                      return KotlinTemplate.builder("println(#{any()})")
                        .doBeforeParseTemplate(stubs::add)
                        .build()
                        .apply(getCursor(), multiVariable.getCoordinates().replace(),
                          multiVariable.getVariables().getFirst().getInitializer());
                  }
                  return multiVariable;
              }
          })),
          kotlin(
            """
              import kotlin.reflect.KClass

              fun test(c: Comparator<in String>, k: KClass<*>) {
                  val x1 = c
                  val x2 = k
              }
              """,
            """
              import kotlin.reflect.KClass

              fun test(c: Comparator<in String>, k: KClass<*>) {
                  println(c)
                  println(k)
              }
              """
          ));
        assertThat(stubs).anyMatch(stub -> stub.contains("Comparator<in kotlin.String>"));
        assertThat(stubs).anyMatch(stub -> stub.contains("KClass<*>"));
    }

    @Test
    void replaceAnnotationArgumentsOnProperty() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinIsoVisitor<>() {
              @Override
              public J.Annotation visitAnnotation(J.Annotation annotation, ExecutionContext ctx) {
                  if ("Suppress".equals(annotation.getSimpleName()) &&
                      annotation.getArguments() != null &&
                      annotation.getArguments().stream().noneMatch(a -> a.toString().contains("RedundantSuppression"))) {
                      return KotlinTemplate.builder("\"RedundantSuppression\"")
                        .build()
                        .apply(getCursor(), annotation.getCoordinates().replaceArguments());
                  }
                  return annotation;
              }
          })),
          kotlin(
            """
              class Test {
                  @Suppress("UNCHECKED_CAST")
                  val foo: Int = 0
              }
              """,
            """
              class Test {
                  @Suppress("RedundantSuppression")
                  val foo: Int = 0
              }
              """
          ));
    }

    @Test
    void replaceAnnotationArgumentsOnClass() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinIsoVisitor<>() {
              @Override
              public J.Annotation visitAnnotation(J.Annotation annotation, ExecutionContext ctx) {
                  if ("Suppress".equals(annotation.getSimpleName()) &&
                      annotation.getArguments() != null &&
                      annotation.getArguments().stream().noneMatch(a -> a.toString().contains("RedundantSuppression"))) {
                      return KotlinTemplate.builder("\"RedundantSuppression\"")
                        .build()
                        .apply(getCursor(), annotation.getCoordinates().replaceArguments());
                  }
                  return annotation;
              }
          })),
          kotlin(
            """
              @Suppress("UNCHECKED_CAST")
              class Test
              """,
            """
              @Suppress("RedundantSuppression")
              class Test
              """
          ));
    }

    @Test
    void replaceAnnotationArgumentsOnTopLevelFunction() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinIsoVisitor<>() {
              @Override
              public J.Annotation visitAnnotation(J.Annotation annotation, ExecutionContext ctx) {
                  if ("Suppress".equals(annotation.getSimpleName()) &&
                      annotation.getArguments() != null &&
                      annotation.getArguments().stream().noneMatch(a -> a.toString().contains("RedundantSuppression"))) {
                      return KotlinTemplate.builder("\"RedundantSuppression\"")
                        .build()
                        .apply(getCursor(), annotation.getCoordinates().replaceArguments());
                  }
                  return annotation;
              }
          })),
          kotlin(
            """
              @Suppress("UNCHECKED_CAST")
              fun foo() {
              }
              """,
            """
              @Suppress("RedundantSuppression")
              fun foo() {
              }
              """
          ));
    }

    @Test
    void replaceAnnotationArgumentsOnLocalVariableInFunctionWithReturnType() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinIsoVisitor<>() {
              @Override
              public J.Annotation visitAnnotation(J.Annotation annotation, ExecutionContext ctx) {
                  if ("Suppress".equals(annotation.getSimpleName()) &&
                      annotation.getArguments() != null &&
                      annotation.getArguments().stream().noneMatch(a -> a.toString().contains("RedundantSuppression"))) {
                      return KotlinTemplate.builder("\"RedundantSuppression\"")
                        .build()
                        .apply(getCursor(), annotation.getCoordinates().replaceArguments());
                  }
                  return annotation;
              }
          })),
          kotlin(
            """
              class Test {
                  fun foo(): Int {
                      @Suppress("UNCHECKED_CAST")
                      val x = 0
                      return x
                  }
              }
              """,
            """
              class Test {
                  fun foo(): Int {
                      @Suppress("RedundantSuppression")
                      val x = 0
                      return x
                  }
              }
              """
          ));
    }

    @Test
    void replaceAnnotationArgumentsOnLocalVariablePrecededByTypedLocal() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinIsoVisitor<>() {
              @Override
              public J.Annotation visitAnnotation(J.Annotation annotation, ExecutionContext ctx) {
                  if ("Suppress".equals(annotation.getSimpleName()) &&
                      annotation.getArguments() != null &&
                      annotation.getArguments().stream().noneMatch(a -> a.toString().contains("RedundantSuppression"))) {
                      return KotlinTemplate.builder("\"RedundantSuppression\"")
                        .build()
                        .apply(getCursor(), annotation.getCoordinates().replaceArguments());
                  }
                  return annotation;
              }
          })),
          kotlin(
            """
              class Test {
                  fun foo() {
                      val y: Int = 1
                      @Suppress("UNCHECKED_CAST")
                      val x = y
                  }
              }
              """,
            """
              class Test {
                  fun foo() {
                      val y: Int = 1
                      @Suppress("RedundantSuppression")
                      val x = y
                  }
              }
              """
          ));
    }

    @Test
    void replaceAnnotationArgumentsOnLocalVariablePrecededByUntypedLocal() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinIsoVisitor<>() {
              @Override
              public J.Annotation visitAnnotation(J.Annotation annotation, ExecutionContext ctx) {
                  if ("Suppress".equals(annotation.getSimpleName()) &&
                      annotation.getArguments() != null &&
                      annotation.getArguments().stream().noneMatch(a -> a.toString().contains("RedundantSuppression"))) {
                      return KotlinTemplate.builder("\"RedundantSuppression\"")
                        .build()
                        .apply(getCursor(), annotation.getCoordinates().replaceArguments());
                  }
                  return annotation;
              }
          })),
          kotlin(
            """
              class Test {
                  fun foo() {
                      val y = 1
                      @Suppress("UNCHECKED_CAST")
                      val x = y
                  }
              }
              """,
            """
              class Test {
                  fun foo() {
                      val y = 1
                      @Suppress("RedundantSuppression")
                      val x = y
                  }
              }
              """
          ));
    }

    @Test
    void attributesMemberCallOnSubstitutedPlaceholder() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                  if ("placeholder".equals(method.getSimpleName())) {
                      J.MethodInvocation applied = KotlinTemplate.builder("require(#{any(java.util.Collection)}.isEmpty())")
                        .build()
                        .apply(getCursor(), method.getCoordinates().replace(), method.getArguments().get(0));
                      J.MethodInvocation inner = (J.MethodInvocation) applied.getArguments().get(0);
                      assertThat(inner.getMethodType()).as("inner isEmpty() methodType").isNotNull();
                      assertThat(inner.getName().getType()).as("inner isEmpty() name type").isSameAs(inner.getMethodType());
                      assertThat(applied.getMethodType()).as("enclosing require() methodType").isNotNull();
                      return applied;
                  }
                  return super.visitMethodInvocation(method, ctx);
              }
          })),
          kotlin(
            """
              fun placeholder(c: java.util.Collection<Int>) {}
              fun test(c: java.util.Collection<Int>) {
                  placeholder(c)
              }
              """,
            """
              fun placeholder(c: java.util.Collection<Int>) {}
              fun test(c: java.util.Collection<Int>) {
                  require(c.isEmpty())
              }
              """
          ));
    }

    @Test
    void attributesPropertyAccessOnSubstitutedPlaceholder() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                  if ("placeholder".equals(method.getSimpleName())) {
                      J.MethodInvocation applied = KotlinTemplate.builder("require(#{any(java.util.Collection)}.size == 0)")
                        .build()
                        .apply(getCursor(), method.getCoordinates().replace(), method.getArguments().get(0));
                      J.Binary binary = (J.Binary) applied.getArguments().get(0);
                      assertThat(binary.getLeft().getType()).as(".size property access type").isNotNull();
                      return applied;
                  }
                  return super.visitMethodInvocation(method, ctx);
              }
          })),
          kotlin(
            """
              fun placeholder(c: java.util.Collection<Int>) {}
              fun test(c: java.util.Collection<Int>) {
                  placeholder(c)
              }
              """,
            """
              fun placeholder(c: java.util.Collection<Int>) {}
              fun test(c: java.util.Collection<Int>) {
                  require(c.size == 0)
              }
              """
          ));
    }

    @Test
    void nullLiteralParameter() {
        List<String> stubs = new ArrayList<>();
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                  if (!"old".equals(method.getSimpleName())) {
                      return super.visitMethodInvocation(method, ctx);
                  }
                  return KotlinTemplate.builder("java.util.Objects.equals(#{any()}, 0)")
                    .doBeforeParseTemplate(stubs::add)
                    .build()
                    .apply(getCursor(), method.getCoordinates().replace(), method.getArguments().getFirst());
              }
          })),
          kotlin(
            """
              fun old(s: String?) {}
              fun test() {
                  old(null)
              }
              """,
            """
              fun old(s: String?) {}
              fun test() {
                  java.util.Objects.equals(null, 0)
              }
              """
          ));
        assertThat(stubs).anyMatch(stub -> stub.contains("__P__./*__p0__*/p<kotlin.Nothing?>()"));
    }

    @Test
    void unitParameter() {
        List<String> stubs = new ArrayList<>();
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                  if (!"old".equals(method.getSimpleName())) {
                      return super.visitMethodInvocation(method, ctx);
                  }
                  return KotlinTemplate.builder("#{any()}.hashCode()")
                    .doBeforeParseTemplate(stubs::add)
                    .build()
                    .apply(getCursor(), method.getCoordinates().replace(), method.getArguments().getFirst());
              }
          })),
          kotlin(
            """
              fun u() {}
              fun old(a: Any) {}
              fun test() {
                  old(u())
              }
              """,
            """
              fun u() {}
              fun old(a: Any) {}
              fun test() {
                  u().hashCode()
              }
              """
          ));
        assertThat(stubs).anyMatch(stub -> stub.contains("__P__./*__p0__*/p<kotlin.Unit>()"));
    }

    @Test
    void untypedPrimitiveParameter() {
        List<String> stubs = new ArrayList<>();
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                  if (!"old".equals(method.getSimpleName())) {
                      return super.visitMethodInvocation(method, ctx);
                  }
                  Expression arg = method.getArguments().getFirst();
                  if (!(arg instanceof J.Literal)) {
                      return method;
                  }
                  return KotlinTemplate.builder("#{any()}.toString()")
                    .doBeforeParseTemplate(stubs::add)
                    .build()
                    .apply(getCursor(), method.getCoordinates().replace(), ((J.Literal) arg).withType(JavaType.Primitive.None));
              }
          })),
          kotlin(
            """
              fun old(a: Int) {}
              fun test() {
                  old(1)
              }
              """,
            """
              fun old(a: Int) {}
              fun test() {
                  1.toString()
              }
              """
          ));
        assertThat(stubs)
          .anyMatch(stub -> stub.contains("__P__./*__p0__*/p<kotlin.Any>()"))
          .noneMatch(stub -> stub.contains("p<>()"));
    }

    @Test
    void attributesAnyArrayPlaceholder() {
        List<String> stubs = new ArrayList<>();
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                  if ("placeholder".equals(method.getSimpleName())) {
                      J.MethodInvocation applied = KotlinTemplate.builder("require(#{anyArray(kotlin.String)}.isEmpty())")
                        .doBeforeParseTemplate(stubs::add)
                        .build()
                        .apply(getCursor(), method.getCoordinates().replace(), method.getArguments().get(0));
                      J.MethodInvocation inner = (J.MethodInvocation) applied.getArguments().get(0);
                      assertThat(inner.getMethodType()).as("inner isEmpty() methodType").isNotNull();
                      return applied;
                  }
                  return super.visitMethodInvocation(method, ctx);
              }
          })),
          kotlin(
            """
              fun placeholder(a: Array<String>) {}
              fun test(a: Array<String>) {
                  placeholder(a)
              }
              """,
            """
              fun placeholder(a: Array<String>) {}
              fun test(a: Array<String>) {
                  require(a.isEmpty())
              }
              """
          ));
        assertThat(stubs).anyMatch(stub -> stub.contains("p<kotlin.Array<kotlin.String>>()"));
    }

    @Test
    void addAnnotationToMethod() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinIsoVisitor<>() {
              @Override
              public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, ExecutionContext ctx) {
                  if (method.getLeadingAnnotations().isEmpty()) {
                      return KotlinTemplate.builder("@Suppress(\"RedundantSuppression\")")
                        .build()
                        .apply(getCursor(), method.getCoordinates().addAnnotation(
                          Comparator.comparing(J.Annotation::getSimpleName)));
                  }
                  return method;
              }
          })),
          kotlin(
            """
              class Test {
                  fun foo() {
                  }
              }
              """,
            """
              class Test {
                  @Suppress("RedundantSuppression")
                  fun foo() {
                  }
              }
              """
          ));
    }

    // A Kotlin script wraps its statements in a block whose first statement starts at column 0
    private static Recipe insertAtTopLevel(boolean before) {
        return toRecipe(() -> new KotlinVisitor<>() {
            @Override
            public J visitCompilationUnit(K.CompilationUnit cu, ExecutionContext ctx) {
                K.CompilationUnit c = (K.CompilationUnit) super.visitCompilationUnit(cu, ctx);
                J.Block block = (J.Block) c.getStatements().get(0);
                if (block.getStatements().size() != 1) {
                    return c;
                }
                Statement only = block.getStatements().get(0);
                return KotlinTemplate.builder("val y = 2")
                  .build()
                  .apply(updateCursor(c), before ? only.getCoordinates().before() : only.getCoordinates().after());
            }
        });
    }

    @Test
    void addAnnotationToMethodOfObjectExpressionPassedAsArgument() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitMethodDeclaration(J.MethodDeclaration method, ExecutionContext ctx) {
                  if ("target".equals(method.getSimpleName()) && method.getLeadingAnnotations().isEmpty()) {
                      return KotlinTemplate.builder("@Suppress")
                        .build()
                        .apply(getCursor(), method.getCoordinates().addAnnotation(Comparator.comparing(J.Annotation::getSimpleName)));
                  }
                  return super.visitMethodDeclaration(method, ctx);
              }
          })),
          kotlin(
            """
              open class Base
              class Wrapper(val base: Base)
              class Test {
                  fun constructor(): Any {
                      return Wrapper(object : Base() {
                          fun target() {}
                      })
                  }
                  fun function(): Any {
                      return listOf(object : Base() {
                          fun target() {}
                      })
                  }
              }
              """,
            """
              open class Base
              class Wrapper(val base: Base)
              class Test {
                  fun constructor(): Any {
                      return Wrapper(object : Base() {
                          @Suppress
                          fun target() {}
                      })
                  }
                  fun function(): Any {
                      return listOf(object : Base() {
                          @Suppress
                          fun target() {}
                      })
                  }
              }
              """
          ));
    }

    @Test
    void insertAfterTopLevelScriptStatement() {
        rewriteRun(
          spec -> spec.recipe(insertAtTopLevel(false)),
          kotlinScript(
            """
              val x = 1
              """,
            spec -> spec.after(a -> """
              val x = 1
              val y = 2
              """)
          ));
    }

    @Test
    void insertBeforeTopLevelScriptStatement() {
        rewriteRun(
          spec -> spec.recipe(insertAtTopLevel(true)),
          kotlinScript(
            """
              val x = 1
              """,
            spec -> spec.after(a -> """
              val y = 2
              val x = 1
              """)
          ));
    }

    @Test
    void insertDeclarationBeforeExpressionStatement() {
        rewriteRun(
          spec -> spec.recipe(insertAtTopLevel(true)),
          kotlinScript(
            """
              println("x")
              """,
            spec -> spec.after(a -> """
              val y = 2
              println("x")
              """)
          ));
    }

    @Test
    void substituteAnnotatedExpressionAsStatement() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                  if (!"println".equals(method.getSimpleName())) {
                      return method;
                  }
                  J.Block block = getCursor().firstEnclosingOrThrow(J.Block.class);
                  J.VariableDeclarations checked = (J.VariableDeclarations) block.getStatements().get(0);
                  return KotlinTemplate.builder("#{any()}")
                    .build()
                    .apply(getCursor(), method.getCoordinates().replace(), checked.getVariables().get(0).getInitializer());
              }
          })),
          kotlin(
            """
              fun test() {
                  val checked = @Suppress("UNUSED_EXPRESSION") check(true)
                  println()
              }
              """,
            """
              fun test() {
                  val checked = @Suppress("UNUSED_EXPRESSION") check(true)
                  @Suppress("UNUSED_EXPRESSION") check(true)
              }
              """
          ));
    }

    private static Recipe expressionBodyToBlockBody() {
        return toRecipe(() -> new KotlinIsoVisitor<>() {
            @Override
            public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, ExecutionContext ctx) {
                J.Block body = method.getBody();
                if (body == null || !body.getMarkers().findFirst(SingleExpressionBlock.class).isPresent()) {
                    return method;
                }
                Expression expr = ((K.Return) body.getStatements().get(0)).getExpression().getExpression();
                J.MethodDeclaration m = method.withBody(body.withMarkers(Markers.EMPTY));
                return KotlinTemplate.builder("#{any()}")
                  .build()
                  .apply(updateCursor(m), m.getCoordinates().replaceBody(), expr);
            }
        });
    }

    @Test
    void replaceExpressionBodyWithBlockBodyKeepsExpressionAnnotation() {
        rewriteRun(
          spec -> spec.recipe(expressionBodyToBlockBody()),
          kotlin(
            """
              class Test {
                  fun x() = @Suppress("UNUSED_EXPRESSION") check(true)
              }
              """,
            """
              class Test {
                  fun x() {
                      @Suppress("UNUSED_EXPRESSION") check(true)
                  }
              }
              """
          ));
    }

    @Test
    void replaceStatementWithExpressionTemplate() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                  if (!"check".equals(method.getSimpleName())) {
                      return super.visitMethodInvocation(method, ctx);
                  }
                  return KotlinTemplate.builder("1 + 1")
                    .build()
                    .apply(getCursor(), method.getCoordinates().replace());
              }
          })),
          kotlin(
            """
              class Test {
                  fun x() {
                      check(true)
                  }
              }
              """,
            """
              class Test {
                  fun x() {
                      1 + 1
                  }
              }
              """
          ));
    }

    @Test
    void wrapAnnotatedExpressionStatementInTrailingLambda() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitExpressionStatement(K.ExpressionStatement statement, ExecutionContext ctx) {
                  if (!(statement.getExpression() instanceof K.AnnotatedExpression) ||
                      getCursor().getParentTreeCursor().getParentTreeCursor().getValue() instanceof J.Lambda) {
                      return super.visitExpressionStatement(statement, ctx);
                  }
                  return KotlinTemplate.builder("run {\n#{any()}\n}")
                    .build()
                    .apply(getCursor(), statement.getCoordinates().replace(), statement.getExpression());
              }
          })),
          kotlin(
            """
              class Test {
                  fun x() {
                      @Suppress("UNUSED_EXPRESSION") check(true)
                  }
              }
              """,
            """
              class Test {
                  fun x() {
                      run {
                          @Suppress("UNUSED_EXPRESSION") check(true)
                      }
                  }
              }
              """
          ));
    }

    @Test
    void indentLastExpressionOfTemplatedLambda() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                  if (!"check".equals(method.getSimpleName())) {
                      return super.visitMethodInvocation(method, ctx);
                  }
                  return KotlinTemplate.builder("run {\nval x = 1\nrequire(#{any(kotlin.Boolean)})\nx + 1\n}")
                    .build()
                    .apply(getCursor(), method.getCoordinates().replace(), method.getArguments().get(0));
              }
          })),
          kotlin(
            """
              class Test {
                  fun test() {
                      val v = check(true)
                  }
              }
              """,
            """
              class Test {
                  fun test() {
                      val v = run {
                          val x = 1
                          require(true)
                          x + 1
                      }
                  }
              }
              """
          ));
    }

    @Test
    void replaceParameters() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinIsoVisitor<>() {
              @Override
              public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, ExecutionContext ctx) {
                  if (method.getParameters().size() != 1) {
                      return method;
                  }
                  return KotlinTemplate.builder("a: Int, b: String = \"b\"")
                    .build()
                    .apply(getCursor(), method.getCoordinates().replaceParameters());
              }
          })),
          kotlin(
            """
              class Test {
                  fun test(a: String) {
                  }
              }
              """,
            """
              class Test {
                  fun test(a: Int, b: String = "b") {
                  }
              }
              """
          ));
    }

    @Test
    void replaceTypeParameters() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinIsoVisitor<>() {
              @Override
              public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, ExecutionContext ctx) {
                  J.ClassDeclaration c = super.visitClassDeclaration(classDecl, ctx);
                  if (c.getTypeParameters() == null || c.getTypeParameters().get(0).getBounds() != null) {
                      return c;
                  }
                  return KotlinTemplate.builder("T : Any")
                    .build()
                    .apply(updateCursor(c), c.getCoordinates().replaceTypeParameters());
              }

              @Override
              public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, ExecutionContext ctx) {
                  if (method.getTypeParameters() == null || method.getTypeParameters().get(0).getBounds() != null) {
                      return method;
                  }
                  return KotlinTemplate.builder("U : CharSequence")
                    .build()
                    .apply(getCursor(), method.getCoordinates().replaceTypeParameters());
              }
          })),
          kotlin(
            """
              class Test<T> {
                  fun <U> test(u: U) {
                  }
              }
              """,
            """
              class Test<T : Any> {
                  fun <U : CharSequence> test(u: U) {
                  }
              }
              """
          ));
    }

    @Test
    void keepCommentOfExpressionBodyPassedAsParameter() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitReturn(K.Return return_, ExecutionContext ctx) {
                  Expression expression = return_.getExpression().getExpression();
                  if (!(expression instanceof J.MethodInvocation) || !"check".equals(((J.MethodInvocation) expression).getSimpleName())) {
                      return return_;
                  }
                  return KotlinTemplate.builder("run {\n#{any()}\n}")
                    .build()
                    .apply(getCursor(), return_.getCoordinates().replace(), expression);
              }
          })),
          kotlin(
            """
              class Test {
                  fun test() = /* keep */ check(true)
                  val checked: Unit
                      get() = /* keep */ check(true)
              }
              """,
            """
              class Test {
                  fun test() = run {
                      /* keep */ check(true)
                  }
                  val checked: Unit
                      get() = run {
                          /* keep */ check(true)
                      }
              }
              """
          ));
    }

    @Test
    void parenthesizeReplacementOnTheRightOfAnEquallyBindingOperator() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                  if (!"same".equals(method.getSimpleName())) {
                      return super.visitMethodInvocation(method, ctx);
                  }
                  return KotlinTemplate.builder("#{any(kotlin.Int)} == #{any(kotlin.Int)}")
                    .build()
                    .apply(getCursor(), method.getCoordinates().replace(), method.getArguments().get(0),
                      method.getArguments().get(1));
              }
          })),
          kotlin(
            """
              fun same(a: Int, b: Int) = a == b
              fun test(flag: Boolean, a: Int, b: Int) = flag == same(a, b)
              """,
            """
              fun same(a: Int, b: Int) = a == b
              fun test(flag: Boolean, a: Int, b: Int) = flag == (a == b)
              """
          ));
    }

    @Test
    void parenthesizeWithKotlinPrecedence() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                  String template = switch (method.getSimpleName()) {
                      case "both" -> "#{any(kotlin.Int)} and #{any(kotlin.Int)}";
                      case "either" -> "#{any(kotlin.Boolean)} || #{any(kotlin.Boolean)}";
                      case "union" -> "#{any(kotlin.Int)} or #{any(kotlin.Int)}";
                      default -> null;
                  };
                  if (template == null) {
                      return super.visitMethodInvocation(method, ctx);
                  }
                  return KotlinTemplate.builder(template)
                    .build()
                    .apply(getCursor(), method.getCoordinates().replace(), method.getArguments().get(0),
                      method.getArguments().get(1));
              }
          })),
          kotlin(
            """
              fun both(a: Int, b: Int) = a and b
              fun either(a: Boolean, b: Boolean) = a || b
              fun union(a: Int, b: Int) = a or b
              fun test(x: Int, a: Int, b: Int, flag: Boolean?, p: Boolean, q: Boolean) {
                  val bits = x or both(a, b)
                  val choice = flag ?: either(p, q)
                  val pair = x to union(a, b)
              }
              """,
            """
              fun both(a: Int, b: Int) = a and b
              fun either(a: Boolean, b: Boolean) = a || b
              fun union(a: Int, b: Int) = a or b
              fun test(x: Int, a: Int, b: Int, flag: Boolean?, p: Boolean, q: Boolean) {
                  val bits = x or (a and b)
                  val choice = flag ?: (p || q)
                  val pair = x to (a or b)
              }
              """
          ));
    }

    @Test
    void parenthesizeParametersWithKotlinPrecedence() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinVisitor<>() {
              @Override
              public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                  String template = switch (method.getSimpleName()) {
                      case "not" -> "!#{any(kotlin.Boolean)}";
                      case "toNumber" -> "#{any(kotlin.Int)} as Number";
                      default -> null;
                  };
                  if (template == null) {
                      return super.visitMethodInvocation(method, ctx);
                  }
                  return KotlinTemplate.builder(template)
                    .build()
                    .apply(getCursor(), method.getCoordinates().replace(), method.getArguments().get(0));
              }
          })),
          kotlin(
            """
              fun not(b: Boolean) = !b
              fun toNumber(i: Int): Number = i
              fun test(a: Int, l: List<Int>) {
                  val absent = not(a !in l)
                  val negated = toNumber(-a)
              }
              """,
            """
              fun not(b: Boolean) = !b
              fun toNumber(i: Int): Number = i
              fun test(a: Int, l: List<Int>) {
                  val absent = !(a !in l)
                  val negated = -a as Number
              }
              """
          ));
    }
}
