package conformance

type Store interface {
	Get(key string) string
}

var declared Store
