// cells: Enum semantics
// cells: Sealed hierarchies and exhaustiveness
enum Direction:
  case North, South

sealed trait Result
case class Ok(value: Int) extends Result
case class Err(message: String) extends Result

object Probe:
  val direction: Direction = Direction.North
  val result: Result = Ok(1)
  val ok: Ok = Ok(1)
  val anInt: Int = 1
