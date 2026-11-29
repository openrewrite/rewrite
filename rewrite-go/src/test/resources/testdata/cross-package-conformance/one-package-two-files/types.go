// cells: One type from many declarations
package conformance

type Store struct{ name string }

func (s Store) Name() string { return s.name }
