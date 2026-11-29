// cells: Member-resolution order
package conformance

type Inner struct{}

func (i Inner) Get() string { return "inner" }

type Outer struct{ Inner }

func (o Outer) Get() string { return "outer" }

var outer Outer
