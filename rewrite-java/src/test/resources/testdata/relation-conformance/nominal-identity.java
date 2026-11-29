// cells: Nominal vs structural identity
// cells: A new nominal type over a representation
class SameShapeA { int held = 1; }
class SameShapeB { int held = 1; }

record Wrapped(String carried) {}

class Probe {
    SameShapeA shapeA = new SameShapeA();
    SameShapeB shapeB = new SameShapeB();
    Wrapped wrapped = new Wrapped("");
    String plain = "";
}
