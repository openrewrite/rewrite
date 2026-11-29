// cells: Overload resolution and specificity
// cells: Default and optional parameters
class Probe
{
    static object Pick(object value) => value;
    static string Pick(string value) => value;
    static int Pick(int value) => value;
    static string WithDefaults(int first = 1, string second = "") => second;

    string byString = Pick("");
    int byInt = Pick(1);
    object byOther = Pick(1.0);
    string omitted = WithDefaults();
}
