# Our semantic model answers in Java, for every language built on it

## What I measured

Nine languages in this repository are built on the semantic model we wrote for Java, and more are
built on it outside — PHP and COBOL among them. Data formats are the exception: JSON, YAML, XML,
TOML, HCL, properties and protobuf have their own models and no `JavaType` anywhere, so none of
this touches them.

I took six of the languages — Go, Kotlin, C#, TypeScript, Python, Scala — and asked our model the
same questions each one's own compiler answers. Java went through the same harness as a control:
227 source files in all.

Java against `javac`: **3 disagreements across 24 files.** The other six: **138 to 402 each.**

And the six are the easy ones. They all have nominal types, interfaces and generics, which is what
Java's model was built around. COBOL has PICTURE clauses, packed decimal, and fields aliased over
each other with REDEFINES. I would not expect the fit to improve further out.

## Why it matters

Recipes are built out of relational answers. Can this value go where that one is wanted? Are these
two the same type? Does this pattern match that method? A recipe is exactly as correct as the
answers it gets.

For the six peers, those answers are Java's:

| | our answer | the language |
|---|---|---|
| can a Kotlin `String?` go where a `String` is wanted? | yes | no |
| does Go's `[]Dog` convert to `[]Animal`? | yes, arrays are covariant | no, slices are invariant |
| does C#'s `IProducer<Dog>` convert to `IProducer<Animal>`? | no, generics are invariant | yes, `out P` makes it covariant |
| can `(s: string) => Promise<number>` go where `() => number` is wanted? | yes, every function type is one type to us | no |
| can code outside a Go package satisfy an interface with an unexported method? | yes | no |
| does a Go type with the right methods satisfy an interface? | no, it declares no supertype | yes |
| does `class Bounded<T>(val held: T)` have a member named `held`? | no | yes |
| is a C# `int` a struct deriving from `System.Object`? | no, we store a primitive | yes |
| does a pattern for `scala.Any` find a Scala `Any`? | no, only `java.lang.Object` does | yes |
| can a Scala `Int` go where an `AnyRef` is wanted? | yes | no, `Int` is below `Any` but not `AnyRef` |

I picked those to show the range rather than the worst of it. The counts are a minimum because we
only catch a difference if one of our sources asks that question. This means the numbers climb as we
add code. Nothing pushes them the other way — a harness bug would show up in Java, and Java comes
back with three.

## Why we can't fix these one at a time

Our syntax model captures every node of syntax in a source file, but our semantic model is Java's.
As a consequence, we lose the semantics of every other language — sometimes ours happen to match
theirs and sometimes we conflict outright.

Kotlin's `?` shows an example of where the loss happens. We parse it into the tree, which is why the
source prints back out exactly as written. Then we drop it at the door of the type system, where the
rules live.

A type in our model does not record which language it came from, so a rule cannot tell one language
from another. Make Kotlin's nullability correct and you change the rule Java relies on. The control
column proves Java relies on it and gets it right today.

No single fix makes one semantic model correct for every language that shares it.

## What it costs today

One cost I can show you is duplicated work. Our users have been focused on migrations, and
migrations have proven time and again that they can be made to succeed through changes to the
syntax model alone. That is why none of this has bitten yet.

It stops working when the question changes. "Rename this method" is a question about shape. "Find
everywhere a null can reach" is a question about meaning, and the second kind is what gets asked
for next — null-safety, dataflow, anything security-adjacent. We have run into that at least once
already. Rather than extend the type model, we built a second analysis beside it.

`rewrite-nullability` reads Kotlin call sites to work out whether a Java method can return null. It
looks for `?.`, `!!` and `?:` in the source, because the type model does not carry the nullability
the Kotlin compiler had already worked out. We maintain that to recover something we parsed and
threw away, and every capability of that kind pays the same again.

## The decision in front of us

Two options:

1. **Accept it.** Say plainly that the losslessness is in the syntax and not the semantics,
   document what each language's types can and cannot answer, and tell users which recipes they
   can trust where. It is the cheapest thing to do today and the most expensive to keep doing,
   because every language we add widens the gap.

2. **Fix it.** Two parts, and both are needed.

   1. **Make the distinctions representable.** Some of these are not wrong rules but differences
      the model has nowhere to put — Kotlin's `String` and `String?` are one `JavaType`. Holding
      them means changing a fundamental public type, and there is no version of that which avoids
      the break.

   2. **Make the rules language-aware.** Elsewhere the types are already distinct and only the
      rule is wrong, as with Go's slices being invariant where Java's arrays are covariant. A
      language-supplied rule fixes those without touching the model, through the service construct
      we already use for `ImportService` and `ScopeService`.

The complexity is not new either way. A recipe author calling `isAssignableTo` on Kotlin code
today already gets a Java answer, and nothing in the result says so. The choice is not whether to
take on nine type systems, because we have them already. It is whether their differences are
written down somewhere a rule can reach.

The measurement is done. Which of these to fund is the call I need from you.

---

*Backing evidence: `doc/type-conformance.md`, and seven test suites that compare our answers against
`go/types`, Kotlin's `AbstractTypeChecker`, Roslyn, the TypeScript checker, `ty`, scalac and javac.
Those suites fail by design — the failures are the findings.*
