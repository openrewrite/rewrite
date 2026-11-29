// cells: Primitives as type arguments
package conformance

type Box[T any] struct{ v T }

var ints Box[int]
var strings Box[string]
