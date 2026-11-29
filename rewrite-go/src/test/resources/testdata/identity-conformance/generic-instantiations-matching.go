// cells: Primitives as type arguments
package conformance

type Box[T any] struct{ v T }

var one Box[int]
var two Box[int]

var other Box[string]
