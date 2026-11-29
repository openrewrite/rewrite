// cells: Top type
// cells: Bottom type
// cells: Two tops under one name
// cells: Unit against `void`
object Probe:
  val any: Any = 1
  val anyRef: AnyRef = ""
  val anyVal: AnyVal = 1
  val nothing: Nothing = throw RuntimeException()
  val unit: Unit = ()
  val anInt: Int = 1
  val aString: String = ""
