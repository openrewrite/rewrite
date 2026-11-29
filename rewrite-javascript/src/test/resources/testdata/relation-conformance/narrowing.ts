// cells: Flow-sensitive typing
let anything: unknown = "";
let byAssertion: string = anything as string;
let byGuard: string = typeof anything === "string" ? anything : "";
let aString: string = "";
let aNumber: number = 1;
