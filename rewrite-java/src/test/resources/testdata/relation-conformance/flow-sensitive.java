// cells: Flow-sensitive typing
class Probe {
    Object anything = "";
    String aString = "";
    Integer aBoxed = 1;

    // A field cannot be `var`, so the narrowing is observable only on a local: without the
    // pattern `byPattern` would be Object, and the inferred type is what records the narrowing.
    void narrow() {
        var byPattern = anything instanceof String s ? s : "";
        var byCast = (String) anything;
        var byIntPattern = anything instanceof Integer i ? i : Integer.valueOf(0);
    }
}
