// cells: F-bounded and recursive generics
package conformance

type Ordered[T any] interface {
	Less(other T) bool
}

type Version struct{ n int }

func (v Version) Less(other Version) bool { return v.n < other.n }

type Sorter[T Ordered[T]] struct{ items []T }

var versions Sorter[Version]

var one Version

var two Version
