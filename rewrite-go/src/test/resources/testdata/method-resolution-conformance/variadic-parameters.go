// cells: Variadic generics
package conformance

type Sink interface{ Put(xs ...int) }

type collector struct{}

func (c collector) Put(xs ...int) {}

func (c collector) PutOne(x int) {}

var sink Sink

var impl collector
