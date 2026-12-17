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

import dotty.tools.dotc.core.Contexts.*
import dotty.tools.dotc.core.Flags
import dotty.tools.dotc.core.Names
import dotty.tools.dotc.core.Symbols
import dotty.tools.dotc.core.Types.*

import java.util.HashSet
import java.util.StringJoiner

/**
 * Generates unique string signatures for Dotty types, used as cache keys
 * in JavaTypeCache. Follows the same contract as GroovyAstTypeSignatureBuilder.
 */
class ScalaTypeSignatureBuilder(using ctx: Context) {

  private var typeVariableNameStack: HashSet[String] = null

  private var depth = 0

  /** Signatures of the types described outside any type variable's bound, where they depend on the type alone. */
  private val signatures = new java.util.IdentityHashMap[Type, String]()

  private val binaryNames = new java.util.IdentityHashMap[Symbols.Symbol, String]()

  /** The method whose type parameters a [[PolyType]] binds, since a [[TypeParamRef]] has no symbol to own it. */
  private val polyTypeOwners = new java.util.IdentityHashMap[Type, Symbols.Symbol]()

  def signature(tpe: Type): String = {
    if (tpe == null) return "{undefined}"
    if (typeVariableNameStack != null && !typeVariableNameStack.isEmpty) return describe(tpe)
    var sig = signatures.get(tpe)
    if (sig == null) {
      sig = describe(tpe)
      signatures.put(tpe, sig)
    }
    sig
  }

  private def describe(tpe: Type): String = {
    depth += 1
    try {
      tpe.dealias match {
        case ct: ConstantType =>
          primitiveSignature(ct)
        case tr: TypeRef =>
          typeRefSignature(tr)
        case tmr: TermRef =>
          termRefSignature(tmr)
        case at: AppliedType if at.isRepeatedParam =>
          signature(at.translateFromRepeated(toArray = false))
        case at: AppliedType =>
          parameterizedSignature(at)
        case tp: TypeParamRef =>
          genericSignature(tp)
        case tb: TypeBounds =>
          boundsSignature(tb)
        case mt: MethodType =>
          "{method}"
        case pt: PolyType =>
          "{method}"
        case at: AndType =>
          signature(at.tp1) + " & " + signature(at.tp2)
        case ot: OrType =>
          unionMembers(ot).map(_._1).mkString(" | ")
        case ci: ClassInfo =>
          classFqn(ci.cls)
        case tt: ThisType =>
          signature(tt.tref)
        case et: ExprType =>
          signature(et.resultType)
        case lambda: HKTypeLambda => lambda.resType match {
          case at: AppliedType if !at.tycon.isInstanceOf[TypeParamRef] => signature(at.tycon)
          case _ => "{undefined}"
        }
        // What `ScalaTypeMapping.mapType` maps to `JavaType.Unknown`
        case _ =>
          "{undefined}"
      }
    } catch {
      // A type too deep to describe is undefined as a whole. Answering at the level that ran out
      // of stack would let the caller go on to its next argument and descend just as deep again.
      case e: VirtualMachineError if depth > 1 => throw e
      case _: Throwable => "{undefined}"
    } finally {
      depth -= 1
    }
  }

  private def primitiveSignature(ct: ConstantType): String = {
    ct.value.tag match {
      case dotty.tools.dotc.core.Constants.BooleanTag => "boolean"
      case dotty.tools.dotc.core.Constants.ByteTag => "byte"
      case dotty.tools.dotc.core.Constants.ShortTag => "short"
      case dotty.tools.dotc.core.Constants.CharTag => "char"
      case dotty.tools.dotc.core.Constants.IntTag => "int"
      case dotty.tools.dotc.core.Constants.LongTag => "long"
      case dotty.tools.dotc.core.Constants.FloatTag => "float"
      case dotty.tools.dotc.core.Constants.DoubleTag => "double"
      case dotty.tools.dotc.core.Constants.StringTag => "java.lang.String"
      case dotty.tools.dotc.core.Constants.NullTag => "null"
      case dotty.tools.dotc.core.Constants.UnitTag => "void"
      case _ => ct.show
    }
  }

  private def typeRefSignature(tr: TypeRef): String = {
    val sym = tr.symbol
    if (!sym.exists) return tr.show
    if (sym.isTypeParam) return typeVariableSignature(sym.name.toString + shadowedOwnerSuffix(sym.owner, sym.name), tr.underlying)

    mapScalaFqnToJava(binaryName(sym))
  }

