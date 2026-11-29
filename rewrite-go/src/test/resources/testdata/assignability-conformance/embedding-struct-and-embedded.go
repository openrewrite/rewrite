// cells: Promoted and inherited members
package conformance

type Inner struct{ X int }

type Outer struct{ Inner }

var outer Outer
var inner Inner
