# cells: Declaration-site variance
# cells: Variadic generics
from typing import Generic, TypeVar

class Animal: pass
class Dog(Animal): pass

TCovariant = TypeVar("TCovariant", covariant=True)
TContravariant = TypeVar("TContravariant", contravariant=True)

class Producer(Generic[TCovariant]):
    def produce(self) -> TCovariant: ...

class Consumer(Generic[TContravariant]):
    def take(self, value: TContravariant) -> None: ...

dog_producer: Producer[Dog] = Producer()
animal_producer: Producer[Animal] = Producer()
dog_consumer: Consumer[Dog] = Consumer()
animal_consumer: Consumer[Animal] = Consumer()
a_dog: Dog = Dog()
an_animal: Animal = Animal()
