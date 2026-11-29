// cells: Function-type assignability
// cells: Signature coloring
using System;
using System.Threading.Tasks;

delegate int Handler(string s);

class Probe
{
    Handler named;
    Func<string, int> generic;
    Func<int, int> differing;
    Action<string> returningVoid;
    Func<Task<int>> asynchronous;
    string aString;
    int anInt;
}
