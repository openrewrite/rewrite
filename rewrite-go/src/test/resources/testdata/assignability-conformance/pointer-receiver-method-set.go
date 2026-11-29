// cells: Receiver kinds
package conformance

type Store interface{ Get(k string) string }

type memory struct{}

func (m *memory) Get(k string) string { return k }

var impl memory
var store Store
