// cells: Declaration-site variance
// cells: Use-site variance and wildcards
// cells: Array and slice variance
class Animal
class Dog extends Animal

class Producer[+P](val produced: P)
class Consumer[-C]:
  def take(c: C): Unit = ()
class Invariant[T](val held: T)

object Probe:
  val dogProducer: Producer[Dog] = Producer(Dog())
  val animalProducer: Producer[Animal] = Producer(Animal())
  val dogConsumer: Consumer[Dog] = Consumer()
  val animalConsumer: Consumer[Animal] = Consumer()
  val dogArray: Array[Dog] = Array()
  val animalArray: Array[Animal] = Array()
  val dogList: List[Dog] = Nil
  val animalList: List[Animal] = Nil
  val anAnimal: Animal = Animal()
  val aDog: Dog = Dog()
