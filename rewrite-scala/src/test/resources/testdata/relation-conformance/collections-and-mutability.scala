// cells: Immutability and collection mutability
// cells: Primitives as type arguments
import scala.collection.mutable

object Probe:
  val immutable: List[Int] = Nil
  val mutableBuffer: mutable.Buffer[Int] = mutable.Buffer()
  val seq: Seq[Int] = Nil
  val ofString: List[String] = Nil
  val anInt: Int = 1
  val aString: String = ""
  val nested: List[List[Int]] = Nil
  val deeper: List[List[List[Int]]] = Nil
