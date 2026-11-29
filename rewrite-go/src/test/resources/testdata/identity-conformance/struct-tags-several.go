// cells: Structural members
package conformance

var tagged struct {
	X int `json:"x"`
}

var otherTag struct {
	X int `json:"y"`
}

var sameTag struct {
	X int `json:"x"`
}

var untagged struct {
	X int
}
