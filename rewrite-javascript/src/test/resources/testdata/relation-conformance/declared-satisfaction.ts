// cells: Declared vs computed satisfaction
// cells: Cyclic satisfaction read as inheritance
// cells: Promoted and inherited members
interface Shape { area(): number }
class Square implements Shape { area() { return 1 } }
class Untyped { area() { return 1 } }
class Derived extends Square { extra = 1 }

let shape: Shape = new Square();
let square: Square = new Square();
let untyped: Untyped = new Untyped();
let derived: Derived = new Derived();
