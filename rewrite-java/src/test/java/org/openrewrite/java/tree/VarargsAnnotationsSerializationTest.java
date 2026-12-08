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
package org.openrewrite.java.tree;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.ConstructorDetector;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import com.fasterxml.jackson.databind.cfg.MapperConfig;
import com.fasterxml.jackson.databind.introspect.Annotated;
import com.fasterxml.jackson.databind.introspect.AnnotatedConstructor;
import com.fasterxml.jackson.databind.introspect.JacksonAnnotationIntrospector;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.module.paramnames.ParameterNamesModule;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.openrewrite.Issue;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.test.RewriteTest;

import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.SoftReference;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.function.Supplier;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.java;

/**
 * {@link J.VariableDeclarations#getVarargsAnnotations()} is optional on the wire: an LST written before it existed
 * reads and prints as it did, and an LST without such annotations is written as it was before.
 */
@Issue("https://github.com/openrewrite/rewrite/issues/3881")
class VarargsAnnotationsSerializationTest implements RewriteTest {

    private static final ObjectMapper MAPPER = mapper();

    /**
     * {@code lst/varargs-8.128.0.json} is {@code Test.java} below, parsed and written by rewrite 8.128.0, with its
     * types and markers removed and its ids numbered to keep it small and stable.
     */
    @Test
    void readsLstWrittenByEarlierRelease() throws IOException {
        J.CompilationUnit cu;
        try (InputStream json = requireNonNull(getClass().getResourceAsStream("/lst/varargs-8.128.0.json"))) {
            cu = MAPPER.readValue(json, J.CompilationUnit.class);
        }

        assertThat(cu.printAll()).isEqualTo(
          """
            class Test {
                void a(Object... args) {
                }

                void b(String[] ... args) {
                }

                void c(final Object  ...args) {
                }
            }
            """
        );
        assertThat(variableDeclarations(cu)).hasSize(3).allSatisfy(v -> {
            assertThat(v.getVarargs()).isNotNull();
            assertThat(v.getVarargsAnnotations()).isNull();
        });
    }

    @Test
    void writesNoVarargsAnnotationsWhenThereAreNone() {
        rewriteRun(
          java(
            """
              class Test {
                  void a(Object... args) {
                  }

                  void b(String[] ... args) {
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> assertThat(MAPPER.writeValueAsString(cu)).doesNotContain("varargsAnnotations"))
          )
        );
    }

    @Test
    void roundTripsVarargsAnnotations() {
        rewriteRun(
          java(
            """
              import java.lang.annotation.ElementType;
              import java.lang.annotation.Target;

              @Target(ElementType.TYPE_USE)
              @interface A {
              }

              class Test {
                  void m(Object @A [] @A ... args) {
                      args[0] = null;
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                J.CompilationUnit read = MAPPER.readValue(MAPPER.writeValueAsString(cu), J.CompilationUnit.class);
                assertThat(read.printAll()).isEqualTo(cu.printAll());
                assertThat(variableDeclarations(read))
                  .filteredOn(v -> v.getVarargs() != null)
                  .singleElement()
                  .satisfies(v -> assertThat(v.getVarargsAnnotations()).hasSize(1));
            })
          )
        );
    }

    private static List<J.VariableDeclarations> variableDeclarations(J.CompilationUnit cu) {
        List<J.VariableDeclarations> declarations = new ArrayList<>();
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.VariableDeclarations visitVariableDeclarations(J.VariableDeclarations multiVariable, Integer p) {
                declarations.add(multiVariable);
                return super.visitVariableDeclarations(multiVariable, p);
            }
        }.visit(cu, 0);
        return declarations;
    }

    /**
     * Reads and writes LST fields the way LST stores do, absent properties included.
     */
    private static ObjectMapper mapper() {
        ObjectMapper mapper = JsonMapper.builder()
          // the fixture starts with the repository's license header
          .enable(JsonReadFeature.ALLOW_JAVA_COMMENTS)
          .constructorDetector(ConstructorDetector.USE_PROPERTIES_BASED)
          .configure(MapperFeature.PROPAGATE_TRANSIENT_MARKER, true)
          .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
          .serializationInclusion(JsonInclude.Include.NON_NULL)
          .annotationIntrospector(new WidestConstructorIntrospector())
          .addModule(new ParameterNamesModule())
          .addModule(new SimpleModule()
            // transient caches are not written, and read back empty
            .addDeserializer(WeakReference.class, new EmptyReferenceDeserializer<>(WeakReference.class, () -> new WeakReference<>(null)))
            .addDeserializer(SoftReference.class, new EmptyReferenceDeserializer<>(SoftReference.class, () -> new SoftReference<>(null))))
          .build();
        return mapper.setVisibility(mapper.getSerializationConfig().getDefaultVisibilityChecker()
          .withCreatorVisibility(JsonAutoDetect.Visibility.PUBLIC_ONLY)
          .withGetterVisibility(JsonAutoDetect.Visibility.NONE)
          .withIsGetterVisibility(JsonAutoDetect.Visibility.NONE)
          .withFieldVisibility(JsonAutoDetect.Visibility.ANY));
    }

    private static class EmptyReferenceDeserializer<R> extends StdDeserializer<R> {
        private final Supplier<R> empty;

        EmptyReferenceDeserializer(Class<R> type, Supplier<R> empty) {
            super(type);
            this.empty = empty;
        }

        @Override
        public R deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            p.skipChildren();
            return empty.get();
        }

        @Override
        public R getNullValue(DeserializationContext ctxt) {
            return empty.get();
        }
    }

    /**
     * A type without an explicit {@link JsonCreator} is created through its public constructor with the most parameters.
     */
    private static class WidestConstructorIntrospector extends JacksonAnnotationIntrospector {
        @Override
        public JsonCreator.@Nullable Mode findCreatorAnnotation(MapperConfig<?> config, Annotated a) {
            JsonCreator.Mode mode = super.findCreatorAnnotation(config, a);
            if (mode != null || !(a instanceof AnnotatedConstructor)) {
                return mode;
            }
            Constructor<?> constructor = ((AnnotatedConstructor) a).getAnnotated();
            Class<?> type = constructor.getDeclaringClass();
            if (!type.getName().startsWith("org.openrewrite.") || hasExplicitCreator(type)) {
                return null;
            }
            return Arrays.stream(type.getConstructors())
                     .max(Comparator.comparingInt(Constructor::getParameterCount))
                     .filter(constructor::equals)
                     .map(c -> JsonCreator.Mode.PROPERTIES)
                     .orElse(null);
        }

        private static boolean hasExplicitCreator(Class<?> type) {
            for (Constructor<?> c : type.getDeclaredConstructors()) {
                if (c.isAnnotationPresent(JsonCreator.class)) {
                    return true;
                }
            }
            for (Method m : type.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers()) && m.isAnnotationPresent(JsonCreator.class)) {
                    return true;
                }
            }
            return false;
        }
    }
}
