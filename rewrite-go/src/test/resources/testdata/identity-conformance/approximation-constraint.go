// cells: Constraints that are not types
package conformance

type Approx interface{ ~string }

type Exact interface{ string }

type Name string

var name Name

var plain string
