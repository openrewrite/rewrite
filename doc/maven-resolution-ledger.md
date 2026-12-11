# Maven resolution ledger

Each row is a difference found between rewrite-maven's former resolver and Maven, and what resolution does now
([ADR 17](adr/0017-maven-dependency-resolution-on-maven-apis.md)). The former resolver re-implemented Maven in
`ResolvedPom`, and #8240 removed it.

- **Follows Maven:** rows decide which version, scope or property wins. Each is pinned by a test that asserts
  Maven's behavior.
- **Follows rewrite:** rows keep rewrite's behavior. They concern output shape, API identity, transport or caching,
  never resolution semantics.

Row ids are stable because the planning record in `maven-resolution-plan/` cites them. "—" in the last column means no test pins the row
since the comparison against the former resolver was removed. Rows that are not settled are under
[Open](#open).

## Settled

| id | area | former resolver | now | follows | pinned by |
|---|---|---|---|---|---|
| L-P0-001 | direct dependency deduplication | Deduplicated direct dependencies by groupId:artifactId, so two that differ only by classifier collapsed to the later one | The conflict key is groupId:artifactId:classifier:type, and both variants resolve | Maven | `IdentityContractsTest.classifierVariantsBothResolve`, `MavenParserTest.lastListedDependencyIsUsedForScope` |
| L-P0-001 (type filter) | dependency types | Skipped types other than jar, ejb, pom, zip, bom and tgz | Every declared type resolves | Maven | `RemoveDependencyTest.shouldRemoveScopedDependency`, `MavenDependencyFailuresTest.unresolvableTgzDependencyShouldNotFailBuild` |
| L-P0-002 | plugin execution merge | Merged a parent's and a child's goals through a `HashSet`, in hash order | Goals merge in declaration order | Maven | `ResolvedPomTest.resolveExecutionsFromDifferentParents` |
| L-P0-003 | plugin order after inheritance | Moved a child plugin that merges with a parent declaration to the end | Inherited plugins come first, in declaration order | Maven | `DefaultMavenResolutionTest.inheritedPluginsComeFirst` |
| L-P0-004 | partial failure | A dependency that could not be resolved in one scope removed the whole `MavenResolutionResult` | The marker stays with every resolvable scope populated. The failure is reported through `MavenDownloadingExceptions` and a `ParseExceptionResult` | Maven for the failure, rewrite for the complete model | `PartialFailureCompleteModelTest` |
| L-P0-005 | `datedSnapshotVersion` | Set it to the plain version on downloaded release POMs and left it null on project POMs | A snapshot gets its timestamped form from the serving repository's metadata. A release still repeats the plain version | rewrite | `SnapshotResolutionTest` |
| L-P0-006 | metadata from an HTML index | When `maven-metadata.xml` was missing, derived versions from the repository's HTML directory index. A 4xx other than 404 turned this off for that repository | Same, in `RegionMetadataResolver`. It only answers where Maven fails | rewrite | `HtmlIndexMetadataTest` |
| L-P0-007 | unresolved `${...}` credentials | Sent them literally as basic authentication on POM and metadata requests | Never sent, as in Maven and `MavenArtifactDownloader` | Maven | `AuthFallbackTest.unresolvedPlaceholderCredentialsAreNeverSent`, `HttpSenderTransporterAuthFallbackTest.unresolvedPlaceholderCredentials_neverSent` |
| L-P2-B2-001 | super POM | Never merged Maven's super POM | `ResolvedPom` lists only declared and inherited plugin management, repositories and plugin repositories, without the super POM's. Whether Central takes part in resolution is decided by `addCentralRepository` | rewrite | — |
| L-P2-B2-002 | dependencies of active profiles | Added them in reverse profile order | Added in profile declaration order | Maven | `DefaultMavenResolutionTest.activeProfileDependenciesFollowDeclarationOrder` |
| L-P2-C-001 | plugin management | Kept coordinates as written and merged in its own order | Maven merges and orders plugins and plugin management over the raw models. Coordinates keep their `${...}`, and `ResolvedPom.getValue` interpolates them | Maven for the merge, rewrite for the values | — |
| L-P2-C-002 | modules of an aggregator | Lost `subprojects` whenever a re-resolution changed anything | Modules are kept | rewrite | — |
| L-P2-C-003 | POM without `<modelVersion>` | Accepted it | Accepted. `DefaultMavenResolution.ensureModelVersion` adds `4.0.0`, which Maven would otherwise require | rewrite | every `MavenParserTest` POM without a `<modelVersion>` |
| L-P2-C-004 | local and central in `ResolvedPom` repositories | Listed `local` and `central` ahead of the declared repositories | `ResolvedPom` lists declared and inherited repositories. Local and central join resolution through `addLocalRepository` and `addCentralRepository` | rewrite | `EffectiveMavenRepositoriesTest`, `FindRepositoryOrderTest` |
| L-P2-C-005 | plugin repositories | Dropped `<pluginRepositories>` on any resolution that changed the POM | Declared and inherited plugin repositories are kept | Maven | `SnapshotCoverageTest.pluginRepositoriesCaptured` |
| L-P2-D-001 | parent with the project's own groupId:artifactId | Accepted it | Rejected, as Maven's model validator does | Maven | `MavenParserTest.selfRecursiveParent` |
| L-P2-D-002 | recursive `${...}` expression | Left the placeholder as written | Model building fails on the cycle | Maven | `MavenParserTest.{selfReferencingPropertyDoesNotStackOverflow,cyclicPropertyReferenceDoesNotStackOverflow}`, `ResolvedPomTest.{projectVersion,dependencyWithCircularProjectVersionReference}` |
| L-P2-D-003 | parent without `pom` packaging | Accepted it | Rejected | Maven | — |
| L-P2-D-004 | aggregator without `pom` packaging | Accepted it | Rejected at parse, a warning while recipes run (L-R-002) | Maven at parse | — |
| L-P2-D-005 | dependency without a version | Built the model and failed later, at download | Rejected at parse. While recipes run, that dependency fails (L-R-002) | Maven at parse | `MavenParserTest.invalidDirect`, `MavenDependencyFailuresTest.unresolvablePlaceholderCoordinatesRejectedAtModelBuild` |
| L-P2-D-006 | duplicate managed dependencies | Kept one per groupId:artifactId:classifier:type, the first | Same. Maven keeps every entry, but `getManagedDependency` looks up by that key, so duplicates carry nothing | rewrite | `MavenParserTest$DependencyManagement.allDependencyManagementEntryVariants_allDependencyVariants` |
| L-P2-D-007 | `${...}` in the project's coordinates | Interpolated them | Same, through `ResolvedPom.getValue` | rewrite | `MavenParserTest.{propertyFromMavenConfig,circularMavenProperty,multipleCiFriendlyVersionPlaceholders,groupIdAndArtifactIdAsProperties}` |
| L-P2-D-008 | properties injected through `MavenParser.builder().property(...)` | They overrode a POM property of the same name | Same | rewrite | `MavenParserTest.projectVersionPropertyOverriddenByBuilderProperty` |
| L-P2-E-001 | system scope with a missing or relative `<systemPath>` | Accepted it | Rejected at parse, a warning while recipes run (L-R-002) | Maven at parse | `AddDependencyTest.handlesSystemScopeToAllowableScopeChange`, `NoSystemScopeDependenciesTest` |
| L-P2-E-002 | `latest` or `release` in `<dependencyManagement>` | Resolved it to a concrete version, which changed over time | Kept as written, as in Maven's effective model | Maven | `MavenParserTest.latestOrReleaseVersionInDependencyManagement` |
| L-P2-E-003 | managed dependencies from a profile in an imported BOM | Activated profiles by environment variable, so a property-negation profile in `infinispan-bom` never contributed its four managed dependencies to `spring-boot-dependencies:3.2.4` | Profiles activate by property, and the four entries are present | Maven | `NestedImportBomTest.profileNegationActivatedImportsAreIncluded` |
| L-P3-A-001 | widest scope of a conflict winner | — | A coordinate declared `runtime` on one path and `compile` on another stays on the compile classpath. `mvn dependency:tree` on `grpc-core:1.60.1` confirmed it for `error_prone_annotations` | Maven | `CompileScopeWideningTest.wideningToCompileMatchesMaven` |
| L-P3-C-001 | `requested` of a transitive dependency | Recorded the declaring POM's version as written, null when managed | Same, with `${project.groupId}` interpolated before matching and reactor members readable | rewrite | — |
| L-P3-C-002 | `effectiveExclusions` | Recorded every coordinate its exclusions pruned, attributed to the shallowest declarer | Same, from Maven's graph | rewrite | — |
| L-P3-C-003 | repository of a dependency reached through a reactor member | Recorded the repository, `datedSnapshotVersion` and licenses | Same. Attribution accumulates across collects, so a descriptor served from Maven's cache stays attributed | rewrite | — |
| L-P3-C-004 | transitive closure | Some POMs resolved to a different set of transitive dependencies | Each case was checked against Maven. L-P3-D-001 and L-P3-A-001 are settled, and the rest is L-P3-D-003 (b) under Open | — | — |
| L-P3-C-005 | download failure message | `Unable to download POM: <gav>. Tried repositories: <uri>: HTTP 404` | Same. The transporter records the status, because Maven Resolver drops it from a not-found exception | rewrite | `DependencyGraphCollectorTest.missingDirectIsToleratedAndFlagged` |
| L-P3-C-006 | resolution events | Emitted events in its own order | Events arrive in a different order. `downloadError` fires once for each POM that every repository lacks, with a null containing POM | rewrite | — |
| L-P3-D-001 | test and provided scope of a test- or provided-scoped dependency | Included that dependency's compile and runtime dependencies | Same, as `mvn dependency:tree` does | Maven | `MavenParserTest.{parse,diamondProblem,inheritScopeFromDependencyManagement}` |
| L-P3-D-002 | `~/.m2` as a source | Served a jar-packaged artifact from a file repository only when its jar was there and not empty | Same, in `RepositoryPomReader` | rewrite | — |
| L-P3-D-004 | re-resolution without a change | Returned the caller's `ResolvedPom` when nothing changed | Same, through `DefaultMavenResolution.threadingEqual` | rewrite | `IdentityContractsTest.resolveWithoutChangeReturnsSameInstance` |
| L-P3-E-001 | a POM's own duplicate dependency declarations | Kept both in `requestedDependencies` | Same, in `EffectivePomMapper.mergeRequested` | rewrite | — |
| L-P3-E-002 | `requested` of a transitive dependency declared in its declarer's parent | Recorded the parent's declaration | Same | rewrite | `UpgradeDependencyVersionTest.{upgradeVersionDefinedViaImplicitPropertyInRemoteParent,upgradeVersionDefinedViaExplicitPropertyInRemoteParent}` |
| L-P3-E-003 | default plugin groupId | — | Comes out as `org.apache.maven.plugins`. An earlier, shaded build of the new resolution relocated it. Maven's classes are no longer relocated | Maven | — |
| L-P3-E-004 | `RELEASE` or `LATEST` as a direct dependency's version | Resolved it through metadata | Same, before collection | Maven | `MetaversionResolutionTest.{releaseMetaversionResolvesToReleaseVersion,latestMetaversionResolvesToLatestVersion}` |
| L-P3-E-005 | duplicate groupId:artifactId with a different scope, classifier or type | Resolved each scope's last matching declaration | The last of two same-type, same-classifier declarations wins. Different types or classifiers both resolve | Maven | `MavenParserTest.lastListedDependencyIsUsedForScope`, `RemoveDuplicateDependenciesTest.{keepDependencyWithClassifier,keepDependencyWithType}` |
| L-P3-G-001 | `${project.parent.*}` in a transitive dependency's `requested` | Interpolated it | Same | rewrite | — |
| L-P3-G-002 | `<os>`, `<jdk>` and `<file>` profile activation | Never activated them | Activated from the host JVM's system properties and file system, as in Maven. `MavenExecutionContextView.setActivationSystemProperties` pins the properties | Maven | — |
| L-P3-G-003 | repository of a transitive dependency | Searched the parent's repositories too | Same. Collection uses the parent-merged repositories in declaration order | rewrite | — |
| L-P3-G-004 | a `system` dependency from a `<file>`-activated profile | Never added it | Added when the profile activates (L-P3-G-002) | Maven | — |
| L-P4-B-001 | `<distributionManagement><relocation>` | Ignored it | Followed | Maven | `IdentityContractsTest.relocatedCoordinateResolvesTarget`, `ChangeDependencyGroupIdAndArtifactIdTest.changeGroupIdOnWildcardArtifacts` |
| L-P4-B-002 | empty `<classifier/>` in a transitive declaration | Recorded `""` | Same | rewrite | — |
| L-P4-C-001 | overrides of Maven Resolver's components | — | `CollectRepositorySystemSupplier` extends `HttpSenderRepositorySystemSupplier`, so collection and model building share the transport and its other overrides | rewrite | `SupplierOverrideParityTest` |
| L-P4-C-002 | metadata during collection | — | Read and written through `MavenPomCache`'s metadata region, like POM bytes | rewrite | `MetadataRegionRoutingTest` |
| L-P5-A-001 | plugin configuration | Kept `${...}` as written | Same. Recipes that need a value call `ResolvedPom.getValue` | rewrite | `UpdateMavenProjectPropertyJavaVersionTest.updateChildProperty` |
| L-P5-B-001 | a JVM system property with the name of a POM property | The system property won | The POM property wins. Only injected properties override it (L-P2-D-008) | Maven | `MavenParserTest.pomPropertyTakesPrecedenceOverSystemProperty` |
| L-P5-C-001 | `scope=import` without `type=pom` | Imported it | Kept as an ordinary managed dependency, as in Maven | Maven | `MavenParserTest.circularImportDependency` |
| L-P5-C-002 | a direct dependency with an invalid POM | Resolved it without transitive dependencies | Same | Maven | `MavenDependencyFailuresTest.unresolvableTransitiveDependencyDueToInvalidPom` |
| L-P5-C-003 | Maven 1 POM (`<pomVersion>`) | Skipped dependency resolution | Same, so `ModernizeObsoletePoms` can rewrite it | rewrite | `MavenDependencyFailuresTest.oldPomVersionNoDependencyResolution`, `ModernizeObsoletePomsTest.oldPom` |
| L-P5-C-004 | http repositories | Probed https first for each http repository | The transporter retries an http request over https when it fails to connect, and keeps https once it answers | rewrite | `MavenParserTest.mirrorsAndAuth` |
| L-R-001 | dependency whose POM no repository has | Failed resolution | Stays in the graph without transitive dependencies. The resolution listener hears about it, and while recipes run `UpdateMavenModel` warns on a direct one. A POM that could not be fetched (a 5xx, a timeout, a refused credential) still fails. This replaces L-P3-D-003 (a) | Maven | `MavenDependencyFailuresTest.{unresolvableDependency,transitiveDependencyWithoutPomStaysInTheGraph}`, `DependencyGraphCollectorTest.{missingJarTransitiveIsTolerated,missingDirectIsToleratedAndFlagged,unavailableJarTransitiveFails,unavailableDirectFails}` |
| L-R-002 | model problems while recipes run | Accepted them | A missing dependency version, a missing or relative `<systemPath>` and an aggregator without `pom` packaging are warnings while a recipe run is in progress. A recipe passes through such states between edits | rewrite | `NoSystemScopeDependenciesTest` |
| L-R-003 | repositories that can never be requested | Skipped a repository with an unresolved `${...}` URL, the 0.0.0.0 address or a scheme other than http(s) or file | Same, for the request list and for repositories that POMs declare, with a `repositoryAccessFailed` event. Maven fails on such a repository | rewrite | `ResolverSettingsTest.repositoriesThatCanNeverBeRequestedAreLeftOutAndReported`, `DependencyGraphCollectorTest.repositoryThatCanNeverBeRequestedLeavesAMissingPomNotFound` |

## Open

| id | area | difference | pinned by |
|---|---|---|---|
| L-P3-D-003 (b) | version mediation | A few version-range and mediation differences from the former resolver have not been explained against Maven | — |
| L-P3-E-006 | a coordinate declared twice in a transitive descriptor | `org.eclipse.persistence.moxy:4.0.0` declares `persistence.core` as compile, then test. Maven leaves it off the compile classpath, and resolution includes it. "Last declaration wins" is not the cause: a POM shaped the same way resolves into compile under both resolvers | — |
| L-R-004 | versions that `UpgradeDependencyVersion` retains when a parent and its child import the same BOM | The child now sees the parent's retained managed dependencies where the former resolver saw a stale model, so `RetainVersionsModulesTest.parentAndChildImportingSameBomRetainRemovedManagement` fails in both orders. To be settled with the dependency recipe work | `RetainVersionsModulesTest.parentAndChildImportingSameBomRetainRemovedManagement` (failing) |
