// cells: Member-resolution order
package conformance

type Left struct{}

func (l Left) Get() string { return "left" }

type Right struct{}

func (r Right) Get() string { return "right" }

type Outer struct {
	Left
	Right
}

var outer Outer

func (l Left) Only() string { return "" }
