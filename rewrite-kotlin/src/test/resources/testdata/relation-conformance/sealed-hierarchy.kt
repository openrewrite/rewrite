// cells: Sealed hierarchies and exhaustiveness
sealed class Result
class Ok : Result()
class Err : Result()

val sealedBase: Result = Ok()
val ok: Ok = Ok()
val err: Err = Err()
