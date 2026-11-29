// cells: Generic method inference
package conformance

func Identity[T any](value T) T { return value }

func Pairs[K comparable, V any](m map[K]V) int { return len(m) }

type Box[T any] struct{ value T }

func (b Box[T]) Value() T { return b.value }

var ints Box[int]

var strings Box[string]

var counts map[string]int
