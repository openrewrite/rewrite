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
package org.openrewrite.kotlin;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Issue;
import org.openrewrite.Parser;
import org.openrewrite.SourceFile;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.MethodMatcher;
import org.openrewrite.java.tree.*;
import org.openrewrite.kotlin.tree.K;
import org.openrewrite.test.RewriteTest;

import javax.tools.ToolProvider;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static java.util.Collections.singletonList;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.ExecutionContext.REQUIRE_PRINT_EQUALS_INPUT;
import static org.openrewrite.java.Assertions.java;
import static org.openrewrite.java.tree.JavaType.GenericTypeVariable.Variance.*;
import static org.openrewrite.kotlin.Assertions.kotlin;
import static org.openrewrite.kotlin.Assertions.kotlinScript;

@SuppressWarnings("ConstantConditions")
class KotlinTypeMappingTest {
    private static final String goat = StringUtils.readFully(KotlinTypeMappingTest.class.getResourceAsStream("/KotlinTypeGoat.kt"));
    private static final K.CompilationUnit cu;
    private static final K.ClassDeclaration goatClassDeclaration;

    static {
        var ctx = new InMemoryExecutionContext();
        ctx.putMessage(REQUIRE_PRINT_EQUALS_INPUT, false);
        cu = (K.CompilationUnit) KotlinParser.builder()
            .logCompilationWarningsAndErrors(true)
            .build()
            .parseInputs(singletonList(new Parser.Input(Path.of("KotlinTypeGoat.kt"), () -> new ByteArrayInputStream(goat.getBytes(StandardCharsets.UTF_8)))), null, ctx)
            .findFirst()
            .orElseThrow();

        goatClassDeclaration = cu
          .getStatements()
          .stream()
          .filter(K.ClassDeclaration.class::isInstance)
          .findFirst()
          .map(K.ClassDeclaration.class::cast)
          .orElseThrow();
    }

    private static final JavaType.Parameterized goatType =
      requireNonNull(TypeUtils.asParameterized(goatClassDeclaration.getType()));

    public JavaType.Method methodType(String methodName) {
        JavaType.Method type = goatType.getMethods().stream()
          .filter(m -> m.getName().equals(methodName))
          .findFirst()
          .orElseThrow(() -> new IllegalStateException("Expected to find matching method named " + methodName));
        assertThat(type.getDeclaringType().toString()).isEqualTo("org.openrewrite.kotlin.KotlinTypeGoat");
        return type;
    }

    public K.Property getProperty(String fieldName) {
        return goatClassDeclaration.getClassDeclaration().getBody().getStatements().stream()
                .filter(K.Property.class::isInstance)
                .map(K.Property.class::cast)
                .filter(mv -> mv.getVariableDeclarations().getVariables().stream().anyMatch(v -> v.getSimpleName().equals(fieldName)))
                .findFirst()
                .orElse(null);
    }

    public JavaType firstMethodParameter(String methodName) {
        return methodType(methodName).getParameterTypes().getFirst();
    }

    @Test
    void extendsKotlinAny() {
        // Kotlin's kotlin.Any is remapped to java.lang.Object so that Java-authored recipes
        // matching on java.lang.Object / java.lang.String work uniformly over Kotlin code.
        assertThat(goatType.getSupertype().getFullyQualifiedName()).isEqualTo("java.lang.Object");
    }

    @Test
    void fieldType() {
        K.Property property = getProperty("field");
        J.VariableDeclarations.NamedVariable variable = property.getVariableDeclarations().getVariables().getFirst();
        J.Identifier id = variable.getName();
        assertThat(variable.getType()).isEqualTo(id.getType());
        assertThat(id.getFieldType()).isInstanceOf(JavaType.Variable.class);
        assertThat(id.getFieldType().toString()).isEqualTo("org.openrewrite.kotlin.KotlinTypeGoat{name=field,type=int}");
        assertThat(id.getType()).isEqualTo(JavaType.Primitive.Int);

        J.MethodDeclaration getter = property.getAccessors().getElements().stream().filter(x -> "get".equals(x.getName().getSimpleName())).findFirst().orElse(null);
        JavaType.FullyQualified declaringType = getter.getMethodType().getDeclaringType();
        assertThat(declaringType.getFullyQualifiedName()).isEqualTo("org.openrewrite.kotlin.KotlinTypeGoat");
        assertThat(getter.getMethodType().getName()).isEqualTo("getField");
        assertThat(getter.getMethodType().getReturnType()).isEqualTo(id.getType());
        assertThat(getter.getName().getType()).isEqualTo(getter.getMethodType());
        assertThat(getter.getMethodType().toString().substring(declaringType.toString().length())).isEqualTo("{name=getField,return=int,parameters=[]}");

        J.MethodDeclaration setter = property.getAccessors().getElements().stream().filter(x -> "set".equals(x.getName().getSimpleName())).findFirst().orElse(null);
        declaringType = setter.getMethodType().getDeclaringType();
        assertThat(declaringType.getFullyQualifiedName()).isEqualTo("org.openrewrite.kotlin.KotlinTypeGoat");
        assertThat(setter.getMethodType().getName()).isEqualTo("setField");
        assertThat(setter.getMethodType()).isEqualTo(setter.getName().getType());
        assertThat(setter.getMethodType().toString().substring(declaringType.toString().length())).isEqualTo("{name=setField,return=void,parameters=[int]}");
    }

    @Test
    void fileField() {
        J.VariableDeclarations.NamedVariable nv = cu.getStatements().stream()
          .filter(J.VariableDeclarations.class::isInstance)
          .flatMap(it -> ((J.VariableDeclarations) it).getVariables().stream())
          .filter(it -> "field".equals(it.getSimpleName())).findFirst().orElseThrow();

        assertThat(nv.getName().getType().toString()).isEqualTo("int");
        assertThat(nv.getName().getFieldType()).isEqualTo(nv.getVariableType());
        assertThat(nv.getVariableType().toString())
          .isEqualTo("org.openrewrite.kotlin.KotlinTypeGoatKt{name=field,type=int}");
    }

    @Test
    void fileFunction() {
        J.MethodDeclaration md = cu.getStatements().stream()
            .filter(J.MethodDeclaration.class::isInstance)
              .map(J.MethodDeclaration.class::cast)
                .filter(it -> "function".equals(it.getSimpleName())).findFirst().orElseThrow();

        assertThat(md.getName().getType()).isEqualTo(md.getMethodType());
        assertThat(md.getMethodType().toString())
          .isEqualTo("org.openrewrite.kotlin.KotlinTypeGoatKt{name=function,return=void,parameters=[org.openrewrite.kotlin.C]}");

        J.VariableDeclarations.NamedVariable nv = ((J.VariableDeclarations) md.getParameters().getFirst()).getVariables().getFirst();
        assertThat(nv.getVariableType()).isEqualTo(nv.getName().getFieldType());
        assertThat(nv.getType().toString()).isEqualTo("org.openrewrite.kotlin.C");
        assertThat(nv.getVariableType().toString())
          .isEqualTo("org.openrewrite.kotlin.KotlinTypeGoatKt{name=function,return=void,parameters=[org.openrewrite.kotlin.C]}{name=arg,type=org.openrewrite.kotlin.C}");

        J.VariableDeclarations.NamedVariable inMethod = ((J.VariableDeclarations) md.getBody().getStatements().getFirst()).getVariables().getFirst();
        assertThat(inMethod.getVariableType()).isEqualTo(inMethod.getName().getFieldType());
        assertThat(inMethod.getType().toString()).isEqualTo("int");
        assertThat(inMethod.getVariableType().toString())
          .isEqualTo("org.openrewrite.kotlin.KotlinTypeGoatKt{name=function,return=void,parameters=[org.openrewrite.kotlin.C]}{name=inFun,type=int}");
    }

    @Test
    void kotlinAnyHasNoSuperType() {
        assertThat(goatType.getSupertype().getSupertype()).isNull();
    }

    @Test
    void className() {
        var clazz = (JavaType.Class) this.firstMethodParameter("clazz");
        assertThat(TypeUtils.asFullyQualified(clazz).getFullyQualifiedName()).isEqualTo("org.openrewrite.kotlin.C");
    }

    @Test
    void interfacesContainImplicitAbstractFlag() {
        var clazz = (JavaType.Class) firstMethodParameter("clazz");
        JavaType.Method methodType = methodType("clazz");
        assertThat(clazz.getFlags()).contains(Flag.Abstract);
        assertThat(methodType.getFlags()).contains(Flag.Abstract);
    }

    @Test
    void constructor() {
        JavaType.Method ctor = methodType("<constructor>");
        assertThat(ctor.getDeclaringType().getFullyQualifiedName()).isEqualTo("org.openrewrite.kotlin.KotlinTypeGoat");
    }

    @Test
    void parameterized() {
        var parameterized = (JavaType.Parameterized) firstMethodParameter("parameterized");
        assertThat(parameterized.getType().getFullyQualifiedName()).isEqualTo("org.openrewrite.kotlin.PT");
        assertThat(TypeUtils.asFullyQualified(parameterized.getTypeParameters().getFirst()).getFullyQualifiedName()).isEqualTo("org.openrewrite.kotlin.C");

        J.MethodDeclaration md = goatClassDeclaration.getClassDeclaration().getBody().getStatements().stream()
          .filter(it -> (it instanceof J.MethodDeclaration md1) && "parameterized".equals(md1.getSimpleName()))
          .map(J.MethodDeclaration.class::cast).findFirst().orElseThrow();
        assertThat(md.getMethodType().toString())
          .isEqualTo("org.openrewrite.kotlin.KotlinTypeGoat{name=parameterized,return=org.openrewrite.kotlin.PT<org.openrewrite.kotlin.C>,parameters=[org.openrewrite.kotlin.PT<org.openrewrite.kotlin.C>]}");
        var vd = (J.VariableDeclarations) md.getParameters().getFirst();
        assertThat(vd.getTypeExpression().getType().toString())
          .isEqualTo("org.openrewrite.kotlin.PT<org.openrewrite.kotlin.C>");
        assertThat(((J.ParameterizedType) vd.getTypeExpression()).getClazz().getType().toString())
          .isEqualTo("org.openrewrite.kotlin.PT");
    }

    @Test
    void primitive() {
        // Kotlin's non-nullable primitives (kotlin.Int / kotlin.Boolean / …) are mapped
        // to JVM primitives so Java-authored recipes match against `int` uniformly.
        var kotlinPrimitive = firstMethodParameter("primitive");
        assertThat(kotlinPrimitive).isEqualTo(JavaType.Primitive.Int);
    }

    @Test
    void generic() {
        var generic = (JavaType.GenericTypeVariable) TypeUtils.asParameterized(firstMethodParameter("generic")).getTypeParameters().getFirst();
        assertThat(generic.getName()).isEqualTo("?");
        assertThat(generic.getVariance()).isEqualTo(COVARIANT);
        assertThat(TypeUtils.asFullyQualified(generic.getBounds().getFirst()).getFullyQualifiedName()).isEqualTo("org.openrewrite.kotlin.C");
    }

    @Test
    void genericContravariant() {
        var generic = (JavaType.GenericTypeVariable) TypeUtils.asParameterized(firstMethodParameter("genericContravariant")).getTypeParameters().getFirst();
        assertThat(generic.getName()).isEqualTo("?");
        assertThat(generic.getVariance()).isEqualTo(CONTRAVARIANT);
        assertThat(TypeUtils.asFullyQualified(generic.getBounds().getFirst()).getFullyQualifiedName()).
          isEqualTo("org.openrewrite.kotlin.C");
    }

    @Test
    void genericMultipleBounds() {
        List<JavaType> typeParameters = goatType.getTypeParameters();
        var generic = (JavaType.GenericTypeVariable) typeParameters.getLast();
        assertThat(generic.getName()).isEqualTo("S");
        assertThat(generic.getVariance()).isEqualTo(COVARIANT);
        assertThat(TypeUtils.asFullyQualified(generic.getBounds().getFirst()).getFullyQualifiedName()).isEqualTo("org.openrewrite.kotlin.PT");
        assertThat(TypeUtils.asFullyQualified(generic.getBounds().get(1)).getFullyQualifiedName()).
          isEqualTo("org.openrewrite.kotlin.C");
    }

    @Test
    void genericUnbounded() {
        var generic = (JavaType.GenericTypeVariable) TypeUtils.asParameterized(firstMethodParameter("genericUnbounded")).getTypeParameters().getFirst();
        assertThat(generic.getName()).isEqualTo("U");
        assertThat(generic.getVariance()).isEqualTo(INVARIANT);
        assertThat(generic.getBounds()).isEmpty();
    }

    @Test
    void genericRecursive() {
        var param = (JavaType.Parameterized) firstMethodParameter("genericRecursive");
        JavaType typeParam = param.getTypeParameters().getFirst();
        var generic = (JavaType.GenericTypeVariable) typeParam;
        assertThat(generic.getName()).isEqualTo("?");
        assertThat(generic.getVariance()).isEqualTo(COVARIANT);
        assertThat(TypeUtils.asParameterized(generic.getBounds().getFirst())).isNotNull();

        var elemType = (JavaType.GenericTypeVariable) TypeUtils.asParameterized(generic.getBounds().getFirst()).getTypeParameters().getFirst();
        assertThat(elemType.getName()).isEqualTo("U");
        assertThat(elemType.getVariance()).isEqualTo(COVARIANT);
        assertThat(elemType.getBounds()).hasSize(1);
    }

    @Test
    void innerClass() {
        JavaType.FullyQualified clazz = TypeUtils.asFullyQualified(firstMethodParameter("inner"));
        assertThat(clazz.getFullyQualifiedName()).isEqualTo("org.openrewrite.kotlin.C$Inner");
    }

    @Test
    void inheritedJavaTypeGoat() {
        var clazz = (JavaType.Parameterized) firstMethodParameter("inheritedKotlinTypeGoat");
        assertThat(clazz.getTypeParameters().getFirst().toString()).isEqualTo("Generic{T}");
        assertThat(clazz.getTypeParameters().get(1).toString()).isEqualTo("Generic{U extends org.openrewrite.kotlin.PT<Generic{U}> & org.openrewrite.kotlin.C}");
        assertThat(clazz.toString()).isEqualTo("org.openrewrite.kotlin.KotlinTypeGoat$InheritedKotlinTypeGoat<Generic{T}, Generic{U extends org.openrewrite.kotlin.PT<Generic{U}> & org.openrewrite.kotlin.C}>");
    }

