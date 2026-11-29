// cells: Flow-sensitive typing
object Probe:
  val anything: Any = ""
  val byMatch: String = anything match
    case s: String => s
    case _ => ""
  val byCast: String = anything.asInstanceOf[String]
  val aString: String = ""
