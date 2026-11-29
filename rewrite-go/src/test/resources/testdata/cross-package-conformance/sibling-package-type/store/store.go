package store

type Store interface {
	Get(key string) string
}

type Memory struct{}

func (m Memory) Get(key string) string { return key }
