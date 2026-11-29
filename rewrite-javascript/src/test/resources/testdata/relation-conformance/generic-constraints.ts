// cells: Upper bounds
// cells: Default type arguments
// cells: Type parameters outside class or method
class Animal { kind: string = "" }
class Dog extends Animal { breed: string = "" }

interface Bounded<T extends Animal> { held: T }
interface Defaulted<T = string> { held: T }
type Alias<T> = {held: T};

let bounded: Bounded<Dog> = {held: new Dog()};
let defaulted: Defaulted = {held: ""};
let explicitly: Defaulted<string> = {held: ""};
let aliased: Alias<string> = {held: ""};
let aDog: Dog = new Dog();
let aString: string = "";
let nested: Array<Array<string>> = [];
let deeper: Array<Array<Array<string>>> = [];
