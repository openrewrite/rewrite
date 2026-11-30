// cells: Generic method inference
// cells: Variadic generics
using System;
using System.Collections.Generic;

class Probe
{
    static T Identity<T>(T value) => value;
    static int Count(params int[] values) => values.Length;

    int inferredInt = Identity(1);
    string inferredString = Identity("");
    int[] variadic;
    int anInt;
    List<List<int>> nested;
    List<List<List<int>>> deeper;
}
