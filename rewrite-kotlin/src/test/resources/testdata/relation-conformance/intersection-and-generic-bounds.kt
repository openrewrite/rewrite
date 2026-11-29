// cells: Intersection types
// cells: Declared vs computed satisfaction
interface Readable
interface Writable
class Both : Readable, Writable

val onlyReadable: Readable = Both()
val onlyWritable: Writable = Both()
val both: Both = Both()
