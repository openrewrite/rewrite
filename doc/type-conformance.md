# Type conformance against a language's own compiler

Every language OpenRewrite parses is attributed with the type model written for Java. This records
where that model's answers differ from the answers the language's own compiler gives, what each
difference would take to close, and how to measure the next language.

Seven languages are measured: the six peers, and Java itself as a control.

## The syntax model stretches; the semantic model does not

The two halves of the model are not in the same position, and the measurements separate them.

**The syntax model absorbs the peer grammars.** A grammar is a flexible thing to map, and `J` plus a
language's own `S`, `K` or `Py` nodes have proved able to hold what the peers write. The measurements
say so positively rather than by assumption: C# declares `Holder<T>` and `Holder<T, U>` as two types
under one name and instantiates one of them at `int`, both of which Java forbids outright, and the
model stores them as distinct parameterized types that Roslyn agrees are distinct. Nothing about
representing peer syntax is the problem, and that is the unsurprising half.

**The semantic model cannot be shared.** `JavaType` has thirteen kinds, none of which carries the
language a type came from, and the relation over them — `TypeUtils.isAssignableTo`, `isOfType`,
`MethodMatcher` — applies the rules of the Java Language Specification. A type records no origin, so
the node is the only thing a rule can key on, and **choosing a node is choosing its rules.** The
rules are not a layer over the model that could be swapped; they are what the model means.

### Erasure, as the worked example

Java erases generics and C# does not, and the consequence is visible from both directions in the
corpora.

Erasure is why Java has a raw type at all. `List` with no type argument is a type in Java, and the
JLS admits an unchecked conversion from it to `List<String>`, because at run time there is nothing
left to check. The Java control column measures exactly that and finds the model refusing it:

    raw->ofString — javac accepts it, the model rejects it
        from raw      Class java.util.List
        to   ofString Parameterized java.util.List<java.lang.String>

C# has no such type and no such conversion. A `List` with no type argument is an error, not a raw
type, because `List<int>` and `List<string>` are distinct at run time and no conversion between them
exists to admit. So the model carries a rule — unchecked conversion between a raw type and a
parameterized one — that is not merely wrong for C# but meaningless in it, keyed on a node a C# type
occupies. In the other direction, C# permits what Java's rules forbid: arity overloading under one
name, and a value type as a type argument. The model *stores* both faithfully. What it cannot do is
hold Java's erasure rules and C#'s reification rules at once, because a single relation over an
origin-less type has only one answer to give.

That is the shape of the whole finding. The representation stretches. The rules cannot.

### The four consequences

Every difference measured so far is one of four consequences of sharing the semantic model:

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
| Sources | 23 |
| Facts that differ | 3 — assignability 2, identity 1 |
| Sources that agree completely | 20 of 23 |
| Capabilities covered | 35 of 35 |
| Oracle | `javax.lang.model.util.Types` through a `JavacTask`, in the same process |

Three facts across 23 sources, against 1,058 across the peers' 196, is the evidence that the form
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
| Facts compared | 2,528 |
| Facts that differ | 383 |
| Sources with at least one difference | 72 of 73 |

Measured and **matching**: build-constraint selection, type-switch and assertion narrowing, alias
resolution, generic instantiation at differing type arguments, map invariance, and the nominal
distinctness of identically-shaped named types.

### What differs, by the change that would close it

**Go's basic types are reference types in the model — 200 facts.** `int` maps to a `JavaType.Class`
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
| Sources | 39 |
| Facts that differ | 251 — null 134, subtyping 81, resolution 22, identity 14 |
| Sources that agree completely | none |
| Capabilities covered | 47 of 50 |

Each source is compared over every pair of its declarations, in both directions for subtyping. A
member is reached by declaring a property from the member access, so the type the compiler resolved
it to is the property's type, and candidates that differ in type make the resolved type say which
one won — no scope walk is needed to compare resolution.

### What differs, by the change that would close it

**A non-null type admits null — 134 facts.** Every Kotlin type that is not marked nullable maps to a
`JavaType.Class` or `Parameterized`, so Java's rule that the null type sits below every reference
type admits `null` as a value of `String`, of `Array<Dog>`, of `List<String>`. Null safety is the
language's central guarantee and the model does not hold it. `JavaType` carries no nullability for a
rule to consult, so this cannot be closed by choosing a different node.

