// cells: Static-only types
// cells: Visibility
// cells: Functions belonging to no type
// cells: Anonymous type identity
// cells: Nominal vs structural identity
object Singleton:
  val held: Int = 1

class Holder:
  private val hidden: Int = 1
  protected val guarded: Int = 1

case class Left(x: Int)
case class Right(x: Int)

def free(value: Int): Int = value

object Probe:
  val singleton: Singleton.type = Singleton
  val holder: Holder = Holder()
  val left: Left = Left(1)
  val right: Right = Right(1)
  val reference: Int => Int = free
  val anInt: Int = 1
