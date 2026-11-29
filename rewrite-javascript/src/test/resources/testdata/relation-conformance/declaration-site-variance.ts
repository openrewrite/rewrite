// cells: Declaration-site variance
class Animal { kind: string = "" }
class Dog extends Animal { breed: string = "" }

interface Producer<out P> { produce(): P }
interface Consumer<in C> { take(value: C): void }

let dogProducer: Producer<Dog> = {produce: () => new Dog()};
let animalProducer: Producer<Animal> = {produce: () => new Animal()};
let dogConsumer: Consumer<Dog> = {take: () => {}};
let animalConsumer: Consumer<Animal> = {take: () => {}};
let anAnimal: Animal = new Animal();
let aDog: Dog = new Dog();
