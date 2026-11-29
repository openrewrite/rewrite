// cells: Declaration-site variance
class Producer<out P>(val produced: P)
class Consumer<in C> { fun take(c: C) {} }
class Invariant<T>(val held: T)

open class Animal
class Dog : Animal()

val dogProducer: Producer<Dog> = Producer(Dog())
val animalProducer: Producer<Animal> = Producer(Animal())
val dogConsumer: Consumer<Dog> = Consumer()
val animalConsumer: Consumer<Animal> = Consumer()
val dogInvariant: Invariant<Dog> = Invariant(Dog())
val animalInvariant: Invariant<Animal> = Invariant(Animal())
val anAnimal: Animal = Animal()
val aDog: Dog = Dog()
