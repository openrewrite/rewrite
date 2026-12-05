// cells: Union types
class FirstFailure extends Exception {}
class SecondFailure extends Exception {}

class Probe {
    Exception anException = null;
    FirstFailure aFirstFailure = null;
    Object aTop = null;

    // A multicatch parameter has the union of the caught types, which Java reads as their least
    // upper bound; the binding is where that type is observable.
    void caught() {
        try {
            if (aTop == null) {
                throw new FirstFailure();
            } else {
                throw new SecondFailure();
            }
        } catch (FirstFailure | SecondFailure either) {
            var fromUnion = either;
        }
    }
}
