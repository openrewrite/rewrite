// cells: Checked exceptions
import java.io.IOException

class Throwing {
    @Throws(IOException::class)
    fun annotated() {}

    fun unannotated() {}
}

val aThrowing: Throwing = Throwing()
val anAny: Any = 1
