# 17. Maven dependency resolution on real Maven APIs

Date: 2026-07-09

## Status

Accepted. Revised on December 10, 2026, when the old resolver was removed. Resolution moved from a separate,
shaded `rewrite-maven-engine` module into `rewrite-maven`, behind its own classloader. The switch between the two
resolvers and the comparison of their results went away with the old resolver.

## Context

`rewrite-maven` re-implemented Maven's dependency resolution in about 900 lines of its own
(`ResolvedPom.Resolver` and `doResolveDependencies`). This covered effective POM construction
(inheritance, interpolation, profile activation, BOM import), dependency collection, conflict mediation and scope
derivation. It drifted from Maven in dozens of observable ways. A differential study against the Maven 3.9.x
sources, `mvn dependency:tree` output and a recorded corpus of real POMs catalogued each divergence in
[the ledger](0017-maven-dependency-resolution-on-maven-apis/ledger.md). Among them:

- profile activation that read environment variables where Maven reads properties
- nondeterministic metaversion resolution
- classifiers shadowing each other in dependency deduplication
- dropped `<pluginRepositories>` and ignored `<distributionManagement><relocation>`
- `<os>`, `<jdk>` and `<file>` profiles that never activated
- narrowed scopes and reordered plugin merges
- POMs that Maven rejects being accepted

Each divergence gives wrong answers to recipes that reason about a project's dependency graph, and each fix to the
custom resolver risked new ones.

## Decision

**A divergence from Maven's resolution behavior is a bug.** Maven's own code decides resolution semantics, and
rewrite keeps only what it must own.

- **Maven decides which version, scope and property wins.** Maven's `DefaultModelBuilder` builds every
  effective model: the project's, its parents', each imported BOM's and each dependency's descriptor. Maven
  Resolver collects the graph with its breadth-first collector and verbose `ConflictResolver`. Both follow Maven
  Resolver's latest release and the Maven 3 its `maven-resolver-supplier-mvn3` pairs with it.
- **The super POM is the one of the Maven that builds the project.** Maven 3.10's super POM sets default
  encodings and an output timestamp, which earlier super POMs do not. `MavenParser.Builder.mavenVersion` names the
  version at parse, and the document's `BuildTool` marker names it while recipes run. A project whose Maven is
  unknown gets Maven 3.9's super POM. Hosts such as `rewrite-maven-plugin` and the Moderne CLI pass the version
  they build with.
- **Dependency management is transitive when the Maven that builds the project makes it so.** Maven 4 applies the
  `<dependencyManagement>` of a dependency's POM to that dependency's own transitive dependencies. Maven 3 applies
  only the project's. The same version decides this, and `maven.resolver.dependencyManagerTransitivity` overrides it
  on Maven 3.10 and later.
- **rewrite decides where bytes come from, where they are cached and how results are reported.**
  - `HttpSenderTransporter` is Maven Resolver's only network transport. It, `MavenPomDownloader` and
    `MavenArtifactDownloader` send through `MavenRepositoryRequests`, over the host's `HttpSender`. Like Maven, it
    sends anonymously first and with credentials once a repository answers with a 4xx, and also when it does not
    answer at all. A host that showed it needs credentials gets them first for the rest of the run, so it costs one
    extra request per host, not per artifact.
  - `MavenPomCache` keeps POM bytes, parsed POMs and metadata between runs. Resolution never writes files,
    because it also runs inside recipes. `RepositoryFiles` reads POMs and metadata into memory over Maven
    Resolver's transports, and the session's local repository rejects writes. Maven's version resolvers can only
    read metadata from a file, so `MetadataVersionResolver` applies their rules to the metadata in `MavenPomCache`.
  - `EffectivePomMapper` and `DependencyGraphMapper` project Maven's results into `ResolvedPom` and
    `ResolvedDependency`, whose shape and serialized form are unchanged.
