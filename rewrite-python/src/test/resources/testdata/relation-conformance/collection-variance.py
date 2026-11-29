# cells: Array and slice variance
# cells: Immutability and collection mutability
from typing import Sequence

class Animal: pass
class Dog(Animal): pass

dogs: list[Dog] = []
animals: list[Animal] = []
dog_sequence: Sequence[Dog] = []
animal_sequence: Sequence[Animal] = []
a_tuple: tuple[Dog, ...] = ()
a_dog: Dog = Dog()
an_animal: Animal = Animal()