**Nullability is absent from identity — 14 facts.** `String` and `String?` are one
`JavaType.Class kotlin.String`; so are `Any` and `Any?`, and `Nothing` and `Nothing?`. The model
therefore accepts assigning a `String?` where a `String` is required, which is the assignment the
language exists to reject. Both the top and the bottom of the lattice are collapsed with their
nullable forms.

**`Nothing` is below nothing.** Kotlin's bottom type is uninhabited and below every type, `Int`
included. It maps to an ordinary class with no subtype edges, so every assignment from it is
rejected. This is the inverse of the null case, and the two are unrelated: Java has no bottom type
to lend — its null type is inhabited by one value and sits below reference types only — so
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
| Facts that differ | 74 — convertibility 40, null 18, resolution 12, identity 3, unattributed 1 |
| Sources that agree completely | 9 of 27 |
| Capabilities covered | 52 of 52 |

### What differs, by the change that would close it

**A type a `#nullable enable` region declares non-nullable admits null — 18 facts.** The same mechanism as Go and Kotlin: the type maps to a `JavaType.Class`, which carries no nullability, so Java's rule that the null type sits below every reference type admits null as a value of it. Only 18 because a parse of a loose source runs with the nullable context disabled, where C# itself admits null into a reference type, and the corpus asks under the configuration the model actually parsed with.

**Declaration-site variance is absent, and here it makes the model too strict — 38 facts.**
`Dog[]` converts to `IEnumerable<Animal>`, `List<Dog>` to `IEnumerable<Animal>`, `Dog[]` to
`IReadOnlyList<Dog>`, and the model rejects each. Go's variance difference ran the other way — Java's
array covariance firing where Go is invariant — and both come from the same absence: a variance a
rule could consult. Which direction it surfaces in depends only on whether a Java rule happens to
be keyed on the node the type landed on.

**A member's declaring type loses its type arguments — 12 facts.** `animalConsumer.Take` resolves to
`IConsumer<Animal>` for the compiler and to `IConsumer` for the model. A `MethodMatcher` naming the
instantiated interface cannot match, and one naming the raw interface matches every instantiation.

## Where TypeScript stands

The checker answers through `isTypeAssignableTo`, which is internal API reached through a cast —
nothing public answers it. It runs in node, so the TypeScript-side test records its answers in
goldens the Java side reads. TypeScript is structural and has no nominal identity, so the golden
records two types as the same type exactly when each is assignable to the other.

| | |
|---|---|
| Sources | 21 |
| Facts that differ | 157 — assignability 90, identity 27, null 26, resolution 14 |
| Sources that agree completely | 2 of 21 |
| Capabilities covered | 47 of 47 |

The model is wrong in both directions here, which no earlier column showed.

### What differs, by the change that would close it

**A type that does not include null admits null — 24 facts.** The parser pins `strict: false` for a
source with no project of its own, and under that setting TypeScript itself admits null into a
`string`, so the corpus asks under that configuration. The 24 that remain are where TypeScript
refuses null even so.

**Literal types are erased into the primitive they widen to — part of 33 identity facts.** `a` and
`string` are one `JavaType`, and so are `1` and `number`. Literal and singleton types are what
discriminated unions are built from, so a model that cannot hold them apart cannot hold apart the
members of any discriminated union either.

**Every function type is mutually assignable.** The model accepts `(s: string) => Promise<number>`
where `() => number` is required, and the reverse, so signatures differing in arity, parameter type,
optionality or return type are one type to it. Go showed the same thing from the other side: a
function type there maps to a `JavaType.Method` with no owner and no name.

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
assignability, an annotated `None` for nullability, an attribute access for resolution. That is the
question the language itself asks.

Each probe line annotates a fresh variable with a declaration's own annotation text rather than
assigning to the declaration, since assigning to it would narrow its type for every line that
follows and quietly corrupt every fact after the first.

| | |
|---|---|
| Sources | 17 |
| Facts that differ | 132 — assignability 54, null 52, identity 17, resolution 9 |
| Sources that agree completely | 9 of 27 |
| Capabilities covered | 52 of 52 |

### What differs, by the change that would close it

**A type that does not include None admits it — 52 facts, 50 of them in the one direction.** The fifth language to show the same
mechanism.

**Every `Callable` is one type — 12 identity facts and most of the assignability ones.** The model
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
| Facts that differ | 61 — assignability 37, resolution 13, null 6, identity 5 |
| Sources that agree completely | 7 of 19 |
| Capabilities covered | 55 of 55 |

