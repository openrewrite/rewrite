// cells: Type parameters outside class or method
class Outer {
    class Nested
    inner class Inner
}

val nested: Outer.Nested = Outer.Nested()
val inner: Outer.Inner = Outer().Inner()
val outer: Outer = Outer()