- **Resolution lives in `rewrite-maven`, behind its own classloader.** `org.openrewrite.maven.internal.resolution`
  is the only package that uses Maven types. `MavenResolverClassLoader` loads it together with the Maven jars,
  which are bundled as resources under `META-INF/rewrite/maven-resolver/` instead of declared as dependencies.
  Maven exports its resolver and model classes to every plugin ahead of the plugin's own jars, and drops them from
  plugin dependencies. So inside `rewrite-maven-plugin` an ordinary dependency would resolve to the host Maven's
  versions. Maven's classes keep their own package names, with nothing relocated. The rest of `rewrite-maven`
  reaches resolution only through the `MavenResolution` interface.
- **One resolver, no switch.** The old resolver is removed. Each deliberate behavior change is a row in the
  ledger, pinned by a test that asserts Maven's behavior. The unit suite, not the implementation, is the contract.
- **Strict at parse, lenient while recipes run.** Parsing applies Maven's model validation. During a recipe run,
  a missing dependency version, a missing or relative `systemPath` and an aggregator without `pom` packaging are
  only warnings. A recipe run passes through such states between edits, for example when a BOM upgrade drops a
  managed version before another recipe sets an explicit one.
- **A dependency whose POM no repository has, or no repository's release or snapshot policy allows, stays in
  the graph without transitive dependencies**, as in Maven.
  The resolution listener hears about it at parse. During a recipe run, `UpdateMavenModel` puts a warning on each
  direct dependency whose POM is missing. A POM that could not be fetched (a 5xx, a timeout, a refused credential)
  fails resolution.
- **A repository that can never be requested is left out and reported**, as `MavenPomDownloader` does. That is
  one with an unresolved `${...}` URL, the 0.0.0.0 address or a scheme other than http(s) or file.
- **Markers keep values as written.** Plugins keep their `${...}` placeholders, and `ResolvedPom.getValue`
  computes interpolated values from the properties the marker already holds.

## Consequences

- Recipes see Maven's dependency graph. POMs that Maven rejects fail at parse as they do in Maven: self-parents,
  parents or aggregators without `pom` packaging, missing dependency versions, recursive property expressions and
  invalid `systemPath`. Each is reported per file through `ParseExceptionResult` without stopping the run.
- `<os>` and `<jdk>` profile activation reads the host JVM's system properties, as Maven does. Hosts that need the
  same answer on every machine pin them with `MavenExecutionContextView.setActivationSystemProperties`. `<file>`
  activation reads the file system under the root the parser was given. A profile it activated at parse stays
  active on re-resolution, which may run without that file system.
- `MavenPomCache` stores POM bytes too, because the model builder needs the XML and a parsed `Pom` does not keep it.
  `getPomBytes` and `putPomBytes` are abstract, so every cache, including those hosts write, has to decide how to
  store them. A cache that returns `null` downloads every POM again in every run.
- `rewrite-maven`'s published POM has no Maven dependencies. The compiler no longer guards the boundary, so
  `MavenResolverClassLoaderTest` does. It checks that Maven classes come from the bundle and not the host, that
  only the resolution package refers to Maven types or to the resolution package, and that the bundled classes run
  on Java 8.
- `ResolvedPom.resolveDependencies(Scope, Map<GroupArtifact, VersionRequirement>, …)` is removed. It only ran the
  old resolver, and its signature exposed an internal type.
- `ResolutionEventListener` still hears about each POM that resolution fetches (`download`, `repository`,
  `downloadSuccess`, `downloadError`) and about repositories it can't reach. The Maven plugin and the Moderne CLI
  log these. Maven Resolver reads POMs on several threads, so the listener gets these events one at a time. The
  events about the model (`clear`, `parent`, `dependency`, `bomImport`, `property`, `dependencyManagement`) are
  deprecated and no longer sent, because no host uses them. Resolution does not send `downloadMetadata`.
- On July 9, 2026, measured against the old resolver on the Camel benchmark, the re-resolution loop that recipes
  run cost 1.04 to 1.10 times as much. A warm full parse cost 1.26 to 1.49 times as much, the price of building a
  real effective model for each dependency's descriptor.