The smallest count of the six peers, and the only peer column where sources agree completely. Scala runs on
the JVM and its type system coincides with Java's exactly where Java's rules are keyed: `Null` is
below `AnyRef`, classes are nominal, and generics erase.

### What differs, by the change that would close it

**Null is the one place the model is nearly right — 6 facts.** Without `-Yexplicit-nulls`, Scala
keeps `Null` below every reference type, so Java's rule is Scala's rule. The six that differ are
where Scala is narrower than that: a literal type and an `opaque type` do not admit null, and
neither does a singleton `object`.

**And one fact runs the other way, which no other column shows.** `String` and `String | Null` are
one type to the compiler and two to the model, so here the model is *more* precise than the
language. Every other difference in all six peer columns is the model being less precise.

**Literal types are erased into the primitive they widen to.** `a` and `String` are one
`JavaType`, as are `1` and `Int`, exactly as in TypeScript — and the assignability that follows:
`widened->literal` and `anInt->numericLiteral` are accepted where the compiler refuses them.

**A type argument is sometimes not consulted.** `List[String]` is held assignable to `Seq[Int]`.

## Where the parse itself is wrong

Every fact above is an answer the relation gives. A smaller group is different: the compiler finds a
member and the stored type has none of it, or the stored type has one the compiler does not. No
predicate is involved in either, so these are the parse's own defects, and they were separated by
asking which side of each resolution divergence held the member.

| | Member absent from the stored type | Member the compiler does not have | Nothing stored at all |
|---|---|---|---|
| Java (control) | 0 | 0 | 0 |
| Go | 19 | 2 | 0 |
| Kotlin | 21 | 0 | 0 |
| TypeScript | 14 | 0 | 0 |
| C# | 5 | 0 | 2 |
| Scala | 3 | 0 | 0 |
| Python | 0 | 0 | 0 |

Sixty-four facts, which had been counted among the relation's. The control column scoring zero is
what makes the attribution safe: the shape is not an artifact of how the question is asked. Python
scoring zero is a result in its own right.

Each group was then checked against what the parse actually stored, rather than inferred from the
divergence, and they have three different causes.

**A member the mapper never records — TypeScript 14, Kotlin 21.** These are ordinary defects, fixable
where they are. TypeScript's `interface Producer<out P> { produce(): P }` is stored as a
`Parameterized` over a `Class Producer` whose `methods` list is empty, so nothing reaches `produce`
by name. Kotlin's `class Bounded<T>(val held: T)` stores a class whose `members` list is empty,
while a property declared in the class body is recorded correctly — so it is the primary
constructor's properties specifically that are dropped.

**A node with nowhere to put one — C# 5, Scala 3.** These cannot be fixed in a mapper, and the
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
holds an element type and nothing else.

**Scope the model does not carry — Go 2.** `allowed.secret` is reachable on the model where Go
forbids it, because an unexported interface method is unexported, and nothing in the stored type
records the package that decides it. The model does not fail to find a member here; it invents
access the language refuses.

Go's 19 are listed with the first group but belong with neither: they are members promoted through
embedding, which is the case that needs members to flow along an edge assignability must not follow,
and is treated under Go's own column.

## The separation: which phase owns each fact

A predicate's answer cannot say by itself whether the relation applied a rule the language does not
have, or whether it was asked about a type the parse never recorded properly. So every declaration's
shape — its kind, its arity, and its nullability where the language has one — is now compared
without a predicate, in each language's own vocabulary against an explicit correspondence to the
model's nodes. Every predicate divergence then carries whether its operands were stored faithfully.

| | Wrong kind stored | Rested on an unfaithful type | **Rested on a faithful type** | Member dropped or invented | Total |
|---|---|---|---|---|---|
| Java (control) | 0 | 0 | **3** | 0 | 3 |
| Go | 16 | 20 | **329** | 34 | 399 |
| Kotlin | 34 | 51 | **178** | 22 | 285 |
| TypeScript | 30 | 79 | **64** | 14 | 187 |
| Python | 18 | 55 | **68** | 0 | 141 |
| Scala | 32 | 37 | **11** | 12 | 92 |
| C# | 14 | 38 | **23** | 6 | 81 |
| | 144 | 280 | **673** | 88 | 1,185 |

**Every count here is a lower bound.** A fact exists only where a source asks for it, and a shape
difference registers only where the vocabulary has a word for it: this one carries kind, arity and
nullability, so a wrong element type, a channel's direction, a variance annotation or a refinement
passes unseen. A richer corpus and a richer vocabulary would both raise every column. The one thing
that could inflate a count instead is an error in the harness, and the control bounds that at three
facts across twenty-three sources with no shape difference at all.

