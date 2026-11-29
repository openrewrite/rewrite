// cells: Properties, indexers, events
// cells: Operators resolved as methods
class Indexed {
    operator fun get(index: Int): String = ""
    operator fun plus(other: Indexed): Indexed = this
    operator fun invoke(): Int = 1
    var mutable: Int = 1
        get() = field
        set(value) { field = value }
}

val indexed: Indexed = Indexed()
val byIndex = indexed[0]
val bySum = indexed + indexed
val byInvoke = indexed()
val byAccessor = indexed.mutable
val aString: String = ""
val anInt: Int = 1
