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
package org.openrewrite.kotlin

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.openrewrite.InMemoryExecutionContext
import org.openrewrite.Parser
import org.openrewrite.java.internal.DefaultJavaTypeFactory
import org.openrewrite.java.internal.JavaTypeCache
import org.openrewrite.java.tree.JavaType
import org.openrewrite.java.tree.JavaType.FullyQualified.Kind
import org.openrewrite.tree.ParseError
import java.nio.file.Path
import java.nio.file.Paths
import java.util.function.Consumer

/**
 * The parser tells its type factory which input declares each class it maps from a compiled file: the path of
 * that input, and null for a class the compiler read from a library.
 */
class KotlinTypeMappingSourceTest {

    @Test
    fun eachClassFromSourceCarriesThePathOfItsInput() {
        val sources = HashMap<String, Path?>()
        val factory = object : DefaultJavaTypeFactory(JavaTypeCache()) {
            override fun computeClass(
                fqn: String, flags: Long, kind: Kind, source: Path?, initializer: Consumer<JavaType.Class>
            ): JavaType.Class {
                if (!sources.containsKey(fqn)) sources[fqn] = source
                return super.computeClass(fqn, flags, kind, source, initializer)
            }
        }
        val a = Paths.get("src/main/kotlin/example/A.kt")
        val util = Paths.get("src/main/kotlin/example/Util.kt")

        val parsed = KotlinParser.builder().typeFactory(factory).build().parseInputs(
            listOf(
                Parser.Input.fromString(
                    a, """
                    package example
                    class A {
                        val b: B? = null
                        val regex: Regex? = null
                        class Nested
                    }
                    """.trimIndent()
                ),
                Parser.Input.fromString(
                    util, """
                    package example
                    class B
                    fun util(): Int = 1
                    """.trimIndent()
                )
            ), null, InMemoryExecutionContext { throw it }
        ).toList()

        assertThat(parsed).noneMatch { it is ParseError }
        assertThat(sources)
            .containsEntry("example.A", a)
            .containsEntry("example.A\$Nested", a)
            .containsEntry("example.B", util)
            .containsEntry("example.UtilKt", util)
            .containsEntry("kotlin.text.Regex", null)
    }
}
