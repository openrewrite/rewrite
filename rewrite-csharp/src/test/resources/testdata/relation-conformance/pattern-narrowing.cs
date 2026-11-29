// cells: Flow-sensitive typing
class Probe
{
    object anything = "";
    string aString = "";
    int anInt = 1;
    object anObject = 1;

    // A field cannot be `var`, so a narrowing's inferred type is observable only on a local:
    // without the pattern `byPattern` would be object, and the inferred type is what records that
    // the narrowing happened. An annotated field would fix the type and compare nothing.
    void Narrow()
    {
        var byPattern = anything is string s ? s : "";
        var byCast = (string)anything;
        var byIntPattern = anything is int i ? i : 0;
    }
}
