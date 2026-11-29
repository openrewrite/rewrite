// cells: Promoted and inherited members
package conformance

type Reader interface{ Get() string }

type ReadWriter interface {
	Reader
	Put() error
}

var rw ReadWriter
