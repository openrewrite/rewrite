// cells: Static-only types
object Singleton {
    val held: Int = 1
}

class WithCompanion {
    companion object {
        val held: Int = 1
    }
}

val singleton: Singleton = Singleton
val instance: WithCompanion = WithCompanion()
val companionRef: WithCompanion.Companion = WithCompanion
