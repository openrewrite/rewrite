# 18. Node lock regeneration holds facts and starts from the lock in hand

Date: 2026-12-22

## Status

Proposed. Amends [ADR 0013](0013-lock-regeneration-follows-each-package-manager.md) on what the dependency recipes keep
between the scan and the visit. The ports still read files' text, printed from what is kept, except for a file beside
the lock that they rewrite, which they are given as parsed (`LockDirectory.read`).

## Context

The dependency recipes share one engine, `internal.NodeDependencyEdits`, over the scan in `NodeDependencyScan`. Its
accumulator keeps the text of every file a port might read:

- every lock (`Accumulator.locks`, again in `ProjectState.capturedLockContent`);
- every package.json (`Manifest.text`) and package-manager file (`packageManagerFiles`, `besideLock`, `yamlFiles`);
- the text of each file it visits and writes (`visited`, `left`), and each regenerated lock (`Regeneration.result`).

On a synthetic npm workspace of 200 members and 4,000 locked packages, the scan keeps 100.3% of the text it reads
(`NodeDependencyEditsFootprintTest`). Every dependency recipe in a run keeps its own copy.

The kept text is also stale. A run visits file by file: every recipe visits a file before the next file is visited
(`RecipeRunCycle.editSource`). `generate` regenerates every lock from its scan-time text, and the visit writes that
result over the lock in hand. So an earlier recipe's edit of a lock is lost, and so is its edit of `.npmrc` or another
file the port reads (`ChainedRecipesLockInHandTest`).

## Decision

### What the scan keeps

Each port was traced for what it reads (`NpmInputs`, `PnpmInputs`, `YarnClassicInputs`, `YarnBerryInputs`,
`BunInputs`). The scan keeps the following.

