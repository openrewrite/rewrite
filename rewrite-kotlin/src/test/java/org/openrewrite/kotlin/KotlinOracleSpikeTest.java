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
package org.openrewrite.kotlin;

import org.jetbrains.kotlin.com.intellij.openapi.Disposable;
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer;
import org.jetbrains.kotlin.fir.FirSession;
import org.jetbrains.kotlin.fir.declarations.FirDeclaration;
import org.jetbrains.kotlin.fir.declarations.FirFile;
import org.jetbrains.kotlin.fir.declarations.FirProperty;
import org.jetbrains.kotlin.fir.types.ConeInferenceContext;
import org.jetbrains.kotlin.fir.types.ConeKotlinType;
import org.jetbrains.kotlin.fir.types.FirTypeUtilsKt;
import org.jetbrains.kotlin.fir.types.TypeComponentsKt;
import org.jetbrains.kotlin.types.AbstractTypeChecker;
import org.junit.jupiter.api.Test;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Parser;
import org.openrewrite.kotlin.internal.CompiledSource;
import org.openrewrite.tree.ParsingExecutionContextView;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Whether the Kotlin compiler can be asked the questions a conformance corpus needs.
 * <p>
 * {@code rewrite-kotlin} parses with the compiler's own frontend, so the oracle and the model share
 * a front end and a process: a difference between them cannot be the parse, only the mapping onto
 * {@code JavaType}. This establishes that the frontend's subtyping and type-equality predicates are
 * reachable from a test before a corpus is built on them.
 */
class KotlinOracleSpikeTest {

    private static final String SOURCE = """
      val nonNull: String = ""
      val nullable: String? = null
      val anInt: Int = 1
      val nullableInt: Int? = null
      val nothing: Nothing get() = throw RuntimeException()
      """;

    @Test
    void theFrontendAnswersSubtypingAndEquality() {
        Disposable disposable = Disposer.newDisposable();
        try {
            CompiledSource compiled = KotlinParser.builder()
                    .moduleName("spike")
                    .build()
                    .parse(singletonList(new Parser.Input(Path.of("spike.kt"),
                                    () -> new ByteArrayInputStream(SOURCE.getBytes(StandardCharsets.UTF_8)))),
                            disposable,
                            new ParsingExecutionContextView(
                                    new InMemoryExecutionContext(Throwable::printStackTrace)));

            FirSession session = compiled.getFirSession();
            FirFile file = compiled.getSources().iterator().next().getFirFile();
            assertThat(file).as("the source compiled to a FirFile").isNotNull();

            Map<String, ConeKotlinType> types = new HashMap<>();
            for (FirDeclaration declaration : file.getDeclarations()) {
                if (declaration instanceof FirProperty property) {
                    types.put(property.getName().asString(),
                            FirTypeUtilsKt.getConeType(property.getReturnTypeRef()));
                }
            }
            assertThat(types.keySet())
                    .as("every top-level property is reachable with a type")
                    .contains("nonNull", "nullable", "anInt", "nullableInt", "nothing");

            ConeInferenceContext context = TypeComponentsKt.getTypeContext(session);

            // Kotlin: String is a subtype of String?, and not the reverse; the two are not equal.
            assertThat(subtype(context, types, "nonNull", "nullable"))
                    .as("String is assignable to String?").isTrue();
            assertThat(subtype(context, types, "nullable", "nonNull"))
                    .as("String? is not assignable to String").isFalse();
            assertThat(equal(context, types, "nonNull", "nullable"))
                    .as("String and String? are different types").isFalse();

            // Int? boxes where Int does not, so the two are distinct in the same way.
            assertThat(subtype(context, types, "anInt", "nullableInt"))
                    .as("Int is assignable to Int?").isTrue();
            assertThat(equal(context, types, "anInt", "nullableInt"))
                    .as("Int and Int? are different types").isFalse();

            // Nothing is below every type, the primitives included, which Java has no counterpart for.
            assertThat(subtype(context, types, "nothing", "anInt"))
                    .as("Nothing is assignable to Int").isTrue();
            assertThat(subtype(context, types, "nothing", "nonNull"))
                    .as("Nothing is assignable to String").isTrue();
        } finally {
            Disposer.dispose(disposable);
        }
    }

    private static boolean subtype(ConeInferenceContext context, Map<String, ConeKotlinType> types,
                                   String sub, String sup) {
        return AbstractTypeChecker.INSTANCE.isSubtypeOf(context, types.get(sub), types.get(sup), false);
    }

    private static boolean equal(ConeInferenceContext context, Map<String, ConeKotlinType> types,
                                 String left, String right) {
        return AbstractTypeChecker.INSTANCE.equalTypes(context, types.get(left), types.get(right),
                false, false);
    }
}
