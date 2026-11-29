// cells: The null type as a rule
package conformance

type Store interface{ Get() string }

type memory struct{}

var p *memory

var s []int

var m map[string]int

var c chan int

var f func()

var i Store

var v memory

var n int
