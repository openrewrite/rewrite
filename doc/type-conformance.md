# Type conformance against a language's own compiler

Every language OpenRewrite parses is attributed with the type model written for Java. This records
where that model's answers differ from the answers the language's own compiler gives, what each
difference would take to close, and how to measure the next language.

Go is measured. The others are not yet.

## Why the differences are one thing

`JavaType` has thirteen kinds, none of which carries the language a type came from, and the relation
over them — `TypeUtils.isAssignableTo`, `isOfType`, `MethodMatcher` — applies the rules of the Java
Language Specification. A peer language's syntax is mapped onto Java's nodes, and from there every
rule dispatches on the node it landed on. A type records no origin, so the node is the only thing a
rule can key on, and choosing a node is choosing its rules.

Every difference measured so far is one of four consequences:

- **Identity collapse.** Two of the language's distinct types land on one `JavaType`. No rule
  applied afterwards can separate them, so the relation answers about them trivially rather than
  wrongly — which is harder to notice and harder to test for.
- **A Java rule firing where the language rejects it.** Array covariance, the null type below every
  reference type, numeric widening: all keyed on a node a peer type now occupies.
- **A peer relation with no Java edge to carry it.** Structural satisfaction, promotion through
  embedding, channel direction, a defined type's relation to its underlying type.
- **Scope not modelled.** Package-scoped access has no representation, so members are reachable
  that the language forbids.

## How it is measured

A corpus of Go sources, each with a sibling golden holding every answer `go/types` gives about it:
which of its declarations name the same type, which are assignable to which, what each selector on
each of them resolves to, whether `nil` is a value of each, and what a type switch narrows a binding
to.

The Go-side test generates those goldens from the compiler and fails when one no longer matches it,
so a golden is a cache of the compiler's answers and not an expectation anyone wrote down. The
Java-side test asks the model the same questions about the same sources.

A source states no question of its own. The whole relation over all of its declarations is compared,
so a model insensitive to a distinction the source contains cannot agree by coincidence on the one
pair someone thought to check. Five agreements that held for the wrong reason were found and removed
while arriving at that form — among them a selector the model refused for the same answer but not
the same reason, Go because the member was ambiguous and the model because it could see no promoted
member at all.

```
./gradlew :rewrite-go:test --tests 'org.openrewrite.golang.GoRelationConformanceTest'
cd rewrite-go && go test ./test/ -run Relation
cd rewrite-go && UPDATE_GOLDENS=1 go test ./test/ -run Relation     # after changing a source
```

Adding a case is one `.go` file under `src/test/resources/testdata/*-conformance/` and a `.json`
holding just a `feature` line; the Go side fills in the facts. A case needing more than one package
is a directory with its own `go.mod`, under `cross-package-conformance/`.

## Where Go stands

| | |
|---|---|
| Sources | 72 — 68 single-file, 4 multi-package |
| Facts compared | 2,421 |
| Facts that differ | 380 |
| Sources with at least one difference | 71 of 72 |

Measured and **matching**: build-constraint selection, type-switch and assertion narrowing, alias
resolution, generic instantiation at differing type arguments, map invariance, and the nominal
distinctness of identically-shaped named types.

## What differs, by the change that would close it

**Go's basic types are reference types in the model — 197 facts.** `int` maps to a `JavaType.Class`
named `int` rather than a `JavaType.Primitive`, so Java's rule that the null type sits below every
reference type admits `nil` as a value of `int`, of a defined type, and of an array. Go admits `nil`
only for a pointer, slice, map, channel, function or interface. This is the largest single group and
the narrowest change.

**No member promoted through struct embedding is found — 19 facts.** Neither fields nor methods, at
any depth, through a value or a pointer. Promotion is what a Go struct embeds *for*, and
`TypeUtils.findDeclaredMethod` walks a supertype and interfaces, which an embedded field is neither.
Closing it means recording an embedded type as something that walk reaches.

**A member promoted from an embedded interface is attributed to the embedder.** Go resolves
`rw.Read` to the interface that declares it; the model names the one that embeds it. This inverts
`MethodMatcher`: a pattern naming the declaring interface misses every call, and one naming the
embedding interface fires on calls it should not touch.

**Distinct Go types collapse onto one `JavaType` — 27 facts.** `*T` and `T`; `[3]int` and `[4]int`;
a slice and an array of one element type; and every anonymous struct, which maps to a single
`JavaType.Class` with an empty name regardless of its fields. Each needs a representation before any
rule can tell the pair apart.

**Java's array covariance fires on a Go slice.** `[]Dog` is assignable to `[]Animal` in the model and
not in Go. A Go map is unaffected only because it maps to `JavaType.Parameterized`, which no
covariance rule is keyed on — the same language rule, two answers, decided by the container chosen.

**Satisfaction is not computed for an imported type.** A type from another package carries none of
the interfaces it satisfies, so every question about whether an imported type implements an imported
interface answers no.

**Package scope is not modelled.** The model resolves an unexported member of another package, which
Go refuses. A recipe can match and rename a member it has no access to.

**A type is qualified two ways within one model.** A type of the package being parsed is named by
its package clause, a type of an imported package by its import path. A `MethodMatcher` written
against one form does not match the other.

## Gaps that no comparison of answers can reach

**A source the build configuration excludes carries no type at all.** It is parsed, so a recipe
reaches its whole syntax tree, and 0 of 13 identifiers in the measured case carry a type. A
type-directed recipe therefore passes over whichever half of a cross-platform package the host
excludes and reports no reason for having done so. Nothing is ever wrong; things are absent.

**No caller can ask for a configuration.** `GoParser.BuildContext` exists and the Parse RPC carries
nothing to set it, so a parse driven from Java evaluates constraints against the host. Note also
that `exported_types.go` pins its own context to linux/amd64 for determinism across machines, so a
dependency's types can be read under a configuration the host's own sources were not.

Neither is a wrong answer, so no amount of comparing answers surfaces them. Both were found by
asking what the corpus could not express.

## Not yet measured

**Editing and printing.** Every fact above is about what the model *answers*, which is what a recipe
consults before deciding. Nothing yet checks that the tree a recipe produces prints as source the
compiler accepts, which is where a wrong answer becomes a broken file rather than a missed edit. The
exposure is larger than measured, not smaller.

**The other languages.** C#, Kotlin, Scala, TypeScript and Python each have a compiler that can
serve as the same oracle. Go was first because its oracle is the cheapest: `go/types` answers in
process, and the corpus needs no toolchain beyond the one `rewrite-go` already requires.

## Fixed while measuring

A sibling package's types resolved to `Unknown` whenever the module root was not the parse root, and
on Windows for every multi-package module. An import path is derived from a source's path relative
to the module root, and the parse passed a path relative to the parse root, carrying this platform's
separator where the deriving code splits on a slash. Every `goProject` fixture hit the first; every
Windows parse of a multi-package module hit the second.
