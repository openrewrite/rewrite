// cells: Promoted and inherited members
// cells: Member-resolution order
class Base { public object Held = 1; }
class Shadowing : Base { public new string Held = ""; }

class Probe
{
    Base asBase;
    Shadowing shadowing;
    object fromBase;
    string fromShadowing;
}
