// cells: Generic arity in identity
class Holder<T> { public T Held; }
class Holder<T, U> { public T First; public U Second; }

class Probe
{
    Holder<int> ofOne;
    Holder<int, int> ofTwo;
    int anInt;
}
