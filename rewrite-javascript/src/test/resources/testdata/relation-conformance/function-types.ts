// cells: Function-type assignability
// cells: Signature coloring
// cells: Default and optional parameters
let unary: (s: string) => number = () => 1;
let nullary: () => number = () => 1;
let differing: (n: number) => number = () => 1;
let optionalParameter: (s?: string) => number = () => 1;
let asynchronous: (s: string) => Promise<number> = async () => 1;
