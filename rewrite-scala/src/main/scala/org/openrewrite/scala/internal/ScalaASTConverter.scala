/*
 * Copyright 2025 the original author or authors.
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
package org.openrewrite.scala.internal

import dotty.tools.dotc.ast.{Trees, untpd}
import dotty.tools.dotc.core.Contexts.*
import org.openrewrite.Tree
import org.openrewrite.java.internal.JavaTypeFactory
import org.openrewrite.java.tree.*
import org.openrewrite.marker.Markers
import org.openrewrite.scala.marker.{ChainedPackage, IndentedSyntax, PackageSemicolon}
import org.openrewrite.scala.tree.S

import java.util
import java.util.{Collections, List as JList}

/**
 * Result of converting a Scala AST to compilation unit components.
 * Imports (plain `J.Import` and brace-form `S.Import`) are part of
 * [[statements]] in source order — Scala allows them anywhere a statement
 * can appear, so there is no separate imports list.
 */
class CompilationUnitResult(
                             val packageDecl: J.Package,
                             val statements: JList[JRightPadded[Statement]],
                             val lastCursorPosition: Int
                           ) {
  def getPackageDecl: J.Package = packageDecl

  def getStatements: JList[JRightPadded[Statement]] = statements

  def getLastCursorPosition: Int = lastCursorPosition
}

/**
 * Java-callable wrapper for converting Scala AST to OpenRewrite LST.
 */
class ScalaASTConverter {

  /**
   * Converts a Scala parse result to compilation unit components.
   */
  def convertToCompilationUnit(parseResult: ScalaParseResult, source: String, typeFactory: JavaTypeFactory = null): CompilationUnitResult = {
    val statements = new util.ArrayList[JRightPadded[Statement]]()
    var packageDecl: J.Package = null

    // Use the context from the parse result (carries type info from batch compilation)
    given Context = if (parseResult.context != null) parseResult.context else dotty.tools.dotc.core.Contexts.NoContext

    // Calculate offset adjustment if content was wrapped before parsing.
    // For `.sbt` content wrapped as `object __SbtScript__ { ... }`, spans in
    // the parsed tree are offset by the wrapper prefix (`object __SbtScript__ {\n`).
    val offsetAdjustment =
      if (parseResult.wasObjectWrapped) ScalaParseResultConstants.ObjectScriptPrefix.length
      else if (parseResult.wasWrapped) "object ExprWrapper { val result = ".length
      else 0

    // Build type mapping from typed tree if available
    val mapping: Option[ScalaTypeMapping] = if (typeFactory != null) {
      parseResult.typedTree.map(tpd => new ScalaTypeMapping(typeFactory, tpd, parseResult.typedNodes))
    } else None

    val visitor = new ScalaTreeVisitor(source, offsetAdjustment, mapping)
    // Traverse the untyped tree for source-faithful structure.
    // Types are extracted via ScalaTypeMapping, which knows the typed tree of each of its nodes.
    val tree: Trees.Tree[?] = parseResult.tree

    // Check if tree is empty (parse error case)
    if (tree.isEmpty) {
      // Return empty result for parse errors
      return new CompilationUnitResult(packageDecl, statements, 0)
    }

    // Handle different types of top-level trees
    tree match {
      case pkgDef: Trees.PackageDef[?] if isBracedPackage(pkgDef, visitor) =>
        // A single top-level braced package is a scope that owns its body, so it
        // becomes a statement rather than the compilation unit's package header.
        statements.add(JRightPadded.build(buildPackageStatement(pkgDef, visitor)))
      case pkgDef: Trees.PackageDef[?] =>
        // Extract package declaration and create J.Package using the visitor
        // This ensures the cursor is properly updated
        val packageName = extractPackageName(pkgDef)
        var innermost: Trees.PackageDef[?] = pkgDef
        if (packageName.nonEmpty && packageName != "<empty>") {
          // Create package with proper prefix tracking
          val (declaration, lastClause) = createPackageDeclaration(pkgDef, visitor)
          packageDecl = declaration
          innermost = lastClause
        }

        // For `.sbt` content the bridge wrapped statements in
        // `object __SbtScript__ { ... }` so Dotty would accept them at the
        // file level. Lift the wrapper's body back up here so downstream
        // visiting sees the original statements as direct children of the
        // compilation unit. Filter out empty/synthetic trees Dotty may emit
        // for the object's constructor — those carry no span and would crash
        // visitUnknown.
        val rawStats: Seq[Trees.Tree[?]] =
          if (parseResult.wasObjectWrapped) {
            pkgDef.stats.collectFirst {
              case mod: untpd.ModuleDef
                if mod.name.toString == ScalaParseResultConstants.ObjectScriptWrapperName =>
                mod.impl.body.filter(s => !s.isEmpty && s.span.exists)
            }.getOrElse(pkgDef.stats)
          } else innermost.stats

        statements.addAll(convertBody(rawStats, visitor))
        if (packageDecl != null) {
          visitor.endMarkerOf(innermost).foreach { case (endStart, nameStart) =>
            packageDecl = visitor.endMarkerAfter(packageDecl, endStart, nameStart,
              Math.max(0, innermost.span.end - visitor.getOffsetAdjustment))
          }
        }
      case _ =>
        statements.addAll(convertBody(Seq(tree), visitor))
    }

    new CompilationUnitResult(packageDecl, statements, visitor.getCursor)
  }