  private def termRefSignature(tmr: TermRef): String = {
    val sym = tmr.symbol
    if (!sym.exists) return tmr.show
    sym.fullName.toString
  }

  def parameterizedSignature(at: AppliedType): String = {
    if (at.tycon.typeSymbol == ctx.definitions.ArrayClass) return signature(at.args.head) + "[]"
    val base = signature(at.tycon)
    val tj = new StringJoiner(", ", "<", ">")
    at.args.foreach { arg =>
      tj.add(signature(arg))
    }
    base + tj.toString
  }

  private def genericSignature(tp: TypeParamRef): String = {
    val owner = polyTypeOwners.get(tp.binder)
    typeVariableSignature(tp.paramName.toString + (if (owner == null) "" else shadowedOwnerSuffix(owner, tp.paramName)), tp.underlying)
  }

  /**
   * Type variables are cached by signature, so a type variable that shadows a same-named one from an enclosing
   * declaration names its owner to avoid becoming the same `JavaType.GenericTypeVariable`. A constructor's type
   * parameters are those of its class.
   */
  private def shadowedOwnerSuffix(owner: Symbols.Symbol, name: Names.Name): String = {
    if (owner.isConstructor) return shadowedOwnerSuffix(owner.owner, name)
    if (!(owner.isClass || owner.is(Flags.Method))) return ""
    var enclosing = owner.owner
    while (enclosing.exists && !enclosing.is(Flags.Package)) {
      if (declaresTypeParam(enclosing, name)) {
        return "@" + (if (owner.isClass) binaryName(owner) else binaryName(owner.enclosingClass) + "#" + owner.name)
      }
      enclosing = enclosing.owner
    }
    ""
  }

  private def declaresTypeParam(sym: Symbols.Symbol, name: Names.Name): Boolean =
    if (sym.isClass) sym.typeParams.exists(_.name == name)
    else sym.is(Flags.Method) && sym.paramSymss.exists(_.exists(p => p.isType && p.name == name))

  private def typeVariableSignature(name: String, bounds: Type): String = {
    if (typeVariableNameStack == null)
      typeVariableNameStack = new HashSet[String]()

    // Already being described further out: only the frame that added the name takes it off,
    // or a second mention of it in the same bound would describe the bound all over again.
    if (!typeVariableNameStack.add(name)) {
      return "Generic{" + name + "}"
    }

    try {
      val sb = new StringBuilder("Generic{" + name)

      bounds match {
        case tb: TypeBounds if !isAny(upperBoundOfKind(tb.hi)) =>
          sb.append(" extends ")
          sb.append(signature(upperBoundOfKind(tb.hi)))
        case _ =>
      }

      sb.append("}").toString()
    } finally {
      typeVariableNameStack.remove(name)
    }
  }

  private def boundsSignature(tb: TypeBounds): String = {
    if (!isAny(tb.hi)) {
      "? extends " + signature(tb.hi)
    } else if (!isNothing(tb.lo)) {
      "? super " + signature(tb.lo)
    } else {
      "?"
    }
  }

  def methodSignature(sym: Symbols.Symbol): String = methodSignature(sym, sym.info)

  /** The signature of the method with the given parameter and result types, as instantiated at a call. */
  def methodSignature(sym: Symbols.Symbol, info: Type): String = {
    registerTypeParameterOwner(sym, info)
    val owner = classFqn(sym.owner)
    val name = if (sym.isConstructor) "<constructor>" else sym.name.toString
    val returnType = info.finalResultType match {
      case NoType => "void"
      case rt => signature(rt)
    }

    val sb = new StringBuilder(owner)
    sb.append("{name=").append(name)
    sb.append(",return=").append(returnType)

    val paramTypes = new StringJoiner(",", "[", "]")
    info.stripPoly match {
      case mt: MethodType =>
        mt.paramInfos.foreach(pt => paramTypes.add(signature(parameterType(sym, pt))))
      case _ =>
    }
    sb.append(",parameters=").append(paramTypes)
    sb.append("}")
    sb.toString()
  }

  /**
   * Records the method as the owner of the type parameters its type binds, which an extension method declares in more
   * than one clause. A type parameter described before its method is registered can't name its owner.
   */
  def registerTypeParameterOwner(sym: Symbols.Symbol, info: Type): Unit = info match {
    case pt: PolyType =>
      polyTypeOwners.put(pt, sym)
      registerTypeParameterOwner(sym, pt.resultType)
    case mt: MethodType => registerTypeParameterOwner(sym, mt.resultType)
    case _ =>
  }

