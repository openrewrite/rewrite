// cells: Enum semantics
enum Colour { RED, GREEN }
enum Size { SMALL, LARGE }

class Probe {
    Colour aColour = Colour.RED;
    Size aSize = Size.SMALL;
    Enum<Colour> asEnum = Colour.RED;
    Object aTop = Colour.RED;
}
