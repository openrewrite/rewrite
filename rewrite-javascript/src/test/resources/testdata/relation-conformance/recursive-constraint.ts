// cells: F-bounded and recursive generics
// cells: Self and this-types
interface Comparable<T> { less(other: T): boolean }
class Version implements Comparable<Version> { less(other: Version) { return true } }
interface Sorter<T extends Comparable<T>> { items: T[] }
class Fluent { self(): this { return this } }

let sorter: Sorter<Version> = {items: []};
let version: Version = new Version();
let fluent: Fluent = new Fluent();
