// cells: Function-type assignability
package conformance

type Handler func(s string) error

var named Handler
var anonymous func(s string) error

var other int
