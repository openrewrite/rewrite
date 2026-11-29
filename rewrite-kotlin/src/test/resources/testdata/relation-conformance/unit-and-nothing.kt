// cells: Unit against `void`
val unit: Unit = Unit
val nothing: Nothing get() = throw RuntimeException()
val any: Any = 1
val returnsUnit: () -> Unit = { }
val returnsNothing: () -> Nothing = { throw RuntimeException() }
