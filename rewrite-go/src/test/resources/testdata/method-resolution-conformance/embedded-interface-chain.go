// cells: Promoted and inherited members
package conformance

type Innermost interface{ Deep() string }

type Middle interface {
	Innermost
	Mid() string
}

type Outermost interface {
	Middle
	Out() string
}

var out Outermost
