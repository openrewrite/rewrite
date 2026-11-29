# cells: Upper bounds
# cells: Default type arguments
# cells: Generic method inference
# cells: Type parameters outside class or method
# cells: Constraints that are not types
from typing import TypeVar, Generic

class Animal: pass
class Dog(Animal): pass

TBound = TypeVar("TBound", bound=Animal)
TConstrained = TypeVar("TConstrained", str, int)

class Bounded(Generic[TBound]):
    held: TBound

class Constrained(Generic[TConstrained]):
    held: TConstrained

bounded: Bounded[Dog] = Bounded()
constrained: Constrained[str] = Constrained()
a_dog: Dog = Dog()
an_animal: Animal = Animal()
nested: list[list[Dog]] = []
deeper: list[list[list[Dog]]] = []
