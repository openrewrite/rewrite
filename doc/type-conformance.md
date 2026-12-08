# Type conformance against a language's own compiler

## The short version

A semantic model earns its keep by answering questions about what code means. Can a value of this
type go where that one is wanted? Are these two the same type? Does this pattern match that method?
Which type declares this member? The first two ask how types relate and the last two ask what a name
binds to, and a model shared across languages has to answer all four. Recipes are built out of those
answers, and a recipe is only as correct as the answers it gets.

Nine languages in this repository share the semantic model written for Java: C#, ColdFusion, Go,
Groovy, JavaScript and TypeScript, Kotlin, Python, Ruby and Scala. More share it from outside it —
PHP, COBOL and others. The data formats are the exception: JSON, YAML, XML, TOML, HCL, properties
and protobuf carry their own models, with no `JavaType` in them anywhere, so none of this reaches
them.

Six are measured here, and for those six the relational questions cannot be answered correctly. Not
in the sense that some cases are buggy, but in the sense that the model has no way to hold the
answer. The rest are unmeasured, and nothing here establishes anything about them.

The six are also the easy cases, which is worth saying plainly. Each has nominal types, interfaces
and generics, which is what Java's model was built around. COBOL shares the model and has none of
those: PICTURE clauses, group items, packed decimal, REDEFINES aliasing one field over another. The
measurements below cannot speak for it, and there is no reason to expect a better fit further from
Java than the one measured close to it.

`JavaType` has thirteen kinds, and not one of them records which language a type came from. The
relation over those kinds — `isAssignableTo`, `isOfType`, `MethodMatcher` — implements the rules of
the Java Language Specification. With no origin recorded on a type, the node is the only thing a
rule has to key on. **Choosing a node is choosing its rules**, and the rules chosen are Java's.

So the questions come back with Java's answers:

| question | the model | the language |
|---|---|---|
| can a Kotlin `String?` go where a `String` is wanted? | yes | no |
| is `nil` a value of a Go struct? | yes | no |
| does Go's `[]Dog` convert to `[]Animal`? | yes, arrays are covariant | no |
| does a Go type with the right methods satisfy an interface? | no, it declares no supertype | yes |
| is a Scala `Int` a type with members? | no, it is a primitive | yes, a class below `Any` |
| what type is a Scala `Any`? | `java.lang.Object` | `scala.Any` |

Each of those is a relation the model gets wrong, and none of them can be fixed where it stands. One
relation over a type with no origin has exactly one answer available for a given pair of nodes.
Changing `isAssignableTo` so Kotlin's nullability works would break Java, and the Java control
column measures the second half of that: against javac, over 24 sources, the model differs on 3
facts. The six peers differ on between 138 and 402 each.

Both numbers are floors. A difference registers only where a source asks for it, so a richer corpus
raises every column. The control bounds the error in the other direction.

The syntax model is in much better shape. `J` plus each language's own nodes has held what the peers
write, and the corpus shows that rather than assuming it — though it is not flawless either, and the
places it falls short are recorded below. The split matters because of where the information goes.
Kotlin's `?` is parsed, and kept in the tree as a `J.NullableType`, which is why the source prints
back exactly. It is then dropped at the door of the type system, where the rules live. The syntax
knows; the relation cannot see.

What this costs today is mostly not broken migrations. It is that anything needing real semantics
rebuilds them from the syntax: `rewrite-nullability` is a path-sensitive null-flow analysis that
re-derives from `?.`, `!!` and `?:` what the Kotlin type already said and the model did not keep.

Everything below is the evidence, and it is not meant to be read end to end. The findings come next,
then how it was measured. After that there is a column per language, which is reference material: go
to the one you care about, or use it to check a claim above.

## The syntax model stretches; the semantic model does not

The two halves are in very different shape.

The syntax model copes. `J`, plus a language's own `S`, `K` or `Py` nodes, has turned out able to
hold what the peers write — and the corpus shows that rather than assuming it. C# declares
`Holder<T>` and `Holder<T, U>` as two types under one name, then instantiates one of them at `int`.
Java forbids both outright. The model stores them as distinct parameterized types and Roslyn agrees
they are distinct. Representing peer syntax is not the problem.

The semantic model is another matter. `JavaType` has thirteen kinds. None of them records the
language a type came from, and the relation over them — `isAssignableTo`, `isOfType`,
`MethodMatcher` — applies the rules of the Java Language Specification. With no origin on the type,
the node is the only thing a rule can key on. **Choosing a node is choosing its rules.**

Those rules are not a layer sitting on top that could be swapped out. They are what the model
means.

### Erasure, as the worked example

Java erases generics and C# does not, and both directions of that show up in the corpora.

Erasure is why Java has a raw type at all. `List` with no type argument is a type in Java, and the
JLS admits an unchecked conversion from it to `List<String>`, because at run time there is nothing
left to check. The Java control column measures exactly that, and finds the model refusing it:

    raw->ofString — javac accepts it, the model rejects it
        from raw      Class java.util.List
        to   ofString Parameterized java.util.List<java.lang.String>

C# has no such type and no such conversion. `List` without a type argument is an error rather than a
raw type, because `List<int>` and `List<string>` stay distinct at run time, so there is no
conversion between them to admit. The model therefore carries a rule, unchecked conversion from a
raw type to a parameterized one, which is not wrong for C# so much as meaningless in it, and it is
keyed on a node that C# types occupy.

The other direction is the same problem mirrored. C# permits what Java's rules forbid: arity
overloading under one name, and a value type as a type argument. The model stores both faithfully.
What it cannot do is hold Java's erasure rules and C#'s reification rules at the same time, because
one relation over an origin-less type has only one answer available.

### The four consequences

Every difference measured so far is one of four consequences of sharing the semantic model, three of which appear in every column:

- **Identity collapse.** Two of the language's distinct types land on one `JavaType`. No rule
  applied afterwards can separate them, so the relation answers trivially instead of wrongly, which
  is both harder to notice and harder to test for.
- **A Java rule firing where the language rejects it.** Array covariance, null admitted into every
  reference type, numeric widening. All of them keyed on a node a peer type now occupies.
- **A peer relation with no Java edge to carry it.** Structural satisfaction, promotion through
  embedding, channel direction, a defined type's relation to its underlying type.
- **Scope not modelled.** Package-scoped access has no representation at all, so members are
  reachable that the language forbids.

## Running it, and what to expect

**Every conformance suite fails, and the failures are the findings.** Each test asks the model a
question, asks the language's own compiler the same question, and reports every answer that differs.
A green suite would mean the model agreed with the compiler about everything. These are not broken
tests to fix before reading further; the assertion messages are the data, and each one names the two
answers and the stored type that produced them.

The exception is the Java column, which is the control and nearly green: three facts across
twenty-four sources. The other columns are readable because of it.

```
./gradlew :rewrite-java:test   --tests 'org.openrewrite.java.JavaRelationConformanceTest'
./gradlew :rewrite-go:test     --tests 'org.openrewrite.golang.GoRelationConformanceTest'
./gradlew :rewrite-kotlin:test --tests 'org.openrewrite.kotlin.KotlinRelationConformanceTest'
./gradlew :rewrite-scala:test  --tests 'org.openrewrite.scala.ScalaRelationConformanceTest'
./gradlew :rewrite-csharp:integTest     --tests 'org.openrewrite.csharp.CSharpRelationConformanceTest'
./gradlew :rewrite-javascript:integTest --tests 'org.openrewrite.javascript.TypeScriptRelationConformanceTest'
./gradlew :rewrite-python:integTest     --tests 'org.openrewrite.python.PythonRelationConformanceTest'
```

