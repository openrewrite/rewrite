// cells: Type parameters outside class or method
// cells: Static-only types
static class Statics { public static int Held; }

class Outer
{
    public class Nested { }
    public class NestedGeneric<T> { public T Held; }
}

class Probe
{
    Outer outer;
    Outer.Nested nested;
    Outer.NestedGeneric<int> nestedGeneric;
    int anInt;
}
