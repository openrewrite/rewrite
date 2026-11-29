// cells: Receiver kinds
class Holder {
    static Object onTheClass = 1;
    Object onTheInstance = 1;

    static int staticAct() { return 1; }
    int instanceAct() { return 1; }
}

class Probe {
    Holder aHolder = new Holder();
    Object aTop = 1;
}