  /**
   * Converts the body statements of a package (or the compilation unit) into a flat
   * list, visiting in source order so the visitor's cursor advances monotonically.
   * Packages among the statements become [[S.PackageDeclaration]] so they keep their own scope.
   */
  private def convertBody(rawStats: Seq[Trees.Tree[?]], visitor: ScalaTreeVisitor): util.ArrayList[JRightPadded[Statement]] = {
    val out = new util.ArrayList[JRightPadded[Statement]]()
    val sourceLength = visitor.getSourceText.length
    val srcOffset = visitor.getOffsetAdjustment
    // Sort by source position to ensure source order is preserved —
    // the Dotty parser may reorder brace imports internally.
    val sortedStats = rawStats.sortBy(s => if (s.span.exists) s.span.start else Int.MaxValue)
    visitor.consumeEmptyStatements(sourceLength, out)
    for (idx <- sortedStats.indices) {
      val stat = sortedStats(idx)
      val converted: Statement = stat match {
        case pkg: Trees.PackageDef[?] => buildPackageStatement(pkg, visitor)
        case _ =>
          visitor.visitTree(stat) match {
            case _: J.Empty => null
            case stmt: Statement => stmt
            case expr: Expression => new S.ExpressionStatement(Tree.randomId(), expr)
            case _ => null
          }
      }
      if (converted != null) {
        val statEnd = if (stat.span.exists) Math.max(0, stat.span.end - srcOffset) else visitor.getCursor
        val nextStart = sortedStats.drop(idx + 1)
          .find(_.span.exists)
          .map(s => Math.max(0, s.span.start - srcOffset))
          .getOrElse(sourceLength)
        visitor.addStatement(out, converted, statEnd, nextStart)
      }
    }
    out
  }

  /**
   * A `PackageDef` is braced when a `{` immediately follows its package name
   * (`package a { ... }`), as opposed to the file-header (`package a.b.c`),
   * indented (`package a:`) or synthetic empty-package forms.
   */
  private def isBracedPackage(pkgDef: Trees.PackageDef[?], visitor: ScalaTreeVisitor): Boolean = {
    if (!pkgDef.pid.span.exists) return false
    val packageName = extractPackageName(pkgDef)
    if (packageName.isEmpty || packageName == "<empty>") return false
    val srcText = visitor.getSourceText
    val scanStart = pkgDef.pid.span.end - visitor.getOffsetAdjustment
    if (scanStart < 0 || scanStart > srcText.length) return false
    srcText.startsWith("{", visitor.indexOfNextNonWhitespace(scanStart))
  }

