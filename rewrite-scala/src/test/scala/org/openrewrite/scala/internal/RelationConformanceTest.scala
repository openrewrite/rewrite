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

import dotty.tools.dotc.ast.tpd
import dotty.tools.dotc.core.Contexts.Context
import dotty.tools.dotc.core.Names.termName
import dotty.tools.dotc.core.Symbols.defn
import dotty.tools.dotc.core.Types.{AndType, AppliedType, ConstantType, OrType, TermRef, Type, TypeParamRef, TypeRef}
import org.junit.jupiter.api.Assertions.{assertNotNull, assertTrue}
import org.junit.jupiter.api.{Test, TestInstance}
import org.junit.jupiter.api.TestInstance.Lifecycle
import org.junit.jupiter.api.io.TempDir

import java.nio.file.{Files, Path, Paths}
import java.util.ArrayList
import scala.jdk.CollectionConverters.*

/**
 * Records every answer the Scala compiler gives about each source in the relation conformance
 * corpus, so the goldens the Java side reads are the compiler's answers rather than anyone's
 * expectation of them.
 *
 * Each source declares `object Probe` whose `val`s are the declarations the relation is asked
 * over. A source states no question of its own: every pair is compared, in both directions for
 * conformance, so a model that cannot see a distinction the source contains has no way to agree by
 * coincidence on the one pair someone thought to check.
 *
 * Set UPDATE_GOLDENS=1 to write the goldens; without it a golden that no longer matches what the
 * compiler says fails here, so neither side can drift from the other.
 */