| File | Kept | Why |
|---|---|---|
| package.json (and pnpm's package.yaml/json5) | Its **facts** (`PackageJsonFacts`): the members some port or decider reads, as `JSON.parse` values, and the layout npm detects (the newlines and indent after `{`, the ending, a BOM). For a file `JSON.parse` rejects, only why. | Ports parse JSON and read named fields. `toJson()` writes the values out again, so a port parses the same values in the same key order, and npm writes the lock in the root's indent and newline. No source text is kept. |
| A lock | Path, package managers that write one of its name, a digest. **No text.** | The lock in hand is the base at its visit. |
| `.npmrc`, `.yarnrc`, `.yarnrc.yml`, `bunfig.toml`, `.env*`, `pnpm-workspace.yaml` | What its parser reads (`ConfigFileFacts`) and a digest of that, refreshed at its visit: settings and values, or for YAML its nodes with their styles and indents. **No text**, comments or blank lines. | Ports read nearly every key, and take a file printed from these. An edit is made to the file in hand, and only the styles and indents of the others decide whether it can be. A `bunfig.toml` or `.env*` that Bun 1.3 and 1.4 read differently is unknown, so its lock is `CANNOT_KNOW`. |
| `*.patch` | The SHA-256 pnpm records of it (`PatchDigest`), and where the repository has a Yarn Berry lock its parsed effects (`PatchFile`). | Berry hashes and applies the effects to compute a checksum; pnpm and Bun read the patch's hash or existence. |
| Paths | Every path the scan saw. | Workspace globs, corepack and install-root walks read existence. |

The facts keep `name`, `version`, `private`, `flat`, `workspaces`, the four dependency maps,
`dependenciesMeta`, `peerDependenciesMeta`, `acceptDependencies`, `bundleDependencies`/`bundledDependencies`,
`overrides`, `resolutions`, `pnpm`, `packageExtensions`, `patchedDependencies`, `trustedDependencies`, `catalog`,
`catalogs`, `engines`, `devEngines`, `os`, `cpu`, `libc`, `bin`, `directories.bin`, `license`, `funding`, `deprecated`,
`publishConfig.{directory,linkDirectory}`, `packageManager`, `languageName`, `prebuiltVariants`, `hasInstallScript`,
the `_`-prefixed members old npm reads, and of `scripts` only the lifecycle hooks (`preinstall`, `install`,
`postinstall`, `preprepare`, `prepare`, `postprepare`). It drops `scripts` otherwise, `description`, `keywords`,
`files`, `exports`, tool configuration blocks and the like, which no port reads.

### The visit regenerates from the lock in hand

- `generate` decides every manifest's edit from the facts, as `editedBefore` leaves them, and regenerates nothing.
  `FileEditor` gains a facts overload: each editor writes the facts out, edits the parsed tree, and reads the facts
  back. Package-manager files are edited the same way, from their entries.
- The visitor notes the file in hand for every file a port reads, before it decides or writes anything: a manifest's
  facts, a package-manager file's entries. A regeneration after that visit reads it as visited.
- At a lock's visit, the request is built from the lock in hand and the facts as they stand, and dropped after the
  call. The result is written over the lock in hand. What the port writes beside the lock (the settings pnpm
  prunes from its workspace file, applied there to the file in hand; npm's yarn.lock) and the parsed graph for the manifest's marker are kept only until those files' visits.
- A manifest visited after its lock was written, and found changed in a field the port reads, makes the lock stale:
  the existing `staleUntilRegenerated`/`deferToNextCycle` rules apply. That compares digests of how each file was left, so
  `left` keeps digests.

### A lock and the edits it installs stay one change

`rejectFailedEdits` regenerates every lock in `generate` today. Without lock text it cannot. The visit order decides
instead, and the scan records it: scan order and visit order are the same.

- **The lock is visited before every file whose edit it installs** (npm's `package-lock.json` sorts before
  `package.json`, `bun.lock` too, and a member under `packages/`): its visit regenerates and records the verdict. A
  failure cancels those decisions, as `rejectFailedEdits` does, before any of their files is visited.
- **Some such file is visited first** (pnpm-lock.yaml, yarn.lock, an npm member under `apps/`): that file is left as it
  is this cycle. The lock's visit regenerates as a dry run, writes nothing, records the verdict in the run's context,
  and asks for another cycle, as a deferral does. In the next cycle the file is edited if the verdict holds for the
  facts it was made from, and the lock is regenerated again from the lock in hand and written.
- A created package-manager file is added after the files that exist, so it is visited after its lock; a failed one is deleted.
- Locks that install the same edit are held back or written together: those that read one edited catalog file, and the
  lock of a workspace member beside the root lock of another package manager that installs the member too.
- A verdict is keyed by a digest of what the regeneration read (below), the package manager, npmrc settings and Node
  runtime of the project's markers included, and used only when the next cycle reads the
  same. A manifest may wait again in the second cycle. In a later cycle, one that waits a second time on the same inputs
  is `CANNOT_KNOW`, so no run waits forever, and one that waits on new inputs (a plain recipe changed it after its lock's
  visit) waits once more.
- A recipe decides again, at the lock's visit, each manifest that an earlier recipe holds back, since that recipe's edit
  may be rejected there.
- A lock an earlier recipe in the run leaves for the next cycle is left by every later recipe too. The earlier recipe
  hands on the lock its dry run made, for that visit only, so a later recipe tries its own edit from what it will find
  in the next cycle, and a chain of recipes needs no cycle for each. After a rejection it hands on the lock without its
  edit. A recipe with no edit for that lock still tries it when it edits a manifest the lock's regeneration reads, as
  the recipes after it wait for that verdict.
- A lock's visit that times out or throws is discarded, so the lock and its manifests are left to the next cycle, which
  starts with the registry responses this one fetched. Where that fails too, the row says the visit did not finish.
- A recipe that two others name can be one instance, which visits each file twice. The second visit does nothing where
  the file is as the first left it.
- A verdict keeps what the dry run changed of the lock, not the lock: the entries added, removed and changed of the lock
  as its package manager parses it (`LockDelta`). The next cycle parses the lock in hand, changes those entries and
  prints it as that package manager does (`LockPrinter`), when everything read is as it was. It regenerates otherwise,
  and where no printer makes the dry run's text again. A later recipe in the same visit is handed these changes too.
- Every row is written once per run, in whichever cycle finds it. `DataTable.insertRow` drops a row after the first
  cycle, as most recipes would write theirs again, so the engine writes later ones to the store itself, and
  `SourcesFileResults` rows for the files a later cycle is the first to change. Those have the rows and parents
  the first cycle's would, from `RecipeRunCycle.getCurrentRecipeStack()`. A host whose core lacks it gets the recipe's own
  row without a parent.

### Cost

- A run that edits a project whose manifest is visited before its lock takes one more cycle. The lock is regenerated
  once more only when a file it reads changed in between, or when no printer makes the dry run's text again. Tests of those projects expect changes in cycle 2.
- If that second regeneration fails once the manifest is written (a registry stopped answering between the cycles), the
  lock takes the dry run's change, so the two stay one change. Without one, the row for the manifest is `CANNOT_KNOW` and
  the lock is warned.
- npm reads a yarn.lock beside its lock only as arborist's parsed entries. So at yarn.lock's visit, while an edit
  that regenerates the npm lock is pending, the scan keeps that parse, not the text. The yarn.lock npm writes is kept
  as the value it prints from. 405 repositories of 53,910 hold both locks in one directory.
- pnpm with `shared-workspace-lockfile=false` reads every project's lock. A lock not in hand makes that regeneration
  `CANNOT_KNOW`. That is 2 real repositories of 1,386 that hold a pnpm lock.
- A regeneration also reads manifests outside its lock, such as every `package.json` under its root. It learns
  whether another project's lock rejects that project's edit only at that lock's visit. A rejection made from the lock
  in hand is kept for the run, a verdict is keyed by each file as read with this cycle's edits, and manifests another
  lock decides, those above it included, are left out of the key. So a reader's verdict still matches once those locks
  decide.
- The registry client keeps each response for the run, deflated, for every regeneration of every package manager.
- A lock's importers that install alike share one regeneration, so a large workspace stays within one file's time limit.
- `generate`'s decisions see facts. A decision that depended on a dropped member would differ at the visit,
  which decides again from the file in hand; the overturn rules above handle that.

## Consequences

The accumulator grows with the number and size of manifests' facts and small configuration files, not with lock size.
What a run keeps for the next cycle does grow with the lock: a verdict's changed entries and the packages it resolves for
the manifest's marker, until the lock is written. The
lock written is always the lock in hand regenerated, so earlier recipes' lock and configuration edits survive. The
change lands in steps, each byte-identical on real repositories apart from the stale-content fixes:

1. Regenerate at the lock's visit from the lock in hand (generate still validates from scan-time text).
2. Read package-manager files as visited.
3. Keep manifest facts instead of manifest text.
4. Keep digests in `left`.
5. Drop lock text: verdicts by visit order, with the next cycle for manifests visited first.
