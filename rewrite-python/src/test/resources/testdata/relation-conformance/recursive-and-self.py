# cells: F-bounded and recursive generics
# cells: Self and this-types
from typing import Self, TypeVar, Generic

class Comparable:
    def less(self, other: "Comparable") -> bool: return True

class Fluent:
    def me(self) -> Self: return self

T = TypeVar("T", bound=Comparable)

class Sorter(Generic[T]):
    items: list[T]

sorter: Sorter[Comparable] = Sorter()
comparable: Comparable = Comparable()
fluent: Fluent = Fluent()
