// cells: Visibility
package conformance

import "example.com/shop/store"

type imitator struct{}

func (i imitator) Get(key string) string { return key }

func (i imitator) secret() {}

var sealed store.Sealed

var allowed store.Allowed

var mine imitator
