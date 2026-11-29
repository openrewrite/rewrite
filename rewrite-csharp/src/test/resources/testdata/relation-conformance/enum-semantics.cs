// cells: Enum semantics
enum Direction { North, South }
enum Flags : long { None = 0, One = 1 }

class Probe
{
    Direction direction;
    Flags flags;
    int anInt;
    long aLong;
    System.Enum asEnum;
}
