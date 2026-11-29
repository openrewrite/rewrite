// cells: Overload resolution and specificity
class Overloaded {
    int act(Object o) { return 1; }
    int act(String s) { return 2; }
    int act(String s, int n) { return 3; }
}

class Probe {
    Overloaded anOverloaded = new Overloaded();
    String aString = "";
    Object aTop = "";
}
