// cells: Nominal vs structural identity
// cells: Anonymous type identity
// cells: Structural members
interface Named { name: string }
interface AlsoNamed { name: string }
interface Extra { name: string; age: number }

let named: Named = {name: ""};
let alsoNamed: AlsoNamed = {name: ""};
let extra: Extra = {name: "", age: 1};
let anonymous: {name: string} = {name: ""};
