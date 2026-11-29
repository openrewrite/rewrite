// cells: Default and optional parameters
fun withDefaults(first: Int = 1, second: String = ""): String = second

val omittingAll = withDefaults()
val omittingSecond = withDefaults(2)
val namingSecond = withDefaults(second = "x")
val aString: String = ""
