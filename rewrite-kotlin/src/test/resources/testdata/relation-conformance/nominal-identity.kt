// cells: Nominal vs structural identity
data class Left(val x: Int)
data class Right(val x: Int)

val left: Left = Left(1)
val right: Right = Right(1)
val alsoLeft: Left = Left(2)
