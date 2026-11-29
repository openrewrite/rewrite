// cells: Upper bounds
open class Animal
class Dog : Animal()

class Bounded<T : Animal>(val held: T)
class Unbounded<T>(val held: T)
class MultiBounded<T>(val held: T) where T : Animal, T : Comparable<T>

val bounded: Bounded<Dog> = Bounded(Dog())
val unbounded: Unbounded<Dog> = Unbounded(Dog())
val dog: Dog = Dog()
val animal: Animal = Animal()
