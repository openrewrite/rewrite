// cells: F-bounded and recursive generics
interface Ordered<T> { fun less(other: T): Boolean }
class Version(val n: Int) : Ordered<Version> { override fun less(other: Version) = n < other.n }
class Sorter<T : Ordered<T>>(val items: List<T>)

val sorter: Sorter<Version> = Sorter(listOf())
val version: Version = Version(1)
val ordered: Ordered<Version> = Version(1)
