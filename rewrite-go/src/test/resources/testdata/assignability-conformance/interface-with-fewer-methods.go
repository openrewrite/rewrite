// cells: Declared vs computed satisfaction
package conformance

type Reader interface{ Read() string }

type ReadWriter interface {
	Read() string
	Write(s string)
}

var rw ReadWriter
var r Reader

var other int
