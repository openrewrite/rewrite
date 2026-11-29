// cells: F-bounded and recursive generics
using System;

class Version : IComparable<Version> { public int CompareTo(Version other) => 0; }
class Sorter<T> where T : IComparable<T> { public T Held; }

class Probe
{
    Sorter<Version> sorter;
    Version version;
    IComparable<Version> comparable;
}
