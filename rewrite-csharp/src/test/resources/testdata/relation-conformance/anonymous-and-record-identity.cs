// cells: Anonymous type identity
// cells: A new nominal type over a representation
// cells: Sealed hierarchies and exhaustiveness
record Point(int X, int Y);
record Other(int X, int Y);
readonly record struct ValuePoint(int X, int Y);
abstract record Shape;
sealed record Circle : Shape;

class Probe
{
    Point point;
    Other other;
    ValuePoint valuePoint;
    Shape shape;
    Circle circle;
}
