// cells: Visibility
class Holder {
    public Object visibleEverywhere = 1;
    protected Object visibleToSubclasses = 1;
    Object visibleInPackage = 1;
    private Object visibleHere = 1;
}

class Probe {
    Holder aHolder = new Holder();
    Object aTop = 1;
}
