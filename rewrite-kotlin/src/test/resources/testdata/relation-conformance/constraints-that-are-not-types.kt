// cells: Constraints that are not types
inline fun <reified T> isOfType(value: Any): Boolean = value is T

class Bounded<T>(val held: T) where T : Comparable<T>, T : CharSequence

val bounded: Bounded<String> = Bounded("")
val aString: String = ""
val comparable: Comparable<String> = ""
val charSequence: CharSequence = ""
