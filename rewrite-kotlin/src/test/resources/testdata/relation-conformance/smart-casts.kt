// cells: Flow-sensitive typing
val anything: Any = ""

// Inferred, not annotated: without the smart cast the conditional's type is Any, so the inferred
// type is what records whether the narrowing happened. An annotation would fix the type and the
// narrowing would contribute nothing to compare.
val bySmartCast = if (anything is String) anything else ""
val byCast = anything as String
val byIsCheck = if (anything is Int) anything else 0

val aString: String = ""
val anInt: Int = 1
val anAny: Any = 1
