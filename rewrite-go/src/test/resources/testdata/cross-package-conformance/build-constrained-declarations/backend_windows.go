//go:build windows

package conformance

type Backend struct{ Registry string }

func (b Backend) Get(key string) string { return b.Registry }

var active Backend
