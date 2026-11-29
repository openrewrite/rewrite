// cells: How a member finds its owner
package conformance

type memory struct{}

func (m memory) Get() string { return "" }

var impl memory
