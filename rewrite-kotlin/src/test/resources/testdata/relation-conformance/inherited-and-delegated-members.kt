// cells: Promoted and inherited members
interface Source { val provided: Int }
class Provider : Source { override val provided: Int = 1 }

open class Base { val fromBase: String = "" }
class Derived : Base()

class Delegating(source: Source) : Source by source

val derived: Derived = Derived()
val inherited = derived.fromBase
val delegating: Delegating = Delegating(Provider())
val delegated = delegating.provided
val aString: String = ""
val anInt: Int = 1
