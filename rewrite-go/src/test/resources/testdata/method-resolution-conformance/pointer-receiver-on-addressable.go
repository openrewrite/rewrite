// cells: Receiver kinds
package conformance

type memory struct{}

func (m *memory) Get() string { return "" }

var impl memory
