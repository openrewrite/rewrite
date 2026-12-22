# 18. Node lock regeneration holds facts and starts from the lock in hand

Date: 2026-12-22

## Status

Proposed. Amends [ADR 0013](0013-lock-regeneration-follows-each-package-manager.md) on what the dependency recipes keep
between the scan and the visit. The ports and what they are given (`LockDirectory`) do not change.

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
| package.json (and pnpm's package.yaml/json5) | Its **projection**: the top-level members some port or decider reads, printed as written, everything else removed (below). Whether it parses, and its text only when it does not. | Ports parse JSON and read named fields. A projection keeps their values, types, key order, duplicates, number literals, BOM, and the root's indent and newline, which npm writes the lock with. |
| A lock | Path, package manager (`writes`), size. **No text.** | The lock in hand is the base at its visit. |
| `.npmrc`, `.yarnrc`, `.yarnrc.yml`, `bunfig.toml`, `.env*`, `pnpm-workspace.yaml` | Whole, refreshed from the file in hand at its visit. | Ports read nearly every key; Berry rewrites `.yarnrc.yml` and pnpm prunes `pnpm-workspace.yaml` in place. Each is small and there are few. |
| `*.patch` | Whole for Yarn Berry, which applies it; otherwise its existence. | Berry hashes the applied patch into the lock; pnpm hashes it; npm and Bun check existence. |
| Paths | Every path the scan saw. | Workspace globs, corepack and install-root walks read existence. |

The projection keeps `name`, `version`, `private`, `flat`, `workspaces`, the four dependency maps,
`dependenciesMeta`, `peerDependenciesMeta`, `acceptDependencies`, `bundleDependencies`/`bundledDependencies`,
`overrides`, `resolutions`, `pnpm`, `packageExtensions`, `patchedDependencies`, `trustedDependencies`, `catalog`,
`catalogs`, `engines`, `devEngines`, `os`, `cpu`, `libc`, `bin`, `directories.bin`, `license`, `funding`, `deprecated`,
`publishConfig.{directory,linkDirectory}`, `packageManager`, `languageName`, `prebuiltVariants`, `hasInstallScript`,
the `_`-prefixed members old npm reads, and of `scripts` only the lifecycle hooks (`preinstall`, `install`,
`postinstall`, `preprepare`, `prepare`, `postprepare`). It drops `scripts` otherwise, `description`, `keywords`,
`files`, `exports`, tool configuration blocks and the like, which no port reads.

### The visit regenerates from the lock in hand

- `generate` decides every manifest's edit from the projections, as `editedBefore` leaves them, and regenerates
  nothing. `FileEditor.edit` keeps its contract, text in and text out, over the projection.
- The visitor notes the file in hand for every file a port reads, before it decides or writes anything: a manifest's
  projection, a package-manager file's text. A regeneration after that visit reads it as visited.
- At a lock's visit, the request is built from the lock in hand and the facts as they stand, and dropped after the
  call. The result is written over the lock in hand. What the port writes beside the lock (pnpm's pruned workspace
  file, npm's yarn.lock) and the parsed graph for the manifest's marker are kept only until those files' visits.
- A manifest visited after its lock was written, and found changed in a field the port reads, makes the lock stale:
  the existing `staleUntilRegenerated`/`deferToNextCycle` rules apply. That compares digests of the projections, not
  texts, so `visited` and `left` keep digests.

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
- An edited file read by several locks (a catalog shared by two pnpm locks) takes the second path for all of them.

### Cost

- A run that edits a project whose manifest is visited before its lock takes one more cycle, and regenerates that
  lock twice. Registry documents are cached for the run (`NpmRegistryClient`), so the second costs CPU, not network.
  Tests of those projects expect changes in cycle 2.
- If the second regeneration fails where the dry run succeeded (the registry changed between cycles), the manifest
  is already edited; that is reported as `CANNOT_KNOW` on both files.
- Ports that read another lock whole (pnpm across a workspace's locks, npm's yarn.lock beside package-lock.json) are
  given it only when it was visited this cycle; otherwise the regeneration is `CANNOT_KNOW`. How often this happens is
  measured before that step lands.
- `generate`'s decisions see projections. A decision that depended on a dropped member would differ at the visit,
  which decides again from the file in hand; the overturn rules above handle that.

## Consequences

The accumulator grows with the number and size of projections and small configuration files, not with lock size. The
lock written is always the lock in hand regenerated, so earlier recipes' lock and configuration edits survive. The
change lands in steps, each byte-identical on real repositories apart from the stale-content fixes:

1. Regenerate at the lock's visit from the lock in hand (generate still validates from scan-time text).
2. Read package-manager files as visited.
3. Keep manifest projections instead of manifest text.
4. Keep digests in `visited` and `left`.
5. Drop lock text: verdicts by visit order, with the next cycle for manifests visited first.
