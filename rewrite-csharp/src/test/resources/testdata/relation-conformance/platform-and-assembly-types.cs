// cells: Platform types
// cells: Module or assembly qualification
// cells: Out-of-module depth
// cells: Annotations that change a type
// cells: Visibility
using System.Collections.Generic;
using System.Collections.Immutable;

class Probe
{
    System.String frameworkString;
    string keywordString;
    List<int> fromCollections;
    IImmutableList<int> fromImmutable;
    internal int internalField;
    private int privateField;
}
