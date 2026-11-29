// cells: F-bounded and recursive generics
// cells: Intersection types
class Recursive<T extends Recursive<T>> {
    T self = null;
}

class Bounded<T extends Comparable<T> & CharSequence> {
    T carried = null;
}

class Probe {
    Recursive<?> aRecursive = null;
    Bounded<String> aBounded = null;
    Object aTop = null;
    String anArgument = "";
}