    @Test
    void genericIntersectionType() {
        var clazz = (JavaType.GenericTypeVariable) firstMethodParameter("genericIntersection");
        assertThat(clazz.getBounds().getFirst().toString()).isEqualTo("org.openrewrite.kotlin.KotlinTypeGoat$TypeA");
        assertThat(clazz.getBounds().get(1).toString()).isEqualTo("org.openrewrite.kotlin.PT<Generic{U extends org.openrewrite.kotlin.KotlinTypeGoat$TypeA & org.openrewrite.kotlin.C}>");
        assertThat(clazz.getBounds().get(2).toString()).isEqualTo("org.openrewrite.kotlin.C");
        assertThat(clazz.toString()).isEqualTo("Generic{U extends org.openrewrite.kotlin.KotlinTypeGoat$TypeA & org.openrewrite.kotlin.PT<Generic{U}> & org.openrewrite.kotlin.C}");
    }

    @Test
    void enumTypeA() {
        var clazz = (JavaType.Class) firstMethodParameter("enumTypeA");
        JavaType.Method type = clazz.getMethods().stream()
          .filter(m -> "<constructor>".equals(m.getName()))
          .findFirst()
          .orElseThrow(() -> new IllegalStateException("No constructor found"));
        assertThat(type.toString()).isEqualTo("org.openrewrite.kotlin.KotlinTypeGoat$EnumTypeA{name=<constructor>,return=org.openrewrite.kotlin.KotlinTypeGoat$EnumTypeA,parameters=[]}");

        JavaType.FullyQualified supertype = clazz.getSupertype();
        assertThat(supertype).isNotNull();
        assertThat(supertype.toString()).isEqualTo("java.lang.Enum<org.openrewrite.kotlin.KotlinTypeGoat$EnumTypeA>");
    }

    @Test
    void enumTypeB() {
        var clazz = (JavaType.Class) firstMethodParameter("enumTypeB");
        JavaType.Method type = clazz.getMethods().stream()
          .filter(m -> "<constructor>".equals(m.getName()))
          .findFirst()
          .orElseThrow(() -> new IllegalStateException("No constructor found"));
        assertThat(type.toString()).isEqualTo("org.openrewrite.kotlin.KotlinTypeGoat$EnumTypeB{name=<constructor>,return=org.openrewrite.kotlin.KotlinTypeGoat$EnumTypeB,parameters=[org.openrewrite.kotlin.KotlinTypeGoat$TypeA]}");

        JavaType.FullyQualified supertype = clazz.getSupertype();
        assertThat(supertype).isNotNull();
        assertThat(supertype.toString()).isEqualTo("java.lang.Enum<org.openrewrite.kotlin.KotlinTypeGoat$EnumTypeB>");
    }

    @Test
    void ignoreSourceRetentionAnnotations() {
        JavaType.Parameterized goat = goatType;
        assertThat(goat.getAnnotations()).hasSize(1);
        assertThat(goat.getAnnotations().getFirst().getClassName()).isEqualTo("AnnotationWithRuntimeRetention");

        JavaType.Method clazzMethod = methodType("clazz");
        assertThat(clazzMethod.getAnnotations()).hasSize(1);
        assertThat(clazzMethod.getAnnotations().getFirst().getClassName()).isEqualTo("AnnotationWithRuntimeRetention");
    }

    @Test
    void receiver() {
        JavaType.Method receiverMethod = methodType("receiver");
        assertThat(receiverMethod.toString()).isEqualTo("org.openrewrite.kotlin.KotlinTypeGoat{name=receiver,return=void,parameters=[org.openrewrite.kotlin.KotlinTypeGoat$TypeA,org.openrewrite.kotlin.C]}");
    }

    @Test
    void recursiveIntersection() {
        JavaType.GenericTypeVariable clazz = TypeUtils.asGeneric(firstMethodParameter("recursiveIntersection"));
        assertThat(clazz.toString()).isEqualTo("Generic{U extends org.openrewrite.kotlin.KotlinTypeGoat$Extension<Generic{U}> & org.openrewrite.kotlin.Intersection<Generic{U}>}");
    }

    @Test
    void javaLangObject() {
        // These assertions are all based on the JavaTypeMapper.
        var c = (JavaType.Class) firstMethodParameter("javaType");
        assertThat(c.getFullyQualifiedName()).isEqualTo("java.lang.Object");
        assertThat(c.getSupertype()).isNull();
        assertThat(c.getMethods()).hasSize(13);

        // Assert generic type parameters have the correct type bounds.
        JavaType.Method method = c.getMethods().stream().filter(it -> "getClass".equals(it.getName())).findFirst().orElse(null);
        assertThat(method).isNotNull();
        assertThat(method.toString()).isEqualTo("java.lang.Object{name=getClass,return=java.lang.Class<Generic{?}>,parameters=[]}");

        var returnType = (JavaType.Parameterized) method.getReturnType();
        // Assert the type of the parameterized type contains the type parameter from the source.
        assertThat(returnType.getType().getTypeParameters().getFirst().toString()).isEqualTo("Generic{T}");
    }

    @Test
    void topLevelMembersOfFileOnDiskBelongToFacadeNamedAfterFile(@TempDir Path root) throws IOException {
        assertThat(topLevelMemberOwners(root, "src/main/kotlin/lib/functions.kt", """
          package lib

          fun helper() {}
          val answer = 42
          """)).containsExactly("lib.FunctionsKt", "lib.FunctionsKt");
    }

    @Test
    void topLevelMembersOfFileOnDiskBelongToFacadeNamedByJvmName(@TempDir Path root) throws IOException {
        assertThat(topLevelMemberOwners(root, "src/main/kotlin/lib/functions.kt", """
          @file:JvmName("Helpers")
          package lib

          fun helper() {}
          val answer = 42
          """)).containsExactly("lib.Helpers", "lib.Helpers");
    }

    @Test
    void scriptsWithTheSameFileNameKeepTheirOwnFunctions() {
        assertThat(facadesOfTopLevelFunctions(KotlinParser.builder().build().parseInputs(List.of(
            Parser.Input.fromString(Path.of("a/build.gradle.kts"), "fun first() {}"),
            Parser.Input.fromString(Path.of("b/build.gradle.kts"), "fun second() {}")
          ), null, new InMemoryExecutionContext())
        )).containsExactly("a.build.gradleKts [first]", "b.build.gradleKts [second]");
    }

    @Test
    void multifileClassFacadeListsFunctionsOfEveryPart() {
        assertThat(facadesOfTopLevelFunctions(KotlinParser.builder().build().parse(new InMemoryExecutionContext(),
          """
            @file:JvmName("Utils")
            @file:JvmMultifileClass
            package lib

            fun first() {}
            """,
          """
            @file:JvmName("Utils")
            @file:JvmMultifileClass
            package lib

            fun second() {}
            """
        ))).containsExactly("lib.Utils [first, second]", "lib.Utils [first, second]");
    }

    @Test
    void snippetsParsedTogetherGetTheirOwnFacades() {
        assertThat(facadesOfTopLevelFunctions(KotlinParser.builder().build().parse(new InMemoryExecutionContext(),
          """
            package lib

            fun first() {}
            """,
          """
            package lib

            fun second() {}
            """
        ))).containsExactly("lib.OpenRewriteFile0Kt [first]", "lib.OpenRewriteFile1Kt [second]");
    }

