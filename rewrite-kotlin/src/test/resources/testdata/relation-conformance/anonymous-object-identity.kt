// cells: Anonymous type identity
interface Named { fun name(): String }

val first = object : Named { override fun name() = "a" }
val second = object : Named { override fun name() = "b" }
val asInterface: Named = first
