// cells: Array and slice variance
// cells: Immutability and collection mutability
using System.Collections.Generic;

class Animal { }
class Dog : Animal { }

class Probe
{
    Dog[] dogArray;
    Animal[] animalArray;
    List<Dog> dogList;
    List<Animal> animalList;
    IReadOnlyList<Dog> readOnlyDogs;
    IEnumerable<Animal> animalSequence;
    Animal anAnimal;
    Dog aDog;
}
