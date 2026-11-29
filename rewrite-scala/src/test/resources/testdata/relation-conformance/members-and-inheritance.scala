// cells: How a member finds its owner
// cells: Where a declaration's type lives
// cells: Promoted and inherited members
// cells: Member-resolution order
// cells: Receiver kinds
// cells: Properties, indexers, events
class Base:
  val held: Any = 1
  def method(): Int = 1

class Shadowing extends Base:
  override val held: Any = ""

trait Mixin:
  def mixed(): String = ""

class WithMixin extends Base with Mixin

object Probe:
  val base: Base = Base()
  val shadowing: Shadowing = Shadowing()
  val withMixin: WithMixin = WithMixin()
  val fromMethod: Int = Base().method()