Each corpus lives beside its column, under
`rewrite-<language>/src/test/resources/testdata/relation-conformance/` — except Go's, which is split
by question across `assignability-conformance`, `identity-conformance`,
`method-resolution-conformance` and `cross-package-conformance`. A source names the
capabilities it exercises in a `// cells:` header, and a per-language test holds those claims against
`doc/type-conformance-cells.tsv` so a capability that is neither exercised nor declared fails the
build rather than going unasked.

Five of the seven keep the compiler's answers in a golden beside each source, regenerated by the
language's own side and read by the Java side — a cache of what the compiler said, not an
expectation anyone wrote down. Kotlin and Scala need none, because their compiler and the model run
in the same process and can be asked directly. The generators that produce goldens also assert that
every source compiles, after a missing import in one C# source was read as a model defect and had
to be retracted.

This branch is not proposed for merging. The suites are red by construction, and nothing here is
intended to land as-is.

## What was found

In each of these the parse had the compiler's answer and dropped it, or kept it on a node whose
rules belong to Java. They come first because they are the point. Each one gets its measurement in
the per-language column below, and `doc/type-conformance-cells.tsv` ties it back to a capability.

### Nullability is dropped at the boundary into the type system

`val nonNull: String` and `val nullable: String?` get the *same* `JavaType`. The distinction is
parsed and it is kept, as a `J.NullableType` in the tree, which is why the `?` prints back exactly.
The type system never sees it, so `isAssignableTo` answers about `kotlin.String` in both cases. That
accounts for 152 facts in the Kotlin column.

`moderneinc/rewrite-nullability` exists partly because of this. It is a path-sensitive null-flow
analysis that re-derives from `?.`, `!!` and `?:` what the Kotlin type already said.

### `JavaType.Primitive` is an enum, so `int` is one object shared by every language parsed

Java's `int` is not a type with members. Scala's `Int` is a class below `Any`, and has `toString`.
C#'s `int` is a struct implementing `INumberBase<int>`. All three are the same enum constant. There
is nowhere to write the difference, and nowhere to write it per language. A pattern for
`kotlin.Byte` or `scala.Int` reaches nothing at all, whether it uses the language's name or the one
the parse stored.

### Scala has two tops and a bottom; the model has one top and no bottom

`scala.Any` is recorded as `java.lang.Object`, which is `AnyRef` — one level below where `Any`
actually sits. Scala puts `Any` above both `AnyVal` and `AnyRef`, and the `tops-and-bottoms` golden
records scalac holding `Int -> Any` true and `Int -> AnyRef` false. Collapsing the two tops into one
node makes those the same question, and one node has one answer to give. `Nothing` fares worse. It is a type a signature can
name and pass as a type argument, and scalac holds it below every other type: the golden records
`nothing->anInt`, `->aString`, `->anyVal` and `->unit` all true and the model rejects every one.
Java has nothing to map it to, because `null` is a value rather than a type. The language's own name for `Any` also reaches nothing,
while Java's name reaches it.

### Go's nil is not Java's null

Java admits null into every reference type. Go admits nil for a pointer, slice, map, channel,
function and interface, and refuses it everywhere else. 200 facts come from that, and the
predicate quantifies over a different set rather than getting individual cases wrong.

### Go's interface satisfaction is structural and the model's is declared

A Go type satisfies an interface by having its methods. Promotion through embedding is the harder
half: members have to flow along an edge that assignability must not follow, and no arrangement of
Java's nodes expresses that.

### Go's pointer-ness is lost

`*Store` and `Store` are one stored type, and a pointer's component gets dropped because there is no
pointer node to hold it.

### Kotlin drops the properties a primary constructor declares

`class Bounded<T>(val held: T)` is stored with an empty member list. Write the same property in the
class body and it is recorded. 21 facts.

### Java's own erasure rule is not implemented

A raw `List` converts to `List<String>` for javac, by the unchecked conversion the JLS admits
because erasure leaves nothing to check. The model refuses it, which is two of the three facts in
the control column. The same rule is meaningless in C#, where `List<int>` and `List<string>` stay
distinct at run time.

### A type in no package, named as a `java.lang` type, cannot be addressed

`TypeMatcher` rewrites an unqualified pattern to `java.lang.<name>` whenever such a type exists. So
a source-declared `Readable`, `Number`, `Iterable` or `Record` is unreachable. Which names this
affects is not predictable from the JDK, because the list it consults is partial.

### Kinds with nowhere to live

A Go pointer, map and channel. A C# tuple, pointer, `dynamic`, and any nullable annotation. A
TypeScript union, tuple, literal type, `any`, `unknown` and `never`. A Scala value class, union,
literal type and singleton. A Kotlin nullable type and a flexible platform type.

Python is the exception, and it shows the constraint is representational rather than linguistic. Its
parser reuses `JavaType.MultiCatch`, which is Java's node for a multicatch parameter, to hold a
union. A union is storable there and in no other column.

## Which capabilities are covered

`doc/type-conformance-cells.tsv` enumerates 69 type-system capabilities against seven languages,
marking each one the language does not have as `absent`. Every source in a corpus names the
capabilities it exercises in a `// cells:` header, and each corpus carries an `unexpressed.tsv`
naming any capability no source can state yet, with the reason. A test per language holds the three
sets against each other, so a capability that is neither exercised nor declared fails the build
rather than going unasked.

| | Applicable | Covered | Declared with a reason |
|---|---|---|---|
| Java (control) | 35 | 35 | 0 |
| Go | 38 | 38 | 0 |
| Kotlin | 50 | 48 | 2 |
| C# | 52 | 52 | 0 |
| Scala | 55 | 55 | 0 |
| TypeScript | 47 | 47 | 0 |
| Python | 52 | 52 | 0 |

Kotlin's three: checked exceptions, which `@Throws` expresses in a JVM signature rather than in a
Kotlin type; `internal` visibility, whose refusal needs a second module compiled separately; and
`expect`/`actual`, which needs two targets.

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

## Where Java stands

Java is the control. Its rules are the ones the relation already applies, so the model and javac
must agree about every source here; a divergence is not a difference between languages, because
there is no second language. It calibrates every column that follows: a corpus whose form
manufactured divergences would manufacture them here too.

| | |
|---|---|
| Sources | 24 |
| Facts that differ | 3 — assignability 2, identity 1 |
| Sources that agree completely | 22 of 24 |
| Capabilities covered | 35 of 35 |
| Oracle | `javax.lang.model.util.Types` through a `JavacTask`, in the same process |

Three facts across 24 sources, against 1,456 across the peers' 197, is the evidence that the form
measures what it claims to. Both Java divergences are ordinary defects, fixable where they are:

**A raw type does not convert to a parameterized one — 2 facts.** `List` converts to `List<String>`
and to `List<Object>` for javac, by the unchecked conversion the JLS admits because erasure leaves
nothing to check at run time. The model refuses both. This is the erasure rule the peers cannot
share, and the model does not yet implement it for the language it was written for.

