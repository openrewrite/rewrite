// cells: Functions belonging to no type
fun free(value: Int): Int = value

val reference: (Int) -> Int = ::free
val called = free(1)
val anInt: Int = 1
