// cells: Array and slice variance
// cells: Immutability and collection mutability
class Animal { kind: string = "" }
class Dog extends Animal { breed: string = "" }

let dogs: Dog[] = [];
let animals: Animal[] = [];
let readOnlyDogs: readonly Dog[] = [];
let readOnlyAnimals: readonly Animal[] = [];
