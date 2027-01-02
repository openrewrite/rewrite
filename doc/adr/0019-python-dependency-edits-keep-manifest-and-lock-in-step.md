# 19. Python dependency edits keep the manifest and its lock in step

Date: 2026-12-23

## Status

Proposed. Amends [ADR 0009](0009-native-python-lock-regeneration.md) on how recipes use the lock engines, and
[ADR 0014](0014-native-python-delta-resolution-per-manager.md) on which locks they follow. It is the Python counterpart
of ADR 0018, which proposes the same for Node.

## Context

ADR 0009 made lock regeneration native and left the recipes as they were. Each of the five dependency recipes had its
own scan, kept the text of every manifest and lock it saw, and regenerated the lock from that text.

- **A chain lost edits.** Every recipe visits a file before the next file is visited, so the second recipe wrote a lock
  made from scan-time text over the first one's.
- **A failure split the pair.** The manifest was edited although its lock could not follow. Installing from the lock
  then failed, or installed something else.
- **Memory grew with the locks.** For llama_index, one recipe's accumulator held 573.6 MB. With facts it holds 6.0 MB.
- **A migration could not decide for each project** whether the old package goes, stays, or stays with the new one beside
  it. Migrations wrapped shared recipes or added options to them.

## Decision

### One engine, and a decider for each recipe

`internal.PythonDependencyEdits` scans, edits manifests, regenerates locks and writes the rows. A recipe supplies a
decider, which is asked about one manifest and answers with an edit, a reason to decline, or nothing. This is the shape
of Node's `NodeDependencyEdits`. What differs between recipes is a decision about a project, and code says that better
than options do.

- `editManifest` edits the manifest and its lock, or neither.
- `editManifestIfLocked` does so only if the lock holds a package, for a transitive pin.
- `editManifestEvenIfNotLocked` is for a migration whose sources need the edit already. If the lock can't follow, the
  manifest is still edited, the lock is marked, and a row says why.
- An edit is a function. It runs on the facts to decide and again on the file in hand, so it must hold neither.
- `ofMigration` asks the decider only once everything is scanned, because it goes by what the sources import. It is
  asked again in a later cycle, since the migration has changed those sources by then. It also asks about files the
  parser did not resolve, and about setup.py, setup.cfg and tox.ini.

The engine stays in `internal`, as Node's does. Its only callers are OpenRewrite's own recipes, and a recipe module
already uses this package.

### The traits edit declarations

`PythonDependencyFile` is one file that lists requirements, and `PythonDependency` is one declaration in it. The traits
know formats, and nothing about locks. There is one for each of `pyproject.toml`, `Pipfile`, requirements files,
setup.py, setup.cfg and tox.ini.

- setup.py, setup.cfg and tox.ini have no lock. Only a migration edits them. The five recipes still leave them alone.
- In setup.py, only literal lists are edited: `install_requires`, `extras_require`, `setup_requires` and
  `tests_require`.
- Poetry's own tables are read from the document, not from the `PythonResolutionResult` marker. This works on LSTs that
  are already built, and does not change which environment the parser resolves.

### The accumulator holds facts

Between files the engine keeps `ManifestFacts`: the parsed values that a decision or a lock engine reads. It keeps no
file text and no tree. Of a lock it keeps the name and whether it is visited before the manifest. A lock's text is held
only during that lock's visit.

### The lock is regenerated at its visit, from the lock in hand

An earlier recipe's change to the lock therefore survives. File order decides the rest.

- **The lock is visited first** (`uv.lock` and `poetry.lock` in the CLI): it is regenerated there, and the verdict is
  kept. The manifest is edited only if that succeeded.
- **The manifest is visited first** (`pdm.lock`, `Pipfile.lock`): it is left alone. The lock's visit tries the edit and
  keeps the verdict, and the next cycle writes both.

The lock is regenerated from the manifest it was last written for to the manifest as it now is. So an edit by another
recipe in between is followed too.

A later recipe may change the manifest after its lock was written, and nothing tells a recipe about that. So a run that
wrote a lock takes one more cycle to compare the two.

