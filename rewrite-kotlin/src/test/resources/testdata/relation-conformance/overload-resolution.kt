// cells: Overload resolution and specificity
fun pick(value: Any): Any = value
fun pick(value: String): String = value
fun pick(value: Int): Int = value

val byString = pick("")
val byInt = pick(1)
val byAny = pick(1.0)
val aString: String = ""
val anInt: Int = 1
val anAny: Any = 1
