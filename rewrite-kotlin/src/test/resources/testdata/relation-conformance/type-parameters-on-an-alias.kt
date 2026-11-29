// cells: Type parameters outside class or method
typealias Pairs<K, V> = Map<K, V>
typealias Names = List<String>

val aliased: Pairs<String, Int> = mapOf()
val plain: Map<String, Int> = mapOf()
val aliasedNames: Names = listOf()
val plainNames: List<String> = listOf()
val aString: String = ""
val anInt: Int = 1