**`List<? extends Object>` and `List<?>` are two types — 1 fact.** They are one type to javac, as
the JLS says an unbounded wildcard is a wildcard bounded above by `Object`. The model renders the
first `Generic{? extends }`, with the variance kept and the bound dropped, which makes it unequal to
`Generic{?}`.

The column also asks what a member declares it throws, and the model records Java's correctly.
Kotlin is asked the same question to the opposite end: it has no checked exceptions at all, so
`@Throws` writes a throws clause into the JVM signature for Java callers to catch and obliges no
Kotlin caller. The model records `java.io.IOException` on a `@Throws`-annotated Kotlin function
anyway, so a recipe reading the thrown exceptions of Kotlin code learns a checkedness the language
does not have. That capability was declared unexpressible in Kotlin until member resolution existed
to ask it; it is now exercised.

## Where Go stands

| | |
|---|---|
| Sources | 73 — 68 single-file, 5 multi-package |
| Facts that differ | 402 — null 200, assignability 122, resolution 34, identity 27, shape 16, components 3 |
| Sources that agree completely | none |

Measured and **matching**: build-constraint selection, type-switch and assertion narrowing, alias
resolution, generic instantiation at differing type arguments, map invariance, and the nominal
distinctness of identically-shaped named types.

### What differs, by the change that would close it

**Go's basic types are reference types in the model — 200 facts.** `int` maps to a `JavaType.Class`
named `int` rather than a `JavaType.Primitive`, so Java's rule that every reference type admits
null makes `nil` a value of `int`, of a defined type, and of an array. Go admits `nil`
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

### Gaps that no comparison of answers can reach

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

## Where Kotlin stands

`rewrite-kotlin` parses with the compiler's own frontend, so the oracle and the model come from one
process and one front end: a difference between them cannot be the parse, only the mapping onto
`JavaType`. Nothing is cached — `AbstractTypeChecker.isSubtypeOf` and `equalTypes` are asked live
through the session's own type context, so unlike the Go corpus there is no golden to bridge a
process boundary or to go stale.

| | |
|---|---|
| Sources | 40 |
| Facts that differ | 355 — null 152, assignability 84, shape 42, matchers 34, resolution 22, identity 15, components 5, throws 1 |
| Sources that agree completely | none |
| Capabilities covered | 48 of 50 |

Each source is compared over every pair of its declarations, in both directions for subtyping. A
member is reached by declaring a property from the member access, so the type the compiler resolved
it to is the property's type, and candidates that differ in type make the resolved type say which
one won — no scope walk is needed to compare resolution.

### What differs, by the change that would close it

**A non-null type admits null — 152 facts.** Every Kotlin type that is not marked nullable maps to a
`JavaType.Class` or `Parameterized`, so Java's rule that every reference type admits null makes
`null` a value of `String`, of `Array<Dog>`, of `List<String>`. Null safety is the
language's central guarantee and the model does not hold it. `JavaType` carries no nullability for a
rule to consult, so this cannot be closed by choosing a different node.

**Nullability is absent from identity — 12 facts.** `String` and `String?` are one
`JavaType.Class kotlin.String`; so are `Any` and `Any?`, and `Nothing` and `Nothing?`. The model
therefore accepts assigning a `String?` where a `String` is required, which is the assignment the
language exists to reject. Both the top and the bottom of the lattice are collapsed with their
nullable forms.

**`Nothing` is below nothing.** Kotlin's bottom type is uninhabited and below every type, `Int`
included. It maps to an ordinary class with no subtype edges, so every assignment from it is
rejected. This is the inverse of the null case, and the two are unrelated: Java has no bottom type
to lend — `null` is a value, not a type a signature can name, and it reaches reference types
only — so
over-applying that rule and never applying Kotlin's are two gaps, not one with a sign error.

**Java's numeric widening fires where Kotlin has none — 13 facts.** `Byte` to `Short` to `Int` to
`Long` to `Double`, and `Char` to any of them. Kotlin removed implicit numeric conversion
deliberately and `Char` is not a number in it; the model accepts all of them because the types land
on `JavaType.Primitive`, which is exactly where the JLS widening rule is keyed.

**Declaration-site variance has no slot.** `Producer<out P>` and `Consumer<in C>` record their
variance on the declaration, which Java expresses only at a use site as a wildcard. The remaining
subtyping differences are concentrated in variance, collection mutability — `List` against
`MutableList` — and function types, where `suspend` changes a signature with nothing to change it
in.

## Where C# stands

Roslyn answers through public API designed for these questions: `ClassifyConversion` for
convertibility and `SymbolEqualityComparer.IncludeNullability` for identity. It runs in another
process, so the C#-side test records its answers in goldens the Java side reads, as the Go corpus
does. Whether `null` is accepted is asked by compiling the assignment and reading the diagnostics
rather than by classifying a conversion: a nullable reference annotation does not change what
converts — null converts to any reference type, as it does on the CLR — it changes what the compiler
reports, so a conversion classification would say every reference type accepts null and miss the
guarantee C# offers under `#nullable enable`.

| | |
|---|---|
| Sources | 27 |
| Facts that differ | 130 — assignability 40, shape 35, matchers 28, null 18, resolution 5, identity 3, unattributed 1 |
| Sources that agree completely | 4 of 27 |
| Capabilities covered | 52 of 52 |

Measured and **matching** where nothing is guarded, and the one place here where the direction
reverses: a type whose declaration is split across files, which C# writes with `partial`. That is
the form code generation produces — a WinForms form beside its designer file, a XAML class beside
its generated `.g.cs`, and the hand-written half of every source generator added since C# 9. Java
cannot state it, so there is no Java rule to inherit, and the model is right. Each file's
`J.ClassDeclaration` holds only the half its own file wrote, which is what that file says, while the
`JavaType.Class` all of them point at carries the members of both. Everywhere else here the syntax
is faithful and the semantics are Java's; here the semantics are the language's own, assembled
across compilation units, and no single tree holds the whole declaration.

**Guarded, the model holds two configurations at once — not in the counts above.** Conditional
compilation is covered by parsing the `2^N` permutations of the preprocessor symbols a file
mentions, so within one file a member behind an undefined `#if` stays reachable. That is per file,
and assembling a partial type is across files, and the two do not compose. Put one member of the
hand-written half behind `#if FEATURE` and leave the generated half plain, and the model gives
`Widget` three members read through the hand-written file and two read through the generated one, in
the same parse.

Neither answer is wrong on its own, which is what makes it hard to see. Both are roslyn's: three
members is what roslyn reports with `FEATURE` defined, two is what it reports with no symbols
defined, and it compiles clean either way. What roslyn cannot do is answer differently depending on
which file asks, because it binds one symbol per compilation. So a member set that varies by file is
not a wrong answer to the question — it is an answer to a question the compiler has no form for, and
the model is reporting one configuration to one half of a type and a different configuration to the
other.

Go meets the same pressure and lands the other way, for a reason that is structural rather than a
difference in care. `//go:build` selects whole files, and the unit of the model is the file, so "this
configuration is not in play" is sayable exactly: `BuildConstrainedAttributionTest` shows the
excluded half of a cross-platform package sitting in the tree with no type on any identifier in it,
which is why build-constraint selection is in Go's matching list above. `#if` selects regions inside
a file, and a file has to print back whole, so there is no file to leave unattributed and no way to
hold one configuration without discarding text the model is required to keep. Go is sound and
incomplete, passing over the other platform's half; C# is complete and unsound, showing every branch
under a configuration no build used. Both are silent about it, which is the part a recipe author
would want surfaced.

