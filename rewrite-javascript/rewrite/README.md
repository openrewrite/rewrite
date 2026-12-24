<p align="center" style="margin-top: 3rem;"><img src="https://github.com/openrewrite/rewrite/raw/main/doc/logo-oss.png" width="300px" alt="OpenRewrite Logo"></p>

Greetings!

The OpenRewrite project is a mass refactoring ecosystem designed to eliminate technical debt across an engineering organization. Full documentation and information is available at [OpenRewrite](https://docs.openrewrite.org/).

This project contains the LST models as well as the runtime required to execute OpenRewrite recipes.

### How to install

```
npm i -D @openrewrite/rewrite
```

### Unwrapping parentheses while preserving trivia

`Expression.unwrap(expr)` from `@openrewrite/rewrite/java` returns the innermost expression.
`Expression.unwrapWithSpace(expr)` also returns the spaces surrounding it:

```ts
import {Expression} from '@openrewrite/rewrite/java';

const {expr, prefix, after} = Expression.unwrapWithSpace(expression);
const replacement = {...expr, prefix};
```

`expr` is the original inner node. `prefix` combines the parentheses' prefixes from outer to inner,
including `expr.prefix`. Assign it as the replacement's prefix once. `after` combines the spaces before
closing parentheses from inner to outer; the caller must attach it after the replacement. Both spaces
retain comments, their markers and their suffix whitespace in source order. The helper does not mutate
nodes, spaces or comments.

For an unparenthesized input, the result contains that expression, its prefix and an empty `after`.
An `undefined` input returns `undefined`, matching `Expression.unwrap`'s optional-input overload.
Only `J.Parentheses` layers are removed. Markers on removed parentheses or their padding, including
TypeScript non-null assertions and optional markers, are neither collected nor transferred. Callers that
need to inspect those markers or distinguish individual layers must still walk the original parentheses.

### Checking automatic semicolon insertion

Visitors that change the beginning or end of a statement can check its boundary without printing it:

```ts
import {needsSeparatingSemicolon} from '@openrewrite/rewrite/javascript';

const joinsPrevious = needsSeparatingSemicolon(this.cursor, replacement);
const joinsNext = needsSeparatingSemicolon(this.cursor, replacement, 'after');
```

The cursor identifies the original statement's position; `replacement` is the proposed complete statement,
which may have a different ID. The check retains the semicolon markers on the original statement's padding.
It supports compilation units, blocks, switch clauses and class bodies. Object members and other
comma-delimited lists do not need separating semicolons. For the default `'before'` check, the cursor may
also identify an expression on the statement's leftmost spine, such as a comparison being flipped by a visitor.
The `'after'` check requires the complete replacement statement, including any declaration or assignment
that encloses a changed expression.

Two lower-level helpers support visitors that locate their own neighbors:

- `endsUnterminated(paddedStatement)` checks for semicolon markers and whether the statement can continue.
  It follows the last declarator, loop body or conditional branch, and distinguishes function and class
  expressions from declarations. A bodyless signature can continue through its return type. A postfix
  update counts as continuable because `x++` followed by `+y` can form one expression.
- `startsWithContinuationToken(statement, 'statements' | 'classBody')` follows the tree's leftmost expression.
  It recognizes `(`, `[`, template and regex literals, unary `+`/`-`, TypeScript assertions and JSX, plus
  generators and members named `in` or `instanceof` in class bodies. Decorators and modifiers shield
  the member's name. Prefix `++` and `--` trigger ASI across a newline and are not continuation starts.

These are conservative boundary checks for statements separated by a line break, not a syntax validator.
A `true` result means the visitor should preserve or add a separating semicolon, or decline the change.
Some token pairs cannot join even though both classifications are true. Unknown statement endings are
treated as continuable. The helpers do not mutate trees or add semicolons automatically; template splicing
does not invoke them.

### Inspecting type attribution

Most recipe debugging is one question: what type did this expression get, and if none, where was it lost? Set `REWRITE_JAVASCRIPT_DUMP_TYPES` and any `RecipeSpec` test prints the attribution its own parse produced, which is the attribution a `MethodMatcher` pattern written for that test has to match:

```
$ REWRITE_JAVASCRIPT_DUMP_TYPES=1 npx vitest run test/my-recipe.test.ts

--- type attribution: source-0.ts ---
line:col  kind                   source                      type
1:1       MethodDeclaration      function f(arr, s: string)  source-0 f(..) -> <unknown>
1:12      NamedVariable          arr                         ⚠ <unknown>
1:16      NamedVariable          s: string                   String
2:5       MethodInvocation       s.charAt(0)                 String charAt(number) -> String
2:14        └ arg0:Literal       0                           double (Primitive)
3:12      MethodInvocation       arr.tostring()              ⚠ <unknown> tostring(..) -> <unknown>
3:12        └ select:Identifier  arr                         <unknown>
```

The text before `->` is a pattern that `new MethodMatcher(...)` or `usesMethod(...)` accepts for that call. It names the resolved overload's parameter types where the matcher can, and `(..)` where one has no name it compares. A type without a package, such as `Array`, matches only the type of that name in no package, and `*.Array` matches it in any package. Each pattern is checked against the matcher, and a call whose pattern cannot match it, such as one declared on an anonymous class, carries a note saying so.

The `arg` rows give each argument's type and its kind, which is what a capture constraint over that argument reads. Patterns spell primitives the TypeScript way, which the matcher accepts. The type column and `arg` rows use the model's names, so a `number` is the primitive `double` and a `string` is `String`. A kind only JavaScript has carries its namespace, as in `JS.Binary`, since a visitor reaches it through a method of its own.

`arr.tostring()` has no declaring type, and the indented `select` row names the receiver that lost it. `<none>` is a slot the parser left empty and `<unknown>` is `Type.unknownType`.

The variable accepts comma-separated flags. `missing` lists only unattributed nodes, `all` widens the listing beyond calls and declarations, and `supertypes` shows each declaring type's superclass chain, whose types a `matchOverrides` pattern may name.

A recipe gated on a type that never resolved is the usual reason a test sees no change, so that failure names the unattributed nodes without being asked:

```
Nodes with no type attribution (a recipe gated on one of these cannot fire):
  line:col  kind                   source          type
  1:12      NamedVariable          arr             ⚠ <unknown>
  3:12      MethodInvocation       arr.tostring()  ⚠ <unknown> tostring(..) -> <unknown>
  3:12        └ select:Identifier  arr             <unknown>
```

`npx rewrite-javascript-types <file>` runs the same report on a file on disk. It resolves `node_modules` and `tsconfig.json` from the nearest directory with a `package.json`, or from `--project-root`. A project without its dependencies installed attributes differently from a test, so prefer the test output when writing a pattern for a test.

| flag | |
| --- | --- |
| `--only-missing` | list only the nodes whose type is missing |
| `--all` | every node with a type slot, not just calls and declarations |
| `--supertypes` | show each declaring type's ancestry |
| `--tree` | the nested structure with each node's type, for structural rather than type questions |
| `--json` | the listing as JSON |

To see what a recipe's output carries, call `printTypes` from a spec's `afterRecipe` hook. From code, `printTypes(sourceFile)` writes the same listing, `buildTypeReport(sourceFile)` returns it as data, and `new LstDebugPrinter({includeTypes: true})` adds types to the tree view.

### Checking strict code

`isStrictCode(cursor)` from `@openrewrite/rewrite/javascript` checks the cursor's enclosing code: ES module syntax or a `.mjs`/`.mts` path, an exact `"use strict"` or `'use strict'` in the file or an enclosing function's directive prologue, or any part of a class, including its heritage and computed keys. Strictness carries into nested functions. CommonJS alone does not imply strictness.

The check is syntactic. It does not read tsconfig options such as `alwaysStrict` or `strict`, host settings such as `package.json`'s `type`, or strings passed to `eval` and `Function`. TypeScript source without a syntactic source of strictness returns false even if compilation would add a directive.

`isEsModule(cu)` combines `hasEsmSyntax(cu)` with the `.mjs`/`.mts` extensions. `isUseStrict(statement)` recognizes the exact quoted directive spelling, rejecting escapes, line continuations, parentheses and templates; callers must check its position in a directive prologue, for example using `prologueLength(container)`.

### Debugging patterns

When a `pattern` doesn't match code you expected it to, `match()` returns `undefined`. Pass `{debug: true}` to see why:

```ts
const match = await pat.match(node, this.cursor, {debug: true});
```

It prints the pattern and the source with the mismatch marked, and how they differ:

```
[Pattern #1] ${🪝req}.map(${🪝r} => ${🪝r}.json())
[Pattern #1] ❌ FAILED matching against method invocation (J$MethodInvocation) at source-0.ts:2:16
[Pattern #1]    called from test/my-recipe.test.ts:16:27 (JavaScriptVisitor.visitMethodInvocation)
[Pattern #1]    (Mismatched elements are marked with 👉...👈)
[Pattern #1]
[Pattern #1]    Pattern tree:
[Pattern #1]       🪝req.map(🪝r => 👉🪝r👈.json())
[Pattern #1]
[Pattern #1]    Source tree:
[Pattern #1]       req.map(res => 👉other👈.json())
[Pattern #1]
[Pattern #1]    Details:
[Pattern #1]      Pattern:  res (what 🪝r holds already)
[Pattern #1]      Source:   other
[Pattern #1]      Note:     A capture the pattern names twice binds the same code at both places
```

`pattern({debug: true})` prints every attempt of one pattern, `rule.tryOn(cursor, node, {debug: true})` every attempt of a `rewrite` rule's patterns, and `PATTERN_DEBUG=true` every attempt of every pattern. A visitor matches a pattern against every node of a kind, so a predicate can choose the attempts worth printing. It receives the node, its cursor and the attempt, including whether it matched:

```ts
import {isMethodInvocation} from '@openrewrite/rewrite/java';
import {capture, pattern} from '@openrewrite/rewrite/javascript';

const value = capture('value');
const pat = pattern({debug: tree => isMethodInvocation(tree) && tree.name.simpleName === 'stringify'})`JSON.stringify(${value}, null, 2)`;
```

The attempt has a `location` too, so a predicate can pick a line: `(tree, cursor, attempt) => attempt.location?.line === 12`.

In a terminal that shows colours, the mismatch is in inverse video rather than between 👉 and 👈. `FORCE_COLOR` and `NO_COLOR` choose explicitly. `pat.matchWithExplanation(node, cursor)` returns the attempt instead of printing it. Its `explanation` says why it failed, and its `report` holds what debug output would print, without the `[Pattern #N]` prefix and the `called from` line. A test can assert on either, or use `report` as an assertion message.

### Checking scope before a rewrite

Use `scopeOf(cursor).refersToGlobal(name)` when a rewrite requires a global value such as `Object`, `Boolean`, `Array`, `undefined`, `parseInt` or `Number`. It checks lexical value bindings and dynamic name resolution:

```ts
const scope = scopeOf(this.cursor);
if (scope.refersToGlobal('Object')) {
    return objectRule.tryOn(this.cursor, method);
}
```

`scope.isDynamic()` reports positions inside a `with` body, including functions created there. The expression in the `with` head is evaluated in the surrounding scope. It also reports direct `eval` in the same function or an enclosing function, anywhere in that function's blocks, including parameter defaults. Top-level calls affect the file and functions nested in it. A call confined to a nested or sibling function does not make the surrounding position dynamic.

A bare `eval(...)` and `(eval)(...)` are direct; `obj.eval(...)`, `(0, eval)(...)`, and `eval?.(...)` are indirect. A lexical value binding named `eval` excludes that call, unless an intervening `with` can supply the intrinsic `eval`. An ambient `declare` or bodiless declaration of `eval` describes the global and does not exclude it. A class field initializer is its own execution scope, as a static block is. Strict-mode calls are conservatively dynamic too, even though they cannot introduce bindings into their caller. The analysis does not inspect the evaluated string or whether a call will execute.

Before a rewrite that depends on static name resolution, guard with `!scope.isDynamic()`. Replace a global check that combines `!scope.declares('Object', 'value')` with a hand-written `with` check by `scope.refersToGlobal('Object')`. Replacing such a `with` check with `scope.isDynamic()` also guards direct `eval`.

`declares`, `declaringScope`, `resolve`, and the name/reference collectors still describe lexical syntax. `refersToGlobal` establishes that a value name is unshadowed; it does not establish that the global exists or is unchanged. `isDynamic` describes the cursor's execution scope, rather than searching every nested function for possible observers of an outer binding. When moving declarations or changing a binding that nested closures can read, also check those closures' scopes for dynamic access.

### When making changes to JavaScript code

You can run this command from rewrite/ directory to build the JavaScript code. A
subsequent run of JavaScriptRewriteRpc will use that.

```
npm run build
```

Alternatively, `./gradlew npmBuild`.