- That cycle is skipped when, by the visit of a later file, only the engine's own recipe has changed anything. By then
  every recipe is done with the manifest.
- A precondition around a recipe counts as that recipe (`Recipe.DelegatingRecipe`). A recipe that runs another's visitor
  does not, because it may edit the manifest itself. So the cycle is kept for it.
- When a cycle starts with the same manifest and lock as an earlier one, the run stops asking for more. A row says so if
  the lock may be behind.

### Both files change, or a row says why

- `PythonLockRegenerationFailures` has a row for each edit whose lock can't follow. `PythonDependencyEditsDeclined` has
  one for each edit the manifest can't express.
- `Failure.kind` is `PM_REJECTS` when the package manager would refuse too, and `CANNOT_KNOW` when only our engine gives
  up. The first is for the project to fix, and the second is work for us.
- A lock that was stale before the run is refused. Regenerating it would mix the project's own drift into the edit.
- The lock beside a manifest says which package manager it has, because a Poetry or uv project need not have a
  `[tool]` table. With several such locks and nothing to choose between them, the edit is declined.

`RegenerateLockFiles` makes no edit. It is for a composite whose other recipes change a manifest without its lock, such as
`ChangeValue` on `requires-python`. It also follows a manifest the parser did not resolve.

### A lock keeps the format of the version that wrote it

An older package manager rejects a newer hash, so writing the current form would break a working project.

- A `Pipfile.lock` keeps hashing names as written, or in normalized form from Pipenv 2026.4. When nothing shows which,
  and the edit makes it matter, the edit is refused.
- Poetry before 2.3 leaves `[dependency-groups]` out of `content-hash`. A lock whose header names such a version keeps
  that hash.
- `poetry.lock` 2.0 (Poetry 1.3 to 1.8) stays 2.0. Version 1.1 is refused.

### Constraints

- A constraint in Poetry's syntax is written as asked in Poetry's tables, and translated elsewhere as Poetry reads it:
  `^2.0` to `>=2.0,<3.0`, `2.*` to `==2.*`. One that no single PEP 440 specifier set can say, such as `^1 || ^2`, is
  declined.
- In a Poetry table, a new lower bound keeps the declared style: `>=2.31` over `^2.28` gives `^2.31`.
- With both `[project]` and Poetry tables, an edit goes wherever the package is declared. An add goes where Poetry takes
  the main dependencies from.
- No recipe lowers a version. A bound in parentheses, one before a comment and a bare Pipfile version (which is exact)
  are all compared.
- `ChangeDependency` to a package that is already declared drops the old declaration and raises the existing one if it
  starts lower. This needs the existing one to cover the old one's marker and extras. Otherwise a Pipfile or Poetry table
  is declined, and an array or requirements file keeps both.
- A requirement with `--hash` is not upgraded or changed. pip-compile's hashes cover every package a release pulls in,
  so rewriting one entry would leave a file that pip refuses.

## Consequences

- Chained recipes leave a lock that matches the manifest, or a row.
- Fewer manifests are edited than before, because a refused lock now holds its manifest back. A migration that has
  already changed the sources has to use `ofMigration`.
- A run that writes a lock can take one more cycle, so tests may expect changes in cycle 2.
- An edit that Poetry or PDM would need a full resolution for is still refused (ADR 0014).

### Known limits

- A lock that includes another project by path does not follow an edit to that project, and no row says so. It would
  have to wait for another project's verdict.
- A recipe that first changes a manifest in the last cycle a run allows leaves the lock behind with no row.
- If the index fails between the cycle that tries an edit and the one that makes it, a manifest that is visited first is
  edited without its lock. A row says so.
- A precondition that matches only the lock file lets the lock change alone.
- Adding a package to a requirements file with hashes writes a line without one, and pip then refuses the file.
- Raising `httpx<1` drops the upper bound.
- `ChangeDependency` leaves a git, path or URL entry in a Poetry table alone, without a row.
- The five recipes leave some manifests the parser did not resolve alone, such as a `Pipfile` beside a
  `pyproject.toml`.
- `ModuleHasDependency` and `DependencyInsight` read the marker, so they don't see Poetry's tables.
