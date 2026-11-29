// cells: Type sets
// cells: Upper bounds
package conformance

type Num interface{ int | string }

type JustInt interface{ int }

type Box[T Num] struct{ v T }

var ints Box[int]

var strs Box[string]

var i int

var s string