Nothing about the type's shape differs between those two files. What differs is what the model says
the type means, which is the line this document draws when it says the syntax model stretches and
the semantic model does not.

`OneTypeFromManyFilesTest` records what the model holds, and `PartialGuardOracleTests` records
roslyn's two answers and that they do not vary by file. Neither result is among the 130 facts, since
the relation corpus reaches only the same-file form — a case there is one file by construction — so
the cross-file form is counted nowhere above.

### What differs, by the change that would close it

**A type a `#nullable enable` region declares non-nullable admits null — 18 facts.** The same mechanism as Go and Kotlin: the type maps to a `JavaType.Class`, which carries no nullability, so Java's rule that every reference type admits null makes null a value of it. Only 18 because a parse of a loose source runs with the nullable context disabled, where C# itself admits null into a reference type, and the corpus asks under the configuration the model actually parsed with.

**Variance is absent, and here it makes the model too strict — 7 facts.** `Dog[]` converts to
`IEnumerable<Animal>`, `List<Dog>` to `IEnumerable<Animal>`, `Dog[]` to `IReadOnlyList<Dog>`, and
the model rejects each, as it rejects `IProducer<Dog>` to `IProducer<Animal>` where `out P` makes it
covariant. Go's variance difference ran the other way — Java's array covariance firing where Go is
invariant — and both come from the same absence: a variance a rule could consult. Which direction it
surfaces in depends only on whether a Java rule happens to be keyed on the node the type landed on.

**All 40 of C#'s assignability facts are the model refusing what roslyn accepts**, and no other
peer column is one-directional like that — Go splits 61 against 61, Scala leans the other way at 10
against 27. Seventeen of the forty are implicit numeric conversions, five involve `dynamic`, three
are nullable value types, and the rest are spread across pointers, patterns, an overload and a
user-defined conversion. On assignability Java's rules are uniformly the narrower here, while the
null group above runs the other way: the same missing origin reads as too strict in one group and
too loose in the other.

**A member the compiler finds elsewhere is not found at all — 5 facts.** Three are members roslyn
resolves to an interface the type implements: `anInt.One` and `aLong.One` to
`System.Numerics.INumberBase`, `variadic.Count` to `System.Collections.ICollection`. Two are nested
types, `outer.Nested` and `outer.NestedGeneric`, which roslyn resolves to `Outer`. The model resolves
all five to nothing, so no pattern over them reaches anything.

## Where TypeScript stands

The checker answers through `isTypeAssignableTo`, which is internal API reached through a cast —
nothing public answers it. It runs in node, so the TypeScript-side test records its answers in
goldens the Java side reads. TypeScript is structural and has no nominal identity, so the golden
records two types as the same type exactly when each is assignable to the other.

| | |
|---|---|
| Sources | 21 |
| Facts that differ | 204 — assignability 90, shape 32, null 27, identity 27, resolution 17, matchers 7, components 4 |
| Sources that agree completely | 1 of 21 |
| Capabilities covered | 47 of 47 |

The model is wrong in both directions here, which no earlier column showed.

### What differs, by the change that would close it

**A type that does not include null admits null — 27 facts.** The parser pins `strict: false` for a
source with no project of its own, and under that setting TypeScript itself admits null into a
`string`, so the corpus asks under that configuration. The 27 that remain are where TypeScript
refuses null even so.

**Literal types are erased into the primitive they widen to — part of 33 identity facts.** `a` and
`string` are one `JavaType`, and so are `1` and `number`. Literal and singleton types are what
discriminated unions are built from, so a model that cannot hold them apart cannot hold apart the
members of any discriminated union either.

**Every function type is one type.** All five declarations in `function-types.ts` are stored as the
same `JavaType.Class`, named `𝑓`, so signatures differing in arity, parameter type, optionality or
return type are indistinguishable. The checker holds 2 of the 10 pairs identical and the model holds
all 10, which is 8 identity facts. The checker accepts 6 of the 20 ordered assignability questions
and the model accepts all 20, so a further 14 follow from the same collapse rather than from a
separate rule. Twenty-two facts from five one-line declarations.

Go showed the same thing from the other side: a function type there maps to a `JavaType.Method`
with no owner and no name.

**Array covariance is the mirror image of Go's.** TypeScript's arrays *are* covariant — `Dog[]`
assigns to `Animal[]` — and the model rejects it, where Go's arrays are invariant and the model
accepts it. One rule, two opposite errors, decided by which container the mapper chose. `readonly`
has no representation either, so `Dog[]` to `readonly Dog[]` is refused.

**An interface's members are not found.** `animalConsumer.take` resolves to `Consumer` for the
checker and to nothing for the model.

## Where Python stands

`ty` is the checker `rewrite-python` already attributes with, so a difference between a golden and
the model is the mapping onto `JavaType` and not two checkers disagreeing — which is why mypy was
not used. It exposes no predicate, only diagnostics, so each question is asked by writing the code
that would answer it and reading what the checker reports: an annotated assignment for
assignability, an annotated `None` for nullability, an attribute access for resolution. Those
are the questions the language itself asks.

Each probe line annotates a fresh variable with a declaration's own annotation text rather than
assigning to the declaration, since assigning to it would narrow its type for every line that
follows and quietly corrupt every fact after the first.

| | |
|---|---|
| Sources | 17 |
| Facts that differ | 227 — assignability 64, null 61, shape 44, matchers 23, identity 22, resolution 9, components 4 |
| Sources that agree completely | none |
| Capabilities covered | 52 of 52 |

### What differs, by the change that would close it

**A type that does not include None admits it — 61 facts, 58 of them in the one direction.** The fifth language to show the same
mechanism.

**Every `Callable` is one type — 9 identity facts and most of the assignability ones.** The model
accepts `Callable[[], int]` where `Callable[[str], int]` is required and holds the two to be the same
type. Go and TypeScript showed this from their own sides; three languages, one absence.

**Variance over `Sequence` and `tuple` is absent.** `tuple[Dog, ...]` satisfies `Sequence[Animal]`
for the checker and not for the model, so the model is too strict here, as it was for C# and
TypeScript and too loose for Go.

**A gradual type accepts any member and the model refuses it.** `anything.absent_member` resolves
for the checker, because `Any` admits every attribute, and does not for the model. Dunder methods on
built-ins — `a_float.__add__`, `a_float.__float__` — are not found either, so operators resolved as
methods are invisible.

## Where Scala stands

The compiler answers with its own `<:<` and `=:=`, reached from a Scala test through the
`ScalaParseResult` the bridge already returns, which carries both the typed tree and the `Context`
those predicates need. It runs in the same JVM, but the model's side is Java, so the Scala-side test
records its answers in goldens the Java side reads.

| | |
|---|---|
| Sources | 19 |
| Facts that differ | 138 — matchers 40, assignability 37, shape 37, resolution 13, null 6, identity 5 |
| Sources that agree completely | 1 of 19 |
| Capabilities covered | 55 of 55 |

The second-smallest count of the six peers. Scala runs on
the JVM and its type system coincides with Java's exactly where Java's rules are keyed: `Null` is
below `AnyRef`, classes are nominal, and generics erase.

