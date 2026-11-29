// cells: Member-resolution order
package conformance

type Left struct{}

func (l Left) Get() string { return "left" }

type Right struct{}

func (r Right) Get() string { return "right" }

type MiddleA struct{ Left }

type MiddleB struct{ Right }

type Outer struct {
	MiddleA
	MiddleB
}

var outer Outer

func (l Left) Only() string { return "" }