**Faithful means the parse reached the node intended for the construct**, not that nothing was lost
inside it. The model has one array node for a Go slice and a Go array, so a source mixing them is
faithful by this test and collapsed by its identity facts instead.

So the 673 carries two bounds in opposite directions, and they answer different questions. As a
share of these 1,193 facts it is an upper bound, because a type with the right kind and lossy
insides is counted faithful and its divergence charged to the relation when the parse may deserve
it. As a count of the irreducible itself it is a lower bound, because the corpus and the vocabulary
only reach so far. The number to expect from more work is larger, not smaller.

**673 facts rest on a type the parse recorded faithfully and are still answered wrongly.** No fix to
a mapper reaches them: the parse did its job, and the rule attached to the node it correctly chose is
Java's. That is the number the argument rests on, and the control column is what makes it readable —
Java's own three facts are in the same bucket, which is correct, because for Java the rule is Java's
and the three are ordinary defects in applying it.

**The columns divide into two kinds, which the totals had hidden.** Go's divergences are
overwhelmingly rules applied to faithfully stored types: 329 of 399. Scala's are overwhelmingly types
that could not be stored at all: 11 faithful against 69 shape-or-unfaithful. TypeScript and C# sit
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

`TypeUtils` answers questions, but a recipe reaches a type or a method through a pattern — a
`TypeMatcher`, which is what `FindTypes` and `ChangeType` are built on, or a `MethodMatcher`. The
pattern is a fully qualified name, and the author writes it after reading the language, not after
reading the model. So the question is whether a pattern built from the compiler's own name reaches
what the parse stored. This is the one question with no compiler to disagree with: the oracle is the
compiler's names, and the claim under test is that a pattern written from them arrives.

| | `TypeMatcher` reaches nothing | `MethodMatcher` reaches nothing |
|---|---|---|
| Java (control) | **0**, over 25 sources | **0** |
| Go | **0**, over 79% of declarations | **0** |
| Scala | 11 | 2 |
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

That is a convenience for Java — a pattern can say `String` rather than `java.lang.String` — applied
unconditionally. A type that genuinely has no package and is named `Readable`, `Iterable`,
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
| C# | 2 | 0 |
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

Two questions run through this document and it is easy to let the second answer the first.

**Did the parse record what the compiler said?** That is a question about the parse, and it is
answered by the parse. Kotlin's `String?` and `String` are given the same `JavaType`; the
information was available — it is in the tree as a `J.NullableType` — and it was not put in the
type. A Go pointer's pointee-ness is recorded and its pointer-ness is not. A property declared in a
Kotlin primary constructor is left out of its class's member table. Each of those is a finding about
the parse, complete without reference to anything downstream.

**Who pays for it, and how?** That is what the recipe probes answer, and the answer is not whether
the finding is real. Where a consumer can re-derive the information from the syntax, the cost is a
duplicated analysis; where it cannot, the cost is a missing or wrong edit. Both are costs.

The earlier sections slid from the second answer to the first — treating a defect a recipe routed
around as a defect that did not matter. It does matter, and the cost is often the larger one.
`rewrite-nullability` is the clearest case: a path-sensitive null-flow analysis, a per-symbol
nullability boundary model, and a recipe that reads `?.`, `!!`, `?:` and null comparisons to infer
what a Kotlin type already said and the model did not keep. That library exists because the parse
dropped nullability at the boundary into the type system. Nothing in it is a wrong edit, and all of
it is work the type model could have made unnecessary.

So the parse findings stand on their own, and the recipe probes bound one specific claim — that a
user's migration breaks today — rather than the findings themselves. The two should be read in that
order, and the summary tables above should not be read as a count of wrong edits, which they never
were.

## What a recipe does with the answer, and what that calibrates

Every measurement above compares an answer the relation gives. A recipe is what consumes those
answers, and whether a wrong answer reaches a user depends on which path the recipe takes.

**This section is thin on purpose and should be read as a bound rather than a survey.** Six findings
were probed with four recipes, against the fourteen hundred facts above. Its value is not the
findings it produced but the one claim it bounds: that a user's migration breaks today. It bounds
nothing else, and in particular it does not bound the parse findings, which stand whether or not a
consumer can route around them.

