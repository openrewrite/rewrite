// cells: Where a declaration's type lives
interface Readable2 { int read(); }

class Concrete implements Readable2 {
    @Override
    public int read() { return 1; }
}

class Probe {
    Readable2 viaInterface = new Concrete();
    Concrete viaClass = new Concrete();
    Object aTop = new Concrete();
}
