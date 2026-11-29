// cells: Upper bounds
// cells: Constraints that are not types
// cells: Primitives as type arguments
class Animal { }
class Dog : Animal { }

class Bounded<T> where T : Animal { public T Held; }
class Constructible<T> where T : new() { public T Held; }
class ValueConstrained<T> where T : struct { public T Held; }
class Unbounded<T> { public T Held; }

class Probe
{
    Bounded<Dog> bounded;
    Unbounded<Dog> unbounded;
    ValueConstrained<int> valueConstrained;
    Dog dog;
    Animal animal;
}
