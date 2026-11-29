//go:build !windows

package conformance

type Backend struct{ Socket int }

func (b Backend) Get(key string) string { return key }

var active Backend
