// cells: Declaration-site variance
using System.Collections.Generic;

class Animal { }
class Dog : Animal { }

interface IProducer<out P> { P Produce(); }
interface IConsumer<in C> { void Take(C value); }
interface IInvariant<T> { T Held { get; set; } }

class Probe
{
    IProducer<Dog> dogProducer;
    IProducer<Animal> animalProducer;
    IConsumer<Dog> dogConsumer;
    IConsumer<Animal> animalConsumer;
    IInvariant<Dog> dogInvariant;
    IInvariant<Animal> animalInvariant;
    Animal anAnimal;
    Dog aDog;
}
