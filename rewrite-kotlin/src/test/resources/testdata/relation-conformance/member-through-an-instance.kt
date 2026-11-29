// cells: How a member finds its owner
// cells: Where a declaration's type lives
class Holder {
    val held: Int = 1
    fun produce(): String = ""
}

val holder: Holder = Holder()
val throughProperty = holder.held
val throughFunction = holder.produce()
val anInt: Int = 1
val aString: String = ""
