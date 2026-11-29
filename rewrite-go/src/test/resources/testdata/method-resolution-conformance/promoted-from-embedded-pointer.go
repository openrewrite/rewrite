// cells: Promoted and inherited members
package conformance

type Inner struct{}

func (i *Inner) Get() string { return "" }

type Outer struct{ *Inner }

var outer Outer