    private static List<String> facadesOfTopLevelFunctions(Stream<SourceFile> sourceFiles) {
        List<String> facades = new ArrayList<>();
        sourceFiles.forEach(sourceFile -> new KotlinIsoVisitor<List<String>>() {
            @Override
            public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, List<String> facades) {
                JavaType.FullyQualified facade = method.getMethodType().getDeclaringType();
                facades.add(facade.getFullyQualifiedName() + " " +
                            facade.getMethods().stream().map(JavaType.Method::getName).sorted().toList());
                return method;
            }
        }.reduce(sourceFile, facades));
        return facades;
    }

    private static List<String> topLevelMemberOwners(Path root, String relativePath, String source) throws IOException {
        Path file = root.resolve(relativePath);
        Files.createDirectories(file.getParent());
        Files.writeString(file, source);
        K.CompilationUnit cu = (K.CompilationUnit) KotlinParser.builder().build()
          .parse(List.of(file), root, new InMemoryExecutionContext())
          .findFirst()
          .orElseThrow();
        return new KotlinIsoVisitor<List<String>>() {
            @Override
            public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, List<String> owners) {
                owners.add(method.getMethodType().getDeclaringType().getFullyQualifiedName());
                return method;
            }

            @Override
            public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, List<String> owners) {
                owners.add(((JavaType.FullyQualified) variable.getVariableType().getOwner()).getFullyQualifiedName());
                return variable;
            }
        }.reduce(cu, new ArrayList<>());
    }

    @Nested
    @SuppressWarnings({"KotlinConstantConditions", "RedundantExplicitType"})
    class ParsingTest implements RewriteTest {

        @Test
        void accessorMethodTypesUseJvmNames() {
            rewriteRun(
              kotlin(
                """
                  class K {
                      var isOpen: Boolean = false
                          get() = field
                          set(value) { field = value }

                      @get:JvmName("named")
                      @set:JvmName("assign")
                      var j: Int = 0
                          get() = field
                          set(value) { field = value }
                  }
                  """,
                spec -> spec.afterRecipe(cu -> {
                    List<String> names = new ArrayList<>();
                    new KotlinIsoVisitor<List<String>>() {
                        @Override
                        public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, List<String> names) {
                            names.add(method.getMethodType().getName());
                            return method;
                        }
                    }.visit(cu, names);
                    assertThat(names).containsExactly("isOpen", "setOpen", "named", "assign");
                })
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/303")
        @Test
        void coneTypeProjection() {
            rewriteRun(
              kotlin(
                """
                  val newList = buildList {
                      addAll(listOf(""))
                  }
                  """,
                    spec -> spec.afterRecipe(cu -> {
                        var methodMatcher = new MethodMatcher("kotlin.collections.MutableList addAll(..)");
                        var found = new KotlinIsoVisitor<AtomicBoolean>() {
                            @Override
                            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, AtomicBoolean found) {
                                if (methodMatcher.matches(method)) {
                                    assertThat(method.getMethodType().toString()).isEqualTo("kotlin.collections.MutableList<Generic{E}>{name=addAll,return=boolean,parameters=[kotlin.collections.Collection<kotlin.String>]}");
                                    found.set(true);
                                }
                                return super.visitMethodInvocation(method, found);
                            }
                        }.reduce(cu, new AtomicBoolean(false));
                        assertThat(found.get()).isTrue();
                    })
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/199")
        @Test
        void coneFlexibleType() {
            //noinspection RemoveRedundantQualifierName
            rewriteRun(
              kotlin(
                """
                  import java.lang.invoke.TypeDescriptor.OfField

                  abstract class Foo<T> : OfField<Foo<Any>>
                  """,
                    spec -> spec.afterRecipe(cu -> {
                        var found = new KotlinIsoVisitor<AtomicBoolean>() {
                            @Override
                            public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, AtomicBoolean found) {
                                if ("Foo".equals(classDecl.getSimpleName())) {
                                    assertThat(classDecl.getImplements().getFirst().getType().toString()).isEqualTo("java.lang.invoke.TypeDescriptor$OfField<Foo<kotlin.Any>>");
                                    found.set(true);
                                }
                                return super.visitClassDeclaration(classDecl, found);
                            }
                        }.reduce(cu, new AtomicBoolean(false));
                        assertThat(found.get()).isTrue();
                    })
              )
            );
        }

        @Test
        void genericIntersectionType() {
            rewriteRun(
              kotlin(
                """
                  val l = listOf ( "foo" to "1" , "bar" to 2 )
                  """,
                    spec -> spec.afterRecipe(cu -> {
                        var methodMatcher = new MethodMatcher("kotlin.collections.CollectionsKt listOf(..)");
                        var found = new KotlinIsoVisitor<AtomicBoolean>() {
                            @Override
                            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, AtomicBoolean found) {
                                if (methodMatcher.matches(method)) {
                                    assertThat(method.getMethodType().toString())
                                            .isEqualTo("kotlin.collections.CollectionsKt{name=listOf,return=kotlin.collections.List<kotlin.Pair<kotlin.String, Generic{kotlin.Comparable<Generic{?}> & java.io.Serializable}>>,parameters=[kotlin.Array<Generic{? extends Generic{T}}>]}");
                                    found.set(true);
                                }
                                return super.visitMethodInvocation(method, found);
                            }
                        }.reduce(cu, new AtomicBoolean(false));
                        assertThat(found.get()).isTrue();
                    })
              )
            );
        }

        @Test
        void implicitInvoke() {
            rewriteRun(
              kotlin(
                """
                  val block: Collection<Any>.() -> Unit = {}
                  val r = listOf("descriptor").block()
                  """,
                    spec -> spec.afterRecipe(cu -> {
                        var found = new AtomicBoolean(false);
                        new KotlinIsoVisitor<AtomicBoolean>() {
                            final MethodMatcher matcher = new MethodMatcher("kotlin.Function1 block(..)");

                            @Override
                            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, AtomicBoolean atomicBoolean) {
                                if (matcher.matches(method)) {
                                    assertThat(method.getMethodType().toString()).isEqualTo("kotlin.Function1<Generic{P1}, Generic{R}>{name=block,return=void,parameters=[kotlin.collections.Collection<kotlin.Any>]}");
                                    found.set(true);
                                }
                                return super.visitMethodInvocation(method, atomicBoolean);
                            }
                        }.visit(cu, found);
                        assertThat(found.get()).isTrue();
                    })
              )
            );
        }

        @Test
        void coneProjection() {
            rewriteRun(
              kotlin(
                """
                  val map = mapOf(Pair("one", 1)) as? Map<*, *>
                  val s = map.orEmpty().entries.joinToString { (key, value) -> "$key: $value" }
                  """,
                    spec -> spec.afterRecipe(cu -> {
                        var found = new KotlinIsoVisitor<AtomicBoolean>() {
                            @Override
                            public J.FieldAccess visitFieldAccess(J.FieldAccess fieldAccess, AtomicBoolean found) {
                                if ("entries".equals(fieldAccess.getSimpleName())) {
                                    assertThat(fieldAccess.getName().getType().toString())
                                            .isEqualTo("kotlin.collections.Set<kotlin.collections.Map$Entry<Generic{?}, kotlin.Any>>");
                                    assertThat(fieldAccess.getName().getFieldType().toString())
                                            .isEqualTo("kotlin.collections.Map{name=entries,type=kotlin.collections.Set<kotlin.collections.Map$Entry<Generic{?}, kotlin.Any>>}");
                                    found.set(true);
                                }
                                return super.visitFieldAccess(fieldAccess, found);
                            }
                        }.reduce(cu, new AtomicBoolean(false));
                        assertThat(found.get()).isTrue();
                    })
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/366")
        @Test
        void doesNotNpe() {
            rewriteRun(
              kotlin(
                """
                  class BuilderClass
                  class A {
                      val builder = BuilderClass::class.java.constructors[0].newInstance()!!
                  }
                  """
              )
            );
        }

        @Test
        void println() {
            //noinspection RemoveRedundantQualifierName
            rewriteRun(
              kotlin(
                """
                  fun method() {
                      println("foo")
                  }
                  """,
                    spec -> spec.afterRecipe(cu -> {
                        var found = new AtomicBoolean(false);
                        new KotlinIsoVisitor<AtomicBoolean>() {
                            @Override
                            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, AtomicBoolean atomicBoolean) {
                                if ("println".equals(method.getSimpleName())) {
                                    assertThat(method.getMethodType().toString()).isEqualTo("kotlin.io.ConsoleKt{name=println,return=void,parameters=[kotlin.Any]}");
                                    found.set(true);
                                }
                                return super.visitMethodInvocation(method, atomicBoolean);
                            }
                        }.visit(cu, found);
                        assertThat(found.get()).isTrue();
                    })
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite/issues/7427")
        @Test
        void constructorParameterTypesRemapKotlinBuiltinsForJavaOrigin() {
            // A Kotlin call into a Java-origin constructor taking `String` / `Throwable`
            // must surface parameter types as the JVM `java.lang.String` /
            // `java.lang.Throwable`, not the Kotlin builtins, so `MethodMatcher` patterns
            // written against the Java FQN match. Jackson's JsonGenerationException is the
            // motivating case from #7427. Kotlin-declared signatures are intentionally
            // left as-is — see #7428 review discussion.
            rewriteRun(
              kotlin(
                """
                  import com.fasterxml.jackson.core.JsonGenerationException
                  import com.fasterxml.jackson.core.JsonGenerator

                  fun example(gen: JsonGenerator, cause: Throwable) {
                      throw JsonGenerationException("message", cause, gen)
                  }
                  """,
                spec -> spec.afterRecipe(cu -> {
                    var matcher = new MethodMatcher("com.fasterxml.jackson.core.JsonGenerationException <constructor>(String, Throwable, com.fasterxml.jackson.core.JsonGenerator)");
                    AtomicBoolean found = new KotlinIsoVisitor<AtomicBoolean>() {
                        @Override
                        public J.NewClass visitNewClass(J.NewClass newClass, AtomicBoolean found) {
                            var paramTypes = newClass.getConstructorType().getParameterTypes();
                            assertThat(paramTypes.get(0).toString()).isEqualTo("java.lang.String");
                            assertThat(paramTypes.get(1).toString()).isEqualTo("java.lang.Throwable");
                            assertThat(matcher.matches(newClass)).isTrue();
                            found.set(true);
                            return super.visitNewClass(newClass, found);
                        }
                    }.reduce(cu, new AtomicBoolean());
                    assertThat(found.get()).isTrue();
                })
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite/issues/7730")
        @Test
        void staticMethodParameterTypesRemapKotlinBuiltinsForJavaOrigin() {
            // Companion to constructorParameterTypesRemapKotlinBuiltinsForJavaOrigin: a Kotlin
            // call to a Java-origin static method taking `String` must also surface the JVM
            // `java.lang.String`. The static-method path reaches KotlinTypeMapping with an
            // Enhancement-origin FIR wrapper as `parent` rather than the FirJavaClass, so it
            // previously skipped the remap and leaked `kotlin.String` into parameterTypes.
            rewriteRun(
              kotlin(
                """
                  import com.fasterxml.jackson.core.JsonPointer

                  fun example() = JsonPointer.compile("/x")
                  """,
                spec -> spec.afterRecipe(cu -> {
                    var matcher = new MethodMatcher("com.fasterxml.jackson.core.JsonPointer compile(String)");
                    AtomicBoolean found = new KotlinIsoVisitor<AtomicBoolean>() {
                        @Override
                        public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, AtomicBoolean found) {
                            if ("compile".equals(method.getSimpleName())) {
                                var paramTypes = method.getMethodType().getParameterTypes();
                                assertThat(paramTypes.get(0).toString()).isEqualTo("java.lang.String");
                                assertThat(matcher.matches(method)).isTrue();
                                found.set(true);
                            }
                            return super.visitMethodInvocation(method, found);
                        }
                    }.reduce(cu, new AtomicBoolean());
                    assertThat(found.get()).isTrue();
                })
              )
            );
        }

        @Test
        void whenExpression() {
            rewriteRun(
              kotlin(
                """
                  @Suppress("UNUSED_VARIABLE")
                  fun method() {
                      val condition: Int = 11
                      val a = when {
                          condition < 20   ->    'c'
                          condition < 10   ->    -1
                          condition > 10   ->    (true)
                          else             ->    0.9
                      }
                  }
                  """,
                    spec -> spec.afterRecipe(cu -> {
                        var found = new KotlinIsoVisitor<AtomicBoolean>() {
                            @Override
                            public K.When visitWhen(K.When when, AtomicBoolean found) {
                                if (when.getType() instanceof JavaType.GenericTypeVariable) {
                                    assertThat(when.getType().toString()).isEqualTo("Generic{kotlin.Comparable<Generic{?}> & java.io.Serializable}");
                                    found.set(true);
                                }
                                return super.visitWhen(when, found);
                            }
                        }.reduce(cu, new AtomicBoolean(false));
                        assertThat(found.get()).isTrue();
                    })
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite/issues/6140")
        @Test
        void companionObject() {
            rewriteRun(
              kotlin(
                """
                  import kotlin.random.*
                  
                  val foo = Random.nextLong(0, 1)
                  """,
                    spec -> spec.afterRecipe(cu -> {
                        J.VariableDeclarations.NamedVariable foo = ((J.VariableDeclarations) cu.getStatements().get(0)).getVariables().get(0);
                        var random = (J.Identifier) ((J.MethodInvocation) foo.getInitializer()).getSelect();
                        var randomType = (JavaType.Class) random.getType();
                        assertThat(randomType.getFullyQualifiedName()).isEqualTo("kotlin.random.Random");
                        assertThat(randomType.getSupertype().toString()).isEqualTo("java.lang.Object");
                    })
              )
            );
        }

        // All operator expressions on Kotlin primitives flow through the type()
        // dispatch with a ConeClassLikeType and get the JVM primitive remap, so
        // `kotlin.Int` surfaces uniformly as `int` across unary, binary, and
        // assignment-operator forms.
        @CsvSource(value = {
          "n++~int",
          "--n~int",
          "n += a~int",
          "n = a + b~int"
        }, delimiter = '~')
        @ParameterizedTest
        void operatorOverload(String p1, String p2) {
            rewriteRun(
              kotlin(
                """
                  class Foo {
                      fun bar(a: Int, b: Int) {
                          var n = 0
                          %s
                      }
                  }
                  """.formatted(p1), spec -> spec.afterRecipe(cu -> {
                    var found = new AtomicBoolean(false);
                    new KotlinIsoVisitor<AtomicBoolean>() {
                        @Override
                        public J.AssignmentOperation visitAssignmentOperation(J.AssignmentOperation assignOp, AtomicBoolean atomicBoolean) {
                            if (p2.equals(String.valueOf(assignOp.getType()))) {
                                found.set(true);
                            }
                            return super.visitAssignmentOperation(assignOp, atomicBoolean);
                        }

                        @Override
                        public J.Unary visitUnary(J.Unary unary, AtomicBoolean b) {
                            if (p2.equals(String.valueOf(unary.getType()))) {
                                found.set(true);
                            }
                            return super.visitUnary(unary, b);
                        }

                        @Override
                        public J.Binary visitBinary(J.Binary binary, AtomicBoolean b) {
                            if (p2.equals(String.valueOf(binary.getType()))) {
                                found.set(true);
                            }
                            return super.visitBinary(binary, b);
                        }
                    }.visit(cu, found);
                    assertThat(found.get()).isTrue();
                })
              )
            );
        }

        @CsvSource(value = {
          // Method type on overload with no named arguments.
          "foo(\"\", 1, true)~org.example.OpenRewriteFile0Kt{name=foo,return=void,parameters=[kotlin.String,int,boolean]}",
          // Method type on overload with named arguments.
          "foo(b = 1)~org.example.OpenRewriteFile0Kt{name=foo,return=void,parameters=[int,boolean]}",
          // Method type when named arguments are declared out of order.
          "foo(trailingLambda = {}, noDefault = true, c = true, b = 1)~org.example.OpenRewriteFile0Kt{name=foo,return=void,parameters=[kotlin.String,int,boolean,boolean,kotlin.Function0<void>]}",
          // Method type with trailing lambda
          "foo(b = 1, noDefault = true) {}~org.example.OpenRewriteFile0Kt{name=foo,return=void,parameters=[kotlin.String,int,boolean,boolean,kotlin.Function0<void>]}"
        }, delimiter = '~')
        @ParameterizedTest
        void methodInvocationWithDefaults(String invocation, String methodType) {
            rewriteRun(
              kotlin(
                """
                  package org.example
                  
                  fun <T> foo(b: T, c: Boolean = true) {
                      foo("", b, true, c) {}
                  }
                  fun <T> foo(a: String = "", b: T, c: Boolean = true) {
                      foo(a, b, true, c) {}
                  }
                  fun <T> foo(a: String = "", b: T, noDefault: Boolean , c: Boolean = true, trailingLambda: () -> Unit) {
                  }
                  fun m() {
                      %s
                  }
                  """.formatted(invocation), spec -> spec.afterRecipe(cu -> {
                    var matcher = new MethodMatcher("*..* foo(..)");
                    var methodFound = new KotlinIsoVisitor<AtomicBoolean>() {
                        @Override
                        public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, AtomicBoolean found) {
                            if (!"m".equals(method.getSimpleName())) {
                                return method;
                            }
                            return super.visitMethodDeclaration(method, found);
                        }

                        @Override
                        public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, AtomicBoolean found) {
                            if (matcher.matches(method)) {
                                assertThat(method.getMethodType()).satisfies(m -> {
                                    assertThat(m.toString()).isEqualTo(methodType);
                                    assertThat(m.getDeclaringType())
                                      .satisfies(it -> {
                                          assertThat(it.getFullyQualifiedName()).isEqualTo("org.example.OpenRewriteFile0Kt");
                                          assertThat(it.getMethods()).extracting(JavaType.Method::getName).containsExactlyInAnyOrder("foo", "foo", "foo", "m");
                                      });
                                });
                                found.set(true);
                            }
                            return super.visitMethodInvocation(method, found);
                        }
                    }.reduce(cu, new AtomicBoolean(false));
                    assertThat(methodFound.get()).isTrue();
                })
              )
            );
        }

        @Test
        void operatorOverload() {
            rewriteRun(
              kotlin(
                """
                  @Suppress("UNUSED_PARAMETER")
                  class Foo {
                      operator fun contains(element: Int): Boolean {
                          return true
                      }
                      val b = 1 !in listOf(2)
                      val a = 1 !in Foo()
                  }
                  """,
                    spec -> spec.afterRecipe(cu -> new KotlinIsoVisitor<Integer>() {
                        @Override
                        public K.Binary visitBinary(K.Binary binary, Integer integer) {
                            JavaType type = binary.getType();
                            assertThat(type).isEqualTo(JavaType.Primitive.Boolean);
                            return binary;
                        }
                    }.visit(cu, 0))
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/464")
        @Test
        void fieldAccessOnSuperType() {
            rewriteRun(
              kotlin(
                """
                  open class A {
                      val id: Int = 0
                  }
                  class B : A() {
                      fun get(): Int {
                          return super.id
                      }
                  }
                  """,
                    spec -> spec.afterRecipe(cu -> {
                        var found = new AtomicBoolean(false);
                        new KotlinIsoVisitor<Integer>() {
                            @Override
                            public J.FieldAccess visitFieldAccess(J.FieldAccess fieldAccess, Integer integer) {
                                assertThat(fieldAccess.getType().toString()).isEqualTo("int");
                                found.set(true);
                                return super.visitFieldAccess(fieldAccess, integer);
                            }
                        }.visit(cu, 0);
                        assertThat(found.get()).isTrue();
                    })
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/464")
        @Test
        void parameterizedType() {
            rewriteRun(
              kotlin(
                """
                  import java.util.ArrayList

                  class Foo {
                      val l: ArrayList<String> = ArrayList<String>()
                  }
                  """,
                    spec -> spec.afterRecipe(cu -> {
                        var found = new AtomicBoolean(false);
                        new KotlinIsoVisitor<Integer>() {
                            @Override
                            public J.ParameterizedType visitParameterizedType(J.ParameterizedType type, Integer integer) {
                                assertThat(type.getType().toString()).isEqualTo("java.util.ArrayList<kotlin.String>");
                                assertThat(type.getClazz().getType().toString()).isEqualTo("java.util.ArrayList");
                                found.set(true);
                                return super.visitParameterizedType(type, integer);
                            }
                        }.visit(cu, 0);
                        assertThat(found.get()).isTrue();
                    })
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/464")
        @SuppressWarnings("UnusedReceiverParameter")
        @Test
        void parameterizedReceiver() {
            rewriteRun(
              kotlin(
                """
                  class SomeParameterized<T>
                  val SomeParameterized < Int > . receivedMember : Int
                      get ( ) = 42
                  """,
                    spec -> spec.afterRecipe(cu -> new KotlinIsoVisitor<Integer>() {
                        @Override
                        public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, Integer integer) {
                            assertThat(classDecl.getType().toString()).isEqualTo("SomeParameterized<Generic{T}>");
                            assertThat(classDecl.getName().getType().toString()).isEqualTo("SomeParameterized<Generic{T}>");
                            return super.visitClassDeclaration(classDecl, integer);
                        }

                        @Override
                        public K.Property visitProperty(K.Property property, Integer integer) {
                            assertThat(property.getReceiver().getType().toString()).isEqualTo("SomeParameterized<int>");
                            assertThat(((J.ParameterizedType) property.getReceiver()).getClazz().getType().toString()).isEqualTo("SomeParameterized");
                            return super.visitProperty(property, integer);
                        }

                        @Override
                        public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, Integer integer) {
                            assertThat(variable.getVariableType().toString()).isEqualTo("OpenRewriteFile0Kt{name=receivedMember,type=int}");
                            assertThat(variable.getName().getType().toString()).isEqualTo("int");
                            assertThat(variable.getName().getFieldType().toString()).isEqualTo("OpenRewriteFile0Kt{name=receivedMember,type=int}");
                            return super.visitVariable(variable, integer);
                        }
                    }.visit(cu, 0))
              )
            );
        }

        @Test
        void destructs() {
            rewriteRun(
              kotlin(
                """
                  @Suppress("UNUSED_VARIABLE")
                  fun foo() {
                      val ( a , b , c ) = Triple ( 1 , 2 , 3 )
                  }
                  """,
                    spec -> spec.afterRecipe(cu -> {
                        var found = new KotlinIsoVisitor<AtomicBoolean>() {
                            @Override
                            public K.DestructuringPattern visitDestructuringPattern(K.DestructuringPattern pattern, AtomicBoolean found) {
                                found.set(true);
                                assertThat(pattern.getType().toString()).isEqualTo("kotlin.Triple<int, int, int>");
                                return super.visitDestructuringPattern(pattern, found);
                            }

                            @Override
                            public J.NewClass visitNewClass(J.NewClass newClass, AtomicBoolean found) {
                                if ("Triple".equals(((J.Identifier) newClass.getClazz()).getSimpleName())) {
                                    assertThat(newClass.getClazz().getType().toString()).isEqualTo("kotlin.Triple");
                                    assertThat(newClass.getConstructorType().toString()).isEqualTo("kotlin.Triple<int, int, int>{name=<constructor>,return=kotlin.Triple<int, int, int>,parameters=[int,int,int]}");
                                }
                                return super.visitNewClass(newClass, found);
                            }

                            @Override
                            public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, AtomicBoolean found) {
                                if (variable.getDeclarator() instanceof K.DestructuringPattern) {
                                    // The declaration names no variable of its own; it is typed by the synthetic
                                    // receiver the component calls are made on.
                                    assertThat(variable.getVariableType().toString())
                                            .isEqualTo("OpenRewriteFile0Kt{name=foo,return=void,parameters=[]}{name=<destruct>,type=kotlin.Triple<int, int, int>}");
                                    return super.visitVariable(variable, found);
                                }
                                switch (variable.getSimpleName()) {
                                    case "a" -> {
                                        assertThat(variable.getVariableType().toString())
                                                .isEqualTo("OpenRewriteFile0Kt{name=foo,return=void,parameters=[]}{name=a,type=int}");
                                        assertThat(variable.getInitializer()).isNull();
                                    }
                                    case "b" -> {
                                        assertThat(variable.getVariableType().toString())
                                                .isEqualTo("OpenRewriteFile0Kt{name=foo,return=void,parameters=[]}{name=b,type=int}");
                                        assertThat(variable.getInitializer()).isNull();
                                    }
                                    case "c" -> {
                                        assertThat(variable.getVariableType().toString())
                                                .isEqualTo("OpenRewriteFile0Kt{name=foo,return=void,parameters=[]}{name=c,type=int}");
                                        assertThat(variable.getInitializer()).isNull();
                                    }
                                }
                                return super.visitVariable(variable, found);
                            }
                        }.reduce(cu, new AtomicBoolean(false));
                        assertThat(found.get()).isTrue();
                    })
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/374")
        @SuppressWarnings("CanBePrimaryConstructorProperty")
        @Test
        void privateToThisModifier() {
            rewriteRun(
              kotlin(
                """
                  @file:Suppress("UNUSED_VARIABLE")
                  class A<in T>(t: T) {
                      private val t: T = t // visibility for t is PRIVATE_TO_THIS

                      fun test() {
                          val x: T = t // correct
                          val y: T = this.t // also correct
                      }
                  }
                  """
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/373")
        @Test
        void javaTypeFullyQualified() {
            rewriteRun(
              kotlin(
                """
                  @file:Suppress("UNUSED_PARAMETER")
                  open class Object<T>
                  class Test(name: String, any: Any)

                  fun <T> foo(name: String) =
                      Test(name, object : Object<T>() {})
                  """
              )
            );
        }

        @Test
        void variableTypes() {
            rewriteRun(
              kotlin(
                """
                  @file:Suppress("UNUSED_VARIABLE")
                  val foo1: Int = 42
                  class Foo(val foo2: Int) {
                      val foo3: Int = 42
                      fun m(foo4: Int) {
                          val use: Int = foo4
                      }
                  }
                  """,
                    spec -> spec.afterRecipe(cu -> new KotlinIsoVisitor<Integer>() {
                        @Override
                        public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, Integer integer) {
                            switch (variable.getSimpleName()) {
                                case "foo1": {
                                    assertThat(variable.getVariableType().toString()).isEqualTo("OpenRewriteFile0Kt{name=foo1,type=int}");
                                    break;
                                }
                                case "foo2": {
                                    assertThat(variable.getVariableType().toString()).isEqualTo("Foo{name=foo2,type=int}");
                                    break;
                                }
                                case "foo3": {
                                    assertThat(variable.getVariableType().toString()).isEqualTo("Foo{name=foo3,type=int}");
                                    break;
                                }
                                case "foo4": {
                                    assertThat(variable.getVariableType().toString()).isEqualTo("Foo{name=m,return=void,parameters=[int]}{name=foo4,type=int}");
                                    break;
                                }
                            }
                            return super.visitVariable(variable, integer);
                        }
                    }.visit(cu, 0))
              )
            );
        }

        @Test
        void packageStaticModifier() {
            rewriteRun(
              kotlin(
                """
                  import java.rmi.server.RemoteStub

                  class A : RemoteStub()
                  """
              )
            );
        }

        @Test
        void unknownIdentifier() {
            rewriteRun(
              kotlin(
                //language=none
                "class A : RemoteStub",
                    spec -> spec.afterRecipe(cu ->
                        new KotlinIsoVisitor<Integer>() {
                            @Override
                            public J.Identifier visitIdentifier(J.Identifier identifier, Integer integer) {
                                if ("RemoteStub".equals(identifier.getSimpleName())) {
                                    assertThat(identifier.getType()).isNull();
                                }
                                return super.visitIdentifier(identifier, integer);
                            }
                        }.visit(cu, 0))
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/461")
        @Test
        void multipleBounds() {
            rewriteRun(
              kotlin(
                """
                  interface A
                  interface B
                  interface C
                  interface D

                  class KotlinTypeGoat<T, S>  where   S : A, T : D, S : B, T : C
                  """,
                    spec -> spec.afterRecipe(cu -> {
                        var found = new AtomicBoolean(false);
                        new KotlinIsoVisitor<AtomicBoolean>() {
                            @Override
                            public K.ClassDeclaration visitClassDeclaration(K.ClassDeclaration classDeclaration, AtomicBoolean atomicBoolean) {
                                if ("KotlinTypeGoat".equals(classDeclaration.getClassDeclaration().getSimpleName())) {
                                    List<J.TypeParameter> constraints = classDeclaration.getTypeConstraints().getConstraints();
                                    for (int i = 0; i < constraints.size(); i++) {
                                        J.TypeParameter p = constraints.get(i);
                                        switch (i) {
                                            case 0:
                                                assertThat(p.getName().getType().toString()).isEqualTo("A");
                                                break;
                                            case 1:
                                                assertThat(p.getName().getType().toString()).isEqualTo("D");
                                                break;
                                            case 2:
                                                assertThat(p.getName().getType().toString()).isEqualTo("B");
                                                break;
                                            case 3:
                                                assertThat(p.getName().getType().toString()).isEqualTo("C");
                                                found.set(true);
                                                break;
                                        }
                                    }
                                }
                                return super.visitClassDeclaration(classDeclaration, atomicBoolean);
                            }
                        }.visit(cu, found);
                        assertThat(found.get()).isTrue();
                    })
              )
            );
        }

        @Test
        void nullJavaClassifierType() {
            rewriteRun(
              spec -> spec.parser(KotlinParser.builder().classpath("javapoet","compile-testing")),
              kotlin(
                //language=none  turn off language inspection, since the test does not have access to the class path.
                """
                  package org.openrewrite.kotlin

                  import com.google.testing.compile.Compilation
                  import com.google.testing.compile.CompilationSubject
                  import com.google.testing.compile.Compiler.javac
                  import com.squareup.javapoet.JavaFile

                  class Test {
                      fun assertCompilesJava(javaFiles: Collection<JavaFile>): Compilation {
                          val result = javac()
                              .withOptions("-parameters")
                              .compile(javaFiles.map(JavaFile::toJavaFileObject))
                          CompilationSubject.assertThat(result).succeededWithoutWarnings()
                          return result
                      }
                  }
                  """
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/473")
        @ParameterizedTest
        @ValueSource(strings = {
          // Multiple levels of parameterized types. Non-nullable Int collapses to JVM
          // primitive `int`; nullable Int? remains the boxed kotlin.Int class.
          "val map: Map<Map<Int, Int>, Map<Int?, Int?>> = mapOf()",
          // ConeTypeParameterType
          "val <T : Any> Collection<T>.nullable: Collection<T?>"
        })
        void typeParameters(String value) {
            rewriteRun(
              kotlin("%s".formatted(value),
                spec -> spec.afterRecipe(cu -> {
                    var found = new AtomicBoolean(false);
                    new KotlinIsoVisitor<Integer>() {
                        @Override
                        public J.Identifier visitIdentifier(J.Identifier identifier, Integer integer) {
                            if ("Int".equals(identifier.getSimpleName())) {
                                String typeStr = identifier.getType().toString();
                                assertThat(typeStr).isIn("int", "kotlin.Int");
                                found.set(true);
                            } else if ("T".equals(identifier.getSimpleName())) {
                                assertThat(identifier.getType().toString()).isEqualTo("Generic{T extends java.lang.Object}");
                                found.set(true);
                            }
                            return super.visitIdentifier(identifier, integer);
                        }
                    }.visit(cu, 0);
                    assertThat(found.get()).isTrue();
                })
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/479")
        @Test
        void quotedIdentifier() {
            //noinspection RemoveRedundantBackticks,RemoveRedundantQualifierName
            rewriteRun(
              kotlin(
                "val n = java.lang.Integer.`MAX_VALUE`",
                spec -> spec.afterRecipe(cu -> {
                      var found = new AtomicBoolean(false);
                    new KotlinIsoVisitor<Integer>() {
                        @Override
                        public J.Identifier visitIdentifier(J.Identifier identifier, Integer integer) {
                            if ("MAX_VALUE".equals(identifier.getSimpleName())) {
                                assertThat(identifier.getFieldType().getName()).isEqualTo("MAX_VALUE");
                                found.set(true);
                            }
                            return super.visitIdentifier(identifier, integer);
                        }
                    }.visit(cu, 0);
                    assertThat(found.get()).isTrue();
                })
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/483")
        @Test
        void unusedVar() {
            //noinspection RemoveRedundantBackticks,RemoveRedundantQualifierName
            rewriteRun(
              kotlin(
                "val unused: (Int, Int) -> Int = { _, y -> y }",
                spec -> spec.afterRecipe(cu -> {
                    var found = new AtomicBoolean(false);
                    new KotlinIsoVisitor<Integer>() {
                        @Override
                        public J.Identifier visitIdentifier(J.Identifier identifier, Integer integer) {
                            if ("_".equals(identifier.getSimpleName())) {
                                assertThat(identifier.getFieldType().getName()).isEqualTo("_");
                                found.set(true);
                            }
                            return super.visitIdentifier(identifier, integer);
                        }
                    }.visit(cu, 0);
                    assertThat(found.get()).isTrue();
                })
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/481")
        @Test
        void getAndSetMethodNames() {
            //noinspection RemoveRedundantBackticks,RemoveRedundantQualifierName
            rewriteRun(
              kotlin(
                """
                  class Test {
                      var stringRepresentation : String = ""
                          get ( ) = field
                          set ( value ) {
                              field = value
                          }
                  }
                  """,
                spec -> spec.afterRecipe(cu -> {
                    var getMatcher = new MethodMatcher("Test getStringRepresentation()");
                    var foundGet = new AtomicBoolean(false);

                    var setMatcher = new MethodMatcher("Test setStringRepresentation(..)");
                    var foundSet = new AtomicBoolean(false);
                    new KotlinIsoVisitor<Integer>() {
                        @Override
                        public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, Integer integer) {
                            if (getMatcher.matches(method.getMethodType())) {
                                foundGet.set(true);
                            } else if (setMatcher.matches(method.getMethodType())) {
                                foundSet.set(true);
                            }
                            return super.visitMethodDeclaration(method, integer);
                        }
                    }.visit(cu, 0);
                    assertThat(foundGet.get()).isTrue();
                    assertThat(foundSet.get()).isTrue();
                })
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/483")
        @SuppressWarnings("HasPlatformType")
        @Test
        void isStaticFlag() {
            //noinspection RemoveRedundantBackticks,RemoveRedundantQualifierName
            rewriteRun(
              kotlin(
                "val i = Integer.valueOf(1)",
                spec -> spec.afterRecipe(cu -> {
                    var found = new AtomicBoolean(false);
                    var matcher = new MethodMatcher("java.lang.Integer valueOf(..)");
                    new KotlinIsoVisitor<Integer>() {
                        @Override
                        public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer integer) {
                            if (matcher.matches(method)) {
                                assertThat(Flag.hasFlags(method.getMethodType().getFlagsBitMap(), Flag.Static)).isTrue();
                                found.set(true);
                            }
                            return super.visitMethodInvocation(method, integer);
                        }
                    }.visit(cu, 0);
                    assertThat(found.get()).isTrue();
                })
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/493")
        @Test
        void escapedImport() {
            //noinspection RemoveRedundantBackticks
            rewriteRun(
              kotlin(
                """
                  @file:Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                  import `java`.`util`.`List`
                  """,
                spec -> spec.afterRecipe(cu -> {
                    var found = new AtomicBoolean(false);
                    new KotlinIsoVisitor<Integer>() {
                        @Override
                        public J.Identifier visitIdentifier(J.Identifier identifier, Integer integer) {
                            assertThat(identifier.getSimpleName().startsWith("`")).isFalse();
                            return super.visitIdentifier(identifier, integer);
                        }

                        @Override
                        public J.Import visitImport(J.Import _import, Integer integer) {
                            assertThat(_import.getQualid().getType().toString()).isEqualTo("java.util.List");
                            found.set(true);
                            return super.visitImport(_import, integer);
                        }
                    }.visit(cu, 0);
                    assertThat(found.get()).isTrue();
                })
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/485")
        @SuppressWarnings("SuspiciousCallableReferenceInLambda")
        @Test
        void memberReference() {
            //noinspection RemoveRedundantBackticks
            rewriteRun(
              kotlin(
                """
                  class Test ( val answer : Int )
                  fun method ( ) {
                      val l = listOf ( Test ( 42 ) )
                      l . map { Test :: answer }
                  }
                  """,
                spec -> spec.afterRecipe(cu -> {
                    var found = new AtomicBoolean(false);
                    new KotlinIsoVisitor<Integer>() {
                        @Override
                        public J.MemberReference visitMemberReference(J.MemberReference memberRef, Integer integer) {
                            assertThat(memberRef.getType().toString()).isEqualTo("kotlin.reflect.KProperty1<Test, int>");
                            found.set(true);
                            return super.visitMemberReference(memberRef, integer);
                        }
                    }.visit(cu, 0);
                    assertThat(found.get()).isTrue();
                })
              )
            );
        }

        @CsvSource(value = {
          "fun foo(l: MutableList<String>) { @Suppress l += \"x\" }~kotlin.Suppress",
          "val releaseDates: List< @Suppress String > = emptyList()~kotlin.Suppress"
        }, delimiter = '~')
        @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/485")
        @ParameterizedTest
        void annotationOnKotlinConeType(String input, String type) {
            //noinspection RemoveRedundantBackticks
            rewriteRun(
              kotlin(
                      "%s".formatted(input),
                spec -> spec.afterRecipe(cu -> {
                    var found = new AtomicBoolean(false);
                    new KotlinIsoVisitor<Integer>() {
                        @Override
                        public J.Annotation visitAnnotation(J.Annotation annotation, Integer integer) {
                            assertThat(annotation.getType().toString()).isEqualTo(type);
                            found.set(true);
                            return super.visitAnnotation(annotation, integer);
                        }
                    }.visit(cu, 0);
                    assertThat(found.get()).isTrue();
                })
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/506")
        @Test
        void methodTypeOnMethodInvocation() {
            //noinspection RemoveRedundantBackticks
            rewriteRun(
              kotlin(
                "val arr = listOf(1, 2, 3)",
                spec -> spec.afterRecipe(cu -> {
                    var found = new AtomicBoolean(false);
                    new KotlinIsoVisitor<Integer>() {
                        @Override
                        public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer integer) {
                            assertThat(method.getName().getType()).isEqualTo(method.getMethodType());
                            found.set(true);
                            return super.visitMethodInvocation(method, integer);
                        }
                    }.visit(cu, 0);
                    assertThat(found.get()).isTrue();
                })
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/510")
        @Test
        void fullyQualifiedClassConstructor() {
            rewriteRun(
              kotlin(
                """
                 class Test {
                     val sb = java.lang.StringBuilder().toString()
                 }
                 """,
                    spec -> spec.afterRecipe(cu -> {
                        var isFieldTargetNull = new AtomicBoolean(false);
                        var isStringBuilderTyped = new AtomicBoolean(false);
                        new KotlinIsoVisitor<Integer>() {
                            @Override
                            public J.Identifier visitIdentifier(J.Identifier identifier, Integer integer) {
                                if ("lang".equals(identifier.getSimpleName())) {
                                    assertThat(identifier.getType()).isNull();
                                    isFieldTargetNull.set(true);
                                }
                                if ("StringBuilder".equals(identifier.getSimpleName())) {
                                    assertThat(identifier.getType().toString()).isEqualTo("java.lang.StringBuilder");
                                    isStringBuilderTyped.set(true);
                                }
                                return super.visitIdentifier(identifier, integer);
                            }
                        }.visit(cu, 0);
                        assertThat(isFieldTargetNull.get()).isTrue();
                        assertThat(isStringBuilderTyped.get()).isTrue();
                    })
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/510")
        @Test
        void innerClasses() {
            rewriteRun(
              kotlin(
                """
                  @Suppress("UNUSED_PARAMETER")
                  fun foo(l: List<Pair<String, String>>) {}
                  """,
                    spec -> spec.afterRecipe(cu -> {
                        var count = new AtomicInteger(0);
                        new KotlinIsoVisitor<Integer>() {
                            @Override
                            public J.Identifier visitIdentifier(J.Identifier identifier, Integer integer) {
                                switch (identifier.getSimpleName()) {
                                    case "List" -> {
                                        assertThat(identifier.getType().toString()).isEqualTo("kotlin.collections.List");
                                        count.incrementAndGet();
                                    }
                                    case "Pair" -> {
                                        assertThat(identifier.getType().toString()).isEqualTo("kotlin.Pair");
                                        count.incrementAndGet();
                                    }
                                    case "String" -> {
                                        assertThat(identifier.getType().toString()).isEqualTo("kotlin.String");
                                        count.incrementAndGet();
                                    }
                                }
                                return super.visitIdentifier(identifier, integer);
                            }
                        }.visit(cu, 0);
                        assertThat(count.get()).isEqualTo(4);
                    })
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/510")
        @Test
        void parameterizedParentClasses() {
            rewriteRun(
              kotlin(
                """
                  val m: MutableMap.MutableEntry<String, String>? = null
                  """,
                    spec -> spec.afterRecipe(cu -> {
                        var count = new AtomicInteger(0);
                        new KotlinIsoVisitor<Integer>() {
                            @Override
                            public J.Identifier visitIdentifier(J.Identifier identifier, Integer integer) {
                                switch (identifier.getSimpleName()) {
                                    case "MutableMap" -> {
                                        assertThat(identifier.getType().toString()).isEqualTo("kotlin.collections.MutableMap<Generic{K}, Generic{V}>");
                                        count.incrementAndGet();
                                    }
                                    case "MutableEntry" -> {
                                        assertThat(identifier.getType().toString()).isEqualTo("kotlin.collections.MutableMap$MutableEntry<kotlin.String, kotlin.String>");
                                        count.incrementAndGet();
                                    }
                                    case "String" -> {
                                        assertThat(identifier.getType().toString()).isEqualTo("kotlin.String");
                                        count.incrementAndGet();
                                    }
                                }
                                return super.visitIdentifier(identifier, integer);
                            }
                        }.visit(cu, 0);
                        assertThat(count.get()).isEqualTo(4);
                    })
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/510")
        @Test
        void coneTypeProjectInAndOut() {
            rewriteRun(
              kotlin(
                """
                  @file:Suppress("UNUSED_PARAMETER")
                  fun foo(a: Array<in String>) {}
                  fun bar(b: Array<out Number>) {}
                  """,
                    spec -> spec.afterRecipe(cu -> {
                        var count = new AtomicInteger(0);
                        new KotlinIsoVisitor<Integer>() {
                            @Override
                            public J.Identifier visitIdentifier(J.Identifier identifier, Integer integer) {
                                if ("String".equals(identifier.getSimpleName())) {
                                    assertThat(identifier.getType().toString()).isEqualTo("kotlin.String");
                                    count.incrementAndGet();
                                } else if ("Number".equals(identifier.getSimpleName())) {
                                    assertThat(identifier.getType().toString()).isEqualTo("kotlin.Number");
                                    count.incrementAndGet();
                                }
                                return super.visitIdentifier(identifier, integer);
                            }
                        }.visit(cu, 0);
                        assertThat(count.get()).isEqualTo(2);
                    })
              )
            );
        }

        @Test
        void returnTypeIsVoid() {
            rewriteRun(
              kotlin(
                """
                 import java.lang.AutoCloseable
                 abstract class Test : AutoCloseable
                 """,
                    spec -> spec.afterRecipe(cu -> {
                        var found = new AtomicBoolean(false);
                        new KotlinIsoVisitor<Integer>() {
                            @Override
                            public J.Identifier visitIdentifier(J.Identifier identifier, Integer integer) {
                                if ("AutoCloseable".equals(identifier.getSimpleName()) && identifier.getType() != null) {
                                    assertThat(((JavaType.Class) identifier.getType()).getMethods().getFirst().toString())
                                            .isEqualTo("java.lang.AutoCloseable{name=close,return=void,parameters=[]}");
                                    found.set(true);
                                }
                                return super.visitIdentifier(identifier, integer);
                            }
                        }.visit(cu, 0);
                        assertThat(found.get()).isTrue();
                    })
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/533")
        @Test
        void enumConstructorType() {
            rewriteRun(
              kotlin(
                """
                  enum class Code {
                      YES ,
                  }
                  enum class Test ( val arg: Code , ) {
                      FOO ( Code.YES , ) {
                          // Body is required to reproduce issue
                      }
                  }
                  """,
                    spec -> spec.afterRecipe(cu -> {
                        var found = new AtomicBoolean(false);
                        new KotlinIsoVisitor<Integer>() {
                            @Override
                            public J.EnumValue visitEnumValue(J.EnumValue _enum, Integer integer) {
                                if ("FOO".equals(_enum.getName().getSimpleName())) {
                                    assertThat(_enum.getInitializer().getConstructorType().toString())
                                            .isEqualTo("Test{name=<constructor>,return=Test,parameters=[Code]}");
                                    found.set(true);
                                }
                                return super.visitEnumValue(_enum, integer);
                            }
                        }.visit(cu, 0);
                        assertThat(found.get()).isTrue();
                    })
              )
            );
        }

        @Test
        void functionTypeOnParams() {
            rewriteRun(
              kotlin(
                """
                 fun foo() :   suspend    ( param : Int )  -> Unit = { }
                 """,
                    spec -> spec.afterRecipe(cu -> {
                        var found = new AtomicBoolean(false);
                        new KotlinIsoVisitor<Integer>() {
                            @Override
                            public J.Identifier visitIdentifier(J.Identifier identifier, Integer integer) {
                                if ("param".equals(identifier.getSimpleName()) && identifier.getType() != null) {
                                    assertThat(identifier.getType().toString()).isEqualTo("int");
                                    found.set(true);
                                }
                                return super.visitIdentifier(identifier, integer);
                            }
                        }.visit(cu, 0);
                        assertThat(found.get()).isTrue();
                    })
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/526")
        @Test
        void methodDeclarationType() {
            rewriteRun(
              kotlin(
                """
                 val arr = arrayOf(1, 2, 3)
                 """,
                    spec -> spec.afterRecipe(cu -> {
                        var found = new AtomicBoolean(false);
                        new KotlinIsoVisitor<Integer>() {
                            @Override
                            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer integer) {
                                // arrayOf is a library-origin top-level function with no real declaring
                                // class (the old `kotlin.Library` placeholder was a synthetic stand-in);
                                // declaringType is now {undefined} reflecting that.
                                assertThat(method.getMethodType().toString()).isEqualTo("{undefined}{name=arrayOf,return=kotlin.Array<int>,parameters=[kotlin.Array<Generic{? extends Generic{T}}>]}");
                                found.set(true);
                                return super.visitMethodInvocation(method, integer);
                            }
                        }.visit(cu, 0);
                        assertThat(found.get()).isTrue();
                    })
              )
            );
        }

        @Test
        void anonymousConstructor() {
            rewriteRun(
              kotlin(
                """
                 val s = java.util.function.Supplier<String> {
                     @Suppress("UNCHECKED_CAST")
                     requireNotNull("x")
                 }
                 """,
                    spec -> spec.afterRecipe(cu -> {
                        var count = new AtomicInteger(0);
                        new KotlinIsoVisitor<Integer>() {
                            @Override
                            public J.NewClass visitNewClass(J.NewClass newClass, Integer integer) {
                                assertThat(newClass.getMethodType().toString()).isEqualTo("java.util.function.Supplier{name=<constructor>,return=java.util.function.Supplier<kotlin.String>,parameters=[kotlin.Function0<Generic{T extends java.lang.Object}>]}");
                                count.getAndIncrement();
                                assertThat(newClass.getClazz().getType().toString()).isEqualTo("java.util.function.Supplier<kotlin.String>");
                                count.getAndIncrement();
                                return super.visitNewClass(newClass, integer);
                            }
                        }.visit(cu, 0);
                        assertThat(count.get()).isEqualTo(2);
                    })
              )
            );
        }

        @Test
        void constructorMemberReferenceType() {
            rewriteRun(
              kotlin(
                """
                  open class A(
                    val foo : ( ( Any ) -> A) -> A
                  )
                  class B : A ( foo = { x -> ( :: A ) ( x ) } ) {
                    @Suppress("UNUSED_PARAMETER")
                    fun mRef(a: Any) {}
                  }
                  """,
                    spec -> spec.afterRecipe(cu -> {
                        var found = new AtomicBoolean(false);
                        new KotlinIsoVisitor<Integer>() {
                            @Override
                            public J.MemberReference visitMemberReference(J.MemberReference memberRef, Integer integer) {
                                if ("A".equals(memberRef.getReference().getSimpleName())) {
                                    assertThat(memberRef.getMethodType().toString()).isEqualTo("A{name=<constructor>,return=A,parameters=[kotlin.Function1<kotlin.Function1<kotlin.Any, A>, A>]}");
                                    found.set(true);
                                }
                                return super.visitMemberReference(memberRef, integer);
                            }
                        }.visit(cu, 0);
                        assertThat(found.get()).isTrue();
                    })
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/517")
        @Test
        void nestedFieldAccessType() {
            rewriteRun(
              kotlin(
                """
                  class A {
                      class B {
                          class A {
                              class C
                          }
                      }
                  }

                  val x = A.B.A.C()
                  """,
                spec -> spec.afterRecipe(cu -> {
                      var count = new AtomicInteger(0);
                      new KotlinIsoVisitor<Integer>() {
                          @Override
                          public J.FieldAccess visitFieldAccess(J.FieldAccess fieldAccess, Integer n) {
                              // 1. A fieldAccess should have the matched name and type
                              assert fieldAccess.getType() != null;
                              String expectedType = fieldAccess.toString().replace(".","$");
                              String actualType = fieldAccess.getType().toString();
                              assertThat(expectedType).isEqualTo(actualType);
                              count.getAndIncrement();

                              // 2. The 1st element of the field access should have the right type
                              Expression target = fieldAccess.getTarget();
                              if (target instanceof J.Identifier id) {
                                  assert id.getType() != null;
                                  assertThat (id.getType().toString()).isEqualTo(id.getSimpleName());
                                  count.getAndIncrement();
                              }

                              return super.visitFieldAccess(fieldAccess, n);
                          }
                      }.visit(cu, 0);
                      assertThat(count.get()).isEqualTo(4);
                  }
                )
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/517")
        @Test
        void nestedFieldAccessWithPackage() {
            rewriteRun(
              kotlin(
                """
                  package    foo.bar
                  class A {
                      class B {
                          class A {
                              class C<T>
                          }
                      }
                  }
                  """
              ),
              kotlin(
                "val x = foo.bar.A.B.A.C<String>()",
                spec -> spec.afterRecipe(cu -> {
                      var count = new AtomicInteger(0);
                      new KotlinIsoVisitor<Integer>() {

                          @Override
                          public J.Identifier visitIdentifier(J.Identifier identifier, Integer integer) {
                              if ("foo".equals(identifier.getSimpleName())) {
                                  assertThat(identifier.getType()).isNull();
                                  count.getAndIncrement();
                              }
                              return super.visitIdentifier(identifier, integer);
                          }

                          @Override
                          public J.ParameterizedType visitParameterizedType(J.ParameterizedType type, Integer integer) {
                              if ("C".equals(((J.FieldAccess) type.getClazz()).getSimpleName())) {
                                  assertThat(type.getType().toString()).isEqualTo("foo.bar.A$B$A$C<kotlin.String>");
                              }
                              return super.visitParameterizedType(type, integer);
                          }

                          @Override
                          public J.FieldAccess visitFieldAccess(J.FieldAccess fieldAccess, Integer n) {
                              // A fieldAccess should have the matched name and type
                              String text = fieldAccess.toString();
                              String fieldAccessSignature = fieldAccess.getType() != null ? fieldAccess.getType().toString() : "";
                              String nameSignature = fieldAccess.getName().getType() != null ? fieldAccess.getName().getType().toString() : "";
                              assertThat(fieldAccessSignature).isEqualTo(nameSignature);

                              switch (text) {
                                  case "foo.bar.A.B.A.C":
                                      assertThat(fieldAccessSignature).isEqualTo("foo.bar.A$B$A$C");
                                      count.getAndIncrement();
                                      break;
                                  case "foo.bar.A.B.A":
                                      assertThat(fieldAccessSignature).isEqualTo("foo.bar.A$B$A");
                                      count.getAndIncrement();
                                      break;
                                  case "foo.bar.A.B":
                                      assertThat(fieldAccessSignature).isEqualTo("foo.bar.A$B");
                                      count.getAndIncrement();
                                      break;
                                  case "foo.bar.A":
                                      assertThat(fieldAccessSignature).isEqualTo("foo.bar.A");
                                      count.getAndIncrement();
                                      break;
                                  case "foo.bar":
                                      assertThat(fieldAccessSignature).isEmpty();
                                      count.getAndIncrement();
                                      break;
                              }

                              return super.visitFieldAccess(fieldAccess, n);
                          }
                      }.visit(cu, 0);
                      assertThat(count.get()).isEqualTo(6);
                  }
                )
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite/issues/8237")
        @Test
        void nestedFieldAccessViaImportedOuter() {
            rewriteRun(
              kotlin(
                """
                  import java.util.Locale

                  val category = Locale.Category.DISPLAY
                  """,
                spec -> spec.afterRecipe(cu -> {
                    var count = new AtomicInteger(0);
                    new KotlinIsoVisitor<Integer>() {
                        @Override
                        public J.FieldAccess visitFieldAccess(J.FieldAccess fieldAccess, Integer n) {
                            // `Locale.Category` must keep its own nested type rather than collapsing to the imported outer
                            // `Locale`, otherwise ShortenFullyQualifiedTypeReferences would rewrite it to an unresolved `Category`.
                            if ("Category".equals(fieldAccess.getSimpleName())) {
                                JavaType.Class type = (JavaType.Class) fieldAccess.getType();
                                assertThat(type.getFullyQualifiedName()).isEqualTo("java.util.Locale$Category");
                                assertThat(type.getOwningClass()).isNotNull();
                                assertThat(type.getOwningClass().getFullyQualifiedName()).isEqualTo("java.util.Locale");
                                assertThat(fieldAccess.getName().getType()).isEqualTo(type);

                                J.Identifier target = (J.Identifier) fieldAccess.getTarget();
                                assertThat(((JavaType.FullyQualified) target.getType()).getFullyQualifiedName()).isEqualTo("java.util.Locale");
                                count.getAndIncrement();
                            }
                            return super.visitFieldAccess(fieldAccess, n);
                        }
                    }.visit(cu, 0);
                    assertThat(count.get()).isEqualTo(1);
                })
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite/issues/8237")
        @Test
        void nestedFieldAccessViaImportedOuterMultiLevel() {
            // Same shape as `nestedFieldAccessType`, but the outer type is imported, so the reference is
            // package-relative (`A.B.A.C`) rather than root-package or fully qualified. Every nested level must
            // keep its own class id instead of collapsing to the imported outer `foo.bar.A`.
            rewriteRun(
              kotlin(
                """
                  package    foo.bar
                  class A {
                      class B {
                          class A {
                              class C
                          }
                      }
                  }
                  """
              ),
              kotlin(
                """
                  import foo.bar.A

                  val x = A.B.A.C()
                  """,
                spec -> spec.afterRecipe(cu -> {
                    var count = new AtomicInteger(0);
                    new KotlinIsoVisitor<Integer>() {
                        @Override
                        public J.FieldAccess visitFieldAccess(J.FieldAccess fieldAccess, Integer n) {
                            String expected = null;
                            switch (fieldAccess.toString()) {
                                case "A.B.A.C":
                                    expected = "foo.bar.A$B$A$C";
                                    break;
                                case "A.B.A":
                                    expected = "foo.bar.A$B$A";
                                    break;
                                case "A.B":
                                    expected = "foo.bar.A$B";
                                    // The outermost `A` is the imported top-level type, not a nested one.
                                    J.Identifier target = (J.Identifier) fieldAccess.getTarget();
                                    assertThat(((JavaType.FullyQualified) target.getType()).getFullyQualifiedName()).isEqualTo("foo.bar.A");
                                    break;
                            }
                            if (expected != null) {
                                assertThat(fieldAccess.getType()).isNotNull();
                                assertThat(fieldAccess.getType().toString()).isEqualTo(expected);
                                assertThat(fieldAccess.getName().getType()).isEqualTo(fieldAccess.getType());
                                count.getAndIncrement();
                            }
                            return super.visitFieldAccess(fieldAccess, n);
                        }
                    }.visit(cu, 0);
                    assertThat(count.get()).isEqualTo(3);
                })
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite/issues/8237")
        @Test
        void nestedTypesWithSameSimpleNameFromDifferentOuters() {
            // `Status` is nested in both `Alpha` and `Beta`. The package-relative match must select
            // each reference's own outer, not confuse the two because the leaf name is identical.
            rewriteRun(
              kotlin(
                """
                  package p

                  class Alpha { enum class Status { A } }
                  class Beta { enum class Status { B } }

                  val a = Alpha.Status.A
                  val b = Beta.Status.B
                  """,
                spec -> spec.afterRecipe(cu -> {
                    var count = new AtomicInteger(0);
                    new KotlinIsoVisitor<Integer>() {
                        @Override
                        public J.FieldAccess visitFieldAccess(J.FieldAccess fieldAccess, Integer n) {
                            String expected = null;
                            switch (fieldAccess.toString()) {
                                case "Alpha.Status":
                                    expected = "p.Alpha$Status";
                                    break;
                                case "Beta.Status":
                                    expected = "p.Beta$Status";
                                    break;
                            }
                            if (expected != null) {
                                JavaType.Class type = (JavaType.Class) fieldAccess.getType();
                                assertThat(type.getFullyQualifiedName()).isEqualTo(expected);
                                assertThat(type.getOwningClass().getFullyQualifiedName()).isEqualTo(expected.replace("$Status", ""));
                                count.getAndIncrement();
                            }
                            return super.visitFieldAccess(fieldAccess, n);
                        }
                    }.visit(cu, 0);
                    assertThat(count.get()).isEqualTo(2);
                })
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite/issues/8237")
        @Test
        void nestedFieldAccessViaImportedNestedClass() {
            // The imported type is itself nested (`foo.bar.A.B`), so `B.A.C` is only a trailing run of
            // the nested names. Each level must still keep its own class id rather than collapsing to
            // the outer `foo.bar.A`.
            rewriteRun(
              kotlin(
                """
                  package    foo.bar
                  class A {
                      class B {
                          class A {
                              class C
                          }
                      }
                  }
                  """
              ),
              kotlin(
                """
                  import foo.bar.A.B

                  val y = B.A.C()
                  """,
                spec -> spec.afterRecipe(cu -> {
                    var count = new AtomicInteger(0);
                    new KotlinIsoVisitor<Integer>() {
                        @Override
                        public J.FieldAccess visitFieldAccess(J.FieldAccess fieldAccess, Integer n) {
                            String expected = null;
                            switch (fieldAccess.toString()) {
                                case "B.A.C":
                                    expected = "foo.bar.A$B$A$C";
                                    break;
                                case "B.A":
                                    expected = "foo.bar.A$B$A";
                                    break;
                            }
                            if (expected != null) {
                                assertThat(fieldAccess.getType()).isNotNull();
                                assertThat(fieldAccess.getType().toString()).isEqualTo(expected);
                                assertThat(fieldAccess.getName().getType()).isEqualTo(fieldAccess.getType());
                                count.getAndIncrement();
                            }
                            return super.visitFieldAccess(fieldAccess, n);
                        }
                    }.visit(cu, 0);
                    assertThat(count.get()).isEqualTo(2);
                })
              )
            );
        }

        @Test
        void packageFieldAccess() {
            rewriteRun(
              kotlin(
                """
                  package   foo.bar
                  class A
                  """
              ),
              kotlin(
                "val x = foo.bar.A()",
                spec -> spec.afterRecipe(cu -> {
                    var found = new AtomicBoolean(false);
                    new KotlinIsoVisitor<Integer>() {
                        @Override
                        public J.FieldAccess visitFieldAccess(J.FieldAccess fieldAccess, Integer n) {
                            if ("foo.bar".equals(fieldAccess.toString())) {
                                String fieldAccessSignature = fieldAccess.getType() != null ? fieldAccess.getType().toString() : "";
                                assertThat(fieldAccessSignature).isEqualTo("Unknown");
                                found.set(true);
                            }
                            return super.visitFieldAccess(fieldAccess, n);
                        }
                    }.visit(cu, 0);
                    assertThat(found.get()).isTrue();
                })
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite/issues/7408")
        @Test
        void declaringTypeOnKotlinPrimitiveReceiver() {
            rewriteRun(
              kotlin(
                """
                  fun test(c: Char): Int {
                      return c.toInt()
                  }
                  """,
                spec -> spec.afterRecipe(cu -> {
                    AtomicBoolean found = new KotlinIsoVisitor<AtomicBoolean>() {
                        @Override
                        public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, AtomicBoolean found) {
                            if ("toInt".equals(method.getSimpleName())) {
                                JavaType.FullyQualified declaringType = method.getMethodType().getDeclaringType();
                                assertThat(declaringType).isNotInstanceOf(JavaType.Unknown.class);
                                assertThat(declaringType.getFullyQualifiedName()).isEqualTo("kotlin.Char");
                                assertThat(new MethodMatcher("kotlin.Char toInt()").matches(method)).isTrue();
                                found.set(true);
                            }
                            return super.visitMethodInvocation(method, found);
                        }
                    }.reduce(cu, new AtomicBoolean());
                    assertThat(found.get()).isTrue();
                })
              )
            );
        }

        @Test
        void inheritedJavaMethodIsDeclaredWhereJavaDeclaresIt() {
            // `get` is inherited from the generic `ForkJoinTask<V>`. `isEmpty` is inherited from both
            // `AbstractCollection` and the `List` interface, and javac picks the concrete one.
            Map<String, JavaType.Method> fromJava = new HashMap<>();
            Map<String, JavaType.Method> fromKotlin = new HashMap<>();
            rewriteRun(
              java(
                """
                  import java.util.AbstractList;
                  import java.util.concurrent.RecursiveTask;

                  class Test {
                      void test(AbstractList<String> list, RecursiveTask<String> task) throws Exception {
                          list.isEmpty();
                          task.get();
                      }
                  }
                  """,
                spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<Integer>() {
                    @Override
                    public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer p) {
                        fromJava.put(method.getSimpleName(), method.getMethodType());
                        return method;
                    }
                }.visit(cu, 0))
              ),
              kotlin(
                """
                  import java.util.AbstractList
                  import java.util.concurrent.RecursiveTask

                  fun test(list: AbstractList<String>, task: RecursiveTask<String>) {
                      list.isEmpty()
                      task.get()
                  }
                  """,
                spec -> spec.afterRecipe(cu -> new KotlinIsoVisitor<Integer>() {
                    @Override
                    public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer p) {
                        fromKotlin.put(method.getSimpleName(), method.getMethodType());
                        return method;
                    }
                }.visit(cu, 0))
              )
            );
            assertThat(fromJava.get("get").getDeclaringType().getFullyQualifiedName()).isEqualTo("java.util.concurrent.ForkJoinTask");
            assertThat(fromKotlin.get("get").getDeclaringType().getFullyQualifiedName()).isEqualTo("java.util.concurrent.ForkJoinTask");
            assertThat(fromJava.get("isEmpty").getDeclaringType().getFullyQualifiedName()).isEqualTo("java.util.AbstractCollection");
            assertThat(fromKotlin.get("isEmpty").getDeclaringType().getFullyQualifiedName()).isEqualTo("java.util.AbstractCollection");
            // The `throws` clause is read from the declaring class, so it needs the right one.
            assertThat(fromKotlin.get("get").getThrownExceptions())
              .extracting(t -> ((JavaType.FullyQualified) t).getFullyQualifiedName())
              .containsExactly("java.lang.InterruptedException", "java.util.concurrent.ExecutionException");
        }

        @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/590")
        @Test
        void callWithDefaultedGenericParameters() {
            rewriteRun(
              kotlin(
                """
                  internal data class Foo<T : Any>(val i: T, val j: T) {
                      fun f() {
                          return copy(i = 42)
                      }
                  }
                  """,
                spec -> spec.afterRecipe(cu -> {
                    var found = new AtomicBoolean(false);
                    new KotlinIsoVisitor<Integer>() {
                        @Override
                        public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer integer) {
                            if ("copy".equals(method.getSimpleName())) {
                                String signature = method.getMethodType() != null ? method.getMethodType().toString() : "";
                                assertThat(signature).isEqualTo("Foo<Generic{T extends java.lang.Object}>{name=copy,return=Foo<Generic{T extends java.lang.Object}>,parameters=[int,Generic{T extends java.lang.Object}]}");
                                found.set(true);
                            }
                            return super.visitMethodInvocation(method, integer);
                        }
                    }.visit(cu, 0);
                    assertThat(found.get()).isTrue();
                })
              )
            );
        }

        @Test
        void qualifierOfCallableReferenceToInheritedMember() {
            rewriteRun(
              kotlin(
                """
                  val a: Any = NoCompanion<Int>::bar
                  val b: Any = WithCompanion<Int>::bar
                  """,
                spec -> spec.afterRecipe(cu -> assertQualifierTypes(cu, Map.of(
                  "NoCompanion", "NoCompanion",
                  "WithCompanion", "WithCompanion"
                ), "Base"))
              ),
              kotlin(
                """
                  open class Base {
                      fun bar() = 1
                  }
                  class NoCompanion<T> : Base()
                  class WithCompanion<T> : Base() {
                      companion object {
                          fun create() = 2
                      }
                  }
                  """
              )
            );
        }

        @Test
        void qualifierOfParameterizedNestedCallableReference() {
            rewriteRun(
              kotlin(
                """
                  val a = Outer.Nested<Int>::bar
                  val b = Outer.Nested<List<Int>>::bar
                  """,
                spec -> spec.afterRecipe(cu -> assertQualifierTypes(cu, Map.of(
                  "Nested", "Outer$Nested"
                ), "java.lang.Object"))
              ),
              kotlin(
                """
                  class Outer {
                      class Nested<T> {
                          fun bar() = 1
                      }
                  }
                  """
              )
            );
        }

        @Test
        void qualifierOfStaticStyleCall() {
            rewriteRun(
              kotlin(
                """
                  val a = NoCompanion.valueOf("A")
                  val b = WithCompanion.create()
                  val c = Outer.Nested.create()
                  """,
                spec -> spec.afterRecipe(cu -> {
                    assertQualifierTypes(cu, Map.of(
                      "WithCompanion", "WithCompanion",
                      "Nested", "Outer$Nested"
                    ), "java.lang.Object");
                    AtomicBoolean found = new KotlinIsoVisitor<AtomicBoolean>() {
                        @Override
                        public J.Identifier visitIdentifier(J.Identifier identifier, AtomicBoolean found) {
                            if ("NoCompanion".equals(identifier.getSimpleName())) {
                                JavaType.FullyQualified type = TypeUtils.asFullyQualified(identifier.getType());
                                assertThat(type.getFullyQualifiedName()).isEqualTo("NoCompanion");
                                assertThat(type.getKind()).isEqualTo(JavaType.FullyQualified.Kind.Enum);
                                assertThat(type.getMembers()).extracting(JavaType.Variable::getName).containsExactly("A");
                                found.set(true);
                            }
                            return super.visitIdentifier(identifier, found);
                        }
                    }.reduce(cu, new AtomicBoolean());
                    assertThat(found.get()).isTrue();
                })
              ),
              kotlin(
                """
                  enum class NoCompanion {
                      A
                  }
                  class WithCompanion {
                      fun bar() = 1
                      companion object {
                          fun create() = 2
                      }
                  }
                  class Outer {
                      class Nested {
                          fun bar() = 1
                          companion object {
                              fun create() = 2
                          }
                      }
                  }
                  """
              )
            );
        }

        @Test
        void typeAliasQualifier() {
            rewriteRun(
              kotlin(
                """
                  val a = A.create()
                  val b = O.bar()
                  val c = N.create()
                  """,
                spec -> spec.afterRecipe(cu -> assertQualifierTypes(cu, Map.of(
                  "A", "WithCompanion",
                  "O", "Obj",
                  "N", "Outer$Nested"
                ), "java.lang.Object"))
              ),
              kotlin(
                """
                  typealias A = WithCompanion
                  typealias O = Obj
                  typealias N = Outer.Nested

                  class WithCompanion {
                      fun bar() = 1
                      companion object {
                          fun create() = 2
                      }
                  }
                  object Obj {
                      fun bar() = 1
                  }
                  class Outer {
                      class Nested {
                          fun bar() = 1
                          companion object {
                              fun create() = 2
                          }
                      }
                  }
                  """
              )
            );
        }

        @Test
        void typeAliasToJavaClassQualifier() {
            rewriteRun(
              kotlin(
                """
                  typealias E = IllegalStateException
                  val a = E::class
                  val b = Exception::class
                  """,
                spec -> spec.afterRecipe(cu -> {
                    Map<String, String> expected = Map.of(
                      "E", "java.lang.IllegalStateException",
                      "Exception", "java.lang.Exception"
                    );
                    Set<String> seen = new KotlinIsoVisitor<Set<String>>() {
                        @Override
                        public J.MemberReference visitMemberReference(J.MemberReference memberRef, Set<String> seen) {
                            if (memberRef.getContaining() instanceof J.Identifier id) {
                                assertThat(TypeUtils.asFullyQualified(id.getType()).getFullyQualifiedName())
                                  .isEqualTo(expected.get(id.getSimpleName()));
                                seen.add(id.getSimpleName());
                            }
                            return super.visitMemberReference(memberRef, seen);
                        }
                    }.reduce(cu, new HashSet<>());
                    assertThat(seen).containsExactlyInAnyOrderElementsOf(expected.keySet());
                })
              )
            );
        }

        @Test
        void typeAliasQualifierPreservesFixedTypeArguments() {
            rewriteRun(
              kotlin(
                """
                  class Box<T>(val value: T)
                  typealias StringBox = Box<String>

                  val value = StringBox::value
                  """,
                spec -> spec.afterRecipe(cu -> {
                    AtomicBoolean found = new KotlinIsoVisitor<AtomicBoolean>() {
                        @Override
                        public J.MemberReference visitMemberReference(J.MemberReference memberRef, AtomicBoolean found) {
                            JavaType.Parameterized type = TypeUtils.asParameterized(memberRef.getContaining().getType());
                            assertThat(type).isNotNull();
                            assertThat(type.getFullyQualifiedName()).isEqualTo("Box");
                            assertThat(type.getTypeParameters())
                              .extracting(JavaType::toString)
                              .containsExactly("kotlin.String");
                            found.set(true);
                            return super.visitMemberReference(memberRef, found);
                        }
                    }.reduce(cu, new AtomicBoolean());
                    assertThat(found.get()).isTrue();
                })
              )
            );
        }

        @Test
        void packageSegmentOfQualifiedTypeAliasHasNoType() {
            rewriteRun(
              kotlin(
                """
                  val value = p.A.create()
                  """,
                spec -> spec.afterRecipe(cu -> {
                    Set<String> seen = new KotlinIsoVisitor<Set<String>>() {
                        @Override
                        public J.Identifier visitIdentifier(J.Identifier identifier, Set<String> seen) {
                            if ("p".equals(identifier.getSimpleName())) {
                                assertThat(identifier.getType()).isNull();
                                seen.add("p");
                            } else if ("A".equals(identifier.getSimpleName())) {
                                assertThat(TypeUtils.asFullyQualified(identifier.getType()).getFullyQualifiedName())
                                  .isEqualTo("p.Foo");
                                seen.add("A");
                            }
                            return super.visitIdentifier(identifier, seen);
                        }
                    }.reduce(cu, new HashSet<>());
                    assertThat(seen).containsExactlyInAnyOrder("p", "A");
                })
              ),
              kotlin(
                """
                  package p

                  typealias A = Foo

                  class Foo {
                      companion object {
                          fun create() = Foo()
                      }
                  }
                  """
              )
            );
        }

        @Test
        void packageSegmentsOfQualifiedClassHaveNoType() {
            rewriteRun(
              kotlin(
                """
                  val a = p.Foo.create()
                  val b = p.q.Bar.create()
                  """,
                spec -> spec.afterRecipe(cu -> {
                    Set<String> seen = new KotlinIsoVisitor<Set<String>>() {
                        @Override
                        public J.Identifier visitIdentifier(J.Identifier identifier, Set<String> seen) {
                            switch (identifier.getSimpleName()) {
                                case "p", "q" -> assertThat(identifier.getType()).isNull();
                                case "Foo" -> assertThat(TypeUtils.asFullyQualified(identifier.getType()).getFullyQualifiedName()).isEqualTo("p.Foo");
                                case "Bar" -> assertThat(TypeUtils.asFullyQualified(identifier.getType()).getFullyQualifiedName()).isEqualTo("p.q.Bar");
                                default -> {
                                    return super.visitIdentifier(identifier, seen);
                                }
                            }
                            seen.add(identifier.getSimpleName());
                            return super.visitIdentifier(identifier, seen);
                        }
                    }.reduce(cu, new HashSet<>());
                    assertThat(seen).containsExactlyInAnyOrder("p", "q", "Foo", "Bar");
                })
              ),
              kotlin(
                """
                  package p

                  class Foo {
                      companion object {
                          fun create() = Foo()
                      }
                  }
                  """
              ),
              kotlin(
                """
                  package p.q

                  class Bar {
                      companion object {
                          fun create() = Bar()
                      }
                  }
                  """
              )
            );
        }

        @Test
        void topLevelFunctionsAndPropertiesAreStatic() {
            rewriteRun(
              kotlin(
                """
                  package p

                  val topProp = 1

                  fun top() = 1

                  fun String.ext() = length

                  fun main() {
                      top()
                      "a".ext()
                      println(topProp)
                      listOf(1)
                  }
                  """,
                spec -> spec.afterRecipe(cu -> {
                    // when
                    Map<String, Boolean> staticByElement = staticFlagByElement(cu);

                    // then
                    assertThat(staticByElement).containsAllEntriesOf(Map.of(
                      "decl top", true,
                      "decl ext", true,
                      "decl main", true,
                      "call top", true,
                      "call ext", true,
                      "call println", true,
                      "call listOf", true,
                      "var topProp", true,
                      "ref topProp", true
                    ));
                })
              )
            );
        }

        @Test
        void membersAndLocalsAreNotStatic() {
            rewriteRun(
              kotlin(
                """
                  package p

                  class UtilKt {
                      fun f(s: String) = s
                      fun String.memberExt() = length
                      fun use() {
                          f("a")
                          "a".memberExt()
                      }
                  }

                  object O {
                      fun g() = 1
                  }

                  class C {
                      companion object {
                          fun h() = 1
                      }
                  }

                  fun main() {
                      fun local() = 1
                      val localVar = 2
                      O.g()
                      C.h()
                      local()
                      println(localVar)
                  }
                  """,
                spec -> spec.afterRecipe(cu -> {
                    // when
                    Map<String, Boolean> staticByElement = staticFlagByElement(cu);

                    // then
                    assertThat(staticByElement).containsAllEntriesOf(Map.of(
                      "decl f", false,
                      "decl memberExt", false,
                      "decl g", false,
                      "decl h", false,
                      "decl local", false,
                      "call f", false,
                      "call memberExt", false,
                      "call g", false,
                      "call h", false,
                      "call local", false
                    ));
                    assertThat(staticByElement).containsAllEntriesOf(Map.of(
                      "var s", false,
                      "var localVar", false,
                      "ref localVar", false
                    ));
                })
              )
            );
        }

        @Test
        void localUseHasSameOwnerAsDeclaration() {
            rewriteRun(
              kotlin(
                """
                  val top = 1
                  class K2 {
                      fun m(p: Int): Int {
                          val local = 1
                          val lam = { x: Int -> x + local + p + top }
                          return local
                      }
                  }
                  enum class E {
                      A {
                          init {
                              val z = 1
                              println(z)
                          }
                      }
                  }
                  """,
                spec -> spec.afterRecipe(cu -> {
                    // when
                    Map<String, Set<String>> ownersByName = fieldOwnersByName(cu);

                    // then
                    String m = "K2{name=m,return=int,parameters=[int]}";
                    assertThat(ownersByName).containsAllEntriesOf(Map.of(
                      "top", Set.of("OpenRewriteFile0Kt"),
                      "p", Set.of(m),
                      "local", Set.of(m),
                      "x", Set.of(m),
                      "z", Set.of("<anonymous>{name=,return=void,parameters=[]}")
                    ));
                })
              )
            );
        }

        @Test
        void initializerBlockLocalIsOwnedByTheInitializer() {
            rewriteRun(
              kotlin(
                """
                  class C {
                      init { var block = 1; block++ }
                      companion object {
                          init { var sblock = 1; sblock++ }
                      }
                  }
                  object O {
                      init { var oblock = 1; oblock++ }
                  }
                  """,
                spec -> spec.afterRecipe(cu -> assertThat(fieldOwnersByName(cu)).containsAllEntriesOf(Map.of(
                  "block", Set.of("C{name=,return=void,parameters=[]}"),
                  "sblock", Set.of("C$Companion{name=,return=void,parameters=[]}"),
                  "oblock", Set.of("O{name=,return=void,parameters=[]}")
                )))
              )
            );
        }

        @Test
        void topLevelPropertyOwnerIsDeclaringFileFacade() {
            rewriteRun(
              kotlin(
                """
                  package a.b
                  val TOP = 1
                  """
              ),
              kotlin(
                """
                  package c
                  import a.b.TOP
                  import kotlin.math.PI
                  fun f() = TOP + a.b.TOP + PI
                  """,
                spec -> spec.afterRecipe(cu -> {
                    // when
                    Map<String, Set<String>> ownersByName = fieldOwnersByName(cu);

                    // then
                    assertThat(ownersByName).containsExactlyInAnyOrderEntriesOf(Map.of(
                      "TOP", Set.of("a.b.OpenRewriteFile0Kt"),
                      "PI", Set.of("kotlin.math.MathKt")
                    ));
                })
              )
            );
        }

        @Test
        void localOutsideNamedFunctionIsNotOwnedByClass() {
            rewriteRun(
              kotlin(
                """
                  val t = 0
                  val tp = run { val t = 1; t }
                  class K {
                      val x: Int = 0
                      val p = run { val x = 2; x }
                      val f = { x: Int -> x }
                      val g: Int
                          get() {
                              val x = 3
                              return x
                          }
                      init {
                          println(this.x)
                          val x = 1
                          println(x)
                      }
                      constructor(a: Int) {
                          val x = a
                          println(x)
                      }
                  }
                  """,
                spec -> spec.afterRecipe(cu -> {
                    // when
                    Map<String, List<String>> ownersByName = variableOwnersByName(cu);

                    // then
                    assertThat(ownersByName.get("t")).containsExactlyInAnyOrder(
                      "OpenRewriteFile0Kt", "OpenRewriteFile0Kt{name=,return=void,parameters=[]}");
                    assertThat(ownersByName.get("x")).containsExactlyInAnyOrder(
                      "K", "K{name=getG,return=int,parameters=[]}", "K{name=<constructor>,return=K,parameters=[int]}",
                      "K{name=,return=void,parameters=[]}", "K{name=,return=void,parameters=[]}", "K{name=,return=void,parameters=[]}");
                })
              )
            );
        }

        @Test
        void scriptDeclarationsAreNotStatic() {
            rewriteRun(
              kotlinScript(
                """
                  val scriptProp = 1
                  fun scriptFun() = scriptProp
                  scriptFun()
                  listOf(1)
                  """,
                spec -> spec.afterRecipe(cu -> {
                    // when
                    Map<String, Boolean> staticByElement = staticFlagByElement(cu);

                    // then
                    assertThat(staticByElement).containsAllEntriesOf(Map.of(
                      "decl scriptFun", false,
                      "call scriptFun", false,
                      "var scriptProp", false,
                      "ref scriptProp", false,
                      "call listOf", true
                    ));
                })
              )
            );
        }

        @Test
        void innerClassTypeVariableShadowingOuterClassTypeVariableIsItsOwnType() {
            rewriteRun(
              kotlin(
                """
                  import java.util.function.Supplier

                  class Outer<T, V : List<T>> {
                      inner class Inner<T> : Supplier<V> {
                          override fun get(): V = TODO()
                      }
                  }
                  """,
                spec -> spec.afterRecipe(cu -> {
                    Map<String, JavaType.FullyQualified> classes = declaredClassTypes(cu);
                    JavaType outerT = classes.get("Outer").getTypeParameters().get(0);
                    JavaType.GenericTypeVariable outerV = (JavaType.GenericTypeVariable) classes.get("Outer").getTypeParameters().get(1);
                    JavaType innerT = classes.get("Inner").getTypeParameters().get(0);

                    assertThat(innerT).isNotSameAs(outerT);
                    assertThat(((JavaType.Parameterized) outerV.getBounds().get(0)).getTypeParameters().get(0)).isSameAs(outerT);
                    assertThat(innerT).hasToString("Generic{T}");
                })
              )
            );
        }

        @Test
        void functionTypeVariableShadowingClassTypeVariableIsItsOwnType() {
            rewriteRun(
              kotlin(
                """
                  class Test<T> {
                      fun <T> method(t: T) {
                      }
                  }
                  """,
                spec -> spec.afterRecipe(cu -> {
                    JavaType classT = declaredClassTypes(cu).get("Test").getTypeParameters().get(0);
                    JavaType methodT = declaredMethodTypes(cu).get("method").getParameterTypes().get(0);

                    assertThat(methodT).isNotSameAs(classT);
                })
              )
            );
        }

        @Test
        void localClassTypeVariableShadowingFunctionTypeVariableIsItsOwnType() {
            rewriteRun(
              kotlin(
                """
                  class Test {
                      fun <T> method(t: T) {
                          class Local<T>
                      }
                  }
                  """,
                spec -> spec.afterRecipe(cu -> {
                    JavaType methodT = declaredMethodTypes(cu).get("method").getParameterTypes().get(0);
                    JavaType localT = declaredClassTypes(cu).get("Local").getTypeParameters().get(0);

                    assertThat(localT).isNotSameAs(methodT);
                })
              )
            );
        }

        @Test
        void localFunctionTypeVariableShadowingFunctionTypeVariableIsItsOwnType() {
            rewriteRun(
              kotlin(
                """
                  fun <T> outer(t: T) {
                      fun <T> inner(t: T) {
                          fun <T> innermost(t: T) {
                          }
                      }
                  }
                  """,
                spec -> spec.afterRecipe(cu -> {
                    Map<String, JavaType.Method> methods = declaredMethodTypes(cu);
                    JavaType outerT = methods.get("outer").getParameterTypes().get(0);
                    JavaType innerT = methods.get("inner").getParameterTypes().get(0);
                    JavaType innermostT = methods.get("innermost").getParameterTypes().get(0);

                    assertThat(innerT).isNotSameAs(outerT);
                    assertThat(innermostT).isNotSameAs(outerT).isNotSameAs(innerT);
                    assertThat(innerT).hasToString("Generic{T}");
                })
              )
            );
        }

        @Test
        void localFunctionTypeVariableShadowingClassTypeVariableIsItsOwnType() {
            rewriteRun(
              kotlin(
                """
                  class Test<T> {
                      fun method() {
                          fun <T> local(t: T) {
                          }
                      }
                  }
                  """,
                spec -> spec.afterRecipe(cu -> {
                    JavaType classT = declaredClassTypes(cu).get("Test").getTypeParameters().get(0);
                    JavaType localT = declaredMethodTypes(cu).get("local").getParameterTypes().get(0);

                    assertThat(localT).isNotSameAs(classT);
                })
              )
            );
        }

        @Test
        void anonymousObjectFunctionTypeVariableShadowingClassTypeVariableIsItsOwnType() {
            rewriteRun(
              kotlin(
                """
                  class Test<T> {
                      val o = object {
                          fun <T> member(t: T) {
                          }
                      }
                  }
                  """,
                spec -> spec.afterRecipe(cu -> {
                    JavaType classT = declaredClassTypes(cu).get("Test").getTypeParameters().get(0);
                    JavaType memberT = declaredMethodTypes(cu).get("member").getParameterTypes().get(0);

                    assertThat(memberT).isNotSameAs(classT);
                })
              )
            );
        }

        @Test
        void localFunctionTypeVariableNotShadowingKeepsItsName() {
            rewriteRun(
              kotlin(
                """
                  fun <T> top(t: T) {
                  }
                  fun method() {
                      fun <T> local(t: T) {
                      }
                  }
                  """,
                spec -> spec.afterRecipe(cu -> {
                    Map<String, JavaType.Method> methods = declaredMethodTypes(cu);

                    assertThat(methods.get("local").getParameterTypes().get(0))
                      .isSameAs(methods.get("top").getParameterTypes().get(0));
                })
              )
            );
        }

        @Test
        void nestedClassTypeVariableDoesNotShadowOuterClassTypeVariable() {
            rewriteRun(
              kotlin(
                """
                  class Outer<T> {
                      class Nested<T>
                  }
                  """,
                spec -> spec.afterRecipe(cu -> {
                    Map<String, JavaType.FullyQualified> classes = declaredClassTypes(cu);

                    assertThat(classes.get("Nested").getTypeParameters().get(0))
                      .isSameAs(classes.get("Outer").getTypeParameters().get(0));
                })
              )
            );
        }

        @Test
        void javaInnerClassTypeVariableShadowingOuterClassTypeVariableIsItsOwnType(@TempDir Path dir) throws IOException {
            Path source = dir.resolve("p/JOuter.java");
            Files.createDirectories(source.getParent());
            Files.writeString(source, """
              package p;
              public class JOuter<T> {
                  public T outer() { return null; }
                  public class JInner<T> {
                      public T inner() { return null; }
                  }
              }
              """);
            Path classes = Files.createDirectories(dir.resolve("classes"));
            assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", classes.toString(), source.toString())).isZero();
            rewriteRun(
              spec -> spec.parser(KotlinParser.builder().classpath(List.of(classes))),
              kotlin(
                """
                  import p.JOuter

                  fun f(o: JOuter<String>, i: JOuter<String>.JInner<Int>) {
                      o.outer()
                      i.inner()
                  }
                  """,
                spec -> spec.afterRecipe(cu -> {
                    Map<String, JavaType.Method> calls = new KotlinIsoVisitor<Map<String, JavaType.Method>>() {
                        @Override
                        public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Map<String, JavaType.Method> acc) {
                            acc.put(method.getSimpleName(), method.getMethodType());
                            return super.visitMethodInvocation(method, acc);
                        }
                    }.reduce(cu, new HashMap<>());

                    assertThat(calls.get("inner").getDeclaringType().getTypeParameters().get(0))
                      .isNotSameAs(calls.get("outer").getDeclaringType().getTypeParameters().get(0));
                })
              )
            );
        }

        private static Map<String, JavaType.FullyQualified> declaredClassTypes(K.CompilationUnit cu) {
            return new KotlinIsoVisitor<Map<String, JavaType.FullyQualified>>() {
                @Override
                public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, Map<String, JavaType.FullyQualified> acc) {
                    acc.put(classDecl.getSimpleName(), classDecl.getType());
                    return super.visitClassDeclaration(classDecl, acc);
                }
            }.reduce(cu, new HashMap<>());
        }

        private static Map<String, JavaType.Method> declaredMethodTypes(K.CompilationUnit cu) {
            return new KotlinIsoVisitor<Map<String, JavaType.Method>>() {
                @Override
                public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, Map<String, JavaType.Method> acc) {
                    acc.put(method.getSimpleName(), method.getMethodType());
                    return super.visitMethodDeclaration(method, acc);
                }
            }.reduce(cu, new HashMap<>());
        }

        private static Map<String, Set<String>> fieldOwnersByName(K.CompilationUnit cu) {
            return new KotlinIsoVisitor<Map<String, Set<String>>>() {
                @Override
                public J.Identifier visitIdentifier(J.Identifier identifier, Map<String, Set<String>> acc) {
                    JavaType.Variable fieldType = identifier.getFieldType();
                    if (fieldType != null) {
                        acc.computeIfAbsent(identifier.getSimpleName(), k -> new HashSet<>())
                          .add(String.valueOf(fieldType.getOwner()));
                    }
                    return super.visitIdentifier(identifier, acc);
                }
            }.reduce(cu, new HashMap<>());
        }

        /**
         * One owner per distinct variable type, so a declaration and its use sharing a variable type count once.
         */
        private static Map<String, List<String>> variableOwnersByName(K.CompilationUnit cu) {
            Set<JavaType.Variable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            return new KotlinIsoVisitor<Map<String, List<String>>>() {
                @Override
                public J.Identifier visitIdentifier(J.Identifier identifier, Map<String, List<String>> acc) {
                    JavaType.Variable fieldType = identifier.getFieldType();
                    if (fieldType != null && seen.add(fieldType)) {
                        acc.computeIfAbsent(identifier.getSimpleName(), k -> new ArrayList<>())
                          .add(String.valueOf(fieldType.getOwner()));
                    }
                    return super.visitIdentifier(identifier, acc);
                }
            }.reduce(cu, new HashMap<>());
        }

        private static Map<String, Boolean> staticFlagByElement(K.CompilationUnit cu) {
            return new KotlinIsoVisitor<Map<String, Boolean>>() {
                @Override
                public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, Map<String, Boolean> acc) {
                    acc.put("decl " + method.getSimpleName(), method.getMethodType().hasFlags(Flag.Static));
                    return super.visitMethodDeclaration(method, acc);
                }

                @Override
                public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Map<String, Boolean> acc) {
                    acc.put("call " + method.getSimpleName(), method.getMethodType().hasFlags(Flag.Static));
                    return super.visitMethodInvocation(method, acc);
                }

                @Override
                public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, Map<String, Boolean> acc) {
                    if (variable.getVariableType() != null) {
                        acc.put("var " + variable.getSimpleName(), variable.getVariableType().hasFlags(Flag.Static));
                    }
                    return super.visitVariable(variable, acc);
                }

                @Override
                public J.Identifier visitIdentifier(J.Identifier identifier, Map<String, Boolean> acc) {
                    if (identifier.getFieldType() != null && !(getCursor().getParentTreeCursor().getValue() instanceof J.VariableDeclarations.NamedVariable)) {
                        acc.put("ref " + identifier.getSimpleName(), identifier.getFieldType().hasFlags(Flag.Static));
                    }
                    return super.visitIdentifier(identifier, acc);
                }
            }.reduce(cu, new HashMap<>());
        }

        private static void assertQualifierTypes(K.CompilationUnit cu, Map<String, String> expectedFqnBySimpleName, String supertype) {
            Set<String> seen = new KotlinIsoVisitor<Set<String>>() {
                @Override
                public J.Identifier visitIdentifier(J.Identifier identifier, Set<String> seen) {
                    String expectedFqn = expectedFqnBySimpleName.get(identifier.getSimpleName());
                    if (expectedFqn != null) {
                        JavaType.FullyQualified type = TypeUtils.asFullyQualified(identifier.getType());
                        if (type instanceof JavaType.Parameterized parameterized) {
                            type = parameterized.getType();
                        }
                        assertThat(type).as(identifier.getSimpleName()).isNotNull();
                        assertThat(type.getFullyQualifiedName()).as(identifier.getSimpleName()).isEqualTo(expectedFqn);
                        assertThat(type.getKind()).as(identifier.getSimpleName()).isEqualTo(JavaType.FullyQualified.Kind.Class);
                        assertThat(type.getSupertype().getFullyQualifiedName()).as(identifier.getSimpleName()).isEqualTo(supertype);
                        assertThat(type.getMethods()).as(identifier.getSimpleName())
                          .extracting(JavaType.Method::getName)
                          .doesNotContain("create", "toString");
                        seen.add(identifier.getSimpleName());
                    }
                    return super.visitIdentifier(identifier, seen);
                }
            }.reduce(cu, new HashSet<>());
            assertThat(seen).containsExactlyInAnyOrderElementsOf(expectedFqnBySimpleName.keySet());
        }
    }
}
