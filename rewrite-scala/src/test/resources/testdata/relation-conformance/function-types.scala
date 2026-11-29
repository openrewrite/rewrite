// cells: Function-type assignability
// cells: Variadic generics
// cells: Default and optional parameters
object Probe:
  val unary: String => Int = _ => 1
  val nullary: () => Int = () => 1
  val differing: Int => Int = _ => 1
  val binary: (String, String) => Int = (_, _) => 1
  val partial: PartialFunction[String, Int] = { case _ => 1 }
  val aString: String = ""
  val anInt: Int = 1
