// cells: Use-site variance and wildcards
open class Animal
class Dog : Animal()
class Box<T>(val held: T)

val exactBox: Box<Dog> = Box(Dog())
val outBox: Box<out Animal> = Box(Dog())
val inBox: Box<in Dog> = Box(Animal())
val starBox: Box<*> = Box(Dog())
val anAnimal: Animal = Animal()
val aDog: Dog = Dog()
