// cells: Member-resolution order
package conformance

type Deep struct{}

func (d Deep) Get() string { return "" }

type Middle struct{ Deep }

type Outer struct{ Middle }

var outer Outer
