// cells: Flow-sensitive typing
object Probe:
  val anything: Any = ""

  // Inferred, not annotated: without the type test the match's type is Any, so the inferred type
  // is what records whether the narrowing happened.
  val byMatch = anything match
    case s: String => s
    case _ => ""
  val byCast = anything.asInstanceOf[String]
  val byIntMatch = anything match
    case i: Int => i
    case _ => 0

  val aString: String = ""
  val anInt: Int = 1
  val anAny: Any = 1
