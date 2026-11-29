// cells: Function-type assignability
// cells: Signature coloring
typealias Handler = (String) -> Int

val named: Handler = { 1 }
val anonymous: (String) -> Int = { 1 }
val differing: (Int) -> Int = { 1 }
val suspending: suspend (String) -> Int = { 1 }
val aString: String = ""
val anInt: Int = 1
