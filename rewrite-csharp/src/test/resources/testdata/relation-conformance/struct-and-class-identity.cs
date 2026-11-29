// cells: Nominal vs structural identity
// cells: Pointer-ness in identity
struct Left { public int X; }
struct Right { public int X; }
class Reference { public int X; }

class Probe
{
    Left left;
    Right right;
    Reference reference;
    Left alsoLeft;
}
