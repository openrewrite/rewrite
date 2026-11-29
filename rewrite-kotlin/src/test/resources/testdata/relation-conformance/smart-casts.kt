// cells: Flow-sensitive typing
val anything: Any = ""
val byCast = anything as String
val bySmartCast: String = if (anything is String) anything else ""
val aString: String = ""
val anAny: Any = 1
