// cells: Variadic generics
// cells: Generic method inference
type Args<T extends unknown[]> = (...args: T) => void;

let twoArgs: Args<[string, number]> = () => {};
let oneArg: Args<[string]> = () => {};
let spread: (...rest: string[]) => void = () => {};
let fixed: (s: string) => void = () => {};
