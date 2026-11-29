// cells: Constraints that are not types
package conformance

type Key interface{ comparable }

type Set[K comparable] struct{ members map[K]bool }

var byString Set[string]

var byInt Set[int]

var s string
