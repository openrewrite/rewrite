// cells: Array and slice variance
package conformance

type Animal interface{ Noise() string }

type Dog struct{}

func (d Dog) Noise() string { return "woof" }

var dogs []Dog
var animals []Animal
