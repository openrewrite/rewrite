// cells: Cyclic satisfaction read as inheritance
package conformance

type ServerRunner interface{ Run() error }

type ClientSimulator interface{ Run() error }

var runner ServerRunner
var simulator ClientSimulator

var other int
