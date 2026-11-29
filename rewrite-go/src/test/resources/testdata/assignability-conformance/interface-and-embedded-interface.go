// cells: Promoted and inherited members
package conformance

type Reader interface{ Read() string }

type ReadWriter interface {
	Reader
	Write(s string)
}

var rw ReadWriter
var r Reader

var other int
