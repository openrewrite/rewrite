// cells: A new nominal type over a representation
@JvmInline
value class UserId(val raw: String)

val wrapped: UserId = UserId("a")
val raw: String = "a"