What it establishes is worth having anyway. Four of the six probes contradicted what the facts had
led me to expect, one of them retracting a finding already committed, and the pattern in those
contradictions is the taxonomy the rest of this section describes. It also settles a question the
whole document rests on — whether the attribution is the compiler's answer or a plausible guess —
which no amount of further fact-collection could have settled.

**What it does not cover is the largest group.** Every probe here took the identity path, which
holds 391 facts. The subtyping relation holds 903, and forty files in `rewrite-java` and
`rewrite-static-analysis` decide with `isAssignableTo` or `isOfType`, so consumers exist. One
attempt to probe that path was inconclusive for a reason unrelated to types, and nothing has
reached it since. A recipe on that path, firing on a peer language, is the single measurement that
would most change this section — in either direction.

**The matcher's own defect reaches no recipe tried.** `TypeMatcher.matches(JavaType)` is wrong about
an unqualified name `java.lang` also uses, and that is a real behaviour of a public API. But
`ChangeType` compares qualified names itself and renames both an unpackaged `Readable` and every
reference to it; `FindTypes`, which does construct a `TypeMatcher`, does not rely on it for a
reference whose type it can compare directly, and marks the same type. So that defect is the
matcher's and not yet any recipe's. It is recorded here because a finding whose consequence could
not be produced should say so: a wrong answer from an API the corpus asks directly is a fair
measurement, and it is still not evidence that a migration breaks.

That `ChangeType` passed there says nothing about its robustness, and it would be easy to read it
that way. The source was attributed correctly — the Java column has no shape or member divergence
at all — so the only defect in play was the pattern parser, which `ChangeType` does not use. Asked
where the attribution itself is wrong, it fails exactly as a search does:

| recipe | attribution | result |
|---|---|---|
| `ChangeType("kotlin.Byte", "kotlin.Short")` | a value type stored as `Primitive` | **no change** |
| `ChangeType("kotlin.String", "kotlin.CharSequence")` | faithful | renamed |
| `ChangeType("Bounded", "Carrier")` | the class faithful, its members dropped | renamed |

So **"incorrect attribution" is not one thing**, and a recipe breaks on the part of a type it
consumes rather than on the rest. A rename needs a type's identity, so a value type recorded as a
primitive defeats it; the same rename succeeds on a class whose members were dropped, because a
rename never asks for members. Which of the 1,258 facts a user feels therefore depends on which
recipe they run, and no fact can be read as a consequence on its own.

**The `Primitive` node's defect reaches the user.** A search for a Kotlin value type finds nothing,
and finds nothing by either name — not by `kotlin.Byte`, which is what the language calls it, and
not by `byte`, which is what the parse stored:

| recipe | source | result |
|---|---|---|
| `FindTypes("kotlin.Byte")` | `val aByte: Byte = 1` | nothing found |
| `FindTypes("byte")` | the same | nothing found |
| `FindTypes("kotlin.String")` | `val aString: String = ""` | found |

The cause is the node and not the name: `JavaType.Primitive` is an enum constant with no qualified
name for a search to compare, so no spelling reaches it. A reference type in the same source is
found, which is what makes the emptiness about the kind of type rather than about the recipe or the
parse. A recipe searching Kotlin for `Byte`, `Int` or `Long` reports no results, and a reader cannot
tell that from a codebase which genuinely uses none — the failure is not a wrong answer but an empty
one.

### Two kinds of defect, by how far they travel

Pairing a third finding with a recipe that should consume it produced the generalisation the first
two only hinted at. Kotlin drops the properties a primary constructor declares, so
`class Bounded<T>(val held: T)` is stored with an empty member list — confirmed by reading the table
directly. A field search over that class **finds the property anyway**:

| recipe | source | member table | result |
|---|---|---|---|
| `FindFields("Bounded", "held")` | `class Bounded<T>(val held: T)` | empty | found |
| `FindFields("Holder", "held")` | `class Holder { val held: String }` | holds `held` | found |

The recipe walks the syntax and asks each node for its own type. It never reads
`JavaType.FullyQualified.getMembers()`, which is the table the defect emptied, so the two cases are
indistinguishable to it.

That sorts the measurements by reach, and the sort is not even:

- **A wrong type on a node travels.** A Kotlin value type recorded as a `JavaType.Primitive` defeats
  every recipe that matches on it — `FindTypes` finds nothing by either name, and `ChangeType`
  renames nothing. The node is what a recipe matches against, so there is nowhere for it to recover
  the right answer from.
