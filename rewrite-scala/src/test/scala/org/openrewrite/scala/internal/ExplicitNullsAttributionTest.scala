/**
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
package org.openrewrite.scala.internal

import org.junit.jupiter.api.Assertions.{assertEquals, assertTrue}
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

import java.nio.file.{Files, Path}

/**
 * Whether a parse can be told that a project compiles under `-Yexplicit-nulls`.
 *
 * The flag changes what `String` means: without it `Null` is below every reference type, as on the
 * JVM and in Java, and with it a reference type does not admit null at all. Null is the largest
 * group of differences in every other language measured, and Scala's is the smallest precisely
 * because the relation corpus runs under the default. A project compiling with the flag has the
 * other semantics, so what the model answers about it would be wrong by that whole difference.
 *
 * This records both halves: that the compiler's answer really does change, and that nothing a
 * caller can set makes the parse follow it.
 */
class ExplicitNullsAttributionTest:

  private val source =
    """object Probe:
      |  val aString: String = null
      |""".stripMargin

  private def compile(options: List[String], outDir: Path): List[String] =
    val file = outDir.resolve("Probe.scala")
    Files.writeString(file, source)
    val classpath = System.getProperty("java.class.path")
    val reporter = dotty.tools.dotc.Main.process(
      (options ++ List("-classpath", classpath, "-d", outDir.toString, file.toString)).toArray)
    // The reporter keeps the diagnostics; only their count and severity matter here.
    if reporter.hasErrors then List("error") else Nil

  @Test
  def theFlagChangesWhetherAReferenceTypeAdmitsNull(@TempDir outDir: Path): Unit =
    val withoutFlag = compile(Nil, Files.createDirectories(outDir.resolve("default")))
    val withFlag = compile(List("-Yexplicit-nulls"),
      Files.createDirectories(outDir.resolve("explicit")))

    assertTrue(withoutFlag.isEmpty,
      "by default Null is below every reference type, so assigning null to a String compiles")
    assertEquals(List("error"), withFlag,
      "under -Yexplicit-nulls a String does not admit null, so the same source is refused")

  @Test
  def noCallerCanAskAParseForThatConfiguration(): Unit =
    // ScalaCompilerBridge.configuredContext sets the source level, the language imports, the
    // reporter, the output directory and the classpath, and takes nothing else from its caller.
    // compileAll's parameters are the sources, the classpath and an output directory.
    val compileAll = classOf[ScalaCompilerBridge].getMethods
      .filter(_.getName == "compileAll")
      .map(_.getParameterTypes.length)
      .toList
    assertTrue(compileAll.nonEmpty, "the bridge exposes compileAll")
    assertTrue(compileAll.forall(_ <= 3),
      "compileAll takes sources, classpath and an output directory, and no compiler options: " +
        s"parameter counts were $compileAll")
