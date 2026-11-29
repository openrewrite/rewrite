// cells: Overload resolution and specificity
declare function pick(value: string): string;
declare function pick(value: number): number;
declare function pick(value: unknown): unknown;

let byString: string = pick("");
let byNumber: number = pick(1);
let byOther: unknown = pick(true);
let aString: string = "";