- **A wrong table reaches only what cannot re-derive it.** Members and components can be read off
  the tree, and a recipe that reads them off the tree is unaffected. One that cannot is affected,
  and an inherited member is the case that cannot: the subclass's own body holds no node for it, so
  `FindInheritedFields` walks the supertype chain and reads each ancestor's member table.

| recipe | what it consults | inherited from a primary constructor | from a class body |
|---|---|---|---|
| `FindFields` | the tree | found | found |
| `FindInheritedFields` | the member table | **nothing** | found |

So every group of facts here can reach a user, and which group reaches which recipe is the thing to
know. The shape and predicate facts are about the type on a node, so any recipe matching on that
node feels them. The member and component facts are about tables, so a recipe feels them exactly
when it asks a question syntax cannot answer — inheritance, resolution through a hierarchy, anything
that needs the model to have remembered something the file does not repeat. That is a reason to
report the groups separately rather than to sum them, and a reason not to read any single fact as a
consequence without naming the recipe.

### The two remaining findings, probed

**Scala's top type answers to Java's name, which is the only false positive here.**

| recipe | result |
|---|---|
| `FindTypes("scala.Any")` | nothing |
| `FindTypes("java.lang.Object")` | marks `val anAny: Any = 1` |
| `FindTypes("scala.Int")` | nothing |
| `FindTypes("java.lang.String")` | marks the string |

Every other finding in this document costs an edit that does not happen. This one can cost an edit
that should not: a migration written for `java.lang.Object` and run over a Scala file reaches
declarations whose author wrote `Any`, and whose recipe's author never meant to touch Scala at all.
A value class behaves as Kotlin's does and is unreachable by any name.

**C# turned out to have no finding here at all, and the probe is what established that.** The
conformance column reported a nested generic stored as `Unknown`, and a search for the type reached
it anyway and marked both levels. Two readings disagreeing about one piece of source is not a
plausible model defect, so the LST was read directly:

    VARIABLE nested type=Parameterized System.Collections.Generic.List<...List<int>>

The variable is attributed correctly. The `Unknown` came from the corpus: that source carried
`using System;` and not `using System.Collections.Generic;`, so `List` was genuinely unresolvable
and `Unknown` was the right answer. Roslyn reported an error type that still has an arity, the model
reported nothing, and the divergence said something about my source rather than about either side.

So that finding was false, and it had been committed before the recipe probe contradicted it.
Correcting it removes two shape facts and two component facts from the C# column.

Only the Java generator asserted that its sources compile, which is the hole this went through. The
C#, TypeScript and Scala generators now assert it too, and their corpora are clean — so no other
finding here rests on a source that does not compile. Go's generator type-checks already, and
Python has no compiler to ask.

**A Go pointer and its pointee are one thing to a recipe.** The
column reports that a pointer holds no component, since the model stores the pointee's class
directly. A search for the value's name marks both declarations, and marks the pointer twice:

    var aValue   /*~~>*/Store
    var aPointer /*~~>*/*/*~~>*/Store

That costs more in Go than losing a component sounds. A `*Store` and a `Store` have different method
sets — only the pointer carries pointer-receiver methods — and only the pointer admits nil. A
migration written for one reaches the other, and a recipe counting occurrences counts the pointer
twice.

Whether that costs anything depends on the recipe. A rename is unaffected and correct:
`ChangeType` on `Store` rewrites `*Store` to `*Vault` too, which is what a rename must do. The cost
falls only on a recipe whose correctness turns on the distinction, and none has been run here. The
one probed finding that does cost an unwanted edit is Scala's top type answering to
`java.lang.Object`.

That is the edit phase as measured: four recipes against six findings, in fourteen paired cases.
The lesson is the pairing rather than any count. A defect matters when a recipe consumes the part of
the type that holds it; the same defect is invisible to one that does not; in two cases the defect
hands a recipe an edit it should not make; and in one case running the recipe showed there was no
defect to begin with.
**Printing is left alone deliberately, and that is a result rather than a gap.** `RewriteTest`
asserts of every source in the project that parsing and printing it returns the original text, with
a failure message naming it a parser bug. That makes printing the most heavily tested of the three
phases, by thousands of tests none of which are mine, and it is positive evidence for the half of
the thesis this document claims holds: the syntax model carries what the peers write. Kotlin's
`String?` is the case in point — the `?` round-trips exactly, through a `J.NullableType` the type
system cannot see.

### Whether the attribution is real

