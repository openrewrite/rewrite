// cells: Structural members
// cells: Self and this-types
// cells: Declared vs computed satisfaction
trait Fluent:
  self =>
  def me: this.type = this

class Implementation extends Fluent

object Probe:
  val structural: { def read(): String } = new { def read(): String = "" }
  val fluent: Fluent = Implementation()
  val implementation: Implementation = Implementation()
