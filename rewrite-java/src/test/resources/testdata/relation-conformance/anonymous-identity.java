// cells: Anonymous type identity
// cells: Where a declaration's type lives
interface Shape { int sides(); }

class Probe {
    Shape firstAnonymous = new Shape() {
        @Override
        public int sides() { return 3; }
    };
    Shape secondAnonymous = new Shape() {
        @Override
        public int sides() { return 4; }
    };
    Shape aLambda = () -> 5;
}
