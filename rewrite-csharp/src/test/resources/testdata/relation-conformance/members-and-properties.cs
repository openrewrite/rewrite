// cells: How a member finds its owner
// cells: Where a declaration's type lives
// cells: Properties, indexers, events
// cells: Receiver kinds
using System;

class Holder
{
    public int Field;
    public string Property { get; set; }
    public string this[int index] => "";
    public event EventHandler Raised;
    public int Method() => 1;
}

class Probe
{
    Holder holder;
    int throughField;
    string throughProperty;
    string throughIndexer;
    int throughMethod;
}
