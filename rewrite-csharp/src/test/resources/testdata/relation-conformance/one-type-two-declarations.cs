// cells: One type from many declarations
partial class Partial { public int First; }
partial class Partial { public string Second; }

class Probe
{
    Partial partial;
    int anInt;
    string aString;
}