  /**
   * Builds an [[S.PackageDeclaration]] for a braced or indented package among other statements, recursing into its
   * body. The `{` and `}`, or the `:`, are owned by the body [[J.Block]]; the [[J.Package]] head carries only
   * `package <name>`.
   */
  private def buildPackageStatement(pkgDef: Trees.PackageDef[?], visitor: ScalaTreeVisitor): S.PackageDeclaration = {
    val srcText = visitor.getSourceText
    val srcOffset = visitor.getOffsetAdjustment
    val endMarker = visitor.endMarkerOf(pkgDef)
    val prefix = visitor.extractPrefix(pkgDef.span)

    val packageExpr: Expression = TypeTree.build(packageNameFromSource(pkgDef, visitor), '`')
    val namePkg = new J.Package(
      Tree.randomId(),
      Space.EMPTY,
      Markers.EMPTY,
      packageExpr.withPrefix(beforePackageName(pkgDef, visitor)),
      Collections.emptyList()
    )

    val nameEnd = pkgDef.pid.span.end - srcOffset
    val open = visitor.indexOfNextNonWhitespace(nameEnd)
    val braced = srcText.startsWith("{", open)
    if (!braced && !srcText.startsWith(":", open)) {
      throw visitor.unmappedException(pkgDef)
    }
    visitor.updateCursor(open + 1 + srcOffset)

    val rpStmts = convertBody(pkgDef.stats, visitor)

    val bodyEnd = visitor.getCursor
    val close =
      if (braced) visitor.indexOfNextNonWhitespace(bodyEnd)
      else endMarker.fold(bodyEnd)(_._1)
    visitor.updateCursor((if (braced) close + 1 else close) + srcOffset)

    val block = new J.Block(
      Tree.randomId(),
      ScalaSpace.format(srcText, nameEnd, open),
      if (braced) Markers.EMPTY else Markers.build(Collections.singletonList(new IndentedSyntax(Tree.randomId()))),
      JRightPadded.build(false),
      rpStmts,
      ScalaSpace.format(srcText, bodyEnd, close)
    )

    val pkg = new S.PackageDeclaration(Tree.randomId(), prefix, Markers.EMPTY, namePkg, block)
    endMarker.fold(pkg) { case (endStart, nameStart) =>
      visitor.endMarkerAfter(pkg, endStart, nameStart, pkgDef.span.end - srcOffset)
    }
  }

  /**
   * Creates a J.Package from a Scala PackageDef and the clauses chained to it, as in `package a` followed by
   * `package b`. Scala allows such clauses only ahead of everything else, and each holds the rest of the file, so
   * they make up one package name. Returns the last clause too, which holds the file's statements.
   */
  private def createPackageDeclaration(pkgDef: Trees.PackageDef[?], visitor: ScalaTreeVisitor): (J.Package, Trees.PackageDef[?]) = {
    // Extract the prefix (whitespace before 'package' keyword)
    val prefix = visitor.extractPrefix(pkgDef.span)
    val beforeFirstName = beforePackageName(pkgDef, visitor)

    var clause: Trees.PackageDef[?] = pkgDef
    var packageExpr: Expression = TypeTree.build(packageNameFromSource(clause, visitor), '`')
    var end = consumePackageClauseEnd(clause, visitor)
    var chained = chainedClause(clause, end, visitor)
    while (chained.isDefined) {
      clause = chained.get
      val beforeKeyword = visitor.extractPrefix(clause.span)
      val beforeName = beforePackageName(clause, visitor)
      val markers = new util.ArrayList[org.openrewrite.marker.Marker]()
      markers.add(ChainedPackage(Tree.randomId()))
      if (end == ';') {
        markers.add(PackageSemicolon(Tree.randomId()))
      }
      packageExpr = chainName(packageExpr, TypeTree.build(packageNameFromSource(clause, visitor), '`'),
        beforeKeyword, beforeName, Markers.build(markers))
      end = consumePackageClauseEnd(clause, visitor)
      chained = chainedClause(clause, end, visitor)
    }

    val markers = end match {
      case ':' => Markers.build(Collections.singletonList(new IndentedSyntax(Tree.randomId())))
      case ';' => Markers.build(Collections.singletonList(PackageSemicolon(Tree.randomId())))
      case _ => Markers.EMPTY
    }

    val declaration = new J.Package(
      Tree.randomId(),
      prefix,
      markers,
      packageExpr.withPrefix(beforeFirstName),
      Collections.emptyList()
    )
    (declaration, clause)
  }

  /** The space between the `package` keyword, where the cursor is, and the name after it. */
  private def beforePackageName(pkgDef: Trees.PackageDef[?], visitor: ScalaTreeVisitor): Space =
    ScalaSpace.format(visitor.getSourceText, visitor.getCursor + "package".length,
      pkgDef.pid.span.start - visitor.getOffsetAdjustment)

  /**
   * The clause that directly follows `clause` and holds the rest of the file. A braced package is a statement, and an
   * indented clause ends the chain because the packages in it are indented too.
   */
  private def chainedClause(clause: Trees.PackageDef[?], end: Char, visitor: ScalaTreeVisitor): Option[Trees.PackageDef[?]] =
    clause.stats match {
      case List(inner: Trees.PackageDef[?]) if end != ':' && !isBracedPackage(inner, visitor) => Some(inner)
      case _ => None
    }