  /** The type of a parameter of the method as the JVM sees it: a repeated parameter is an array of a Java method, a `Seq` otherwise. */
  def parameterType(method: Symbols.Symbol, pt: Type): Type =
    if (!pt.isRepeatedParam) pt
    else if (method.is(Flags.JavaDefined)) pt.translateParameterized(ctx.definitions.RepeatedParamClass, ctx.definitions.ArrayClass)
    else pt.translateFromRepeated(toArray = false)

  // Sorted so that `A | B` and `B | A` share one cache key.
  def unionMembers(ot: OrType): List[(String, Type)] =
    unionAlternatives(ot).map(t => signature(t) -> t).distinctBy(_._1).sortBy(_._1)

  private def unionAlternatives(tpe: Type): List[Type] = tpe.dealias match {
    case ot: OrType => unionAlternatives(ot.tp1) ++ unionAlternatives(ot.tp2)
    case nothing if nothing.isExactlyNothing => Nil
    case other => List(other)
  }

  /** Most bounds are `Any` or `Nothing` themselves, which needs no subtype check. */
  def isAny(tp: Type): Boolean = tp match {
    case tr: TypeRef if tr.symbol eq ctx.definitions.AnyClass => true
    case _ => tp =:= ctx.definitions.AnyType
  }

  def isNothing(tp: Type): Boolean = tp match {
    case tr: TypeRef if tr.symbol eq ctx.definitions.NothingClass => true
    case _ => tp =:= ctx.definitions.NothingType
  }

  /** The upper bound of a type constructor `CC[X] <: Iterable[X]` is that of its applications, `Iterable[X]`. */
  def upperBoundOfKind(hi: Type): Type = hi match {
    case lambda: HKTypeLambda => lambda.resType
    case other => other
  }

  /**
   * The FQN of a class by its JVM binary name (`Outer$Inner`, `object A` as `A$`), with `scala.Any`/`scala.AnyRef`
   * as `java.lang.Object`. Java statics live on a module class `X$` and are keyed under `X` like the Java parser does.
   */
  def classFqn(sym: Symbols.Symbol): String = methodOwnerFqn(sym) match {
    case "scala.Any" | "scala.AnyRef" => "java.lang.Object"
    case other => other
  }

  /** The owner of a method in its signature: its class by binary name, with Java statics under the Java class. */
  def methodOwnerFqn(owner: Symbols.Symbol): String = {
    val fqn = binaryName(owner)
    if (owner.is(Flags.JavaDefined) && owner.is(Flags.ModuleClass)) fqn.stripSuffix("$") else fqn
  }

  def variableSignature(sym: Symbols.Symbol): String = {
    val name = "{name=" + sym.name.toString
    if (sym.owner.isClass) return binaryName(sym.owner) + name + "}"
    val owner = if (sym.owner.is(Flags.Method)) methodSignature(sym.owner) else sym.owner.fullName.toString
    owner + name + (if (sym.span.exists) ",pos=" + sym.span.start else "") + "}"
  }

  /** `flatName` leaves out the package, and joins a nested class to a module class owner without a doubled `$`. */
  private def binaryName(sym: Symbols.Symbol): String = {
    var name = binaryNames.get(sym)
    if (name == null) {
      val pkg = sym.enclosingPackageClass
      name = if (pkg.isEffectiveRoot) sym.flatName.toString else pkg.fullName.toString + "." + sym.flatName
      binaryNames.put(sym, name)
    }
    name
  }

  def variableSignature(name: String): String = {
    "{undefined}{name=" + name + "}"
  }

  /**
   * Map Scala standard library FQNs to their Java equivalents where appropriate.
   */
  private def mapScalaFqnToJava(fqn: String): String = fqn match {
    case "scala.Int" => "int"
    case "scala.Long" => "long"
    case "scala.Short" => "short"
    case "scala.Byte" => "byte"
    case "scala.Char" => "char"
    case "scala.Float" => "float"
    case "scala.Double" => "double"
    case "scala.Boolean" => "boolean"
    case "scala.Unit" => "void"
    case "scala.Any" => "java.lang.Object"
    case "scala.AnyRef" => "java.lang.Object"
    case "scala.Matchable" => "java.lang.Object"
    case "scala.Nothing" => "scala.Nothing"
    case "scala.Null" => "null"
    case other => other
  }
}
