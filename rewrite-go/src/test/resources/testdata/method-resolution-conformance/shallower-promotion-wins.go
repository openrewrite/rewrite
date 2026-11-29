// cells: Member-resolution order
package conformance

type Deep struct{}

func (d Deep) Get() string { return "deep" }

type Middle struct{ Deep }

type Shallow struct{}

func (s Shallow) Get() string { return "shallow" }

type Outer struct {
	Middle
	Shallow
}

var outer Outer
