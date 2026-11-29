// cells: Declared chain against convertibility
// cells: Declared vs computed satisfaction
// cells: Top type
interface IReadable { string Read(); }
interface IWritable { void Write(string s); }
class Both : IReadable, IWritable { public string Read() => ""; public void Write(string s) { } }
class Derived : Both { }

class Probe
{
    IReadable readable;
    IWritable writable;
    Both both;
    Derived derived;
    object anObject;
}