### What differs, by the change that would close it

**Null is the one place the model is nearly right — 6 facts.** Without `-Yexplicit-nulls`, Scala
keeps `Null` below every reference type, so Java's rule is Scala's rule. The six that differ are
where Scala is narrower than that: a literal type and an `opaque type` do not admit null, and
neither does a singleton `object`.

**And one fact runs the other way.** `String` and `String | Null` are one type to the compiler and
two to the model, so here the model draws a distinction the language does not. It is Scala's only
one, though four other columns have more of them.

**Literal types are erased into the primitive they widen to.** `a` and `String` are one
`JavaType`, as are `1` and `Int`, exactly as in TypeScript — and the assignability that follows:
`widened->literal` and `anInt->numericLiteral` are accepted where the compiler refuses them.

**A type argument is sometimes not consulted.** `List[String]` is held assignable to `Seq[Int]`.

## Where the parse itself is wrong

Every fact above is an answer the relation gives. A smaller group is different: the compiler finds a
member and the stored type has none of it, or the stored type has one the compiler does not. No
predicate is involved in either, so these are the parse's own defects, and they were separated by
asking which side of each resolution divergence held the member.

| | Member absent from the stored type | Member the compiler does not have | Resolved to a different declaring type | Nothing stored at all |
|---|---|---|---|---|
| Java (control) | 0 | 0 | 0 | 0 |
| Go | 19 | 2 | 13 | 0 |
| Kotlin | 21 | 0 | 1 | 0 |
| TypeScript | 14 | 0 | 3 | 0 |
| C# | 5 | 0 | 0 | 1 |
| Scala | 4 | 0 | 9 | 0 |
| Python | 9 | 0 | 0 | 0 |

One hundred and one facts, which had been counted among the relation's. The control column scoring
zero is what makes the attribution safe: the shape is not an artifact of how the question is asked.

Each group was then checked against what the parse actually stored, rather than inferred from the
divergence, and they have four different causes.

**A member the mapper never records — TypeScript 14, Kotlin 21.** These are ordinary defects, fixable
where they are. TypeScript's `interface Producer<out P> { produce(): P }` is stored as a
`Parameterized` over a `Class Producer` whose `methods` list is empty, so nothing reaches `produce`
by name. Kotlin's `class Bounded<T>(val held: T)` stores a class whose `members` list is empty,
while a property declared in the class body is recorded correctly — so it is the primary
constructor's properties specifically that are dropped.

**A node with nowhere to put one — C# 5, Scala 4.** These cannot be fixed in a mapper, and the
reason is in the model's declaration rather than in any language's:

    enum Primitive implements JavaType { Boolean, Byte, Char, ... }
    class Array implements JavaType { JavaType elemType; ... }

`Primitive` is an enum, so `int` is a singleton shared by every language OpenRewrite parses, and it
has no slot for a member, a supertype or an interface. Scala's `Int` is a real type below `Any` and
has `toString`; C#'s `int` is a struct implementing `INumberBase<int>` and has `One`; Java's `int`
is not a type with members at all. All three are the same object. A fix cannot be a mapper writing
something different, because there is nowhere to write it and nowhere to write it per-language —
which makes this the sharpest instance of the finding, provable from a declaration rather than from
a measurement. `Array` is the same shape: a C# array implements `ICollection` and `JavaType.Array`
holds an element type and annotations, with no slot for an interface or a member.

**Scope the model does not carry — Go 2.** `allowed.secret` is reachable on the model where Go
forbids it, because an unexported interface method is unexported, and nothing in the stored type
records the package that decides it. The model does not fail to find a member here; it invents
access the language refuses.

**A member `ty` resolves and the model does not — Python 9.** Six are operator-protocol methods,
`a_float.__add__` and `by_str.__getitem__` among them, which the stored type does not carry. The
other three are `absent_member` on a gradual type, where `ty` resolves any attribute of `Any` and
the model resolves none — a divergence that follows from the language having no closed member set
to compare against.

**A member found but attributed elsewhere — Go 13, Scala 9, TypeScript 3, Kotlin 1.** Both sides
resolve the member and disagree only about which type declares it, so nothing is dropped or
invented. Scala's nine are the `Any` collapse arriving at resolution: `toString` belongs to
`scala.Any` for scalac and to `java.lang.Object` for the model, which is one node. Go's thirteen are
embedding from the other side — go attributes a promoted method to the interface that declares it,
the model to the one that embeds it. Kotlin's one is notation, `WithCompanion.Companion` against
`WithCompanion$Companion`.

Go's 19 are listed with the first group but belong with neither: they are members promoted through
embedding, which is the case that needs members to flow along an edge assignability must not follow,
and is treated under Go's own column.

## The separation: which defects a consumer can recover from

A divergence cannot say by itself whether the parse stored the wrong type or stored a faithful one
whose node carries the wrong rules. Both are the parse's: choosing a node is choosing its rules. But
they differ in what it would take to close them, so every declaration's shape — its kind, its arity,
and its nullability where the language has one — is compared without a predicate, in each language's
own vocabulary against an explicit correspondence to the model's nodes, and every predicate
divergence then carries whether its operands were stored faithfully.

| | Wrong kind or contents stored | Rested on an unfaithful type | **Rested on a faithful type** | Member resolution differs | Pattern reached nothing | Total |
|---|---|---|---|---|---|---|
| Java (control) | 0 | 0 | **3** | 0 | 0 | 3 |
| Go | 19 | 20 | **329** | 34 | 0 | 402 |
| Kotlin | 48 | 54 | **197** | 22 | 34 | 355 |
| Python | 48 | 91 | **56** | 9 | 23 | 227 |
| TypeScript | 36 | 79 | **65** | 17 | 7 | 204 |
| Scala | 37 | 37 | **11** | 13 | 40 | 138 |
| C# | 36 | 36 | **25** | 5 | 28 | 130 |
| | 224 | 317 | **686** | 100 | 132 | 1,459 |

**Every count here is a lower bound.** A fact exists only where a source asks for it, and a shape
difference registers only where the vocabulary has a word for it: this one carries kind, arity and
nullability, so a wrong element type, a channel's direction, a variance annotation or a refinement
passes unseen. A richer corpus and a richer vocabulary would both raise every column. The one thing
that could inflate a count instead is an error in the harness, and the control bounds that at three
facts across twenty-four sources with no shape difference at all.

**Faithful means the parse reached the node intended for the construct**, not that nothing was lost
inside it. The model has one array node for a Go slice and a Go array, so a source mixing them is
faithful by this test and collapsed by its identity facts instead.

So the 686 carries two bounds in opposite directions, and they answer different questions. As a
share of these 1,459 facts it is an upper bound, because a type with the right kind and lossy
insides is counted faithful and its divergence charged to the relation when the parse may deserve
it. As a count of the irreducible itself it is a lower bound, because the corpus and the vocabulary
only reach so far. The number to expect from more work is larger, not smaller.

**686 facts rest on a type the parse recorded faithfully and are still answered wrongly.** No fix to
a mapper reaches them: the type is right and the rules attached to the node holding it are Java's.
The argument rests on that number, and the control column is what makes it readable. Java's own
three facts land in the same bucket, which is right: for Java the rule is Java's, and the three
are ordinary defects in applying it.

