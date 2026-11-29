// cells: Member-resolution order
open class Base { open val held: Any = 1 }
class Shadowing : Base() { override val held: String = "" }

val base: Base = Base()
val shadowing: Shadowing = Shadowing()
val fromBase = base.held
val fromShadowing = shadowing.held
val anAny: Any = 1
val aString: String = ""
