// cells: A new nominal type over a representation
// cells: Annotations that change a type
type UserId = string & {readonly __brand: unique symbol};
type Plain = string;

let branded: UserId = "" as UserId;
let plain: Plain = "";
let aString: string = "";
let readOnlyField: {readonly held: string} = {held: ""};
let mutableField: {held: string} = {held: ""};