**The columns divide into two kinds, which the totals had hidden.** Go's divergences are
overwhelmingly rules applied to faithfully stored types: 329 of 402. Scala's are overwhelmingly types
that could not be stored at all: 11 faithful against 74 shape-or-unfaithful. TypeScript and C# sit
with Scala, Kotlin and Python in between. So "the semantic model cannot be shared" is true twice over
and for different reasons — Go is told the right thing and reasoned about wrongly, while Scala cannot
be told the right thing in the first place.

The kinds with nowhere to live, by language: a Go pointer, map and channel; a C# tuple, pointer,
`dynamic` and any nullable annotation; a TypeScript union, tuple, literal type, `any`, `unknown` and
`never`; a Scala value class, union, literal type and singleton; a Kotlin nullable type and a flexible
platform type. Python is the exception that proves the mechanism is representational rather than
linguistic: its parser reuses `JavaType.MultiCatch`, the node Java has for a multicatch parameter, to
hold a union — so a union is storable there and nowhere else.

## What a recipe can address

`TypeUtils` answers questions, but a recipe reaches a type or a method through a pattern. That
means a `TypeMatcher`, which `FindTypes` and `ChangeType` are built on, or a `MethodMatcher`. The
pattern is a fully qualified name, and whoever writes it has been reading the language, not the
model. So: does a pattern built from the compiler's own name reach what the parse stored?

No compiler disagrees with anything here. The oracle is the compiler's names, and the claim under
test is that a pattern written from them arrives.

| | `TypeMatcher` reaches nothing | `MethodMatcher` reaches nothing |
|---|---|---|
| Java (control) | **0**, over 24 sources | **0** |
| Go | **0**, over 79% of declarations | **0** |
| Scala | 12 | 2 |
| Python | 9 | not askable |
| Kotlin | 8 | 0 |
| C# | 7 | 0 |
| TypeScript | 6 | 0 |

`MethodMatcher` is asked in its loose form, `owner method(..)`, built from the owner and name the
compiler gives: a parameter list would need the compiler's names for the parameter types, and for a
generic method no pattern can spell them at all. Python cannot be asked, because its resolution fact
records only whether a member resolved and not the type declaring it, so there is no owner to build
a pattern from.

Two columns reach everything, and the difference between them and the rest is a mapper's choice
rather than a language's nature. **Go keeps Go's names.** Its `string` is stored as a
`JavaType.Class` whose name is `string`, so a pattern a reader would write arrives; its cross-package
names arrive too, import path and all — `example.com/shop/store.Allowed` matches, so the pattern
grammar is not the obstacle. The other five map a value type onto `JavaType.Primitive`, whose names
are Java's, and the name a reader would write then reaches nothing:

    kotlin.Byte   → Primitive byte          System.Int32 → Primitive int
    scala.Int     → Primitive int           float        → Primitive double
    kotlin.Unit   → Primitive void          bool         → Primitive boolean

Beyond the value types, each column loses something of its own. Scala's `Any` is stored as
`java.lang.Object`, so the language's top type cannot be named; its `Array` is a Java array. Python's
`Sequence[X]` is stored as a `list`, and a `Protocol` as the concrete class that satisfies it, so a
pattern naming the protocol reaches the implementation instead. C#'s `dynamic` and TypeScript's
mapped and aliased types are stored as `Unknown`.

Go's figure covers 79% of its declarations, not all: a struct, slice, map, channel or func literal
has no name for a pattern to spell, so there is nothing to ask. The 51 basic-typed declarations that
the first version of this measurement skipped are included, which is what makes the zero meaningful
— they are the category every other column fails on.

Two failures are unexplained and are not claimed: a source-declared `Readable` in Scala and in
Kotlin, each stored as a `Class` of that very name. An unpackaged name is not the obstacle, since
the control reaches one.

### A name `java.lang` already uses is unreachable

One failure appeared in the Kotlin, Scala and Python columns at once — a source-declared `Readable`,
stored as a `JavaType.Class` named exactly `Readable`, that a pattern naming it did not reach. It is
one cause, and it is not in any language's mapper. `TypeMatcher` rewrites an unqualified pattern:

```java
// Check if it's a java.lang type
if (TypeUtils.findQualifiedJavaLangTypeName(baseType) != null) {
    baseType = "java.lang." + baseType;
}
```

The rewrite is a convenience for Java, letting a pattern say `String` instead of
`java.lang.String`, and it is applied unconditionally. A type that genuinely has no package and is named `Readable`, `Iterable`,
`Comparable`, `Number`, `Record`, `Runnable`, `Character`, `Thread` or `Exception` is therefore
unreachable: the pattern resolves to the JDK's type, matches nothing, and reports no error. The
parser is the one `MethodMatcher` shares, so both are affected, which is why Scala's
`Readable read(..)` fails too. `TypeMatcherUnpackagedTest` records the behaviour.

It is worse for the peers than for Java, because a peer type the model stores without a package has
no other name to be reached by, and every one of these languages lets a source declare a `Number` or
an `Error`. The list consulted is also partial — `java.lang.Process` exists and a bare `Process`
still reaches an unpackaged type of that name — so which names are unreachable cannot be predicted
from the JDK.

`MethodMatcher` is asked the same way, from the compiler's names for the owner, the method and its
parameters, in two forms: the exact signature and a loose `(..)`. A failure of the loose form means
the owner or the name is wrong, and of the exact form alone that the parameter types are. The
control reaches every method by both, which validates the form — and it took two corrections to get
there. Asking about the first stored method of a name compared a pattern for one overload against
another, so every overloaded name looked broken; and the signature of a generic method is not
expressible at all, since the pattern syntax has no spelling for a type variable and erasing it to
its bound would name a different type, which is why the project's own recipes reach such a method
with `(..)`.

### Descending into what a type holds

A shape says a type's kind and arity and nothing about its contents, so a `[]int` stored as a
`[]string` agrees on shape and a `List<String>` stored as a `List<Object>` agrees on both kind and
arity. Each component — a slice's element, a map's key and value, a type argument — is therefore
named by a declaration identical to it, the same way a narrowed local binding is, which keeps the
comparison off the notation each side writes types in.

| | Component count differs | Component type differs |
|---|---|---|
| Java (control) | 0 | 0 |
| Kotlin | 0 | 5 |
| TypeScript | 4 | 0 |
| Python | 2 | 2 |
| Go | 3 | 0 |
| C# | 0 | 0 |
| Scala | 0 | 0 |

The checker descends one level, and that is enough for any depth: a nest is covered by declaring
each of its levels, because a component that is itself a declaration is compared in its own right —
`List<List<String>>` holds `List<String>`, which holds `String`. Declaring the intermediate type is
what makes the chain, and it found something a single level had missed.

The control finds nothing, which is what makes the rest readable. What the others lose is each a
thing the shape check could not see, because the kind and the arity were right:

- **Kotlin loses a use-site projection and a nullable argument.** `Box<out Animal>`, `Box<in Dog>`,
  `Array<out Int>` and `List<out Number>` hold the projected type to the compiler and another to the
  model, and `List<Int?>` holds `Int?` to the compiler and a type that is not `Int?` to the model.
  The variance and the nullability both live on the argument, and neither survives.
- **A TypeScript tuple holds nothing.** `[string, number]` has two components to the checker and
  none to the model, which agrees with the shape finding that a tuple has no node.
