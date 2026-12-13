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
package org.openrewrite.java;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

import static java.util.stream.Collectors.toList;
import static org.assertj.core.api.Assertions.assertThat;

class JavaParserSourcepathTest {

    @TempDir
    Path sources;

    @Test
    void typesAgainstClassesOnTheSourcepath() throws IOException {
        write("org/example/Greeter.java", """
          package org.example;
          public class Greeter {
              public String greet(String name) {
                  return "hello " + name;
              }
          }
          """);

        J.CompilationUnit caller = parse(JavaParser.fromJavaVersion(), """
          package org.example;
          class Caller {
              String s = new Greeter().greet("world");
          }
          """);

        JavaType.Method greet = used(caller, "greet");
        assertThat(TypeUtils.asFullyQualified(greet.getDeclaringType()).getFullyQualifiedName())
          .isEqualTo("org.example.Greeter");
        // Read from source, the parameter keeps its name, as it would were both files parsed together
        assertThat(greet.getParameterNames()).containsExactly("name");
    }

    @Test
    void withoutTheSourcepathAClassOnlyItHoldsIsUnknown() {
        List<SourceFile> parsed = JavaParser.fromJavaVersion().build()
          .parse("""
            package org.example;
            class Caller {
                String s = new Greeter().greet("world");
            }
            """)
          .collect(toList());

        J.CompilationUnit cu = (J.CompilationUnit) parsed.get(0);
        assertThat(cu.getTypesInUse().getUsedMethods()).noneMatch(m -> "greet".equals(m.getName()));
    }

    @MinimumJava11
    @Test
    void aClassOnTheSourcepathHasTheMembersLombokGenerates() throws IOException {
        write("org/example/Person.java", """
          package org.example;
          import lombok.Getter;
          public class Person {
              @Getter
              private String name;
          }
          """);

        J.CompilationUnit caller = parse(JavaParser.fromJavaVersion().classpath("lombok"), """
          package org.example;
          class Caller {
              String name(Person p) {
                  return p.getName();
              }
          }
          """);

        JavaType.Method getName = used(caller, "getName");
        assertThat(TypeUtils.asFullyQualified(getName.getDeclaringType()).getFullyQualifiedName())
          .isEqualTo("org.example.Person");
        assertThat(TypeUtils.asFullyQualified(getName.getReturnType()).getFullyQualifiedName())
          .isEqualTo("java.lang.String");
    }

    @MinimumJava11
    @Test
    void aClassReachedThroughAMemberLombokGeneratesHasItsMembersToo() throws IOException {
        write("org/example/Person.java", """
          package org.example;
          import lombok.Value;
          @Value
          public class Person {
              String name;
          }
          """);
        write("org/example/Team.java", """
          package org.example;
          import lombok.Getter;
          public class Team {
              @Getter
              private Person lead;
          }
          """);

        J.CompilationUnit caller = parse(JavaParser.fromJavaVersion().classpath("lombok"), """
          package org.example;
          class Caller {
              String leadName(Team t) {
                  return t.getLead().getName();
              }
          }
          """);

        assertThat(TypeUtils.asFullyQualified(used(caller, "getLead").getReturnType()).getFullyQualifiedName())
          .isEqualTo("org.example.Person");
        assertThat(TypeUtils.asFullyQualified(used(caller, "getName").getDeclaringType()).getFullyQualifiedName())
          .isEqualTo("org.example.Person");
    }

    @MinimumJava11
    @Test
    void theClassesLombokProcessesForTheInputsAreNotReturned() throws IOException {
        write("org/example/Person.java", """
          package org.example;
          import lombok.Getter;
          public class Person {
              @Getter
              private String name;
          }
          """);

        List<SourceFile> parsed = JavaParser.fromJavaVersion().classpath("lombok")
          .sourcepath(Collections.singletonList(sources))
          .build()
          .parse(new InMemoryExecutionContext(t -> {
              throw new AssertionError(t);
          }), """
            package org.example;
            class Caller {
                String name(Person p) {
                    return p.getName();
                }
            }
            """)
          .collect(toList());

        assertThat(parsed).singleElement().isInstanceOf(J.CompilationUnit.class);
        assertThat(parsed.get(0).getSourcePath().toString()).endsWith("Caller.java");
    }

    private void write(String path, @Language("java") String source) throws IOException {
        Path file = sources.resolve(path);
        Files.createDirectories(file.getParent());
        Files.write(file, source.getBytes(StandardCharsets.UTF_8));
    }

    private J.CompilationUnit parse(JavaParser.Builder<?, ?> builder, @Language("java") String source) {
        List<SourceFile> parsed = builder.sourcepath(Collections.singletonList(sources)).build()
          .parse(source)
          .collect(toList());
        assertThat(parsed).singleElement().isInstanceOf(J.CompilationUnit.class);
        return (J.CompilationUnit) parsed.get(0);
    }

    private static JavaType.Method used(J.CompilationUnit cu, String name) {
        return cu.getTypesInUse().getUsedMethods().stream()
          .filter(m -> name.equals(m.getName()))
          .findFirst()
          .orElseThrow(() -> new AssertionError("no type for a call to " + name));
    }
}
