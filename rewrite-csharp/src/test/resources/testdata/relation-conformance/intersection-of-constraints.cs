// cells: Intersection types
interface IReadable { }
interface IWritable { }

class Both<T> where T : IReadable, IWritable { public T Held; }
class Implementation : IReadable, IWritable { }

class Probe
{
    Both<Implementation> both;
    IReadable readable;
    IWritable writable;
    Implementation implementation;
}
