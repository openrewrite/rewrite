// cells: Type-level computation
// cells: Generic method inference
type Elem[T] = T match
  case List[t] => t
  case _ => T

object Probe:
  def identity[T](value: T): T = value

  val computed: Elem[List[Int]] = 1
  val inferred = identity(1)
  val anInt: Int = 1
  val aString: String = ""
