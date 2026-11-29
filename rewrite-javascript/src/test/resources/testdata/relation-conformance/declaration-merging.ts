// cells: One type from many declarations
// cells: Static-only types
// cells: Functions belonging to no type
interface Merged { first: string }
interface Merged { second: number }
namespace Statics { export const held: number = 1 }
declare function free(value: number): number;

let merged: Merged = {first: "", second: 1};
let viaNamespace: number = Statics.held;
let functionReference: (value: number) => number = free;
let aNumber: number = 1;
