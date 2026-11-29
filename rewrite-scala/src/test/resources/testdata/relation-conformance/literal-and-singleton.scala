// cells: Literal and singleton types
// cells: A new nominal type over a representation
opaque type UserId = String

object Probe:
  val literal: "a" = "a"
  val widened: String = "a"
  val numericLiteral: 1 = 1
  val anInt: Int = 1
  val opaqueValue: UserId = "x".asInstanceOf[UserId]
