// cells: Enum semantics
// cells: Sealed hierarchies and exhaustiveness
enum Direction { North, South }
const enum Inlined { One = 1 }
type Discriminated = {kind: "a"; a: string} | {kind: "b"; b: number};

let direction: Direction = Direction.North;
let inlined: Inlined = Inlined.One;
let discriminated: Discriminated = {kind: "a", a: ""};
let aNumber: number = 1;