- **Python loses a tuple's components too**, and stores `Sequence[Animal]`'s argument as `Unknown`.
- **A Go pointer holds nothing**, because the model stores the pointee's class directly. Everything
  else Go holds survives: a map keeps its key and value, a channel its element, a slice its element.
- **C# does not represent a nested generic at all.** `List<List<int>>` and `List<List<List<int>>>`
  are stored as `JavaType.Unknown`, which the shape comparison reports as well — a `parameterized/1`
  to roslyn stored as something else entirely. Nothing in the column's single-level declarations had
  reached this, and it is the one finding the nesting earned on its own.

Scala loses nothing here, which is worth saying beside its shape results: it stores the *contents*
of a type faithfully while failing to store the type's own kind.

The check is verified by its own vacuity rather than by passing, and that mattered: a component can
only be compared where some declaration shares its type, and on first run the control compared
**nothing at all** — nineteen declarations across seven sources held components no declaration
named, and the check reported success. Kotlin's first run was vacuous in all twelve of its sources
with components. Every corpus now declares the types its components are, and a source that holds a
nameable component none of its declarations reach fails rather than passing quietly. A wildcard, a
type variable and a star projection are exempt, since no declaration can have those types.

Two of my own readings were corrected rather than counted. Python's component extraction first took
every element of a subscript, so `Annotated[str, "note"]` was read as holding two types and
`Callable[[int], str]` likewise — ten of its twelve count divergences were that, and only a real
generic container's subscript is read now.


### Recoverable is not the same as not a finding

Two questions run through this document, and it is easy to let the second one answer the first.

The first is whether the parse recorded what the compiler said. That gets answered by the parse and
nothing else. Kotlin's `String?` and `String` get the same `JavaType`, and the information was
available: it sits in the tree as a `J.NullableType`. It just did not go into the type. A Go
pointer's pointee-ness is recorded and its pointer-ness is not. A property declared in a Kotlin
primary constructor is left out of its class's member table. Each of those is a finding about the
parse, and complete without reference to anything downstream.

The second question is who pays, and how. Where a consumer can re-derive the information from the
syntax, the cost is a duplicated analysis. Where it cannot, the cost is an answer nothing can
correct. Both are costs, and the first kind is easy to mistake for no cost at all.

`rewrite-nullability` makes that concrete. It is a path-sensitive null-flow analysis with a
per-symbol nullability boundary model, plus a recipe that reads `?.`, `!!`, `?:` and comparisons to
null, all to infer what a Kotlin type already said and the model did not keep. It exists because
the parse dropped nullability at the boundary into the type system. None of it is a wrong edit, and
all of it is work the type model could have made unnecessary.

Recoverability tells you what a finding costs. It does not tell you whether to count it. Nothing
here is a count of wrong edits, and the tables should not be read as one.

### Where Kotlin's nullability actually lives

The thesis of this document is visible in one measurement. Two Kotlin declarations, parsed:

    val nonNull: String = ""     JavaType = kotlin.String   type tree node = Identifier
    val nullable: String? = null JavaType = kotlin.String   type tree node = NullableType

**The same `JavaType` for both. The distinction lives entirely in the syntax node.** It is not lost
in the parse — it is parsed, kept in the tree as a `J.NullableType`, and then dropped at the
boundary into the type system, where the rules are. That puts it more precisely than saying the
model cannot represent nullability, and more usefully: the information is present and the
relation cannot see it, so `isAssignableTo` answers about `kotlin.String` in both cases. The 134
null facts in the Kotlin column are that, counted.

It also explains why print fidelity is unaffected. `J.NullableType` is what the printer emits the
`?` from, so the source round-trips exactly while the type system is none the wiser. The syntax
model stretches; the semantic model does not; and here they are holding two different answers about
the same declaration.

The marker that might have carried it into the semantic model, `org.openrewrite.kotlin.marker.IsNullable`,
is deprecated and applied nowhere — its only remaining mention in the module is inside a test
method's name.

**A production recipe library already routes around this.** `moderneinc/rewrite-nullability` makes
Java codebases null-safe, depends on `rewrite-kotlin`, and infers Java return nullability from how
Kotlin code uses those returns. It needs exactly what the type model does not carry, and it reads
the syntax instead: the `IsNullSafe` marker for `?.`, `K.Binary.Type.Elvis` for `?:`, the non-null
assertion `!!`, and comparisons to null. Its own doc comment states the reason — a Java method
returning a reference type "appears to Kotlin as a platform type (`String!`) of unknown
nullability", so the call site is the only evidence available.

That qualifies this document's claim that almost nothing asks the subtyping predicate. Something
does need the answer, and rather than ask the relation it re-derives the answer from the tree. The
pattern is the same one the member facts showed, now at the scale of a product: where the semantic
model cannot answer, consumers read the syntax. Which means the cost of the largest group of facts
here is not borne as wrong edits — it is borne as every consumer that needs those semantics having
to rebuild them.

### Whether the attribution is real

Everything above rests on the model having recorded a type. The conformance facts ask it directly,
and a recipe acts on it. Suppose a mapper resolved a reference by matching its simple name against
whatever was in scope, instead of taking what the compiler resolved. The attribution would then be a
plausible guess, and every result here would be measuring the guess.

Two distinct types that share a simple name tell the two apart, since a name lookup cannot:

```csharp
namespace A { class Thing { } }
namespace B { class Thing { } }

class Probe
{
    A.Thing fromA;
    B.Thing fromB;
}
```

A search for `A.Thing` marks that namespace's declaration and the field declared with it, and leaves
`B.Thing` and its field alone:

    namespace A { class /*~~>*/Thing { } }
    namespace B { class Thing { } }
    class Probe
    {
        /*~~>*/A.Thing fromA;
        B.Thing fromB;
    }

A search for `Z.Thing`, a namespace nothing declares, reaches neither — which rules out the other
way a name match could imitate a type match. And the stored types read directly carry `A.Thing` and
`B.Thing` respectively, so what the recipe matched on is on the record rather than inferred from the
fact that it matched.

So the attribution carries the compiler's answer. That matters most where the model is wrong: a
Kotlin value type recorded as a primitive, a Scala top type recorded as `java.lang.Object`, a Go
pointer recorded as its pointee. Each of those is a definite answer the model holds and recipes act
on — not an absence that a recipe papers over with a name.

## Not yet measured

**What any of it costs a running migration.** Everything here is measured against a compiler: what
the parse recorded, and what the relation answers about it. Nothing is measured against a recipe.
Forty files in `rewrite-java` and `rewrite-static-analysis` decide with `TypeUtils.isAssignableTo`
or `isOfType`, and more reach a type through `TypeMatcher`, `MethodMatcher` or `ChangeType`, so the
consumers exist — but which findings a given migration would feel, and whether the cost falls as a
missed edit or a duplicated analysis, is not established here. This document stops short of that
work, and it is the one measurement most likely to change how the rest reads.

Printing is the exception, and it is left alone because it is already covered: `RewriteTest` asserts
of every source in the project that parsing and printing it returns the original text, with a
failure message naming it a parser bug. Thousands of tests, none of them mine, and positive
evidence for the half of the thesis this document claims holds.

**What a faithful shape still hides.** The correspondence between each language's kinds and the
model's nodes is a documented judgement rather than a measurement, and more corpus is the work that
would raise the totals. Depth is no longer the limit: a nest is covered by declaring each of its
levels, since a component that is itself a declaration is compared in its own right.

