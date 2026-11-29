// cells: User-defined conversions
// cells: Operators resolved as methods
// cells: Overload resolution and specificity
case class Celsius(degrees: Double):
  def +(other: Celsius): Celsius = this
  def apply(index: Int): String = ""

given Conversion[Celsius, Double] = _.degrees

object Probe:
  def pick(value: Any): Any = value
  def pick(value: String): String = value

  val celsius: Celsius = Celsius(1.0)
  val aDouble: Double = 1.0
  val byString: String = pick("")
  val byAny: Any = pick(1)
