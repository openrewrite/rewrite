// cells: User-defined conversions
// cells: Operators resolved as methods
struct Celsius
{
    public double Degrees;
    public static implicit operator double(Celsius c) => c.Degrees;
    public static explicit operator Celsius(double d) => new Celsius { Degrees = d };
    public static Celsius operator +(Celsius a, Celsius b) => a;
}

class Probe
{
    Celsius celsius;
    double degrees;
    int anInt;
}
