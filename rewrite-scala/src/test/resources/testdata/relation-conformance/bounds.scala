// cells: Upper bounds
// cells: Lower bounds
// cells: F-bounded and recursive generics
// cells: Constraints that are not types
class Animal
class Dog extends Animal

class Upper[T <: Animal](val held: T)
class Lower[T >: Dog](val held: T)
trait Ordered2[T <: Ordered2[T]]
class Version extends Ordered2[Version]
class Bounded[T <: Ordered2[T]](val held: T)

object Probe:
  val upper: Upper[Dog] = Upper(Dog())
  val lower: Lower[Animal] = Lower(Animal())
  val bounded: Bounded[Version] = Bounded(Version())
  val aDog: Dog = Dog()
  val anAnimal: Animal = Animal()
