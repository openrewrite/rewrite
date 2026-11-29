// cells: Declared vs computed satisfaction
package conformance

type Store interface{ Get(k string) string }

type memory struct{}

func (m memory) Get(k string) string { return k }

var impl memory
var store Store

var other int
