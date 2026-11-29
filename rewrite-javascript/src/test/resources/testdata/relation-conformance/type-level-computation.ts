// cells: Type-level computation
type Keys = keyof {a: string; b: number};
type Mapped = {[K in "a" | "b"]: string};
type Conditional<T> = T extends string ? number : boolean;

let keys: Keys = "a";
let mapped: Mapped = {a: "", b: ""};
let conditionalTrue: Conditional<string> = 1;
let conditionalFalse: Conditional<number> = true;
let aString: string = "";