  /** Puts `outer` in front of the first segment of `name`. */
  private def chainName(outer: Expression, name: Expression, beforeKeyword: Space, beforeName: Space, markers: Markers): Expression =
    name match {
      case access: J.FieldAccess =>
        access.withTarget(chainName(outer, access.getTarget, beforeKeyword, beforeName, markers))
      case first: J.Identifier =>
        new J.FieldAccess(Tree.randomId(), Space.EMPTY, markers, outer,
          new JLeftPadded(beforeKeyword, first.withPrefix(beforeName), Markers.EMPTY), null)
    }

  /**
   * Moves the cursor past the name of a package clause and the `:` or `;` after it, and returns that character, or 0
   * when there is none.
   */
  private def consumePackageClauseEnd(pkgDef: Trees.PackageDef[?], visitor: ScalaTreeVisitor): Char = {
    // Find the end of the package declaration in the source
    // This includes "package" keyword + package name
    val packageEndPos = pkgDef.pid.span.end

    // Detect Scala 3 indented package syntax: `package foo.bar:` followed by an indented region,
    // and consume the delimiter so the printer re-emits it. Braced packages
    // (`package foo.bar { ... }`) are handled separately as S.PackageDeclaration.
    val srcText = visitor.getSourceText
    val srcOffset = visitor.getOffsetAdjustment
    val scanStart = packageEndPos - srcOffset
    var scanIdx = scanStart
    while (scanIdx < srcText.length && (srcText.charAt(scanIdx) == ' ' || srcText.charAt(scanIdx) == '\t')) {
      scanIdx += 1
    }
    val nextChar = if (scanIdx < srcText.length) srcText.charAt(scanIdx) else 0.toChar
    val hasIndentedColon = nextChar == ':'
    val hasSemicolon = nextChar == ';'
    val cursorAfter =
      if (hasIndentedColon || hasSemicolon) scanIdx + 1 + srcOffset
      else packageEndPos

    // Update the visitor's cursor to after the package declaration
    // This is crucial to prevent the package text from being included
    // in the prefix of subsequent statements
    visitor.updateCursor(cursorAfter)
    if (hasIndentedColon || hasSemicolon) nextChar else 0.toChar
  }

  /**
   * Extracts a qualified name from a Select tree.
   */
  private def extractQualifiedName(sel: Trees.Select[?]): String = {
    sel.qualifier match {
      case id: Trees.Ident[?] => s"${id.name}.${sel.name}"
      case innerSel: Trees.Select[?] => s"${extractQualifiedName(innerSel)}.${sel.name}"
      case _ => sel.name.toString
    }
  }

  /**
   * The package name as written in source (the `pid` span), so backtick-quoted
   * segments like `` `trait` `` retain their quoting — the compiler's name strings
   * strip it. `TypeTree.build` with the backtick escape turns each quoted segment
   * into an identifier with a bare simple name and a [[org.openrewrite.java.marker.Quoted]]
   * marker, which the printer renders back with backticks. Falls back to
   * [[extractPackageName]] when the span is unusable.
   */
  private def packageNameFromSource(pkgDef: Trees.PackageDef[?], visitor: ScalaTreeVisitor): String = {
    if (pkgDef.pid.span.exists) {
      val srcText = visitor.getSourceText
      val srcOffset = visitor.getOffsetAdjustment
      val start = pkgDef.pid.span.start - srcOffset
      val end = pkgDef.pid.span.end - srcOffset
      if (start >= 0 && start < end && end <= srcText.length) {
        return srcText.substring(start, end)
      }
    }
    extractPackageName(pkgDef)
  }

  /**
   * Extracts the package name from a PackageDef.
   */
  private def extractPackageName(pkg: Trees.PackageDef[?]): String = {
    pkg.pid match {
      case id: Trees.Ident[?] => id.name.toString
      case sel: Trees.Select[?] => extractQualifiedName(sel)
      case _ => ""
    }
  }

  /**
   * Converts a Scala parse result to a list of statements (backward compatibility).
   */
  def convertToStatements(parseResult: ScalaParseResult, source: String): JList[Statement] = {
    JRightPadded.getElements(convertToCompilationUnit(parseResult, source, null).statements)
  }

  /**
   * Gets the remaining source after parsing (for EOF space).
   * This should return the source text after the last parsed element.
   */
  def getRemainingSource(parseResult: ScalaParseResult, source: String, lastCursorPosition: Int): String = {
    val start = Math.max(lastCursorPosition, 0)
    if (start < source.length) source.substring(start) else ""
  }
}
