// cells: Intersection types
package conformance

type Reader interface{ Read() string }

type Writer interface{ Write(s string) }

type Both interface {
	Reader
	Writer
}

type file struct{}

func (f file) Read() string { return "" }

func (f file) Write(s string) {}

var both Both

var reader Reader

var impl file
