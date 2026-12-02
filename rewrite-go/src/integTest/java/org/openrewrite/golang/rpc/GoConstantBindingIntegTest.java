/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://docs.moderne.io/licensing/moderne-source-available-license
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.golang.rpc;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.golang.GolangParser;
import org.openrewrite.golang.GolangVisitor;
import org.openrewrite.golang.marker.Builtin;
import org.openrewrite.java.tree.Flag;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.TypeUtils;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class GoConstantBindingIntegTest {
    @TempDir
    Path tempDir;

    @BeforeEach
    void before() {
        GoRewriteRpc.setFactory(GoRewriteRpc.builder()
                .goBinaryPath(Paths.get("build/rewrite-go-rpc").toAbsolutePath())
                .log(tempDir.resolve("go-rpc.log")));
    }

    @AfterEach
    void after() {
        GoRewriteRpc.shutdownCurrent();
    }

    @Test
    void constantBindingsAndBuiltinMarkersSurviveBothDirections() {
        String source = "package main\nconst Answer = 42\nvar x = true\nvar y = Answer\nfunc f(true bool) { _ = true }\n";
        SourceFile cu = GolangParser.builder().build().parse(source).findFirst().orElseThrow();
        assertBindings(cu);
        assertThat(GoRewriteRpc.getOrStart().print(cu)).isEqualTo(source);

        var recipe = GoRewriteRpc.getOrStart().prepareRecipe("org.openrewrite.golang.test.RenameXToFlag");
        var result = recipe.getVisitor().visit(cu, new InMemoryExecutionContext());
        assertThat(result).isInstanceOf(SourceFile.class);
        assertBindings((SourceFile) result);
    }

    private void assertBindings(SourceFile source) {
        List<J.Identifier> booleans = new ArrayList<>();
        List<J.Identifier> constants = new ArrayList<>();
        new GolangVisitor<ExecutionContext>() {
            @Override
            public J visitIdentifier(J.Identifier identifier, ExecutionContext ctx) {
                if ("true".equals(identifier.getSimpleName())) {
                    booleans.add(identifier);
                }
                if ("Answer".equals(identifier.getSimpleName())) {
                    constants.add(identifier);
                }
                return super.visitIdentifier(identifier, ctx);
            }
        }.visit(source, new InMemoryExecutionContext());
        assertThat(booleans).hasSize(3);
        assertThat(booleans.get(0).getMarkers().findFirst(Builtin.class)).isPresent();
        assertThat(booleans.get(0).getFieldType()).isNotNull();
        assertThat(TypeUtils.asFullyQualified(booleans.get(0).getFieldType().getOwner()))
                .isNotNull().extracting(t -> t.getFullyQualifiedName()).isEqualTo("builtin");
        assertThat(booleans.get(1).getMarkers().findFirst(Builtin.class)).isEmpty();
        assertThat(booleans.get(2).getMarkers().findFirst(Builtin.class)).isEmpty();
        assertThat(constants).hasSize(2);
        assertThat(constants.get(0).getFieldType()).isNotNull();
        assertThat(constants.get(0).getFieldType().hasFlags(Flag.Final)).isTrue();
        assertThat(constants.get(1).getFieldType()).isSameAs(constants.get(0).getFieldType());
    }
}
