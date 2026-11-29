// cells: Module or assembly qualification
// cells: Out-of-module depth
package conformance

import "example.com/shop/store"

type local struct{}

func (l local) Get(key string) string { return key }

var declared store.Store

var fromPackage store.Memory

var mine local
