# Our type system answers in Java, for every language

## What I measured

Every language we parse — Go, Kotlin, C#, TypeScript, Python, Scala — is attributed with the type
model we wrote for Java. I asked that model the same questions each language's own compiler answers,
over 227 source files, and compared.

Java against `javac`: **3 disagreements across 23 files.** Same harness, same questions, the other
six languages: **61 to 383 disagreements each.**

## Why it matters

Recipes are built out of relational answers. Can this value go where that one is wanted. Are these
two the same type. Does this pattern match that method. A recipe is exactly as correct as the answers
it gets.

For the six peers, those answers are Java's:

| | our answer | the language |
|---|---|---|
| can a Kotlin `String?` go where a `String` is wanted? | yes | no |
| is `nil` a value of a Go struct? | yes | no |
| is a Scala `Int` a type with members? | no | yes |

The directions matter. The first two are answers we give too freely; the third is one we withhold.
Both happen, so there is no single dial to turn.

## Why we can't just fix them

A type in our model does not record which language it came from. One set of rules therefore serves
all seven languages. Making Kotlin's nullability correct means changing the rule Java depends on —
and the Java control column is the proof that Java currently depends on it and gets it right.

There is no version of this where we patch six languages into correctness one bug at a time. The
answers are wrong because of where the information goes, not because anyone made a mistake: Kotlin's
`?` is parsed and kept, which is why the source prints back perfectly, and then dropped at the door
of the type system where the rules live.

## What it costs today

Mostly not broken migrations. It is duplicated work.

We already ship `rewrite-nullability` — a path-sensitive null-flow analysis that recovers Kotlin's
nullability by reading punctuation (`?.`, `!!`, `?:`) because the type model throws it away. That is
a real library, built and maintained, doing work the type model could have made unnecessary. Every
future capability that needs genuine semantics pays that cost again.

## The decision in front of us

Three options, in increasing cost:

1. **Accept it.** Document the limits per language and be explicit with customers about which
   recipes are trustworthy where. Cheapest, and the exposure grows with every language we add.
2. **Give types an origin.** Record the language on the type and dispatch rules accordingly. Touches
   the core model and everything built on it.
3. **Per-language relations.** Each language supplies its own rules and the model asks the right one.
   Most correct, largest change.

I am not arguing for one of these. The measurement is what I can offer; which to fund is the call I
need from you.

---

*Backing evidence: `doc/type-conformance.md`, and seven test suites that compare our answers against
`go/types`, Kotlin's `AbstractTypeChecker`, Roslyn, the TypeScript checker, `ty`, scalac and javac.
Those suites fail by design — the failures are the findings.*
