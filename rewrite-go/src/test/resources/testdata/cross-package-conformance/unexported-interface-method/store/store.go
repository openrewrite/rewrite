package store

type Sealed interface {
	Get(key string) string
	secret()
}

type Allowed struct{}

func (a Allowed) Get(key string) string { return key }

func (a Allowed) secret() {}
