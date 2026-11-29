// cells: Multiple results
// cells: Tuple types
package conformance

type Reader interface{ Read() (int, error) }

type file struct{}

func (f file) Read() (int, error) { return 0, nil }

var reader Reader

var impl file
