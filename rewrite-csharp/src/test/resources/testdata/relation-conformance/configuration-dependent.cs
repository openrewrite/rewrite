// cells: Configuration-dependent attribution
class Probe
{
#if DEBUG
    int underDebug;
#else
    string underRelease;
#endif
    int always;
    string alwaysText;
}
