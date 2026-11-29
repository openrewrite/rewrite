// cells: Flow-sensitive typing
let anything: unknown = "";

// Inferred, not annotated: without the guard the conditional's type is unknown, so the inferred
// type is what records whether the narrowing happened.
let byGuard = typeof anything === "string" ? anything : "";
let byAssertion = anything as string;
let byNumberGuard = typeof anything === "number" ? anything : 0;

let aString: string = "";
let aNumber: number = 1;
let unknownValue: unknown = 1;