Everything above rests on the model having recorded a type — the conformance facts because they ask
it, and the recipe results because recipes act on it. If a mapper resolved a reference by matching
its simple name against something in scope, instead of taking what the compiler resolved, then the
attribution would be a plausible guess and both sets of results would be measuring the guess.

Two distinct types sharing a simple name separates the two, because a name lookup cannot tell them
apart:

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

### Which code shapes a user would actually feel

A wrong answer is not the same as a cost, and the probes separate them. Three shapes have a
demonstrated cost, one was argued down, and the ordering is not the one the fact counts suggest.

**A Kotlin declaration of a numeric or `Unit` type, with any type-targeted recipe.** `val n: Int`,
`Byte`, `Long`, `Unit` — the most ordinary thing in a Kotlin file. `FindTypes("kotlin.Int")` reaches
nothing and `ChangeType("kotlin.Byte", "kotlin.Short")` changes nothing, by either the language's
name or the stored one. A migration over such a codebase reports success and silently skips every
one of them, and a reader cannot tell that from a codebase which needed no change. This is the
clearest cost here: ubiquitous shape, silent failure.

**A Kotlin property declared in a primary constructor, inherited, with a recipe that resolves
members through a hierarchy.** `class Base(val held: X)` with a subclass is a common idiom.
`FindInheritedFields` returns nothing for it and returns the property when the same declaration sits
in the class body. A recipe reading members off the tree is unaffected, so the cost depends on the
recipe asking something syntax cannot answer.

**A Scala `Any` in a repository that also holds Java, with a recipe targeting
`java.lang.Object`.** The precondition is narrower than the other two, and the failure is the worse
kind: `FindTypes("java.lang.Object")` marks declarations whose author wrote `Any`, in a language the
recipe's author may never have considered. Every other cost here is an edit that does not happen;
this is an edit that should not.

**A Go pointer beside its pointee was argued down.** A search reaches both, and that reads as a
false positive until the rename is tried: `ChangeType` on `Store` correctly rewrites `*Store` too,
because renaming a type must rewrite pointer uses of it. The collapse costs a user only where a
recipe's correctness turns on the distinction — a nil check that is valid only for the pointer, a
migration valid only by value — and no such recipe has been run here. The defect in what the model
can say is real; the cost is not demonstrated.

The ordering is worth noticing. Null is the largest group of facts in three columns — Go 200,
Kotlin 134, Python 52 — and none of it produced a demonstrated cost. The three that did come from
small groups: how a type is named, and whether a member was recorded. Counting facts does not rank
them, and nothing short of running a recipe did.

### Which facts could reach a recipe at all

A total is the wrong summary of this work, and the reason is structural rather than a matter of
luck. A fact is a wrong answer from some API, and whether a user ever feels it depends on whether
recipes ask that API. Sorting the facts by which one they are about:

| what the fact is about | facts | which recipes could feel it |
|---|---|---|
| identity and name | 391 | any type-matched recipe — `FindTypes`, `ChangeType`, the matchers |
| the subtyping predicate | 903 | only a recipe that reasons about assignability |
| member tables | 109 | only a recipe resolving through a hierarchy |

| | identity and name | subtyping predicate | member tables |
|---|---|---|---|
| Java (control) | 1 | 2 | 0 |
| Go | 43 | 322 | 37 |
| Kotlin | 91 | 236 | 28 |
| Scala | 82 | 43 | 13 |
| TypeScript | 66 | 117 | 21 |
| Python | 63 | 125 | 4 |
| C# | 45 | 58 | 6 |

**All three demonstrated costs come from the first row.** How a type is named is what `TypeMatcher`,
`MethodMatcher`, `ChangeType` and `FindTypes` all consult, so a wrong name there is felt by the
most ordinary recipes there are.

**The largest row is the one almost nothing asks of the relation** — though not the one nothing
needs. `TypeUtils.isAssignableTo` and `isOfType` are public and a recipe may call them, but few do,
and that is why Go's 200 nil facts and Kotlin's 134 produced no demonstrated wrong edit. What a
consumer that needs those semantics does instead is rebuild them from the syntax, which
`rewrite-nullability` does at the scale of a product. So this row's cost is not a wrong edit but a
duplicated analysis, and it is the strongest evidence for the argument about the model while being
the weakest about what a migration would do today.

**The smallest row is felt exactly when syntax cannot answer**, which is what the inherited-member
case showed.

