// cells: Functions belonging to no type
// cells: Where a declaration's type lives
// cells: Static-only types
package conformance

func Free(x int) int { return x }

type Handler func(x int) int

var handler Handler

var i int
