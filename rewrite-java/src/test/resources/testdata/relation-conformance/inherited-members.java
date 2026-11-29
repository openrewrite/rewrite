// cells: Promoted and inherited members
// cells: How a member finds its owner
// cells: Member-resolution order
class Base {
    Object held = 1;
    int act() { return 1; }
}

interface Marked {
    int marker();
}

class Derived extends Base implements Marked {
    @Override
    public int marker() { return 2; }
}

class Probe {
    Base aBase = new Base();
    Derived aDerived = new Derived();
    Marked aMarked = new Derived();
}