## What configuration a parse runs under

Three of the six peers have a compiler flag that decides whether a reference type admits null,
and null is the largest group of differences in two columns. So which configuration a parse runs
under is not a detail: it decides what the language's own answer is, and therefore what counts as a
difference at all.

| | Settable by a caller | What a parse of a loose source gets |
|---|---|---|
| Java | classpath, **language level**, styles | the running JDK's level |
| Go | module path, go.mod, module root | the host `GOOS`/`GOARCH` |
| Kotlin | classpath, script options | the compiler's defaults |
| C# | assembly references | `NullableContextOptions.Disable`, no preprocessor symbols |
| TypeScript | max source size | `strict: false`, from the parser's pinned defaults |
| Python | language level | `ty`'s defaults, with attribution on |
| Scala | classpath, type cache, styles | source level `3.6-migration`, no `-Yexplicit-nulls` |

**Two of them honour a real project.** `SolutionParser` loads a `.csproj` through MSBuild, so
`<Nullable>enable</Nullable>` reaches the compilation; `TsConfigResolver` overlays a real project's
`tsconfig.json` over the pinned defaults. For those two the configuration is not unreachable — it
comes from the project rather than from the caller.

**Java and Python take a level from the caller.** `JavaParser.fromJavaVersion()` and `PythonParser.Builder.languageLevel` each accept one directly, rather than reading it from a project or a host. Neither takes a null strictness, and of the three languages that have such a flag — C#'s `#nullable`, TypeScript's `strict` and Scala's `-Yexplicit-nulls` — the first two are reachable only through a project and the third not at all.

**Two of them cannot be told at all.** `GolangParser` carries no build context, so `//go:build` is
evaluated against the host and a source the host excludes is parsed with no types (0 of 13
identifiers in the measured case). `ScalaCompilerBridge.configuredContext` sets the source level,
the language imports, the reporter, the output directory and the classpath, and takes nothing else
from its caller, so a project compiling under `-Yexplicit-nulls` is parsed as though it were not.
That flag changes whether `String` admits null at all — `ExplicitNullsAttributionTest` compiles the
same source twice to show the compiler's answer really does change, and that no parameter exists to
ask for it.

**And where a language has a strictness to get wrong, a loose source gets the permissive default.** That is what every
recipe test parses: a string with no project. So a recipe is tested against type semantics that can
differ from the ones it will meet in the repository it runs on — most sharply where a project turns
strictness on and the test did not.

### What that cost this measurement

The C# and TypeScript columns were first measured with the oracle under `strict`/nullable-enabled
while the model parsed under the permissive default, which reported a configuration mismatch as a
difference in the model. Re-measured under the configuration the model actually parses with, the
C# column fell from 146 facts to 72 and its null group from 92 to 18, and the TypeScript column
from 206 to 146 with its null group from 70 to 24. One hundred and thirty-four facts across the two
were the mismatch rather than the model. Those totals predate the widening of the fact vocabulary to
count shape and matcher facts, so they sit below the columns above.

The three columns that could not make that mistake are the three whose oracle *is* the model's own
configuration: Kotlin and Scala ask the same compiler instance that produced the tree, and Go's
generator uses `build.Default` exactly as the parser does. Where an oracle's configuration is a
choice, the choice has to be the model's; where it is the model's by construction, there is nothing
to get wrong. Python's remains a small residual: the model derives a `--python-version` for `ty`
from its language level and the generator passes none, so the two agree only while `ty`'s default
matches.

## The seven together

| | Sources | Facts differing | Sources agreeing | Oracle | Where it runs |
|---|---|---|---|---|---|
| Java (control) | 24 | 3 | 22 | `javax.lang.model.util.Types` | the same JVM |
| Go | 73 | 402 | 0 | `go/types` | a Go test |
| Kotlin | 40 | 355 | 0 | `AbstractTypeChecker` | the same JVM |
| Python | 17 | 227 | 0 | `ty` diagnostics | a subprocess |
| TypeScript | 21 | 204 | 1 | `isTypeAssignableTo` | node |
| Scala | 19 | 138 | 1 | `<:<` and `=:=` | a Scala test |
| C# | 27 | 130 | 4 | `ClassifyConversion`, diagnostics | .NET |

The counts are not comparable as sizes — a column with more sources, or more declarations per
source, produces more facts — but three things hold across all of them.

**No column needs a consequence outside the same four**, and three of the four are in every column.
Identity collapse, a Java rule firing where the language rejects it, and a peer relation with no
Java edge appear in all six — C#'s instance of the second is its null group rather than its
assignability, which runs entirely the other way. Scope unmodelled is Go's alone, two facts, and Go
is therefore the only column showing all four. Four shapes across six peers with no remainder is
what makes this one mechanism rather than a list of defects.

**Null is the largest single group in two of the six peers** — Go 200 and Kotlin 152 — and small in the other three for a reason worth separating. Scala keeps `Null` below `AnyRef` exactly as Java does, so Java's rule is Scala's. C# and TypeScript parse a loose source with their null strictness off, where the language itself admits null into a reference type, so there is little for the model to get wrong. Where a language's rule is Java's, or where the configuration in force makes it Java's, the model is right; where it differs, the model is wrong by the whole of the difference.

**A function type is one type in three columns.** Go maps one to a `JavaType.Method` with no owner
and no name; TypeScript's are mutually assignable; Python's `Callable`s collapse together. Three
languages arrived at the same place independently, which is what a missing representation looks like
from several directions at once.

One asymmetry is worth keeping in view: **the model is too loose in some columns and too strict in
others for the same reason.** Java's array covariance fires on a Go slice, which is invariant, and
fails to fire on a TypeScript array, which is covariant. The rule never changed. Only the container
the mapper chose did.

And the losses do not all run one way. In twenty-nine facts across five peers the model draws a
distinction the language does not — TypeScript 14, Python 7, Go 5, Kotlin 2, Scala 1, with C# the
only column free of them. The causes differ: TypeScript's types are structural and Python's are
gradual where the model is nominal, Go's `byte` and `uint8` are one type the model stores as two,
and Scala's `String | Null` is a union it splits. This is the mirror of the looseness above rather
than an exception to it, and the same absent origin explains both.

## Fixed while measuring

Two parser bugs, found because the corpus needed a multi-package Go parse and could not get one.

A sibling package's types came out `Unknown` whenever the module root was not the parse root. The
import path is derived from a source's path relative to the module root, and the parse was handing
over a path relative to the parse root instead. Every `goProject` fixture hit it.

The second only showed on Windows. The deriving code splits on a slash, and the path arrived
carrying this platform's separator. So every Windows parse of a multi-package module lost its
types, silently.

Two measurement bugs mattered as much, and they ran the other way: a parser bug understates the
model, while a harness bug flatters it. The C# and Python generators classified each language's
built-in scalars as `primitive`, which is Java's split and neither language's own — `System.Int32`
is a struct deriving from `System.Object` and carrying members, and Python's `int` is a class with
methods. The oracle was writing the model's own answer into the expected result and conceding the
divergence the corpus exists to measure; correcting it is where those two columns' shape facts came
from. Separately a Java control source did not compile, so the control was measuring a parse of
code javac would have rejected. The control is the column everything else is read against, which
makes it the one that has to be right.
