// cells: Flow-sensitive typing
class Probe
{
    object anything = "";
    string byCast = (string)(object)"";
    string byPattern = (object)"" is string s ? s : "";
    object anObject = 1;
}
