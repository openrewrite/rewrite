// cells: Union types
// cells: Intersection types
interface Readable { read(): string }
interface Writable { write(s: string): void }

let union: string | number = "";
let narrowerUnion: string = "";
let intersection: Readable & Writable = {read: () => "", write: () => {}};
let onlyReadable: Readable = {read: () => ""};