@TestInstance(Lifecycle.PER_CLASS)
class RelationConformanceTest:

  private val AbsentMember = "absentMember"

  /** The corpus the Java side also reads, found by walking up rather than assuming a cwd. */
  private def corpusDirectory: Path =
    var directory = Paths.get("").toAbsolutePath
    while directory != null do
      val candidate = directory.resolve("src/test/resources/testdata/relation-conformance")
      if Files.isDirectory(candidate) then return candidate
      directory = directory.getParent
    throw AssertionError("no src/test/resources/testdata/relation-conformance above " +
      Paths.get("").toAbsolutePath)

  private def compilerClasspath: java.util.List[String] =
    val classpath = new ArrayList[String]()
    System.getProperty("java.class.path").split(java.io.File.pathSeparator).foreach(classpath.add)
    classpath

  @Test
  def theCompilersAnswersAreRecorded(@TempDir outDir: Path): Unit =
    val directory = corpusDirectory
    val sources = Files.list(directory).iterator.asScala
      .filter(_.getFileName.toString.endsWith(".scala"))
      .toList.sortBy(_.toString)
    assertTrue(sources.nonEmpty, "conformance corpus is non-empty")

    val update = Option(System.getenv("UPDATE_GOLDENS")).exists(_.nonEmpty)
    val bridge = new ScalaCompilerBridge()
    try
      var mismatches = List.empty[String]
      for source <- sources do
        val caseName = source.getFileName.toString.stripSuffix(".scala")
        val text = Files.readString(source)
        val goldenPath = directory.resolve(caseName + ".json")

        val entries = new ArrayList[SourceEntry]()
        entries.add(SourceEntry(caseName + ".scala", text))
        val results = bridge.compileAll(entries, compilerClasspath, outDir.resolve(caseName).toString)
        results.asScala.values.foreach(assertCompiles(_, caseName))
        val result = results.get(caseName + ".scala")
        assertNotNull(result, s"$caseName compiled")
        assertTrue(result.typedTree.isDefined, s"$caseName type-checked")

        val feature =
          if Files.exists(goldenPath) then
            val prior = Files.readString(goldenPath)
            val marker = "\"feature\": \""
            val at = prior.indexOf(marker)
            if at >= 0 then prior.substring(at + marker.length, prior.indexOf('"', at + marker.length))
            else caseName
          else caseName

        val actual = factsOf(result, feature)(using result.context)
        if update then Files.writeString(goldenPath, actual)
        else
          assertTrue(Files.exists(goldenPath),
            s"$caseName.json is missing; run with UPDATE_GOLDENS=1 to write it")
          val expected = Files.readString(goldenPath).replace("\r\n", "\n")
          if expected != actual then mismatches = caseName :: mismatches
      assertTrue(mismatches.isEmpty,
        s"the compiler no longer answers as these goldens record: ${mismatches.reverse.mkString(", ")}")
    finally bridge.release()

  /** Every answer the compiler gives about one source, as the canonical JSON the Java side reads. */
  // A source that does not compile produces answers about errors rather than about types. An
  // unresolvable name is reported by a compiler as an error type that still has a kind and an
  // arity, and by the model as Unknown, and that divergence says nothing about either. A missing
  // using directive in the C# corpus was read as the model failing to represent a nested generic
  // before its generator asserted this.
  private def assertCompiles(result: ScalaParseResult, feature: String): Unit =
    val errors = result.syntaxErrors.asScala.map(_.toString).toList
    assertTrue(errors.isEmpty,
      s"$feature must compile, so the questions asked of it are about types and not about " +
        s"errors: ${errors.mkString("; ")}")

  private def factsOf(result: ScalaParseResult, feature: String)(using Context): String =
    val declared = scala.collection.mutable.LinkedHashMap.empty[String, Type]
    val members = scala.collection.mutable.TreeSet(AbsentMember)

    new tpd.TreeTraverser:
      def traverse(tree: tpd.Tree)(using Context): Unit =
        tree match
          case definition: tpd.ValDef
            if !definition.name.toString.contains("$") && definition.symbol.exists =>
            if definition.symbol.owner.exists &&
               definition.symbol.owner.name.toString.startsWith("Probe") then
              declared(definition.name.toString) = definition.tpt.tpe
            else members += definition.name.toString
          case definition: tpd.DefDef
            if !definition.name.toString.contains("$") &&
               definition.name.toString != "<init>" =>
            // A constructor is not a selector anyone writes, and the model exposes none under
            // that name, so asking about it would report a difference nothing acts on.
            members += definition.name.toString
          case _ => ()
        traverseChildren(tree)
    .traverse(result.typedTree.get)

    val names = declared.keys.toList.sorted
    val memberNames = members.toList
    val nullType = summon[Context].definitions.NullType

    val identical = for
      (left, index) <- names.zipWithIndex
      right <- names.drop(index + 1)
    yield s""""$left|$right": ${declared(left) =:= declared(right)}"""

    val nullAssignable = names.map(name => s""""$name": ${nullType <:< declared(name)}""")

    val assignable = for
      left <- names
      right <- names if left != right
    yield s""""$left->$right": ${declared(left) <:< declared(right)}"""

    val resolves = for
      name <- names
      member <- memberNames
    yield
      val denotation = declared(name).member(termName(member))
      // A member a type does not have has no denotation, and one naming an overload set has no
      // single symbol, so neither has an owner to read.
      val owner =
        if denotation.exists && denotation.symbol.exists && denotation.symbol.owner.exists
        then denotation.symbol.owner.fullName.toString else ""
      s""""$name.$member": "$owner""""

    // Each declaration's kind and arity in Scala's own vocabulary, so that a type the model
    // recorded as something else is separable from a rule the model applied wrongly to a type it
    // recorded correctly. Stated in Scala's terms rather than pre-mapped to the model's, since a
    // kind the model has no node for must register as a difference. Deliberately not the type's
    // name: naming conventions differ even where both sides are right.
    def shapeOf(tpe: Type): String = tpe.dealias match
      case applied: AppliedType => s"parameterized/${applied.args.length}"
      case _: AndType => "intersection"
      case _: OrType => "union"
      case _: ConstantType => "literal"
      case _: TypeParamRef => "type-parameter"
      case ref: TypeRef if ref.symbol.exists && ref.symbol.isClass =>
        if defn.ScalaValueClasses().contains(ref.symbol) then "value-class" else "class"
      case _: TermRef => "singleton"
      case _ => "other"

    val shapes = names.map(name => s""""$name": "${shapeOf(declared(name))}"""")

    // The name scalac gives each declaration's type, which is what a recipe author writes into a
    // TypeMatcher after reading the source rather than the model.
    def nameOf(tpe: Type): String =
      val symbol = tpe.dealias.typeSymbol
      if symbol.exists && symbol.isClass then symbol.fullName.toString else ""

    val typeNames = names.map(name => s""""$name": "${nameOf(declared(name))}"""")

    // What each declaration's type holds, named by a declaration whose type is the same, so the
    // comparison stays off notation. A shape says a kind and an arity and nothing about contents.
    def partsOf(tpe: Type): List[Type] = tpe.dealias match
      case applied: AppliedType => applied.args
      case _ => Nil

    def declarationSameAs(part: Type): String =
      names.find(candidate => part =:= declared(candidate)).getOrElse("")

    val componentFacts = names.flatMap { name =>
      val parts = partsOf(declared(name))
      if parts.isEmpty then None
      else Some(s""""$name": [${parts.map(p => s""""${declarationSameAs(p)}"""").mkString(", ")}]""")
    }

    s"""{
       |  "feature": "$feature",
       |  "declarations": [${names.map(n => s""""$n"""").mkString(", ")}],
       |  "members": [${memberNames.map(m => s""""$m"""").mkString(", ")}],
       |  "identical": {${identical.map("\n    " + _).mkString(",")}
       |  },
       |  "nullAssignable": {${nullAssignable.map("\n    " + _).mkString(",")}
       |  },
       |  "assignable": {${assignable.map("\n    " + _).mkString(",")}
       |  },
       |  "resolves": {${resolves.map("\n    " + _).mkString(",")}
       |  },
       |  "shapes": {${shapes.map("\n    " + _).mkString(",")}
       |  },
       |  "names": {${typeNames.map("\n    " + _).mkString(",")}
       |  },
       |  "components": {${componentFacts.map("\n    " + _).mkString(",")}
       |  }
       |}
       |""".stripMargin
