package conformance

func Free(x int) int { return x }

type Handler func(x int) int

var handler Handler

var i int
