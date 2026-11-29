// cells: Declared vs computed satisfaction
// cells: Declared chain against convertibility
interface Contract { int act(); }

class Declares implements Contract {
    @Override
    public int act() { return 1; }
}

class SameShapeButUndeclared {
    public int act() { return 1; }
}

class Probe {
    Contract aContract = new Declares();
    Declares declares = new Declares();
    SameShapeButUndeclared undeclared = new SameShapeButUndeclared();
}
