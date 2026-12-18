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

import org.junit.jupiter.api.Test;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.java.JavaParser;
import org.openrewrite.java.MinimumJava11;

import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Lombok's handlers load the compiler's classes through a class loader of their own, which delegates to the parser's.
 * They must get the same classes the parser does, whichever classes the parser happens to have loaded already.
 */
class LombokClassLoadingTest {

    @MinimumJava11
    @Test
    void lombokHandlersSeeTheParsersCompilerClasses() {
        // A Lombok parse without comments, then one with comments, loads javac's comment classes
        // in an order where Lombok's own handlers used to get the JDK's copies of them
        parse("import lombok.Getter; class A { @Getter int a; }");
        parse("import lombok.Getter; /** A doc comment. */ class B { /* a comment */ @Getter int b; }");

        J.CompilationUnit cu = parse("import lombok.Value; import lombok.With; @Value @With class C { int c; }");
        assertThat(cu.getClasses().get(0).getType().getMethods())
          .extracting(JavaType.Method::getName)
          .contains("withC");
    }

    private static J.CompilationUnit parse(String source) {
        List<SourceFile> parsed = JavaParser.fromJavaVersion()
          .classpath("lombok")
          .build()
          .parse(new InMemoryExecutionContext(t -> {
              throw new AssertionError(t);
          }), source)
          .collect(Collectors.toList());
        assertThat(parsed).singleElement().isInstanceOf(J.CompilationUnit.class);
        return (J.CompilationUnit) parsed.get(0);
    }
}
