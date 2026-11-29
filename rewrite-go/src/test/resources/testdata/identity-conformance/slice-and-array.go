// cells: Array and slice variance
package conformance

var s []int
var a [3]int

// A component that is itself a declaration is compared in its own right, so declaring each level
// covers the whole nest with the one-level check.
var nested [][]int
var deeper [][][]int
