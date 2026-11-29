// cells: Visibility
package conformance

type memory struct{}

func (m memory) secret() string { return "" }

var impl memory