So the reading to avoid is that there are a thousand-odd problems of equal weight. There is one
mechanism, measured many times over, and a partition of its consequences by which API carries them.
The first row is where a user is reached, the second is where the argument is strongest, and they
are not the same facts.

### Where Kotlin's nullability actually lives

The thesis of this document is visible in one measurement. Two Kotlin declarations, parsed:

    val nonNull: String = ""     JavaType = kotlin.String   type tree node = Identifier
    val nullable: String? = null JavaType = kotlin.String   type tree node = NullableType

**The same `JavaType` for both. The distinction lives entirely in the syntax node.** It is not lost
in the parse — it is parsed, kept in the tree as a `J.NullableType`, and then dropped at the
boundary into the type system, which is where the rules are. That is a sharper statement than the
model being unable to represent nullability, and a better one: the information is present and the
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

## Not yet measured

**The subtyping path, through a recipe.** Four recipes have been run against six findings, all of
them on the identity path. The subtyping relation holds the larger share of the facts and has forty
consumer files, and one attempt to probe it was inconclusive for a reason unrelated to types. That
measurement is the one most likely to change the picture. Nothing checks the other direction either
— that a tree a recipe produces still prints as source the compiler accepts, which is where a wrong
answer would become a broken file rather than an empty result.

**What a faithful shape still hides.** The correspondence between each language's kinds and the
model's nodes is a documented judgement rather than a measurement, and more corpus is the work that
would raise the totals. Depth is no longer the limit: a nest is covered by declaring each of its
levels, since a component that is itself a declaration is compared in its own right.

## What configuration a parse runs under

Three of the six peers have a compiler flag that decides whether a reference type admits null,
and null is the largest group of differences in three columns. So which configuration a parse runs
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

**Java is the only one whose level a caller sets.** `JavaParser.fromJavaVersion()` takes a language level, which is the one configuration any of the seven accepts from the caller rather than from a project or a host. It is also the one language with no null strictness to be told about.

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
were the mismatch rather than the model.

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
| Java (control) | 23 | 3 | 20 | `javax.lang.model.util.Types` | the same JVM |
| Go | 73 | 383 | 1 | `go/types` | a Go test |
| Kotlin | 39 | 251 | 0 | `AbstractTypeChecker` | the same JVM |
| TypeScript | 21 | 157 | 2 | `isTypeAssignableTo` | node |
| Python | 17 | 132 | 0 | `ty` diagnostics | a subprocess |
| C# | 27 | 74 | 9 | `ClassifyConversion`, diagnostics | .NET |
| Scala | 19 | 61 | 7 | `<:<` and `=:=` | a Scala test |

The counts are not comparable as sizes — a column with more sources, or more declarations per
source, produces more facts — but three things hold across all of them.

**Every column shows the same four consequences, and no column shows a fifth.** Identity collapse,
a Java rule firing where the language rejects it, a peer relation with no Java edge, and scope
unmodelled. That is what makes this one mechanism rather than a list of defects: six peers, four
shapes, no remainder.

**Null is the largest single group in three of the six peers** — Go 200, Kotlin 134, Python 52 — and small in the other three for a reason worth separating. Scala keeps `Null` below `AnyRef` exactly as Java does, so Java's rule is Scala's. C# and TypeScript parse a loose source with their null strictness off, where the language itself admits null into a reference type, so there is little for the model to get wrong. Where a language's rule is Java's, or where the configuration in force makes it Java's, the model is right; where it differs, the model is wrong by the whole of the difference.

**A function type is one type in three columns.** Go maps one to a `JavaType.Method` with no owner
and no name; TypeScript's are mutually assignable; Python's `Callable`s collapse together. Three
languages arrived at the same place independently, which is what a missing representation looks like
from several directions at once.

One asymmetry is worth keeping in view: **the model is too loose in some columns and too strict in
others for the same reason.** Java's array covariance fires on a Go slice, which is invariant, and
fails to fire on a TypeScript array, which is covariant. The rule never changed. Only the container
the mapper chose did.

And one fact runs against the grain, in Scala alone: `String` and `String | Null` are one type to
the compiler and two to the model, so there the model is *more* precise than the language. It is the
only such fact in all six peer columns.

## Fixed while measuring

A sibling package's types resolved to `Unknown` whenever the module root was not the parse root, and
on Windows for every multi-package module. An import path is derived from a source's path relative
to the module root, and the parse passed a path relative to the parse root, carrying this platform's
separator where the deriving code splits on a slash. Every `goProject` fixture hit the first; every
Windows parse of a multi-package module hit the second.
