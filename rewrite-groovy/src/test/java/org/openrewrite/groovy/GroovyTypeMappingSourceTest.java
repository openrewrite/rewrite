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
package org.openrewrite.groovy;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Parser;
import org.openrewrite.SourceFile;
import org.openrewrite.java.internal.DefaultJavaTypeFactory;
import org.openrewrite.java.internal.JavaTypeCache;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.tree.ParseError;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static java.util.stream.Collectors.toList;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The parser tells its type factory which input declares each class it maps from source: the path of that input,
 * and null for a class the compiler did not read from it.
 */
class GroovyTypeMappingSourceTest {

    @Test
    void eachClassFromSourceCarriesThePathOfItsInput() {
        Map<String, Optional<Path>> sources = new HashMap<>();
        DefaultJavaTypeFactory factory = new DefaultJavaTypeFactory(new JavaTypeCache()) {
            @Override
            public JavaType.Class computeClass(String fqn, long flags, JavaType.FullyQualified.Kind kind,
                                               @Nullable Path source, Consumer<JavaType.Class> initializer) {
                sources.putIfAbsent(fqn, Optional.ofNullable(source));
                return super.computeClass(fqn, flags, kind, source, initializer);
            }
        };
        Path a = Paths.get("src/main/groovy/example/A.groovy");

        List<SourceFile> parsed = GroovyParser.builder().typeFactory(factory).build()
          .parseInputs(List.of(Parser.Input.fromString(a, """
            package example
            class A {
                B b
                missing.Thing thing
                static class Inner {
                }
            }
            class B {
            }
            """)), null, new InMemoryExecutionContext(Throwable::printStackTrace))
          .collect(toList());

        assertThat(parsed).noneMatch(ParseError.class::isInstance);
        assertThat(sources)
          .containsEntry("example.A", Optional.of(a))
          .containsEntry("example.A$Inner", Optional.of(a))
          .containsEntry("example.B", Optional.of(a))
          // A class the compiler could not resolve is no class of the input
          .containsEntry("missing.Thing", Optional.empty());
    }
}
