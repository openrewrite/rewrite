// cells: Flow-sensitive typing
package conformance

type Store interface{ Get() string }

type memory struct{}

func (m memory) Get() string { return "" }

var value any

var anInt int

var aString string

var aStore Store

func narrowToInt() {
	switch narrowedToInt := value.(type) {
	case int:
		_ = narrowedToInt
	}
}

func narrowToStore() {
	switch narrowedToStore := value.(type) {
	case Store:
		_ = narrowedToStore
	}
}

func assertToString() {
	assertedToString := value.(string)
	_ = assertedToString
}
