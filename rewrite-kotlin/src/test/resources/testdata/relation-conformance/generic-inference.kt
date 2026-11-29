// cells: Generic method inference
fun <T> identity(value: T): T = value
fun <K, V> pairs(map: Map<K, V>): Int = map.size

val inferredInt = identity(1)
val inferredString = identity("")
val explicitInt: Int = identity(1)
val anInt: Int = 1
val aString: String = ""
