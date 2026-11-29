// cells: A new nominal type over a representation
package conformance

type Underlying struct{ X int }

type AliasOfNamed = Underlying

type AliasOfSlice = []int

type AliasOfPrimitive = int

var named Underlying

var aliasNamed AliasOfNamed

var slice []int

var aliasSlice AliasOfSlice

var primitive int

var aliasPrimitive AliasOfPrimitive
