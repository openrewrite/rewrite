/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://docs.moderne.io/licensing/moderne-source-available-license
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.javascript.internal.lock.pnpm;

import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.lock.CannotKnow;
import org.openrewrite.javascript.internal.lock.ValidateNpmPackageName;
import org.openrewrite.javascript.semver.NodeSemver;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The pnpm release an install is reproduced as. The port follows pnpm 11.2.2; what another release does differently is
 * asked here, one question per upstream change, named for what pnpm does and answered by the release that changed it
 * (tag {@code v<release>} of pnpm/pnpm, as the release's bundle holds the module). The ported modules read as
 * 11.2.2's source with each other release's branch beside it.
 * <p>
 * Every question is answered through {@link #atLeast}, and nothing else reads the version but where pnpm names its own
 * ({@link #version()}). Where the inputs do not say which release of a range installs (a range the project names
 * whose pick the inputs do not hold, corepack and pnpm run directly starting different ones), the release is every
 * release of {@link PnpmReleases#PROVEN} it may be, and a question their answers to differ on is cannot-know.
 */
public final class PnpmRelease {

    private static final Pattern VERSION = Pattern.compile("(\\d+)\\.(\\d+)\\.(\\d+)");

    /**
     * The release the port follows.
     */
    public static final PnpmRelease PORTED = of("11.2.2");

    /**
     * The version, or the range the inputs leave it at.
     */
    private final String name;

    /**
     * The releases it may be, ascending, as major, minor and patch.
     */
    private final List<int[]> releases;

    private PnpmRelease(String name, List<int[]> releases) {
        this.name = name;
        this.releases = releases;
    }

    /**
     * The release of a version such as {@code 11.5.1}; a prerelease or a range names none.
     */
    public static PnpmRelease of(String version) {
        return new PnpmRelease(version, Collections.singletonList(parse(version)));
    }

    /**
     * One of {@code releases}, ascending, which {@code range} names where the inputs do not say which installs.
     */
    static PnpmRelease oneOf(String range, List<String> releases) {
        if (releases.isEmpty()) {
            throw new IllegalArgumentException("no release of " + range);
        }
        if (releases.size() == 1) {
            return of(releases.get(0));
        }
        List<int[]> parsed = new ArrayList<>();
        for (String release : releases) {
            parsed.add(parse(release));
        }
        return new PnpmRelease(range, Collections.unmodifiableList(parsed));
    }

    private static int[] parse(String version) {
        Matcher m = VERSION.matcher(version);
        if (!m.matches()) {
            throw new IllegalArgumentException("not a pnpm release: " + version);
        }
        return new int[]{Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3))};
    }

    /**
     * Whether this is the given release or a later one: the one way a ported module asks about its release.
     *
     * @throws CannotKnow where this is one of several releases, some of them before that release and some not
     */
    public boolean atLeast(int major, int minor, int patch) {
        int at = 0;
        for (int[] release : releases) {
            int c = Integer.compare(release[0], major);
            if (c == 0) {
                c = Integer.compare(release[1], minor);
            }
            if (c == 0) {
                c = Integer.compare(release[2], patch);
            }
            if (c >= 0) {
                at++;
            }
        }
        if (at == releases.size()) {
            return true;
        }
        if (at == 0) {
            return false;
        }
        throw new CannotKnow("the pnpm release that installs the project, one of " + name + ", where the releases " +
                             "from " + major + "." + minor + "." + patch + " install it otherwise than those before");
    }

    /**
     * Whether the release, or one it may be, answers {@code question} with yes: where none does, what the answer would
     * choose between need not be worked out.
     */
    static boolean maybe(BooleanSupplier question) {
        try {
            return question.getAsBoolean();
        } catch (CannotKnow releases) {
            return true;
        }
    }

    /**
     * pnpm 11 moved non-network settings from npm-conf's .npmrc files to pnpm-workspace.yaml.
     */
    boolean readsSettingsFromNpmrc() {
        return !atLeast(11, 0, 0);
    }

    /**
     * pnpm 11 removed package.json's pnpm settings and Yarn resolutions. pnpm 10's
     * config/config src/getOptionsFromRootManifest.ts reads them before the workspace's settings.
     */
    boolean readsSettingsFromRootManifest() {
        return !atLeast(11, 0, 0);
    }

    /**
     * pnpm hashes the lock's packageExtensionsChecksum (pnpm/pnpm#8533) and a peer suffix longer than
     * peersSuffixMaxLength (pnpm/pnpm dcd2917ec) with sha256 from 10.0.0; before, with md5: the checksum as
     * {@code createObjectChecksum}'s hex of the deep-sorted JSON, the suffix as {@code createBase32Hash}'s base32.
     */
    boolean hashesWithSha256() {
        return atLeast(10, 0, 0);
    }

    /**
     * sortLockfileKeys sorts an importer's dependency fields as any other key from 10.0.0, which dropped the lockfile
     * v6 root's dependencies, optionalDependencies, devDependencies and dependenciesMeta from its root keys
     * (pnpm/pnpm#8866); before, they sort first, in that order, by those root keys.
     */
    boolean sortsImporterDependencyFieldsAsOtherKeys() {
        return atLeast(10, 0, 0);
    }

    /**
     * manage-package-manager-versions is on by default from 10.0.0 (pnpm/pnpm dfcf0347c), so that pnpm switches to the
     * release a {@code packageManager} pnpm pin names; before, it is off and pnpm run directly checks only that the
     * pin names pnpm, and the release only under package-manager-strict-version.
     */
    boolean managesPackageManagerVersionsByDefault() {
        return atLeast(10, 0, 0);
    }

    /**
     * getConfig reads a {@code packageManager} without an {@code @} as a name without a version from 9.12.3
     * (pnpm/pnpm#8697); before, parsePackageManager reads the version after an {@code @} that is not there, and every
     * command fails with a TypeError.
     */
    boolean readsAPackageManagerWithoutAVersion() {
        return atLeast(9, 12, 3);
    }

    /**
     * package-requester checks a dependency's engines.pnpm no longer from 9.0.4 (pnpm/pnpm#7968); before, against the
     * running pnpm, so that one it does not satisfy fails under engine-strict and leaves an optional dependency out.
     */
    boolean ignoresTheEnginesPnpmOfDependencies() {
        return atLeast(9, 0, 4);
    }

    /**
     * resolveDependency takes the locked version in place of a locked dependency's range, or of the version of its npm:
     * alias, from 9.0.4 (pnpm/pnpm#7967); before, in place of the whole specifier, so that an alias is requested by its
     * own name and a dist-tag stays at the locked version.
     */
    boolean replacesOnlyTheVersionOfALockedSpecifier() {
        return atLeast(9, 0, 4);
    }

    /**
     * replaceVersionInPref appends the locked version to an npm: alias that names none from 9.0.5 (pnpm/pnpm#7982);
     * in 9.0.4 the version replaces what follows the alias's last {@code @}, the whole alias where it has none.
     */
    boolean appendsTheLockedVersionToAnAliasWithoutOne() {
        return atLeast(9, 0, 5);
    }

    /**
     * hoistPeers takes the highest preferred version of a missing required peer, prereleases included, from 9.0.5
     * (pnpm/pnpm#7981); before, the highest stable one, none where there are only prereleases.
     */
    boolean hoistsAPrereleasePeerVersion() {
        return atLeast(9, 0, 5);
    }

    /**
     * resolveRootDependencies hoists an importer's missing optional peers once, after its required ones, at the
     * highest preferred version their ranges take, from 9.1.0 (pnpm/pnpm#8028); before, with the required peers of
     * each round, as every preferred version of them.
     */
    boolean hoistsAnOptionalPeerInItsRanges() {
        return atLeast(9, 1, 0);
    }

    /**
     * resolvePeersOfChildren resolves the children whose alias a parent already provides before the others from 9.1.3
     * (pnpm/pnpm#8106); before, after them.
     */
    boolean resolvesTheRepeatedChildrenFirst() {
        return atLeast(9, 1, 3);
    }

    /**
     * Reading a project's manifest compares the pnpm version its packageManager pins only under
     * package-manager-strict-version from 9.2.0 (pnpm/pnpm#8166); before, as a string with the running version, which
     * fails outside a workspace on another, and a packageManager of pnpm without a version fails with a TypeError.
     */
    boolean comparesThePinnedPnpmVersionOnlyUnderStrictVersion() {
        return atLeast(9, 2, 0);
    }

    /**
     * createPeersDirSuffix hashes a peers suffix longer than peers-suffix-max-length from 9.3.0 (pnpm/pnpm#8177), a
     * setting the lock records; before, every suffix is kept whole, and pnpm has no such setting.
     */
    boolean shortensAPeersSuffixLongerThanItsMaxLength() {
        return atLeast(9, 3, 0);
    }

    /**
     * pnpm reads the catalogs of pnpm-workspace.yaml and resolves a {@code catalog:} spec from them from 9.5.0
     * (pnpm/pnpm#8122); before, it ignores them and takes such a spec to the resolvers, none of which supports it.
     */
    boolean readsCatalogs() {
        return atLeast(9, 5, 0);
    }

    /**
     * A named catalog that is null is {@code ERR_PNPM_INVALID_WORKSPACE_CONFIGURATION} from 11.0.1 (pnpm/pnpm#11231);
     * before, reading its entries throws a TypeError.
     */
    boolean rejectsANullNamedCatalog() {
        return atLeast(11, 0, 1);
    }

    /**
     * getContext takes the project installed outside a workspace as a workspace package from 9.5.0 (pnpm/pnpm#8248),
     * which its own {@code workspace:} specs and its linked dependencies resolve to; before, there are none.
     */
    boolean takesTheProjectOutsideAWorkspaceAsAWorkspacePackage() {
        return atLeast(9, 5, 0);
    }

    /**
     * main checks the root's {@code packageManager}, which getConfig parses, from 9.7.0 (pnpm/pnpm#8363); before,
     * reading a project's manifest checks its own, under package-manager-strict outside a workspace and with a warning
     * for every project of one.
     */
    boolean parsesThePackageManagerInGetConfig() {
        return atLeast(9, 7, 0);
    }

    /**
     * parseOverrides resolves an override to {@code catalog:} from the catalog from 9.6.0 (pnpm/pnpm#8321); before,
     * the lock records it as given and the overridden dependency takes it to the resolvers.
     */
    boolean resolvesCatalogsInOverrides() {
        return atLeast(9, 6, 0);
    }

    /**
     * An override whose selector does not parse fails with parseOverrides' own ERR_PNPM_INVALID_SELECTOR from 9.6.0
     * (pnpm/pnpm#8321); before, createVersionsOverrider rethrows it as ERR_PNPM_INVALID_OVERRIDES_SELECTOR, its message
     * followed by " in pnpm.overrides".
     */
    boolean failsAnOverrideSelectorAsParseOverridesDoes() {
        return atLeast(9, 6, 0);
    }

    /**
     * resolveRootDependencies repeats the hoisting of every importer's peers while one hoists an optional peer from
     * 9.7.0 (pnpm/pnpm#8330), so that the peers of a hoisted optional peer are installed too; before, each importer
     * hoists its optional peers once, after its required ones.
     */
    boolean installsThePeersOfHoistedOptionalPeers() {
        return atLeast(9, 7, 0);
    }

    /**
     * checkPlatform's checkList accepts an os, cpu or libc list of negations alone that names none of the
     * supportedArchitectures, from 11.0.2 (pnpm/pnpm#11375); before, it counts the negations once for every one of
     * them and accepts the list where they are as many as its entries, so that two of them refuse {@code [!win32]}.
     */
    boolean acceptsNegationsForAnyNumberOfValues() {
        return atLeast(11, 0, 2);
    }

    /**
     * checkPlatform's checkList leaves out the entries of an os, cpu or libc list that are no string from 9.8.0
     * (pnpm/pnpm#8431), and fails on one that is no list; before, it reads every entry, so that a null one fails, and
     * finds no entry in what is no list.
     */
    boolean skipsPlatformEntriesThatAreNoString() {
        return atLeast(9, 8, 0);
    }

    /**
     * A package's own name is no peer of it from 9.15.1 (pnpm/pnpm#8892); before, a package that names itself among
     * its peerDependencies keeps that peer, which its lock entry lists and its snapshot resolves to itself.
     */
    boolean leavesOutAPackageAsItsOwnPeer() {
        return atLeast(9, 15, 1);
    }

    /**
     * A project's peerDependencies are validated from 10.0.0 (pnpm/pnpm#8942), and one that is no range, nor a
     * {@code workspace:} or {@code catalog:} spec, fails; before, they are not, and such a peer installs as given.
     */
    boolean validatesProjectPeerSpecifiers() {
        return atLeast(10, 0, 0);
    }

    /**
     * {@code pnpm add} saves a dependency the default catalog holds as {@code catalog:} from 10.0.0 (pnpm/pnpm#8870);
     * before, it saves the specifier as given.
     */
    boolean savesAnAddedDependencyAsTheDefaultCatalogs() {
        return atLeast(10, 0, 0);
    }

    /**
     * pnpm reads a lockfile v6, and a lock without importers, converting either to the lockfile v9 form, until 10.0.0
     * (pnpm/pnpm#8866); from then it ignores a v6 lock.
     */
    boolean convertsALockfileV6() {
        return !atLeast(10, 0, 0);
    }

    /**
     * The lock's settings.injectWorkspacePackages is written and checked against the setting from 10.0.0
     * (pnpm/pnpm#8836); before, pnpm has no such setting and leaves the lock's settings to the three it has.
     */
    boolean checksTheLockInjectWorkspacePackagesSetting() {
        return atLeast(10, 0, 0);
    }

    /**
     * npm-conf takes {@code userconfig}, {@code globalconfig} and {@code prefix}, which name the files it loads as the
     * user's and the global config, from the command line, the environment, the builtin and the default config alone
     * from pnpm 10.34.3 (pnpm/pnpm#12328, @pnpm/npm-conf 3.0.3); before, a project's or workspace's .npmrc names them
     * too (3.0.0 and 3.0.2).
     */
    boolean loadsTheUserAndGlobalConfigFromTrustedSettings() {
        return atLeast(11, 0, 0) || atLeast(10, 34, 3);
    }

    /**
     * General settings in pnpm-workspace.yaml are read from 10.5.0; before, only packages and catalogs.
     */
    public boolean readsSettingsFromWorkspaceManifest() {
        return atLeast(10, 5, 0);
    }

    /**
     * pnpm bundles normalize-registry-url 2.0.1 from 10.28.1 (pnpm/pnpm#10470), which serializes a registry URL as
     * WHATWG URL does (a default port dropped, the host lowercased) before it adds the trailing slash; before, 2.0.0
     * adds the slash alone.
     */
    boolean normalizesTheRegistryUrlAsAUrl() {
        return atLeast(11, 0, 0) || atLeast(10, 28, 1);
    }

    /**
     * minimumReleaseAge and minimumReleaseAgeExclude are settings from 10.16.0 (pnpm/pnpm#9957); before, an .npmrc's
     * {@code minimum-release-age} is read into no setting.
     */
    boolean readsMinimumReleaseAge() {
        return atLeast(10, 16, 0);
    }

    /**
     * pnpm 11 defaults minimumReleaseAge to one day; pnpm 10 leaves it unset (the resolver uses zero).
     */
    boolean defaultsToOneDayReleaseAge() {
        return atLeast(11, 0, 0);
    }

    /**
     * pnpm 10's store controller fetches full metadata where minimumReleaseAge is set and the registry has no time
     * field, from 10.16.0 (pnpm/pnpm#9957); pnpm 11, which defaults the age to a day, does not.
     */
    boolean fetchesFullMetadataUnderAReleaseAge() {
        return !atLeast(11, 0, 0) && atLeast(10, 16, 0);
    }

    /**
     * A minimumReleaseAge pnpm 10 reads from 10.16.0 to 10.32.x: what it excludes, how it falls back on dist-tags,
     * and how an optional dependency without a mature version fails, changed in 10.17.0 (pnpm/pnpm#9984,
     * pnpm/pnpm#9988), 10.17.1 (pnpm/pnpm#10004), 10.19.0 (pnpm/pnpm#10059), 10.20.0 (pnpm/pnpm#10118,
     * pnpm/pnpm#10130) and 10.25.0 (pnpm/pnpm#10289). The port has the rules of 10.33.0, so that the versions
     * those releases resolve under a release age are cannot-know.
     */
    boolean readsAReleaseAgeThePortDoesNot() {
        return !atLeast(11, 0, 0) && atLeast(10, 16, 0) && !atLeast(10, 33, 0);
    }

    /**
     * trustPolicy, trustPolicyExclude and trustPolicyIgnoreAfter are read from 10.21.0 (pnpm/pnpm#10103); before,
     * no setting.
     */
    boolean readsTrustPolicy() {
        return atLeast(11, 0, 0) || atLeast(10, 21, 0);
    }

    /**
     * A trustPolicy pnpm 10 reads from 10.21.0 to 10.32.x: trustPolicyExclude from 10.22.0 (pnpm/pnpm#10168), an
     * optional dependency that fails the check fails the install from 10.23.0 (pnpm/pnpm#10211), a prerelease's
     * evidence is ignored for a stable version from 10.24.0 (pnpm/pnpm#10227), an excluded package needs no time
     * from 10.25.0 (pnpm/pnpm#10292), and trustPolicyIgnoreAfter is read from 10.27.0 (pnpm/pnpm#10359). The port
     * has the rules of 10.33.0, so that the versions those releases resolve under no-downgrade are cannot-know.
     */
    boolean readsATrustPolicyThePortDoesNot() {
        return !atLeast(11, 0, 0) && atLeast(10, 21, 0) && !atLeast(10, 33, 0);
    }

    /**
     * Optional dependencies request full metadata for libc from 10.28.2 (pnpm/pnpm#10455).
     */
    boolean fetchesFullMetadataForOptionalDependencies() {
        return atLeast(10, 28, 2);
    }

    /**
     * strictPeerDependencies fails over the peer issues peerDependencyRules leave from 10.11.0 (pnpm/pnpm#9505);
     * before, over all of them, the reporter printing only those its rules leave, and nothing where it leaves none.
     */
    boolean filtersPeerIssuesByTheRules() {
        return atLeast(11, 0, 0) || atLeast(10, 11, 0);
    }

    /**
     * Below 10.11.0, the reporter renders the peer issues by the config's peerDependencyRules from 10.6.2
     * (pnpm/pnpm#9245); before, by the root manifest's {@code pnpm.peerDependencyRules} alone.
     */
    boolean reportsTheRulesOfTheConfig() {
        return atLeast(11, 0, 0) || atLeast(10, 6, 2);
    }

    /**
     * peerDependencyRules leave out a missing peer every dependent takes as optional from 10.11.1 (pnpm/pnpm#9567).
     */
    boolean leavesOutAMissingOptionalPeer() {
        return atLeast(11, 0, 0) || atLeast(10, 11, 1);
    }

    /**
     * getOptionsFromPnpmSettings reads every setting of pnpm-workspace.yaml from 10.6.0 (pnpm/pnpm#9211); before,
     * the ones the root manifest's pnpm field holds.
     */
    boolean readsEverySettingFromTheWorkspaceManifest() {
        return atLeast(11, 0, 0) || atLeast(10, 6, 0);
    }

    /**
     * getOptionsFromPnpmSettings drops empty overrides from 10.5.1 (pnpm/pnpm#9176); before, the root manifest's
     * empty ones replace pnpm-workspace.yaml's.
     */
    boolean dropsEmptyOverrides() {
        return atLeast(11, 0, 0) || atLeast(10, 5, 1);
    }

    /**
     * workspace.root-finder takes pnpm-workspaces.yaml and pnpm-workspaces.yml for misspellings from 10.5.1
     * (pnpm/pnpm#9173); before, pnpm-workspace.yml alone.
     */
    boolean detectsMisspelledWorkspaceManifests() {
        return atLeast(11, 0, 0) || atLeast(10, 5, 1);
    }

    /**
     * getConfig derives useLockfile after reading pnpm-workspace.yaml from 11.0.0; before, from the lockfile setting
     * as .npmrc leaves it.
     */
    boolean readsTheLockfileSettingFromTheWorkspaceManifest() {
        return atLeast(11, 0, 0);
    }

    /**
     * getConfig derives useGitBranchLockfile after reading pnpm-workspace.yaml from 10.21.0 (pnpm/pnpm#10139);
     * before, from the gitBranchLockfile setting as .npmrc leaves it.
     */
    boolean readsGitBranchLockfileFromTheWorkspaceManifest() {
        return atLeast(11, 0, 0) || atLeast(10, 21, 0);
    }

    /**
     * validatePeerDependencies takes a project peer that holds a {@code workspace:} or {@code catalog:} spec within a
     * wider range from 10.1.0 (pnpm/pnpm#8946); before, only one that starts with it.
     */
    boolean acceptsAWorkspaceOrCatalogPeerWithinARange() {
        return atLeast(11, 0, 0) || atLeast(10, 1, 0);
    }

    /**
     * An override of a peer whose value is no peer range goes to the package's dependencies from 10.2.0
     * (pnpm/pnpm#9000); before, peers are overridden as the other dependencies are.
     */
    boolean movesAnOverrideThatIsNoPeerRangeToDependencies() {
        return atLeast(11, 0, 0) || atLeast(10, 2, 0);
    }

    /**
     * The {@code catalog:} specs of an injected workspace package's dependencies are replaced from 10.6.5
     * (pnpm/pnpm#9266); before, no resolver supports them.
     */
    boolean replacesTheCatalogProtocolOfAnInjectedWorkspacePackage() {
        return atLeast(11, 0, 0) || atLeast(10, 6, 5);
    }

    /**
     * switchCliVersion installs as the running release where the packageManager version is not clean, such as
     * {@code v10.4.0}, from 10.4.0 (pnpm/pnpm#9057); before, it switches to it.
     */
    boolean keepsTheRunningReleaseForAPackageManagerVersionThatIsNotClean() {
        return atLeast(11, 0, 0) || atLeast(10, 4, 0);
    }

    /**
     * package-requester seeds the preferred version from currentPkg from 10.11.1 (pnpm/pnpm#9588).
     */
    boolean prefersTheCurrentPackageVersion() {
        return atLeast(10, 11, 1);
    }

    /**
     * resolvePeersOfChildren adds the peer edges of an npm-aliased child under its package's name too from 10.12.4
     * (pnpm/pnpm#9675); before, under its alias alone, so that a cycle through the package's name is not found and
     * its dependency paths wait for each other forever.
     */
    boolean findsPeerCyclesUnderTheNameOfAnAlias() {
        return atLeast(10, 12, 4);
    }

    /**
     * resolvePeersOfChildren finds the cycles of peers among the children's names from 9.13.1 (pnpm/pnpm#8755), and
     * among their aliases from 9.13.2 (pnpm/pnpm#8760); before, among their dependency tree nodes, so that a cycle
     * between two nodes and one between two aliases may cut other peers. The port has no 9.13.1 form.
     */
    boolean findsPeerCyclesAmongAliases() {
        return atLeast(9, 13, 1);
    }

    /**
     * resolvePeersOfNode keeps the peer provider a node inherits where its own child matches it in version, alias and
     * package name from 9.9.0 (pnpm/pnpm#8457); before, the child replaces it.
     */
    boolean keepsAnInheritedPeerProviderTheChildMatches() {
        return atLeast(9, 9, 0);
    }

    /**
     * calculateDepPath settles the path of a cyclic peer as its name and version from 9.12.0 (pnpm/pnpm#8584), for the
     * nodes that wait on it too; before, it only takes that name and version itself, and the others wait for the
     * peer's dependency path, which in some cycles from 9.9.0 is never settled.
     */
    boolean settlesACyclicPeersPathAsItsNameAndVersion() {
        return atLeast(9, 12, 0);
    }

    /**
     * The install command fetches full metadata where the root manifest's pnpm.supportedArchitectures sets libc from
     * 9.12.0 (pnpm/pnpm#8569), so that the lock records a package's libc; before, abbreviated metadata, which has none.
     */
    boolean fetchesFullMetadataForTheRootManifestsLibc() {
        return atLeast(9, 12, 0);
    }

    /**
     * An override to {@code -} removes the dependency from 9.12.0 (pnpm/pnpm#8576); before, it is the dependency's
     * specifier, a dist-tag the registry has not.
     */
    boolean removesADependencyAnOverrideSetsToADash() {
        return atLeast(9, 12, 0);
    }

    /**
     * A catalog entry's locked version is requested as the catalog's range, with that version its only preferred
     * one, from 10.27.0 (pnpm/pnpm#10370); before, the locked version itself is requested.
     */
    boolean requestsTheCatalogRangeOfALockedVersion() {
        return atLeast(10, 27, 0);
    }

    /**
     * resolveRootDependencies passes the workspace root's providers to hoistPeers from 10.15.0.
     */
    boolean hoistsPeersFromTheWorkspaceRoot() {
        return atLeast(10, 15, 0);
    }

    /**
     * hoistPeers takes the workspace root's dependency of a missing peer's alias, else of its package's name, by the
     * specifier it is saved with from 10.15.1 (pnpm/pnpm#9919); before, the one of its alias, by its version.
     */
    boolean hoistsTheRootSpecifierByAliasOrName() {
        return atLeast(10, 15, 1);
    }

    /**
     * satisfiesPackageManifest takes an importer whose locked version its unchanged range does not admit for one out
     * of date from 10.15.0 (pnpm/pnpm#9832); before, it is up to date.
     */
    boolean checksTheLockedVersionOfAnImporter() {
        return atLeast(10, 15, 0);
    }

    /**
     * hoistPeers reads a weighted preferred selector's type and omits a null maximum from 10.33.0.
     */
    boolean readsWeightedRequiredPeerSelectors() {
        return atLeast(10, 33, 0);
    }

    /**
     * hoistPeers takes the highest preferred version an exact peer version (an override's, say) names from 10.30.2
     * (pnpm/pnpm#10655), and under autoInstallPeers the version itself where none does; before, the highest
     * preferred version.
     */
    boolean hoistsAnExactPeerVersion() {
        return atLeast(11, 0, 0) || atLeast(10, 30, 2);
    }

    /**
     * pnpm 11 weights versions from the existing lock above direct dependency selectors. pnpm 10 keeps each
     * locked version as the bare selector type, without increasing an existing selector's weight.
     */
    boolean weightsLockedPreferredVersions() {
        return atLeast(11, 0, 0);
    }

    /**
     * Dot-prefixed workspace manifest misspellings are detected from 10.29.0.
     */
    boolean detectsDotPrefixedWorkspaceManifests() {
        return atLeast(10, 29, 0);
    }

    /**
     * A bare {@code workspace:} is read as {@code workspace:*}, a prerelease workspace version among those it takes,
     * from 10.29.0 (pnpm/pnpm#10436); before, its range is {@code ''}, which takes no prerelease.
     */
    boolean readsABareWorkspaceSpecAsAny() {
        return atLeast(11, 0, 0) || atLeast(10, 29, 0);
    }

    /**
     * getConfig takes the root alone ({@code ['.']}) for a pnpm-workspace.yaml without packages from 10.5.0
     * (pnpm/pnpm#9121), but in 10.29.0 to 10.29.1 (1dbbffb6a, put back by 595cd414f) and 10.31.0 to 10.32.0
     * (pnpm/pnpm#10127, put back by pnpm/pnpm#10927) leaves the patterns unset, as every release before 10.5.0 does,
     * so that findPackages takes every package.json ({@code ['.', '**']}).
     */
    boolean takesEveryManifestOfAWorkspaceWithoutPackages() {
        return !atLeast(11, 0, 0) && (!atLeast(10, 5, 0) || atLeast(10, 29, 0) && !atLeast(10, 29, 2) ||
                                     atLeast(10, 31, 0) && !atLeast(10, 32, 1));
    }

    /**
     * pnpm 11.19.0 bundles @yarnpkg/extensions 2.0.7, which adds the peers of vite-plugin-vue-devtools, the Parcel
     * resolvers and the Volar packages; before, 2.0.6.
     */
    boolean usesCompatibilityDatabase207() {
        return atLeast(11, 19, 0);
    }

    /**
     * The compatibility database extends only a dependency's manifest, never a project's, which the project's own
     * packageExtensions still extend (pnpm/pnpm#13670), from 11.28.1; before, every manifest.
     */
    boolean extendsOnlyDependenciesByTheCompatibilityDatabase() {
        return atLeast(11, 28, 1);
    }

    /**
     * pnpm's own compatibility entries, tslib for @angular/build and unplugin for @nuxt/vite-builder, are merged after
     * @yarnpkg/extensions from 11.21.0 (pnpm/pnpm#13727); before, there are none.
     */
    boolean addsPnpmsOwnCompatibilityEntries() {
        return atLeast(11, 21, 0);
    }

    /**
     * pnpm 10 bundles @yarnpkg/extensions 2.0.3; pnpm 11's compatibility database is 2.0.6.
     */
    boolean usesCompatibilityDatabase206() {
        return atLeast(11, 0, 0);
    }

    /**
     * pnpm 10.0.0 bundles @yarnpkg/extensions 2.0.3 (pnpm/pnpm 7fb437186), which adds eslint-import-resolver-vite's
     * dependencies; pnpm 9 bundles 2.0.1.
     */
    boolean usesCompatibilityDatabase203() {
        return atLeast(10, 0, 0);
    }

    /**
     * pnpm 9.0.0 bundles @yarnpkg/extensions 2.0.1 (pnpm/pnpm#7460), which narrows babel-preset-react-app's and
     * connect-mongo's selectors and adds the peers of vite-plugin-vuetify and webpack-plugin-vuetify; pnpm 8 bundles
     * 2.0.0-rc.22.
     */
    boolean usesCompatibilityDatabase201() {
        return atLeast(9, 0, 0);
    }

    // @pnpm/lockfile.utils src/toLockfileResolution.ts and pkgSnapshotToResolution.ts, @pnpm/lockfile.fs
    // src/lockfileFormatConverters.ts

    /**
     * A git-hosted tarball's resolution (codeload.github.com, gitlab.com, bitbucket.org) carries
     * {@code gitHosted: true}, written by toLockfileResolution and added to a lock read without it, from 11.0.7
     * ("Pin the integrity of git-hosted tarballs"); before, there is no such field, and a lock's is not written back.
     * pnpm 10 marks them from 10.33.4 (pnpm/pnpm#11491).
     */
    boolean marksGitHostedTarballs() {
        return !atLeast(11, 0, 0) ? atLeast(10, 33, 4) : atLeast(11, 0, 7);
    }

    /**
     * Under {@code lockfileIncludeTarballUrl: false}, the default, a {@code file:} or git-hosted tarball URL is kept in
     * the lock, from 11.0.3 (pnpm/pnpm#11410); in 11.0.0 to 11.0.2 the resolution is the integrity alone. pnpm 10
     * keeps them.
     */
    boolean keepsALocalOrGitHostedTarballUrl() {
        return !atLeast(11, 0, 0) || atLeast(11, 0, 3);
    }

    /**
     * A snapshot whose dep path is a {@code file:} tarball and whose resolution names no tarball resolves to the dep
     * path's, from 11.0.3 (pkgSnapshotToResolution, pnpm/pnpm#11410); before, to the registry's tarball of its name
     * and version.
     */
    boolean recoversALocalTarballFromItsDepPath() {
        return atLeast(11, 0, 3);
    }

    /**
     * Under {@code lockfileIncludeTarballUrl: false}, the default, a tarball URL the registry, name and version do not
     * give is kept in the lock, from 11.0.8 (pnpm/pnpm#11276); before, the resolution is the integrity alone.
     */
    boolean keepsATarballUrlTheRegistryCannotGive() {
        return !atLeast(11, 0, 0) || atLeast(11, 0, 8);
    }

    /**
     * A snapshot without a resolution whose dep path is a {@code file:} directory reads as that directory's
     * resolution, from 11.2.0 (convertToLockfileObject, for a pruned lock); before, it has none.
     */
    boolean readsADirectoryResolutionFromItsDepPath() {
        return atLeast(11, 2, 0);
    }

    /**
     * A locked registry tarball without an integrity is {@code ERR_PNPM_MISSING_TARBALL_INTEGRITY}, from 11.4.0
     * (pkgSnapshotToResolution); before, it is resolved as it is. pnpm 10 requires it from 10.34.1
     * (pnpm/pnpm#12007).
     */
    boolean requiresALockedTarballsIntegrity() {
        return !atLeast(11, 0, 0) ? atLeast(10, 34, 1) : atLeast(11, 4, 0);
    }

    /**
     * pkgSnapshotToResolution of pnpm 10.34.1 lets any URL of a git host's ({@code https://codeload.github.com/},
     * {@code https://bitbucket.org/}, {@code https://gitlab.com/}) go without an integrity, as written and without
     * {@code tar.gz} in it, its own copy of isGitHostedTarballUrl; from 10.34.2 it asks lockfile.utils', as pnpm 11
     * does.
     */
    boolean exemptsAnyGitHostUrlFromTheLockedIntegrity() {
        return !atLeast(11, 0, 0) && !atLeast(10, 34, 2);
    }

    /**
     * A tarball URL is git-hosted in any case ({@code https://CodeLoad.GitHub.com/...}, {@code TAR.GZ}), and
     * lockfile.fs asks lockfile.utils, from 11.5.3; before, only as written in lower case. pnpm 10 reads the lock so
     * from 10.34.2 (pnpm/pnpm#12306), the lock written as before ({@link #writesGitHostedTarballUrlsInAnyCase}).
     */
    boolean matchesGitHostedTarballUrlsInAnyCase() {
        return !atLeast(11, 0, 0) ? atLeast(10, 34, 2) : atLeast(11, 5, 3);
    }

    /**
     * toLockfileResolution takes a tarball URL for git-hosted in any case from 11.5.3, as
     * {@link #matchesGitHostedTarballUrlsInAnyCase}; pnpm 10's (resolve-dependencies' updateLockfile.ts, its own copy
     * of isGitHostedTarballUrl) only as written in lower case.
     */
    boolean writesGitHostedTarballUrlsInAnyCase() {
        return atLeast(11, 5, 3);
    }

    /**
     * A resolution written with its tarball URL keeps its {@code path} (a git repository's subdirectory), from 11.7.0;
     * before, the path is left out.
     */
    boolean keepsATarballResolutionsPath() {
        return atLeast(11, 7, 0);
    }

    /**
     * A registry tarball URL with an escaped slash in any case ({@code @s%2Fp}) is the registry's own and left out
     * of the lock, only an http(s) protocol removed before comparing, from 11.9.0 (tarball-url's
     * isCanonicalRegistryTarballUrl); before, only {@code %2f} is unescaped, and the URL is kept.
     */
    boolean unescapesAnyCaseSlashInATarballUrl() {
        return atLeast(11, 9, 0);
    }

    /**
     * A tarball URL is git-hosted only as an https URL of a commit's archive ({@code codeload.github.com/<o>/<r>/
     * tar.gz/<sha>}, bitbucket.org's {@code <o>/<r>/get/<sha>.tar.gz}, gitlab.com's {@code api/v4/projects/<id>/
     * repository/archive.tar.gz?ref=<sha>} or {@code <o>/<r>/-/archive/<sha>/<name>.tar.gz}), a tarball that is no
     * string none, from 11.9.0 (resolver-base's isGitHostedTarballUrl, which toLockfileResolution, lockfile.fs, both
     * verifiers and the fetcher's classifyResolution share, the npm verifier in place of the {@code gitHosted} flag);
     * before, any URL of those hosts with {@code tar.gz} in it, and lockfile.fs fails on a tarball that is no string.
     */
    boolean recognizesOnlyCommitArchivesAsGitHosted() {
        return atLeast(11, 9, 0);
    }

    // @pnpm/lockfile.merger src/index.ts

    /**
     * A lock with git merge conflicts merges into one keeping its settings, catalogs, overrides,
     * packageExtensionsChecksum, untrackedPnpmfileReadPackageHook, patchedDependencies, neverBuiltDependencies,
     * onlyBuiltDependencies, time and keys it does not know (pnpm/pnpm#15488), from 11.28.0; before, only its
     * lockfileVersion, pnpmfileChecksum, ignoredOptionalDependencies, importers and packages.
     */
    boolean keepsTheConfigFieldsOfAMergedLock() {
        return atLeast(11, 28, 0);
    }

    // @pnpm/lockfile.fs src/yamlDocuments.ts

    /**
     * A lock with CRLF line ends reads its env document and its main document apart, from 11.1.3
     * (pnpm/pnpm#11612); before, the two documents are read as one, which no YAML reader accepts.
     */
    boolean readsACrLfLockWithAnEnvDocument() {
        return atLeast(11, 1, 3);
    }

    // @pnpm/lockfile.fs src/write.ts (EnvLockfile.OnDisk)

    /**
     * A lock file that already reads as the lock pnpm writes, its BOM stripped and its CRLF line ends read as LF, is
     * left as it is, from 11.14.0 (writeLockfileDoc); before, it is written over, LF and without a BOM.
     */
    boolean leavesAnUnchangedLockAsItIs() {
        return atLeast(11, 14, 0);
    }

    // @pnpm/lockfile.verification src/satisfiesPackageManifest.ts, allCatalogsAreUpToDate.ts,
    // gitSpecifiersAreEquivalent.ts

    /**
     * A local directory dependency is up to date only where every directory dependency beneath it, whose spec still
     * names its recorded directory, is too (localDirectoryDepIsUpToDate, pnpm/pnpm#17141), from 11.28.7; before, only
     * the directory the project depends on is checked.
     */
    boolean checksTheLocalDirectoriesBeneathALocalDirectory() {
        return atLeast(11, 28, 7);
    }

    /**
     * A local directory dependency's dependencies are judged by the resolver's rules (localDirectoryDepIsUpToDate,
     * pnpm/pnpm#17065), from 11.28.7: the children it walks in the manifest the read-package hook gives, its peers
     * dropped where it skips them, its declared peers as the lock records them, catalog entries resolved, and a locked
     * version by {@code lockedVersionSatisfies}, each directory once per peer scope. Before, the manifest's own
     * {@code dependencies}, {@code optionalDependencies} and {@code peerDependencies} against the snapshot's.
     */
    boolean judgesALocalDirectoryByTheResolversRules() {
        return atLeast(11, 28, 7);
    }

    /**
     * The up-to-date check reads the path of an aliased {@code file:} child recorded as {@code name@file:<path>}
     * ({@code getLocalPath}, pnpm/pnpm#17136), from 11.28.7; before, such a child never matches its spec.
     */
    boolean readsThePathOfAnAliasedFileChild() {
        return atLeast(11, 28, 7);
    }

    /**
     * The up-to-date check (checkLinkedPackagesAreUpToDate) holds a project out of date where a dependency of a local
     * directory dependency is a {@code link:}, {@code file:} or {@code workspace:} edge that no longer matches the lock,
     * or its optional peers changed (pnpm/pnpm#15356), and where a workspace range is locked to a directory without
     * injection, injects a project of another name or version than it admits, links outside the projects of its name,
     * or is left unlinked though a project admits it (pnpm/pnpm#15435), from 11.28.0; before, a local directory's
     * local edges and a workspace range locked to a directory are up to date.
     */
    boolean rechecksLocalAndWorkspaceDependencies() {
        return atLeast(11, 28, 0);
    }

    /**
     * A git specifier the lock records is the manifest's where both name one repository and committish
     * ({@code github:o/r#x}, {@code o/r#x}, {@code git+https://github.com/o/r.git#x}; gitlab and bitbucket alike, and
     * {@code git://}, {@code git+https://} and {@code https://} URLs of those hosts or ending in {@code .git}), so
     * that the project and the catalogs are up to date and the lock is kept, from 11.14.0
     * (dependencySpecifiersAreEqual); before, only the same specifier is.
     */
    boolean takesEquivalentGitSpecifiersAsEqual() {
        return atLeast(11, 14, 0);
    }

    /**
     * minimumReleaseAge set explicitly makes minimumReleaseAgeStrict default to true, from 11.0.4; before, it stays
     * unset, and the picker takes the lowest immature version.
     */
    boolean defaultsMinimumReleaseAgeStrict() {
        return atLeast(11, 0, 4);
    }

    /**
     * A {@code PNPM_CONFIG_} environment variable sets a setting as its {@code pnpm_config_} form does, from 11.0.6;
     * before, only the lower-case form is read.
     */
    boolean readsUpperCaseConfigVariables() {
        return atLeast(11, 0, 6);
    }

    /**
     * The .npmrc the environment's {@code pnpm_config_npmrc_auth_file}, else {@code pnpm_config_userconfig} (or its
     * {@code PNPM_CONFIG_} form), names is read as the user's in place of ~/.npmrc, an empty value unset, from 11.0.6
     * (readEnvVar); before, the environment names none.
     */
    boolean readsTheUserNpmrcTheEnvironmentNames() {
        return atLeast(11, 0, 6);
    }

    /**
     * The .npmrc {@code npm_config_userconfig} (or {@code NPM_CONFIG_USERCONFIG}, which actions/setup-node sets) names
     * is read as the user's where neither pnpm variable nor the global config.yaml's npmrcAuthFile names one, from
     * 11.0.9 (readNpmEnvVar); before, pnpm reads ~/.npmrc all the same.
     */
    boolean readsTheUserNpmrcNpmConfigUserconfigNames() {
        return atLeast(11, 0, 9);
    }

    /**
     * An {@code overrides} setting that is no object of strings is {@code ERR_PNPM_INVALID_OVERRIDES}, from 11.0.6;
     * before, it is read as it is.
     */
    boolean rejectsOverridesThatAreNoStrings() {
        return atLeast(11, 0, 6);
    }

    /**
     * {@code updateWorkspaceManifest} keeps the order of a pnpm-workspace.yaml level that is not sorted, a new key
     * last, and the blank lines between keys, from 11.0.6 (reorderRecursive, propagateBlankLinesToNewPairs); before,
     * it sorts every level, packages first, as pnpm 10 does.
     */
    public boolean keepsTheWorkspaceManifestKeyOrder() {
        return atLeast(11, 0, 6);
    }

    /**
     * The catalog cleanup after an install is turned on by {@code catalogPrune}, or by {@code cleanupUnusedCatalogs}
     * where that is unset, from 11.22.0 (pnpm/pnpm#13653); before, by {@code cleanupUnusedCatalogs}.
     */
    public boolean readsCatalogPrune() {
        return atLeast(11, 22, 0);
    }

    /**
     * {@code namedRegistries} (and the built-in {@code gh}) name registries an {@code <alias>:} spec resolves from,
     * whose URLs and those of {@code registries} take the environment's {@code ${VAR}}, from 11.1.0
     * (pnpm/pnpm#11324); before, no resolver claims such a spec, and neither setting is read.
     */
    boolean readsNamedRegistries() {
        return atLeast(11, 1, 0);
    }

    /**
     * devEngines.packageManager as one object without {@code onFail} takes pmOnFail's default ({@code download}),
     * from 11.1.3 (pnpm/pnpm#11676); before, {@code error}.
     */
    boolean takesPmOnFailForDevEnginesWithoutOnFail() {
        return atLeast(11, 1, 3);
    }

    /**
     * A node runtime whose version is no valid range gives no {@code nodeVersion}, from 11.4.0; before, its
     * {@code semver.minVersion} throws.
     */
    boolean skipsAnInvalidNodeRuntimeRange() {
        return atLeast(11, 4, 0);
    }

    /**
     * {@code nodeVersion} comes from a node runtime's range only where it is downloaded ({@code onFail: download},
     * runtimeOnFail applied first), its lower bound; otherwise from an exact version, a range leaving the host's
     * Node.js (pnpm/pnpm#15256), from 11.28.0; before, from the lower bound of any range.
     */
    boolean takesTheNodeVersionOfARangeOnlyWhereItIsDownloaded() {
        return atLeast(11, 28, 0);
    }

    /**
     * pnpm-workspace.yaml's {@code update} and {@code audit} settings are objects, read into updateConfig, auditConfig
     * and auditLevel ({@code ERR_PNPM_INVALID_SETTING} otherwise), and {@code update} no longer sets the install's
     * update, from 11.16.0; before, both are read as they are.
     */
    boolean translatesTheUpdateAndAuditSettings() {
        return atLeast(11, 16, 0);
    }

    /**
     * The {@code update} setting's githubActionsServer is read into updateConfig from 11.17.0 (pnpm/pnpm#13230), and
     * one that is no string fails with {@code ERR_PNPM_INVALID_SETTING}; before, it is not read.
     */
    boolean readsTheGithubActionsServerSetting() {
        return atLeast(11, 17, 0);
    }

    /**
     * A lock whose only outdated setting is the overrides or the catalogs, or whose projects only changed specifiers,
     * is first rewritten without resolving (tryFastUpdateLockfile, pnpm/pnpm#13464 and #13477), from 11.18.0; before,
     * the first two resolve in full, and the last resolves the changed dependencies.
     */
    boolean updatesTheLockWithoutResolvingWhereItCan() {
        return atLeast(11, 18, 0);
    }

    /**
     * A catalog entry moved to an exact version its locked one does not satisfy, which nothing but the importers
     * referencing it reaches, is rewritten as an exact override would be, without resolving
     * (tryFastUpdateCatalogVersions, pnpm/pnpm#13689), from 11.21.0; before, only an entry whose locked version still
     * satisfies it is.
     */
    boolean rewritesAnExactCatalogMoveWithoutResolving() {
        return atLeast(11, 21, 0);
    }

    /**
     * A dependency a project no longer declares is dropped from its importer, and what only it reached pruned, without
     * resolving, where no remaining package takes it as a peer (pnpm/pnpm#13698), from 11.21.0; before, the importer
     * path does not see it, and the lock resolves.
     */
    boolean dropsARemovedDependencyWithoutResolving() {
        return atLeast(11, 21, 0);
    }

    /**
     * An importer's {@code catalog:default} references the default catalog when the catalogs are rewritten without
     * resolving (pnpm/pnpm#13698), from 11.21.0; before, only {@code catalog:} does.
     */
    boolean readsCatalogDefaultAsTheDefaultCatalog() {
        return atLeast(11, 21, 0);
    }

    /**
     * A project's optional dependency {@code ignoredOptionalDependencies} names is left out where the lock's importer
     * is checked against the manifest (satisfiesPackageManifest, pnpm/pnpm#13482), from 11.21.0; before, it counts, and
     * the importer, which never records it, is out of date.
     */
    boolean leavesIgnoredOptionalDependenciesOutOfTheImportersCheck() {
        return atLeast(11, 21, 0);
    }

    /**
     * The lock is rewritten without resolving by composing every kind of drift it can absorb on one candidate
     * (tryComposeFastUpdates, pnpm/pnpm#13766 and #13804): specifier changes, added and removed dependencies and
     * projects, dependencies moved between groups, a changed range taking the highest locked version that satisfies it
     * as resolution would (#13779), overrides of ranges and of {@code parent>child} selectors (#13792, #13797),
     * catalogs, settings, ignored optional dependencies and patches together, a lock with a {@code time} field
     * (#13777), declining where a patch would be left unused (#13828), from 11.22.0; before, one kind at a time
     * (tryFastUpdateLockfile of 11.18.0 to 11.21.0).
     */
    boolean composesTheLockUpdatesWithoutResolving() {
        return atLeast(11, 22, 0);
    }

    /**
     * A project whose {@code catalog:} dependency records another version than its catalog entry resolved to is out of
     * date and re-resolves that dependency (pnpm/pnpm#13860), from 11.22.0; before, it keeps it.
     */
    boolean reResolvesAProjectTheCatalogEntryMovedPast() {
        return atLeast(11, 22, 0);
    }

    /**
     * A missing required peer is hoisted as the overrides name it, a root dependency counting only with a specifier,
     * and a missing optional peer only at a version the root's own specifier admits (pnpm/pnpm#13369), from 11.18.0;
     * before, neither reads the overrides or bounds by the root.
     */
    boolean overridesAHoistedPeer() {
        return atLeast(11, 18, 0);
    }

    /**
     * A root dependency of {@code link:}, {@code file:} or {@code workspace:.} is hoisted as a peer at its target's
     * version (pnpm/pnpm#13387), from 11.18.0; before, at its specifier.
     */
    boolean hoistsALocalRootDependencyByItsVersion() {
        return atLeast(11, 18, 0);
    }

    /**
     * An install through a pnpr server runs under {@code trustPolicy: no-downgrade}, the server enforcing it
     * (pnpm/pnpm#13279), from 11.18.0; before, it fails with {@code ERR_PNPM_TRUST_POLICY_INCOMPATIBLE_WITH_PNPR}.
     */
    boolean enforcesTheTrustPolicyOnAPnprServer() {
        return atLeast(11, 18, 0);
    }

    /**
     * The {@code packageManager} field is split at the first {@code @} after a scope's, everything after it the
     * reference ({@code @pnpm/exe@11.2.2} names @pnpm/exe), from 11.8.0; before, at each {@code @}, the first two
     * parts the name and the reference.
     */
    boolean splitsThePackageManagerAtItsVersionsAt() {
        return atLeast(11, 8, 0);
    }

    /**
     * {@code trustLockfile} skips the verification of the lock's resolutions, from 11.3.0; before, it is no setting.
     */
    boolean readsTrustLockfile() {
        return atLeast(11, 3, 0);
    }

    /**
     * An explicit {@code registry} setting (pnpm-workspace.yaml's) is the default registry the install resolves from,
     * over the workspace's {@code registries} and pnpm_config__auth's, from 11.10.0; before, it is the setting alone,
     * and the default registry the .npmrc's.
     */
    boolean takesTheRegistrySettingAsTheDefault() {
        return atLeast(11, 10, 0);
    }

    // @pnpm/config.reader src/loadNpmrcFiles.ts, getNetworkConfigs.ts

    /**
     * An .npmrc's unscoped credentials ({@code _authToken}, {@code _auth}, {@code username}, {@code _password},
     * {@code tokenHelper}, {@code cert}, {@code key}) are pinned to the registry that .npmrc names, else npm's, and
     * checked with that registry's own, from 11.4.0; before, the merged unscoped ones are checked as the default
     * registry's. pnpm 10 rescopes each source from 10.34.0 (pnpm/pnpm#11986).
     */
    boolean rescopesUnscopedCredentials() {
        return !atLeast(11, 0, 0) ? atLeast(10, 34, 0) : atLeast(11, 4, 0);
    }

    /**
     * An .npmrc value with a placeholder the environment does not set loses that placeholder, the others substituted
     * (envReplaceLossy), from 11.1.3; before, the value is kept as written, every placeholder in it.
     */
    boolean dropsAnUnresolvedNpmrcPlaceholder() {
        return atLeast(11, 1, 3);
    }

    /**
     * An .npmrc's {@code ${VAR?}} is VAR's value, or empty where VAR is unset (pnpm/pnpm#15565), from 11.28.0;
     * before, it names a variable {@code VAR?}, which no environment sets.
     */
    boolean expandsAnOptionalNpmrcPlaceholder() {
        return atLeast(11, 28, 0);
    }

    /**
     * The environment's {@code npm_config_//…} and {@code pnpm_config_//…} variables set their {@code //…} key (a
     * registry's credentials, certificates) after the project's .npmrc, the pnpm one winning, from 11.6.0; before,
     * they set nothing.
     */
    boolean readsUrlScopedConfigFromTheEnvironment() {
        return atLeast(11, 6, 0);
    }

    /**
     * A registry's credentials are checked together by registry and scope, a scope written after the URL
     * ({@code //h/@s/:}) or after a colon ({@code //h/:@s:}) alike, from 11.7.0; before, by the key as written.
     */
    boolean groupsCredentialsByRegistryAndScope() {
        return atLeast(11, 7, 0);
    }

    /**
     * The environment's {@code pnpm_config__auth} (else {@code PNPM_CONFIG__AUTH}), a JSON object of registry URLs and
     * the {@code authToken} of each scope ({@code @} the default), sets those tokens after the URL-scoped config and
     * routes each scope to its registry, over the workspace's {@code registries} and for pnpm's own bootstrap too,
     * {@code ERR_PNPM_INVALID_AUTH_SETTING} where it is no such object, from 11.10.0 (readJsonAuthEnv); before, pnpm
     * reads no such setting.
     */
    boolean readsTheAuthSetting() {
        return atLeast(11, 10, 0);
    }

    /**
     * Of pnpm_config__auth's {@code @} entries, one for a registry a config file routes a scope to is no default, and
     * among several left the default a config file declares wins, else the last ({@code resolveJsonAuthRegistries},
     * pnpm/pnpm#15579), from 11.28.0; before, the last {@code @} entry is the default.
     */
    boolean keepsTheDeclaredDefaultOverAuthEntriesOfScopeRegistries() {
        return atLeast(11, 28, 0);
    }

    /**
     * A pnpm_config__auth scope key that is neither {@code @} nor a package scope is skipped with a warning, unless its
     * value is an object holding an {@code authToken}, which fails with a hint at the scope it means
     * (pnpm/pnpm#16826), from 11.28.6; before, every such key is {@code ERR_PNPM_INVALID_AUTH_SETTING}.
     */
    boolean skipsAnAuthKeyThatIsNoScope() {
        return atLeast(11, 28, 6);
    }

    // @pnpm/config.reader src/getOptionsFromRootManifest.ts, settingAssertions.ts

    /**
     * pnpm-workspace.yaml's {@code patchedDependencies} must be an object of strings, null included
     * ({@code ERR_PNPM_INVALID_PATCHED_DEPENDENCY}, pnpm/pnpm#11379), from 11.28.1; before, a falsy one is no patch
     * and a value that is no string fails as the path it is joined to.
     */
    boolean validatesThePatchedDependenciesSetting() {
        return atLeast(11, 28, 1);
    }

    /**
     * {@code allowBuilds} must be an object of booleans and strings ({@code ERR_PNPM_INVALID_ALLOW_BUILDS},
     * pnpm/pnpm#16398), from 11.28.3; before, it is not checked, which a lock-only install does not read.
     */
    boolean validatesTheAllowBuildsSetting() {
        return atLeast(11, 28, 3);
    }

    /**
     * {@code allowUnusedPatches} must be a boolean where set ({@code ERR_PNPM_INVALID_SETTING}, pnpm/pnpm#16395),
     * from 11.28.4; before, it is read for its truthiness.
     */
    boolean validatesTheAllowUnusedPatchesSetting() {
        return atLeast(11, 28, 4);
    }

    /**
     * {@code ignoredOptionalDependencies} and {@code requiredScripts} must be arrays of strings where set
     * ({@code ERR_PNPM_INVALID_SETTING}, pnpm/pnpm#16394), from 11.28.4; before, they are taken as they are.
     */
    boolean validatesTheStringArraySettings() {
        return atLeast(11, 28, 4);
    }

    /**
     * {@code autoInstallPeersFromHighestMatch} must be a boolean and {@code externalDependencies} an array of strings
     * where set ({@code ERR_PNPM_INVALID_SETTING}, pnpm/pnpm#17153), from 11.28.7; before, they are read as they are.
     */
    boolean validatesTheHighestMatchAndExternalDependenciesSettings() {
        return atLeast(11, 28, 7);
    }

    /**
     * {@code httpProxy} and {@code httpsProxy} must be strings where set, null included ({@code ERR_PNPM_INVALID_SETTING},
     * pnpm/pnpm#16536), from 11.28.5; before, they reach the fetcher as they are.
     */
    boolean validatesTheProxySettings() {
        return atLeast(11, 28, 5);
    }

    /**
     * A null {@code httpProxy} or {@code httpsProxy} is left unset, so a lower config file's applies
     * (pnpm/pnpm#16763), from 11.28.6; from 11.28.5 it is {@code ERR_PNPM_INVALID_SETTING}.
     */
    boolean leavesANullProxyUnset() {
        return atLeast(11, 28, 6);
    }

    // @pnpm/config.env-replace src/env-replace.ts

    /**
     * Only a string the environment holds sets a {@code ${NAME}} placeholder, so one named after an
     * {@code Object.prototype} member is unset (pnpm/pnpm#16225), from 11.28.1; before, it reads that member's text.
     */
    boolean readsOnlyStringEnvValues() {
        return atLeast(11, 28, 1);
    }

    /**
     * A placeholder's {@code NAME-fallback} splits at the first dash, and a name with a colon before it is a bare
     * name (pnpm/pnpm#16225), from 11.28.1; before, {@code /([^:-]+)(:?)-(.+)/} splits at the first match, so
     * {@code ${A:B-x}} reads B with the fallback x.
     */
    boolean splitsAnEnvFallbackAtTheFirstDash() {
        return atLeast(11, 28, 1);
    }

    // @pnpm/config.matcher src/index.ts

    /**
     * A {@code ?} in a pattern matches one character (pnpm/pnpm#15269), from 11.28.4; before, it is the literal
     * character.
     */
    boolean matchesASingleCharacterWildcard() {
        return atLeast(11, 28, 4);
    }

    // @pnpm/store.connection-manager src/createNewStoreController.ts, @pnpm/store.index (ReadOnlyStoreIndex)

    /**
     * {@code frozenStore} opens the store index read-only, which needs a Node.js that opens a SQLite "immutable" URI
     * ({@code ERR_PNPM_FROZEN_STORE_UNSUPPORTED_NODE}) and a seeded store, from 11.7.0; before, it is no setting.
     */
    boolean opensAFrozenStoreReadOnly() {
        return atLeast(11, 7, 0);
    }

    /**
     * The resolver fetches full packuments, unless the config's fetchFullMetadata says otherwise, wherever
     * supportedArchitectures sets libc, under trustPolicy no-downgrade, and under time-based resolution where the
     * registry has no time field, the install command passing nothing over it, from 11.13.0 (shouldFetchFullMetadata);
     * before, the install command passes {@code supportedArchitectures.libc && true} (getFetchFullMetadata), and
     * otherwise time-based resolution and no-downgrade fetch them only where the registry has no time field.
     */
    boolean fetchesFullMetadataForLibcAndNoDowngrade() {
        return atLeast(11, 13, 0);
    }

    // @pnpm/hooks.read-package-hook src/createReadPackageHook.ts

    /**
     * The compatibility database's and the project's packageExtensions are one extender whose entries of one selector
     * are merged, the first one's keys winning, from 11.7.0; before, the database's last entry of a selector wins,
     * and the project's are a second extender.
     */
    boolean mergesThePackageExtensionsOfASelector() {
        return atLeast(11, 7, 0);
    }

    // @pnpm/config.parse-overrides src/index.ts, @pnpm/hooks.read-package-hook src/createVersionsOverrider.ts

    /**
     * An override value {@code workspace:./x} is anchored at the workspace root and rendered relative to each
     * consumer, opening with {@code .} (pnpm/pnpm#17016), from 11.28.7; before, it is passed on as written.
     */
    boolean anchorsAWorkspacePathOverrideAtTheRoot() {
        return atLeast(11, 28, 7);
    }

    /**
     * An override value {@code workspace:./x} is anchored at the workspace root for a package without a directory too,
     * a registry one, and an absolute {@code workspace:} path is a directory (pnpm/pnpm#17947), from 11.28.12; before,
     * the value is passed on as written, and an absolute path is read as a version range.
     */
    boolean anchorsAWorkspacePathOverrideOfADependency() {
        return atLeast(11, 28, 12);
    }

    /**
     * An override selector with a range matches a {@code catalog:} dependency by the range of its catalog entry
     * (pnpm/pnpm#17924), from 11.28.12; before, {@code catalog:} is no range, which only a selector without one
     * matches.
     */
    boolean matchesAnOverrideByTheCatalogEntry() {
        return atLeast(11, 28, 12);
    }

    /**
     * Of several matching override selectors, the first that no other one strictly narrows is taken, by the parent
     * and target ranges ({@code pickMostSpecificVersionOverride}, pnpm/pnpm#18071), from 11.28.13; before, the first
     * after a sort that calls any two intersecting target ranges the narrower of each other.
     */
    boolean takesTheNarrowestOverrideSelector() {
        return atLeast(11, 28, 13);
    }

    /**
     * A removal override ({@code "-"}) of a name {@code peerDependenciesMeta} holds but {@code peerDependencies} does
     * not, which the resolver reads as an optional {@code *} peer, removes its meta too (pnpm/pnpm#16682), from
     * 11.28.6; before, the meta stays.
     */
    boolean removesAMetaOnlyPeerAnOverrideRemoves() {
        return atLeast(11, 28, 6);
    }

    /**
     * An override of a package with an empty range ({@code foo@}) converges: its value must be an exact version, and
     * it replaces only a declared range (a peer's too) that version satisfies, where no other override matches; an
     * empty range in a parent>child selector, and a convergence value that is no version, are
     * {@code ERR_PNPM_INVALID_CONVERGENCE_OVERRIDE} (in allowedVersions
     * {@code ERR_PNPM_INVALID_ALLOWED_VERSION_SELECTOR}), from 11.13.0 (markConvergeOverride, convergeDep); before, an
     * empty range is any, and the value replaces every range.
     */
    boolean convergesAnEmptyRangeOverride() {
        return atLeast(11, 13, 0);
    }

    /**
     * An {@code _auth} or {@code _password} that is no base64 is decoded again with its padding mended, else is
     * {@code ERR_PNPM_AUTH_INVALID_BASE64}, from 11.1.3; before, Node's atob throws its InvalidCharacterError.
     */
    boolean decodesACredentialForgivingItsPadding() {
        return atLeast(11, 1, 3);
    }

    /**
     * The project's own .npmrc expands no environment variable in a request destination (a registry, a {@code //}
     * key, a proxy) or a credential, and its pnpm-workspace.yaml none in {@code registry}, {@code pnprServer},
     * {@code registries} or {@code namedRegistries}: such an entry is left out with a warning, from 11.5.3; before,
     * each is expanded as any other. pnpm 10 applies this filter from 10.34.2 (pnpm/pnpm#12300, config/config's
     * dropUntrustedEnvExpansions).
     */
    boolean ignoresTheEnvironmentInRepositoryRequestDestinations() {
        return !atLeast(11, 0, 0) ? atLeast(10, 34, 2) : atLeast(11, 5, 3);
    }

    /**
     * A proxy setting of pnpm-workspace.yaml that names an environment variable is left out with a warning, from
     * 11.11.0 and in pnpm 10 from 10.34.5; before, it is expanded as any other ({@code Failed to replace env in
     * config} where the variable is unset).
     */
    boolean ignoresTheEnvironmentInAProxySetting() {
        return !atLeast(11, 0, 0) ? atLeast(10, 34, 5) : atLeast(11, 11, 0);
    }

    /**
     * A {@code userAgent} of pnpm-workspace.yaml that names an environment variable is left out with a warning, from
     * 11.28.0; before, it is expanded as any other.
     */
    boolean ignoresTheEnvironmentInTheUserAgent() {
        return atLeast(11, 28, 0);
    }

    /**
     * pnpm resolves and fetches itself (the package manager check and the switch) from {@code
     * packageManagerRegistries}, those of its built-in config, the user's .npmrc and the environment alone, from
     * 11.5.3 (getPackageManagerBootstrapConfig); before, from the install's registries, the project's among them.
     * pnpm 10 does so from 10.34.2 (pnpm/pnpm#12300, config/config's packageManagerRegistries), where the engine hands
     * no install over and its getNetworkConfigs fails on no credential.
     */
    boolean resolvesThePackageManagerFromTrustedConfig() {
        return !atLeast(11, 0, 0) ? atLeast(10, 34, 2) : atLeast(11, 5, 3);
    }

    // pnpm/src main.ts, syncEnvLockfile.ts, switchCliVersion.ts, packageManagerLockfile.ts

    /**
     * devEngines.runtime and engines.runtime with {@code onFail} error or warn check the runtime's version, error
     * failing with {@code ERR_PNPM_BAD_RUNTIME_VERSION}, from 11.4.0 (pnpm/pnpm#11818); before, only
     * {@code download} does anything.
     */
    boolean checksTheRuntimeVersion() {
        return atLeast(11, 4, 0);
    }

    /**
     * The package manager check is followed by syncEnvLockfile, which refreshes an env document's pnpm entry the
     * wanted range does not satisfy, from 11.0.1 (pnpm/pnpm#11392); before, the entry is left as it is.
     */
    boolean syncsTheEnvDocument() {
        return atLeast(11, 0, 1);
    }

    /**
     * main checks the package manager, and syncs the env document, under corepack too, from 11.0.2
     * (pnpm/pnpm#11406); before, pnpm run by corepack leaves both out.
     */
    boolean checksThePackageManagerUnderCorepack() {
        return atLeast(11, 0, 2);
    }

    /**
     * The package manager check records the release that runs in an env document that has no pnpm entry, from 11.1.3
     * (pnpm/pnpm#11674); before, it refreshes only an entry the wanted range does not satisfy.
     */
    boolean recordsTheReleaseAnEnvDocumentLacks() {
        return atLeast(11, 1, 3);
    }

    /**
     * Before it hands the install to another release, pnpm checks that each package the env document's
     * packageManagerDependencies reach is a registry package locked by an integrity alone
     * ({@code ERR_PNPM_INVALID_PACKAGE_MANAGER_LOCKFILE}), ahead of its store controller, from 11.5.3; before, it
     * checks nothing.
     */
    boolean checksTheEnvDocumentBeforeSwitching() {
        return atLeast(11, 5, 3);
    }

    /**
     * pnpm refuses to hand the install to a broken release, 11.12.0 or 11.13.0, which it resolved and recorded in the
     * env document, with {@code ERR_PNPM_BROKEN_PNPM_RELEASE}, ahead of the env document's check, from 11.14.0
     * (assertReleaseIsInstallable); before, it hands the install over.
     */
    boolean refusesToSwitchToABrokenRelease() {
        return atLeast(11, 14, 0);
    }

    /**
     * The env document holds the release only where its packageManagerDependencies are exactly pnpm and @pnpm/exe,
     * from 11.20.0 (pnpm/pnpm#13599); before, another entry beside them is taken too.
     */
    boolean resolvesAnEnvDocumentWithOtherPackageManagerEntries() {
        return atLeast(11, 20, 0);
    }

    /**
     * The env document holds the release where it has pnpm and @pnpm/exe and every entry, another one too, pins the
     * release and has its packages and snapshots records (pnpm/pnpm#14958), from 11.28.0; before, pnpm and
     * @pnpm/exe pin it, records or not.
     */
    boolean resolvesAnEnvDocumentByTheRecordsOfEachEntry() {
        return atLeast(11, 28, 0);
    }

    /**
     * syncEnvLockfile records the release that runs over an env document whose locked pnpm satisfies the wanted range
     * but does not pin every package of that release ({@code isPackageManagerResolved}, pnpm/pnpm#14013), from
     * 11.23.0; before, the locked pnpm satisfying the range is enough.
     */
    boolean syncsAnIncompleteEnvDocument() {
        return atLeast(11, 23, 0);
    }

    /**
     * A configDependencies entry of the old forms, {@code <version>+<integrity>} or an object without a tarball, is
     * resolved from the packument for its tarball URL, keeping the pinned integrity and none of its optional
     * dependencies (pnpm/pnpm#13767), from 11.23.0; before, the URL is derived from the registry.
     */
    boolean resolvesAMigratedConfigDependencyFromItsPackument() {
        return atLeast(11, 23, 0);
    }

    /**
     * Under {@code onFail: download}, a locked pnpm the pin does not satisfy is dropped and the running release taken
     * where it satisfies the pin ({@code switchCliVersion}, pnpm/pnpm#14245), from 11.25.0; before, the registry
     * resolves the pin whenever the locked pnpm does not satisfy it.
     */
    boolean takesTheRunningReleaseForASatisfiedPin() {
        return atLeast(11, 25, 0);
    }

    /**
     * Under {@code onFail: download}, the env document's pnpm entries must record the pin as their specifier, and are
     * resolved again from the pin itself where they do not ({@code isPackageManagerResolved},
     * {@code resolveWantedPnpmPackages}, pnpm/pnpm#14245), from 11.25.0; before, the locked version is enough, and
     * the entries are resolved at it.
     */
    boolean recordsThePinAsTheEnvDocumentsSpecifier() {
        return atLeast(11, 25, 0);
    }

    /**
     * Registry revisions: a {@code <version>+rN} selector picks a revision, a packument's {@code dist.revision} and an
     * integrity-addressed tarball URL ({@code /-/tarballs/sha512/}) are validated and recorded as an
     * {@code {integrity, revision}} resolution, and a lock's {@code revision} resolves to such a URL
     * (pnpm/pnpm#13475, pnpm/pnpm#14175), from 11.25.0; before, {@code +rN} is build metadata and the rest is a
     * plain tarball. The engine does not reproduce them, so where the inputs have one it cannot know what these
     * releases write.
     */
    boolean handlesRegistryRevisions() {
        return atLeast(11, 25, 0);
    }

    /**
     * A {@code +rN} selector, a packument's {@code dist.revision} and a lock entry's {@code resolution.revision} fail
     * with {@code ERR_PNPM_REGISTRY_REVISIONS_UNSUPPORTED}, and an integrity-addressed tarball URL is a plain tarball
     * (pnpm/pnpm#17092), from 11.28.7; from 11.25.0, pnpm resolves registry revisions.
     */
    boolean rejectsRegistryRevisions() {
        return atLeast(11, 28, 7);
    }

    /**
     * An importer whose {@code publishConfig} has a {@code directory} and {@code linkDirectory: false} records
     * {@code linkDirectory: false} beside its {@code publishDirectory}, and a mismatch with the manifest is drift
     * (pnpm/pnpm#14517), from 11.26.0; before, the lock has no such field.
     */
    boolean recordsALinkDirectory() {
        return atLeast(11, 26, 0);
    }

    /**
     * A catalog entry may use the workspace protocol (pnpm/pnpm#14332), from 11.26.0; before, it fails with
     * {@code ERR_PNPM_CATALOG_ENTRY_INVALID_WORKSPACE_SPEC}.
     */
    boolean allowsAWorkspaceCatalogEntry() {
        return atLeast(11, 26, 0);
    }

    /**
     * The peer diamond check of a node that inherits a peer provider skips a linked local package of the same name
     * and version among its children (pnpm/pnpm#14130), from 11.26.0; before, reading that package's absent
     * peerDependencies is a TypeError.
     */
    boolean guardsALinkedPackageInThePeerDiamondCheck() {
        return atLeast(11, 26, 0);
    }

    /**
     * The workspace root's specifier bounds a missing optional peer's hoisted version only where it intersects every
     * range declared for the peer ({@code getHoistableOptionalPeers}, pnpm/pnpm#13869), from 11.26.0; before, from
     * 11.18.0, a disjoint one bounds the candidates down to none.
     */
    boolean boundsAnOptionalPeerOnlyByAnIntersectingRootPin() {
        return atLeast(11, 26, 0);
    }

    /**
     * Under {@code catalogMode} strict or prefer, {@code pnpm add} of a concrete version the catalog entry's range
     * admits saves {@code catalog:} and resolves the entry to that version ({@code catalogCovers},
     * {@code resolveCatalogEntryTo}, pnpm/pnpm#13716, pnpm/pnpm#13841), from 11.22.0; before, only an equal version
     * keeps the catalog, and strict mode rejects the rest.
     */
    boolean resolvesAWantedVersionTheCatalogCoversThroughIt() {
        return atLeast(11, 22, 0);
    }

    /**
     * Under {@code catalogMode} strict or prefer, {@code pnpm add} of a project-relative path (a {@code link:} or
     * {@code file:} specifier, a path, a tarball file name or a {@code workspace:} directory) leaves it out of the
     * catalogs (pnpm/pnpm#14442), from 11.26.0; before, it is cataloged as any other.
     */
    boolean keepsAProjectRelativePathOutOfTheCatalog() {
        return atLeast(11, 26, 0);
    }

    /**
     * A peer range that is a bare {@code workspace:} shorthand ({@code workspace:^}, {@code workspace:~} or
     * {@code workspace:}) is any version ({@code getPeerVersionRange}, pnpm/pnpm#14774), from 11.27.0; before, the
     * shorthand less its prefix, which no version satisfies but the empty one.
     */
    boolean takesAWorkspaceShorthandPeerAsAnyVersion() {
        return atLeast(11, 27, 0);
    }

    /**
     * Under autoInstallPeers an importer's missing peers take the required peers its graph leaves unprovided
     * ({@code collectMissingRequiredPeers}, pnpm/pnpm#14841), from 11.27.0, so a child another importer's resolution
     * shares gets the peers of each depth it is reached at; before, only those its own resolution reported.
     */
    boolean collectsTheRequiredPeersOfSharedChildren() {
        return atLeast(11, 27, 0);
    }

    /**
     * Peer-dependent dedupe takes a node as covering another where each child of the other's is its child of the same
     * alias, the same dep path or a variant of the same package that covers it in turn ({@code
     * isCompatibleAndHasMoreDeps}, pnpm/pnpm#14810), from 11.27.1; before, where each of the other's child dep paths
     * is one of its children's.
     */
    boolean matchesAChildVariantInPeerDedupe() {
        return atLeast(11, 27, 1);
    }

    /**
     * An override's bare path ({@code ./x}, {@code ../x}, {@code /x}, {@code ~/x}) is anchored at the workspace root
     * and rendered again for each package it rewrites, as a {@code file:} or {@code link:} one is; a {@code ~} path
     * is not anchored, and a target that is the package's own directory renders {@code .} ({@code
     * createVersionsOverrider}, pnpm/pnpm#15134), from 11.27.1; before, a bare path is written into each package as
     * it is.
     */
    boolean measuresABarePathOverrideFromTheWorkspace() {
        return atLeast(11, 27, 1);
    }

    /**
     * A {@code .tar.bz2}, {@code .tbz2} or {@code .tbz} file is a local tarball, and a lock's {@code file:} ref names
     * one in any case (pnpm/pnpm#15313), from 11.28.0; before, such a file is a directory, and a ref names a tarball
     * only by a lower-case {@code .tgz}, {@code .tar.gz} or {@code .tar}, the update depth of a {@code file:} spec
     * only by a {@code .tgz}.
     */
    boolean readsABzip2TarballAsALocalTarball() {
        return atLeast(11, 28, 0);
    }

    /**
     * A local tarball that is a directory fails {@code getTarballIntegrity} with {@code expected a file}
     * (pnpm/pnpm#15266), from 11.28.0; before, reading it fails with {@code EISDIR}.
     */
    boolean expectsALocalTarballToBeAFile() {
        return atLeast(11, 28, 0);
    }

    /**
     * The local resolver reads a tarball's {@code .tar.gz} suffix literally and admits a tarball name in any case
     * (local-resolver's {@code isTarballFilename}, pnpm/pnpm#15134), from 11.27.1; before, the {@code .} in
     * {@code tar.gz} matches any character and a path is admitted only by a lower-case suffix.
     */
    boolean readsATarballSuffixLiterallyInAnyCase() {
        return atLeast(11, 27, 1);
    }

    /**
     * Run in a directory below the workspace root that holds a manifest the {@code packages} patterns do not select,
     * pnpm installs that project alone, into its own lock ({@code findWorkspaceDir}, pnpm/pnpm#15125), from 11.27.1;
     * before, it installs the workspace into the workspace's lock and leaves the directory's alone.
     */
    boolean installsAProjectTheWorkspaceLeavesOutAlone() {
        return atLeast(11, 27, 1);
    }

    /**
     * Where the config fails to load, pnpm loads it again without what it cannot read (pnpm-workspace.yaml's
     * settings, the .npmrc files, _auth) and, where the root's manifest pins pnpm with {@code onFail: download},
     * switches to that release, which reads the config itself (pnpm/pnpm#16826), from 11.28.6; before, the failure
     * stops pnpm.
     */
    boolean switchesPastAConfigItCannotRead() {
        return atLeast(11, 28, 6);
    }

    /**
     * Under minimumReleaseAge, a {@code devEngines.packageManager} range the running pnpm satisfies records it in the
     * env document only where it is mature, else the newest mature release of the range, else the running one, and
     * nothing where the lookup fails ({@code pnpmVersionToRecord}, pnpm/pnpm#16437), from 11.28.4; before, the
     * running release.
     */
    boolean recordsAMaturePnpmForARangePin() {
        return atLeast(11, 28, 4);
    }

    /**
     * The pinned pnpm and @pnpm/exe resolve into the env document under the project's {@code trustPolicy},
     * {@code trustPolicyExclude} and {@code trustPolicyIgnoreAfter} (resolvePackageManagerIntegrities,
     * pnpm/pnpm#17038), from 11.28.7; before, under none.
     */
    boolean resolvesThePinnedPnpmUnderTheTrustPolicy() {
        return atLeast(11, 28, 7);
    }

    /**
     * {@code PNPM_CONFIG_WORKSPACE_DIR}, {@code pnpm_config_workspace_dir}, {@code NPM_CONFIG_WORKSPACE_DIR} and
     * {@code npm_config_workspace_dir} name the workspace, the first that is not empty (pnpm/pnpm#16281), from
     * 11.28.1; before, {@code NPM_CONFIG_WORKSPACE_DIR} where set, else {@code npm_config_workspace_dir}.
     */
    boolean readsThePnpmWorkspaceDirVariable() {
        return atLeast(11, 28, 1);
    }

    // @pnpm/installing.commands src/installDeps.ts, verifyPacquetIdentity.ts

    /**
     * A pacquet the configDependencies name, locked with its binary for the host by integrity, has its registry
     * signatures checked before every install, a lock-only one too, from 11.5.3; before, a lock-only install never
     * reads it.
     */
    boolean verifiesPacquetBeforeInstalling() {
        return atLeast(11, 5, 3);
    }

    // @pnpm/engine.runtime.node-resolver src/index.ts, @pnpm/crypto.shasums-file src/verifyNodeShasums.ts

    /**
     * A Node.js runtime of the release channel is resolved from a SHASUMS256.txt whose OpenPGP signature
     * ({@code SHASUMS256.txt.sig}) a Node.js release key must have made, from 11.5.3; before, the file is read
     * unsigned.
     */
    boolean verifiesTheNodeShasumsSignature() {
        return atLeast(11, 5, 3);
    }

    /**
     * A Node.js runtime's saved specifier keeps the {@code ^} or {@code ~} of the one it replaces, a prerelease or
     * another specifier pinning the version, from 11.8.0; before, {@code ^} unless the specifier was the version.
     */
    boolean keepsARuntimeSpecifiersRangeOperator() {
        return atLeast(11, 8, 0);
    }

    /**
     * A runtime's version is trimmed, both where engines.runtime gives it (pkg-manifest.utils'
     * convertEnginesRuntimeToDependencies, which skips a version that is no string) and where the node, bun and deno
     * resolvers read a {@code runtime:} specifier, a blank one {@code latest} (normalizeRuntimeSpec), from 11.9.0;
     * before, any truthy version is taken as written ({@code 22} a {@code runtime:22}, an empty one none).
     */
    boolean trimsRuntimeVersions() {
        return atLeast(11, 9, 0);
    }

    /**
     * Only a 404 from unofficial-builds.nodejs.org leaves the musl assets out, any other answer failing the resolve
     * (pnpm/pnpm#14854), from 11.27.1; before, any failure to read them leaves them out.
     */
    boolean leavesOutMuslAssetsOnlyOnA404() {
        return atLeast(11, 27, 1);
    }

    /**
     * An x64 asset also targets arm64 where that Node.js has no arm64 build, darwin below 16 and win32 below 20, and
     * a win32 arm64 asset below 20 is fetched as the x64 one (pnpm/pnpm#15386), from 11.28.0; before, each asset
     * targets its own platform and cpu, and only a darwin arm64 one below 16 is fetched as x64.
     */
    boolean targetsArm64WithAnOlderX64NodeAsset() {
        return atLeast(11, 28, 0);
    }

    // @pnpm/installing.deps-resolver src/resolveDependencyTree.ts (resolveRootRuntimeNodeVersion)

    /**
     * Where {@code nodeVersion} is not configured, or comes from engines.runtime, each package's engines are checked
     * against the Node.js the root project's {@code node} runtime dependency resolves to, its locked version where
     * its specifier is unchanged (pnpm/pnpm#15612), from 11.28.0; before, against {@code nodeVersion}.
     */
    boolean checksEnginesAgainstTheRootRuntime() {
        return atLeast(11, 28, 0);
    }

    /**
     * Under autoInstallPeers, an importer's auto-installed peer whose locked version no workspace project's
     * specifier of it accepts, where one of them meets the peer range, is resolved again without its lock pin and
     * that pin's weight ({@code findStalePeerPins}, pnpm/pnpm#15629), from 11.28.0; before, it keeps its pin.
     */
    boolean releasesStaleAutoInstalledPeerPins() {
        return atLeast(11, 28, 0);
    }

    /**
     * An auto-installed peer's pin is stale where any project's specifier of it that meets the peer range rejects
     * it, and releasing it takes the lock's weight from the versions a project's specifier names exactly too
     * ({@code findStalePeerPins}, {@code releaseStalePeerPins}, pnpm/pnpm#17077), from 11.28.7; before, where every
     * such specifier rejects it, and only the pinned version loses the lock's weight.
     */
    boolean releasesAPeerPinAnyOverlappingSpecifierRejects() {
        return atLeast(11, 28, 7);
    }

    /**
     * A dependency updated below an importer's own dependencies no longer marks its alias updated, which re-resolves
     * every locked edge of that alias (pnpm/pnpm#11461), from 11.28.1; before, an update at any depth does.
     */
    boolean takesOnlyAnImportersUpdateAsUpdated() {
        return atLeast(11, 28, 1);
    }

    /**
     * An optional peer is not hoisted at a version whose own peers the importer's direct dependencies, or the
     * workspace root's, give out of their ranges, and the root importer hoists its optional peers before the others
     * (pnpm/pnpm#15573), from 11.28.1; before, at the highest version known, every importer at once.
     */
    boolean checksTheOwnPeersOfAnOptionalPeerProvider() {
        return atLeast(11, 28, 1);
    }

    /**
     * The peer diamond that makes a node's own child of a package win over the inherited one is closed by any
     * descendant that inherits it, down to one with its own copy (pnpm/pnpm#15674), from 11.28.1; before, only by a
     * direct child.
     */
    boolean findsAPeerDiamondClosedByAnyInheritingDescendant() {
        return atLeast(11, 28, 1);
    }

    /**
     * Under engineStrict, a package a patch applies to has its engines checked once patched, which a lock-only
     * install never does (pnpm/pnpm#15675, pnpm/pnpm#15735), from 11.28.1; before, its published engines are
     * checked.
     */
    boolean defersTheEnginesOfAPatchedPackage() {
        return atLeast(11, 28, 1);
    }

    /**
     * A {@code workspace:} path such as {@code workspace:../b} is injected, a {@code file:} dependency, under
     * injectWorkspacePackages (pnpm/pnpm#15655), from 11.28.1; before, it is a link.
     */
    boolean injectsAWorkspacePathUnderInjectWorkspacePackages() {
        return atLeast(11, 28, 1);
    }

    /**
     * A registry or tarball package's relative {@code file:} dependency inside it is a {@code link:<root>/<path>}
     * edge the lock records (pnpm/pnpm#16296), from 11.28.1; before, it is resolved from the importer's directory,
     * where pnpm finds no such directory.
     */
    boolean linksAFileDependencyInsideItsPackage() {
        return atLeast(11, 28, 1);
    }

    /**
     * The lock's {@code (patch_hash=...)} paths are checked against its own {@code patchedDependencies}: a lock they
     * disagree with, or one they cannot be checked against, is resolved in full and composes no fast update, and the
     * importer fast path takes no patched locked version (checkPatchedDepPaths, pnpm/pnpm#15336), from 11.28.1;
     * before, the patchedDependencies map alone is compared, and the fast path writes a patched version bare.
     */
    boolean checksThePatchHashesOfTheLock() {
        return atLeast(11, 28, 1);
    }

    /**
     * A peer segment without peers of its own, as a cycle collapses one to {@code name@version}, is no patched path
     * the patch-hash check infers (pnpm/pnpm#16419), from 11.28.3; before, a bare segment naming a patched package
     * is judged, and found stale for its missing hash.
     */
    boolean judgesOnlyAPeerWithItsOwnPeersAsPatched() {
        return atLeast(11, 28, 3);
    }

    // @pnpm/pkg-manifest.utils src/convertEnginesRuntimeToDependencies.ts

    /**
     * A {@code runtimeOnFail} other than {@code download} removes from an engines field's dependencies field only the
     * {@code runtime:} dependencies of the runtimes that engines field names, from 11.15.1
     * (applyRuntimeOnFailOverride); before, those of node, deno and bun alike.
     */
    boolean dropsOnlyTheRuntimesTheEnginesFieldNames() {
        return atLeast(11, 15, 1);
    }

    // @pnpm/config.version-policy src/index.ts

    /**
     * A version policy (minimumReleaseAgeExclude, trustPolicyExclude) merges the exact versions of every rule that
     * matches a name until a rule of the bare name, from 11.9.0; before, the first rule that matches decides
     * ({@code foo@1.0.0, foo@2.0.0} exempts 1.0.0 alone).
     */
    boolean mergesExactVersionsAcrossPolicyRules() {
        return atLeast(11, 9, 0);
    }

    // @pnpm/lockfile.preferred-versions src/index.ts

    /**
     * The preferred versions weigh by tier, a digit each: a version the command line names (1e9) over a manifest's
     * specifier (1e6) over a version resolved higher in the chain (1000) over a lock's pin (1), so a re-resolved edge
     * lands where a fresh install lands (pnpm/pnpm#17090), from 11.28.7; before, a lock's pin (1e6) outweighs a
     * manifest's specifier (1000) and a resolved version counts 1.
     */
    boolean ordersThePreferredVersionsByTier() {
        return atLeast(11, 28, 7);
    }

    /**
     * The preferred versions are seeded without a prototype, so that a lock package named after an Object.prototype
     * member ({@code constructor}) is a package as any other, from 11.10.0; before, pnpm finds that member and throws
     * {@code TypeError: uniqueNameVersions[name].add is not a function}.
     */
    boolean seedsPreferredVersionsWithoutAPrototype() {
        return atLeast(11, 10, 0);
    }

    /**
     * A manifest's {@code catalog:} specifier is preferred as its catalog entry, weighted as a direct dependency
     * (pnpm/pnpm#15518), from 11.28.0; before, it is skipped.
     */
    boolean prefersTheEntryOfACatalogSpecifier() {
        return atLeast(11, 28, 0);
    }

    // @pnpm/config.package-is-installable src/index.ts, inferPlatformFromPackageName.ts

    /**
     * An optional package that does not declare all of os, cpu and libc takes the rest from the tokens of its name
     * ({@code foo-win32-x64} is win32 and x64), from 11.6.0; before, an undeclared one is any.
     */
    boolean infersAnOptionalPackagesPlatformFromItsName() {
        return atLeast(11, 6, 0);
    }

    // @pnpm/workspace.workspace-manifest-reader src/index.ts, versioning.ts

    /**
     * pnpm-workspace.yaml's {@code versioning} must be an object whose fixed, epics, ignore, maxBump, lanes and
     * changelog are well formed ({@code ERR_PNPM_INVALID_WORKSPACE_CONFIGURATION}), from 11.13.0
     * (assertValidWorkspaceManifestVersioning); before, the key is not read.
     */
    boolean validatesTheVersioningSettings() {
        return atLeast(11, 13, 0);
    }

    /**
     * A {@code packages} that is set and falsy ({@code false}, {@code 0}, {@code ""}) is
     * {@code ERR_PNPM_INVALID_WORKSPACE_CONFIGURATION} (pnpm/pnpm#11181), from 11.28.1; before, it passes the check and
     * the projects reader fails on it.
     */
    boolean rejectsAFalsyPackagesThatIsNoArray() {
        return atLeast(11, 28, 1);
    }

    // @pnpm/workspace.projects-reader src/index.ts, findPackages.ts, @pnpm/workspace.package-patterns src/index.ts

    /**
     * A negated {@code packages} pattern also excludes a project in a dot directory ({@code !**}{@code /tool} leaves
     * out {@code packages/.dev/tool}), from 11.28.0 (pnpm/pnpm#15306); before, its wildcards skip dot directories.
     */
    boolean excludesDotDirectoriesByANegatedPattern() {
        return atLeast(11, 28, 0);
    }

    /**
     * A custom {@code modulesDir}, the workspace's or the one packageConfigs sets for a project, holds no project,
     * from 11.28.0 (pnpm/pnpm#15412); before, a project in it is one of the workspace's.
     */
    boolean skipsTheModulesDirInDiscovery() {
        return atLeast(11, 28, 0);
    }

    // @pnpm/workspace.project-manifest-reader src/index.ts

    /**
     * {@code pnpm add} keeps a dependency field the manifest held empty when read, dropping only one it emptied
     * itself (pnpm/pnpm#15286), from 11.28.0; before, it drops every empty dependency field.
     */
    public boolean keepsTheEmptyDependencyFieldsAddReads() {
        return atLeast(11, 28, 0);
    }

    /**
     * {@code pnpm add} drops a request the readPackage hooks remove from the manifest, such as an optional dependency
     * ignoredOptionalDependencies names, and saves the specifier of one they rewrite ({@code getHookGovernedAdds},
     * pnpm/pnpm#15169), from 11.28.0; before, it writes the request into package.json and the lock.
     */
    boolean skipsAnAddTheReadPackageHooksRemove() {
        return atLeast(11, 28, 0);
    }

    /**
     * A project's or {@code file:} directory's manifest whose dependency field is {@code null} is read as any other,
     * from 11.3.0; before, the manifest writer's normalize throws {@code Cannot convert undefined or null to object}.
     */
    boolean readsANullDependencyField() {
        return atLeast(11, 3, 0);
    }

    /**
     * The manifest writer, which a recursive install runs over each project it installs once the lock is written,
     * fails on a devDependencies, then dependencies field that is null, an array or no object
     * ({@code ERR_PNPM_INVALID_DEPENDENCIES_FIELD}), from 11.9.0 (readDependenciesField); before, it reads no such
     * field.
     */
    boolean rejectsANonObjectDependenciesFieldOnWrite() {
        return atLeast(11, 9, 0);
    }

    // @pnpm/workspace.range-resolver src/index.ts

    /**
     * A workspace version that is no semver ({@code 1.0}) is taken by a range identical to it, and, the highest by
     * string, by {@code *}, {@code ^}, {@code ~} and the empty range where no project's version is semver, from
     * 11.28.0 (pnpm/pnpm#15365); before, no range takes it.
     */
    boolean matchesANonSemverWorkspaceVersion() {
        return atLeast(11, 28, 0);
    }

    // @pnpm/workspace.projects-graph src/index.ts

    /**
     * A {@code link:} dependency is an edge of the projects graph, as a {@code file:} directory, so
     * {@code disallowWorkspaceCycles} sees a cycle through it (pnpm/pnpm#17177), from 11.28.7; before, it is no edge.
     */
    boolean addsALinkDependencyToTheProjectsGraph() {
        return atLeast(11, 28, 7);
    }

    /**
     * A {@code workspace:} spec that is a relative path ({@code workspace:../b}) is an edge to the project in that
     * directory, and one no bare specifier parses is taken as it is, from 11.19.0 (pnpm/pnpm#13189); before, neither
     * is an edge.
     */
    boolean resolvesARelativeWorkspaceSpecAsADirectory() {
        return atLeast(11, 19, 0);
    }

    /**
     * A {@code catalog:} specifier is an edge where its catalog entry is one ({@code workspace:*}), from 11.28.0
     * (pnpm/pnpm#15591); before, it is no edge.
     */
    boolean followsCatalogEntriesInTheProjectsGraph() {
        return atLeast(11, 28, 0);
    }

    /**
     * An {@code npm:} alias of a workspace project ({@code npm:b@^1.0.0}) is an edge, and a {@code workspace:} spec
     * no bare specifier parses is no edge, from 11.28.0 (pnpm/pnpm#15606); before, an alias is no edge.
     */
    boolean followsNpmAliasesInTheProjectsGraph() {
        return atLeast(11, 28, 0);
    }

    // @pnpm/config.pick-registry-for-package src/index.ts

    /**
     * An {@code npm:} alias whose target is unscoped is fetched from the default registry, from 11.2.1; before, from
     * the registry of the alias's own scope.
     */
    boolean fetchesAnUnscopedAliasTargetFromTheDefaultRegistry() {
        return atLeast(11, 2, 1);
    }

    // @pnpm/resolving.default-resolver src/index.ts

    /**
     * The local resolver's path shapes (a {@code /}, a tarball name) come after the named-registry resolver, so that
     * {@code <alias>:@scope/pkg} reaches its registry, from 11.1.1; before, the local resolver claims them first.
     */
    boolean resolvesNamedRegistrySpecsBeforeLocalPaths() {
        return atLeast(11, 1, 1);
    }

    // @pnpm/resolving.npm-resolver src/pickPackage.ts, pickPackageFromMeta.ts

    /**
     * A packument whose {@code name} is not the requested package's fails with
     * {@code ERR_PNPM_REGISTRY_NAME_MISMATCH}, and the picked manifest takes the requested name (pnpm/pnpm#16968),
     * from 11.28.7; before, the manifest takes the packument's name.
     */
    boolean keepsTheRequestedNameOfAPackument() {
        return atLeast(11, 28, 7);
    }

    /**
     * A tarball URL under the registry reads the package name after the registry's own path, its file name opening
     * with the scopeless name, and a malformed escape is no registry spec (pnpm/pnpm#17086), from 11.28.7; before,
     * the name is the whole path before {@code /-/}, and a malformed escape fails.
     */
    boolean readsATarballNameAfterTheRegistryPath() {
        return atLeast(11, 28, 7);
    }

    /**
     * A dist tag whose target the release-age filter drops moves to the best kept version by tier first: one of the
     * target's prerelease-ness and major, then a prerelease of a stable target's major below it, then (for
     * {@code latest}) a lower major (pnpm/pnpm#16407), from 11.28.3; before, only a version of the target's
     * prerelease-ness counts, the highest.
     */
    boolean ranksADistTagFallbackByTier() {
        return atLeast(11, 28, 3);
    }

    /**
     * A packument the run already holds, abbreviated and changed after the release-age cutoff, is fetched again in
     * full, from 11.1.2 (maybeUpgradeAbbreviatedMetaForReleaseAge); before, it is picked from as it is. pnpm 10 fetches
     * it again from 10.34.0 (pnpm/pnpm#11630), whatever its {@code modified}
     * ({@link #readsTheModifiedDateOfAnAbbreviatedPackument}).
     */
    boolean upgradesAHeldPackumentForTheReleaseAge() {
        return !atLeast(11, 0, 0) ? atLeast(10, 34, 0) : atLeast(11, 1, 2);
    }

    /**
     * A {@code latest} tag the release age filters out moves to the highest version left at or below it, from 11.19.0
     * (pnpm/pnpm#13044, @pnpm/resolving.registry.pkg-metadata-filter); before, to the highest of any major.
     */
    boolean boundsTheLatestFallbackByItsTarget() {
        return atLeast(11, 19, 0);
    }

    /**
     * Any dist-tag the release age filters out moves to no version above it, from 11.21.0 (pnpm/pnpm#13706); before,
     * one but {@code latest} to the highest version left of its major
     * ({@link #boundsTheLatestFallbackByItsTarget}).
     */
    boolean boundsEveryTagsFallbackByItsTarget() {
        return atLeast(11, 21, 0);
    }

    /**
     * {@code minimumReleaseAgeIgnoreMissingTime}, true by default, lets the picker skip the release-age policy of a
     * packument without a time field in pnpm 11 (pnpm/pnpm#11293); pnpm 10 has no such setting, and the picker fails
     * with {@code ERR_PNPM_MISSING_TIME}.
     */
    boolean readsMinimumReleaseAgeIgnoreMissingTime() {
        return atLeast(11, 0, 0);
    }

    /**
     * An abbreviated packument without a time field that the registry gives under a release-age cutoff is fetched
     * again in full, in pnpm 10 from 10.34.0 (pnpm/pnpm#11630, pickPackage); before, it is picked from as it is.
     */
    boolean fetchesAFullPackumentForTheReleaseAge() {
        return atLeast(11, 0, 0) || atLeast(10, 34, 0);
    }

    /**
     * An abbreviated packument whose {@code modified} is before the release-age cutoff is mature as it is, and is not
     * fetched again in full, in pnpm 11; pnpm 10 does not read its {@code modified}: it fetches it in full all the same
     * ({@link #fetchesAFullPackumentForTheReleaseAge}, {@link #upgradesAHeldPackumentForTheReleaseAge}), and its picker
     * fails on one without a time field ({@code ERR_PNPM_MISSING_TIME}).
     */
    boolean readsTheModifiedDateOfAnAbbreviatedPackument() {
        return atLeast(11, 0, 0);
    }

    /**
     * The packuments a run holds are keyed by registry and name, a filtered one apart, from 11.9.0
     * (getPkgMetaCacheKey); before, by name, so that a name from a second registry takes the first one's packument.
     */
    boolean keysThePackumentCacheByRegistry() {
        return atLeast(11, 9, 0);
    }

    /**
     * Under a release-age cutoff, a resolution that picks the lowest version (resolution-mode lowest-direct or
     * time-based) picks the lowest mature one, from 11.22.0; before, the highest mature one.
     */
    boolean picksTheLowestMatureVersion() {
        return atLeast(11, 22, 0);
    }

    /**
     * Where the time-based cutoff, tighter than minimumReleaseAge's, admits no version, the lowest one minimumReleaseAge
     * admits is picked before any version at all (pnpm/pnpm#16304), from 11.28.1; before, the lowest of any age.
     */
    boolean picksUnderTheReleaseAgeCutoffAfterTheTimeBasedOne() {
        return atLeast(11, 28, 1);
    }

    /**
     * A pick's minimumReleaseAge violation is checked again against minimumReleaseAge's own cutoff and exclusions, so
     * that the tighter time-based cutoff it was picked under flags none (pnpm/pnpm#16207), from 11.28.1; before, the
     * time-based cutoff's violation stands.
     */
    boolean rechecksAViolationAgainstTheReleaseAgeCutoff() {
        return atLeast(11, 28, 1);
    }

    /**
     * A {@code catalog:} specifier pins nothing, its catalog entry's specifier deciding, from 11.8.0
     * (whichVersionIsPinned); before, a catalog name that reads as a version ({@code catalog:react18}) pins.
     */
    boolean takesNoPinFromACatalogSpecifier() {
        return atLeast(11, 8, 0);
    }

    /**
     * A version prefixed with {@code =} ({@code =1.2.3}) pins as the version does, so that a specifier the resolver
     * saves for it, or a peer hoisted as it, keeps it exact, from 11.14.0 (whichVersionIsPinned); before, it pins
     * nothing, and the default pin ({@code ^}) applies.
     */
    boolean pinsAVersionPrefixedWithEqualsAsTheVersion() {
        return atLeast(11, 14, 0);
    }

    /**
     * An abbreviated packument modified exactly at the release-age cutoff counts as mature, from 11.2.0; before, it
     * is fetched in full (and without a time field is {@code ERR_PNPM_MISSING_TIME}).
     */
    boolean takesAPackumentModifiedAtTheCutoffAsMature() {
        return atLeast(11, 2, 0);
    }

    /**
     * The release-age policy is checked as a policy: the lock's resolutions are verified against minimumReleaseAge
     * and trustPolicy before resolving, and an immature pick is a violation the install command handles (loose mode
     * keeps it, minimumReleaseAgeStrict fails after resolution), from 11.1.3 (pnpm/pnpm#10438, #10488, #11687).
     * Before, nothing verifies the lock, and under minimumReleaseAgeStrict the picker finds no version and the
     * resolver throws {@code ERR_PNPM_NO_MATURE_MATCHING_VERSION}, which skips no optional dependency; otherwise it
     * takes the lowest immature version unreported.
     */
    boolean checksTheReleaseAgeAsAPolicy() {
        return atLeast(11, 1, 3);
    }

    /**
     * A deprecated pick is retried onto the newest non-deprecated version in range on every range pick: within the
     * winning preferred-version group, and among all versions where the pick is a deprecated {@code latest}
     * (pnpm/pnpm#15259), from 11.28.0; before, only the pick of the newest version in range is.
     */
    boolean skipsDeprecatedVersionsOnEveryRangePick() {
        return atLeast(11, 28, 0);
    }

    // @pnpm/resolving.npm-resolver src/index.ts, parseBareSpecifier.ts

    /**
     * The release age ERR_PNPM_NO_MATURE_MATCHING_VERSION tells is the largest whole unit of years, months of 30 days,
     * days, hours and minutes ({@code 1 day ago}), else {@code a few seconds ago}, and {@code just now} for a date
     * ahead or none, from 11.1.0 (formatTimeAgo, pnpm/pnpm#11532); before, minutes under 90 of them, hours under 48 and
     * days after ({@code 30 hours ago}), {@code just now} under a minute and for a date ahead, and {@code NaN minutes
     * ago} for none.
     */
    boolean tellsAReleaseAgeInItsLargestWholeUnit() {
        return atLeast(11, 1, 0);
    }

    /**
     * An {@code npm:} specifier that is a range alone ({@code foo: npm:^1.0.0}) is a range of the dependency's alias,
     * which the locked version replaces as {@code npm:1.2.3}, from 11.1.0 (pnpm/pnpm#11324, parseBareSpecifier and
     * replaceVersionInBareSpecifier); before, it names a package {@code ^1.0.0} at the default tag, which the registry
     * does not have, and the locked version is appended to it ({@code npm:^1.0.0@1.2.3}).
     */
    boolean takesTheAliasAsTheNameOfAnNpmRange() {
        return atLeast(11, 1, 0);
    }

    /**
     * A jsr package is picked as an npm one is, under the release-age exclusions (minimumReleaseAgeExclude) and, for a
     * dependency that is optional, from the full packument, from 11.1.0 (pickFromSimpleRegistry, pnpm/pnpm#11324);
     * before, an excluded jsr package is held to the cutoff all the same, and an optional one is picked from the
     * abbreviated packument.
     */
    boolean picksAJsrPackageWithItsExclusionsAndOptionality() {
        return atLeast(11, 1, 0);
    }

    /**
     * A selector whose first union member holds a protocol ({@code jsr:^1.0.0 || ^3.0.0}) is not a registry spec, so
     * the resolver of that protocol takes it (pnpm/pnpm#15443), from 11.28.0; before, loose semver drops the member it
     * cannot parse and the registry resolves the rest.
     */
    boolean leavesAProtocolUnionToItsResolver() {
        return atLeast(11, 28, 0);
    }

    /**
     * A workspace project whose version the registry's pick equals in precedence ({@code 1.0.0+build.1} against
     * {@code 1.0.0}) is linked in its place, from 11.28.0 (pnpm/pnpm#15232); before, only a higher one is.
     */
    boolean takesAWorkspaceVersionAsHighAsTheRegistryPick() {
        return atLeast(11, 28, 0);
    }

    /**
     * An exact version no workspace project has is matched as a range ({@code 1.0.0} takes {@code 1.0.0+build.1}),
     * from 11.28.0 (pnpm/pnpm#15340); before, it takes no project.
     */
    boolean matchesAWorkspaceVersionByItsRange() {
        return atLeast(11, 28, 0);
    }

    // @pnpm/resolving.npm-resolver src/index.ts, parseBareSpecifier.ts, @pnpm/resolving.jsr-specifier-parser
    // src/index.ts

    /**
     * A JSR package name validate-npm-package-name rejects ({@code @s/}, {@code @/x}) is
     * {@code ERR_PNPM_INVALID_JSR_PACKAGE_NAME}, from 11.10.0 (jsrToNpmPackageName's validForOldPackages); before, only
     * one without a slash, the rest named {@code @jsr/<scope>__<name>} as they are.
     */
    boolean validatesAJsrPackageName() {
        return atLeast(11, 10, 0);
    }

    /**
     * A named registry spec's package name validate-npm-package-name rejects, in whatever form the spec gives it, is
     * {@code ERR_PNPM_INVALID_NAMED_REGISTRY_PACKAGE_NAME}, from 11.10.0
     * (parseNamedRegistrySpecifierToRegistryPackageSpec); before, only a scope without a name ({@code gh:@s},
     * {@code gh:@s/}), so that {@code gh:@/bar} resolves.
     */
    boolean validatesANamedRegistryPackageName() {
        return atLeast(11, 10, 0);
    }

    /**
     * A package resolved from a named registry has the id, and so the dependency path, {@code name@alias:version}, a
     * qualified path parses to its registry and version, its snapshot has no {@code version} field and its tarball
     * is canonical for the named registry, and a locked one satisfies only a spec of that registry, from 11.20.0
     * (pnpm/pnpm#13528); before, {@code name@version}, and a qualified path is a non-semver version.
     */
    boolean keysANamedRegistryPackageByItsRegistry() {
        return atLeast(11, 20, 0);
    }

    /**
     * {@code npmjs} is a built-in named registry beside {@code gh}, https://registry.npmjs.org/, from 11.20.0
     * (pnpm/pnpm#13528); before, only {@code gh}.
     */
    boolean hasTheNpmjsNamedRegistry() {
        return atLeast(11, 20, 0);
    }

    /**
     * A named registry called after a reserved version prefix ({@code file}, {@code npm}, {@code workspace}, ...) or
     * not starting with a letter followed by letters, digits, {@code .}, {@code _} and {@code -} is
     * {@code ERR_PNPM_RESERVED_NAMED_REGISTRY_NAME}, from 11.20.0 (pnpm/pnpm#13528); before, it is taken.
     */
    boolean rejectsAReservedNamedRegistryName() {
        return atLeast(11, 20, 0);
    }

    /**
     * Where the registry has no version of a package (its 404, or no version in range) and the workspace's are tried
     * (linkWorkspacePackages), a workspace without a matching version fails the resolution
     * ({@code ERR_PNPM_NO_MATCHING_VERSION_INSIDE_WORKSPACE}), from 11.10.0 (resolveNpm); before, the registry's error
     * is reported.
     */
    boolean reportsTheWorkspaceVersionsTheRegistryLacks() {
        return atLeast(11, 10, 0);
    }

    // @pnpm/resolving.npm-resolver src/trustChecks.ts, createNpmResolutionVerifier.ts

    /**
     * Under trustPolicy no-downgrade, a pick that is a trust downgrade is set aside and the pick made again from the
     * other versions, the first downgrade failing only where none is left (pnpm/pnpm#15553), from 11.28.0; before,
     * the pick fails with {@code ERR_PNPM_TRUST_DOWNGRADE}.
     */
    boolean fallsBackPastTrustDowngrades() {
        return atLeast(11, 28, 0);
    }

    /**
     * A version's trusted publisher counts as trust evidence only with a provenance attestation, from 11.4.0;
     * before, alone.
     */
    boolean requiresProvenanceOfATrustedPublisher() {
        return atLeast(11, 4, 0);
    }

    /**
     * A staged publish (the version's {@code _npmUser.approver}) is the strongest trust evidence, from 11.5.0
     * (pnpm/pnpm#11887); before, it is none.
     */
    boolean ranksAStagedPublish() {
        return atLeast(11, 5, 0);
    }

    /**
     * The lock's resolutions are verified on every install, and a registry entry's explicit tarball URL must be the
     * one the registry's metadata lists for that version ({@code ERR_PNPM_TARBALL_URL_MISMATCH}), a version with a
     * non-semver dep path not checked, from 11.5.2; before, only under minimumReleaseAge or trustPolicy, and the URL
     * not at all.
     */
    boolean bindsALockedTarballUrlToTheRegistry() {
        return atLeast(11, 5, 2);
    }

    /**
     * A locked tarball URL is matched, longest first, against the scope registries beside the named ones, a scoped
     * package's own scope registry alone where it has one (pnpm/pnpm#15579), from 11.28.0; before, against the named
     * registries, else the package's registry.
     */
    boolean matchesALockedTarballAgainstTheScopeRegistries() {
        return atLeast(11, 28, 0);
    }

    /**
     * A tarball whose URL is neither http nor https ({@code file:}) is no registry resolution to verify, from 11.5.2;
     * before, it is checked against the registry's metadata.
     */
    boolean verifiesOnlyHttpTarballs() {
        return atLeast(11, 5, 2);
    }

    /**
     * Every untyped resolution but a {@code file:}, non-http or git-hosted tarball's is a registry tarball to verify,
     * and one without an integrity fails the lock's verification ({@code ERR_PNPM_MISSING_TARBALL_INTEGRITY}) ahead of
     * a non-semver dep path's pass, a non-semver version or a tarball that is no string a
     * {@code TARBALL_URL_MISMATCH}; pkgSnapshotToResolution fails on such a tarball
     * ({@code ERR_PNPM_INVALID_TARBALL_RESOLUTION}) and no longer on the missing integrity, from 11.9.0; before, a
     * resolution with neither a tarball nor an integrity is none, a non-semver version passes, and from 11.4.0
     * pkgSnapshotToResolution fails on the missing integrity ({@link #requiresALockedTarballsIntegrity}).
     */
    boolean verifiesALockedTarballsIntegrity() {
        return atLeast(11, 9, 0);
    }

    /**
     * A registry fetch error the verification meets (a 404 of the metadata its age, trust or tarball URL check
     * reads) fails the install, from 11.9.0; before, it is a violation the check could not decide (or for the URL
     * check, a URL that could not be verified), but in the abbreviated metadata's "modified" shortcut, which ignores
     * it either way.
     */
    boolean failsVerificationOnARegistryFetchError() {
        return atLeast(11, 9, 0);
    }

    // @pnpm/error src/index.ts (FetchError)

    /**
     * A failed request's message names its URL without the credentials in it ({@code GET https://r.test/foo: …} for
     * {@code https://u:p@r.test/foo}), from 11.9.0 (redactUrlCredentials); before, as requested.
     */
    boolean redactsUrlCredentialsInFetchErrors() {
        return atLeast(11, 9, 0);
    }

    // @pnpm/installing.deps-installer src/install/verifyLockfileResolutions.ts

    /**
     * A {@code variations} resolution is registry-shaped only with variants that each have a resolution, and the npm
     * verifier verifies each variant's (pnpm/pnpm#16611), from 11.28.5; before, an empty list passes, a variant
     * without a resolution is skipped and no variant is verified.
     */
    boolean verifiesTheVariantsOfAVariationsResolution() {
        return atLeast(11, 28, 5);
    }

    /**
     * A lock entry whose dep path is a registry version ({@code name@version}) but whose resolution is no registry
     * tarball (typed, git-hosted, or a tarball URL neither http nor https) fails the lock's verification with
     * {@code ERR_PNPM_RESOLUTION_SHAPE_MISMATCH}, ahead of any verifier and with none active, from 11.5.3; before, it
     * is read as it is. pnpm 10 makes the check where pkgSnapshotToResolution reads the entry
     * ({@link #rejectsARegistryDepPathWithANonRegistryResolutionOnRead}).
     */
    boolean rejectsARegistryDepPathWithANonRegistryResolution() {
        return atLeast(11, 5, 3);
    }

    /**
     * pkgSnapshotToResolution fails on a lock entry whose dep path is a registry version but whose resolution is no
     * registry tarball ({@code ERR_PNPM_RESOLUTION_SHAPE_MISMATCH}, lockfile.utils' assertRegistryShapedResolution),
     * in pnpm 10 from 10.34.2 (pnpm/pnpm#12306); pnpm 11 verifies the whole lock instead
     * ({@link #rejectsARegistryDepPathWithANonRegistryResolution}).
     */
    boolean rejectsARegistryDepPathWithANonRegistryResolutionOnRead() {
        return !atLeast(11, 0, 0) && atLeast(10, 34, 2);
    }

    /**
     * A dependency alias of the lock's importers or snapshots that is no package name fails the lock's verification
     * first ({@code ERR_PNPM_INVALID_DEPENDENCY_NAME}), from 11.7.0; before, it is read as it is.
     */
    boolean rejectsAnInvalidDependencyAliasInTheLock() {
        return atLeast(11, 7, 0);
    }

    /**
     * The verification error's hint offers to relax a policy only where every violation is a policy's (release age,
     * trust downgrade), and else says pnpm cannot verify the entries whatever the policies (pnpm/pnpm#14412), from
     * 11.28.1; before, it offers to relax the policy whatever the violations.
     */
    boolean hintsAtAPolicyOnlyForPolicyViolations() {
        return atLeast(11, 28, 1);
    }

    // @pnpm/installing.deps-installer src/install/index.ts (mutateModules)

    /**
     * The lock's verification runs beside the install, so that a project without a package.json fails with that
     * first, from 11.7.0; before, the verification comes first.
     */
    boolean verifiesTheLockBesideTheInstall() {
        return atLeast(11, 7, 0);
    }

    /**
     * {@code updateChecksums} makes the install resolve in full, from 11.4.0; before, a lock-only install does not
     * read it. pnpm 10 takes it from 10.34.0 (pnpm/pnpm#11985) on the command line alone, which no input gives: an
     * .npmrc's {@code update-checksums} is no setting there.
     */
    boolean resolvesInFullToUpdateChecksums() {
        return atLeast(11, 4, 0);
    }

    /**
     * A {@code pnprServer} resolves the install ({@code ERR_PNPM_TRUST_POLICY_INCOMPATIBLE_WITH_PNPR} under trustPolicy
     * no-downgrade), from 11.5.2; before, an {@code agent} does ({@code ..._WITH_AGENT}).
     */
    boolean resolvesThroughAPnprServer() {
        return atLeast(11, 5, 2);
    }

    // @pnpm/installing.commands src/install.ts (dryRunInstall)

    /**
     * A {@code dryRun} setting resolves in full and writes no lock ({@code ERR_PNPM_CONFIG_CONFLICT_DRY_RUN_WITH_PNPR
     * _SERVER} beside a pnpr server), from 11.8.0; before, pnpm install does not read it.
     */
    boolean stopsTheLockWriteOnADryRun() {
        return atLeast(11, 8, 0);
    }

    // @pnpm/installing.commands src/resolvedPackageVersionsForPrune.ts, @pnpm/workspace.workspace-manifest-writer
    // src/pruneResolvedLists.ts

    /**
     * Under {@code minimumReleaseAgeExcludePrune} an install that resolves drops from pnpm-workspace.yaml's
     * {@code minimumReleaseAgeExclude} what its lock no longer holds (pnpm/pnpm#13653), from 11.22.0; before, the
     * setting is not read.
     */
    boolean prunesTheMinimumReleaseAgeExcludes() {
        return atLeast(11, 22, 0);
    }

    /**
     * An install that resolves drops the {@code allowBuilds} entries left undecided of packages its lock no longer
     * holds (pnpm/pnpm#13917), from 11.23.0; before, they stay.
     */
    boolean prunesTheUndecidedBuilds() {
        return atLeast(11, 23, 0);
    }

    /**
     * Under {@code trustPolicyExcludePrune} an install that resolves drops from {@code trustPolicyExclude} what its
     * lock no longer holds (pnpm/pnpm#14068), from 11.27.0; before, the setting is not read.
     */
    boolean prunesTheTrustPolicyExcludes() {
        return atLeast(11, 27, 0);
    }

    /**
     * Those lists are pruned in a workspace whose projects install into their own locks too, by all of the locks
     * together, resolved or not (pnpm/pnpm#15557), from 11.28.0; before, only by a lock the projects share.
     */
    boolean prunesTheListsByEveryProjectsLock() {
        return atLeast(11, 28, 0);
    }

    /**
     * The packages of the env document's declared config dependencies and package manager count as resolved where the
     * exclude lists are pruned (pnpm/pnpm#17144), from 11.28.7; before, those of the lock alone.
     */
    boolean countsTheEnvDocumentsPackagesAsResolved() {
        return atLeast(11, 28, 7);
    }

    // @pnpm/installing.env-installer src/resolveOptionalSubdeps.ts, resolveAndInstallConfigDeps.ts,
    // installConfigDeps.ts

    /**
     * An install reconciles the env document's config dependencies with the declared ones, none declared included:
     * a root no longer declared is dropped and the document pruned (retainConfigDependencies, pnpm/pnpm#17149), from
     * 11.28.7; before, only declared ones are resolved and none dropped.
     */
    boolean reconcilesTheConfigDependencies() {
        return atLeast(11, 28, 7);
    }

    /**
     * The env document prunes its config and package manager dependencies as two importers, so a package both hold at
     * different versions keeps both (pruneEnvLockfile, pnpm/pnpm#17149), from 11.28.7; before, as one, the package
     * manager's pin winning.
     */
    boolean prunesTheConfigAndPackageManagerPinsApart() {
        return atLeast(11, 28, 7);
    }

    /**
     * Before the env document is written, its config dependencies are checked: a {@code version+integrity} pin must
     * be locked at that version and integrity, every other one (and its optional dependencies) must resolve from an
     * npm registry and pass the npm verifier's tarball, release-age and trust checks ({@code ERR_PNPM_BAD_CONFIG_DEP},
     * createConfigDepsVerifier, pnpm/pnpm#16613), from 11.28.5; before, only the env document's own checks run.
     */
    boolean verifiesTheConfigDependencies() {
        return atLeast(11, 28, 5);
    }

    /**
     * A config dependency that is no pin, and its optional dependencies, resolve under minimumReleaseAge and its
     * exclusions, a violation being {@code ERR_PNPM_BAD_CONFIG_DEP} (createConfigDepResolvers, pnpm/pnpm#16670), from
     * 11.28.6; before, with no release-age policy.
     */
    boolean resolvesConfigDependenciesUnderMinimumReleaseAge() {
        return atLeast(11, 28, 6);
    }

    /**
     * A config dependency's optionalDependencies are resolved into the env document and checked, from 11.2.0; before,
     * its snapshot is empty and they are not read.
     */
    boolean resolvesTheOptionalDependenciesOfAConfigDependency() {
        return atLeast(11, 2, 0);
    }

    /**
     * A config dependency's optional dependency's snapshot is {@code optional: true}, from 11.2.1; before, empty.
     */
    boolean marksAConfigDependencysOptionalDependenciesOptional() {
        return atLeast(11, 2, 1);
    }

    /**
     * The env document's config dependencies, and their optional dependencies, must have package names and exact
     * versions ({@code ERR_PNPM_INVALID_DEPENDENCY_NAME}, {@code ERR_PNPM_INVALID_CONFIG_DEP_VERSION}) before each
     * write of the document and each install of them, from 11.8.0 (verifyEnvLockfile); before, nothing checks them.
     */
    boolean verifiesTheEnvDocumentsConfigDependencies() {
        return atLeast(11, 8, 0);
    }

    // @pnpm/installing.deps-resolver src/resolveDependencies.ts, getWantedDependencies.ts,
    // getNonDevWantedDependencies.ts, updateLockfile.ts

    /**
     * A package's lock entry records every peer it declares, one that is also among its {@code dependencies} too,
     * whichever scope wrote it (getDeclaredPeerDependencies, pnpm/pnpm#17067), from 11.28.7; before, only the peers it
     * takes in the scope that wrote it.
     */
    boolean recordsEveryDeclaredPeer() {
        return atLeast(11, 28, 7);
    }

    /**
     * The importer fast path adds no direct dependency under a name the lock records as a peer, which the resolver
     * binds (tryFastUpdateImporters, pnpm/pnpm#17067), from 11.28.7; before, it adds it.
     */
    boolean leavesADirectDependencyUnderAPeerNameToTheResolver() {
        return atLeast(11, 28, 7);
    }

    /**
     * The importer fast path leaves to the resolver a dependency whose locked subtree declares peers, and a removed
     * one whose subtree provides a surviving package's peer or whose own peers another importer's copy shares
     * ({@code droppedEdges.ts}, pnpm/pnpm#17982), from 11.28.12; before, it reuses any locked key without a peer
     * suffix, and only a removed dependency that a suffix names goes to the resolver.
     */
    boolean resolvesThePeerContextsAFastUpdateChanges() {
        return atLeast(11, 28, 12);
    }

    /**
     * A registry or git package reused from a lock written under the current settings and hooks keeps the
     * {@code peerDependencies} and {@code peerDependenciesMeta} its entry records (pnpm/pnpm#16622), from 11.28.5;
     * before, those of the registry's manifest.
     */
    boolean keepsTheLockedPeersOfAReusedPackage() {
        return atLeast(11, 28, 5);
    }

    /**
     * Where an occurrence of a package takes over the resolution of its children, it also sets the package's peers,
     * so a dependency that is also an optional peer stays one or the other (pnpm/pnpm#16903), from 11.28.6; before,
     * the first occurrence's peers stand.
     */
    boolean setsThePeersAtTheChildrenOwner() {
        return atLeast(11, 28, 6);
    }

    /**
     * The children of one package are taken in the order they are wanted, from 11.3.0 (pnpm/pnpm#8155); before, in
     * the order their resolutions end.
     */
    boolean takesChildrenInTheOrderWanted() {
        return atLeast(11, 3, 0);
    }

    /**
     * A dependency name no npm package can have is {@code ERR_PNPM_INVALID_DEPENDENCY_NAME}, in a project's manifest
     * and a package's, from 11.4.0; before, it is taken as a name. pnpm 10 rejects it from 10.34.0 (pnpm/pnpm
     * 455cfcd84), with the validate-npm-package-name it bundles ({@link #validateNpmPackageName}).
     */
    boolean rejectsAnInvalidDependencyName() {
        return !atLeast(11, 0, 0) ? atLeast(10, 34, 0) : atLeast(11, 4, 0);
    }

    /**
     * The validate-npm-package-name pnpm checks a dependency's name with (validateDependencyAlias.ts,
     * safeJoinModulesDir): 7.0.2 in pnpm 11, whose {@code -x} and {@code @s/.x} are no names; pnpm 10 bundles 5.0.0.
     */
    ValidateNpmPackageName.Release validateNpmPackageName() {
        return atLeast(11, 0, 0) ? ValidateNpmPackageName.Release.V7_0_2 : ValidateNpmPackageName.Release.V5_0_0;
    }

    /**
     * A remote tarball's resolution without an integrity keeps the one its locked entry had for the same tarball, from
     * 11.5.1 (pnpm/pnpm#12067); before, it is written without.
     */
    boolean keepsTheIntegrityOfALockedRemoteTarball() {
        return atLeast(11, 5, 1);
    }

    /**
     * A locked package the install does not update, whose snapshot records no peers, is read from its snapshot under
     * the manifest: {@code hasBin} as the lock records it, no git {@code prepare}, from 11.5.2, whose
     * getInfoFromLockfile names the package's dep path, as it does before 9.1.2 (pnpm/pnpm#8084); between, the
     * manifest decides, the lock's {@code hasBin} only where the manifest has no {@code bin}.
     */
    boolean readsALockedPackageFromItsSnapshot() {
        return atLeast(11, 5, 2) || !atLeast(9, 1, 2);
    }

    /**
     * The children of a package several occurrences reach are resolved in the context of the occurrence lowest by
     * depth, importer and the ids of its parents, a lower one that resolves later taking them over from the one
     * resolving them, and no package is requested while a shallower one's resolution is active, from 11.7.0
     * (pnpm/pnpm#12358); before, in the context of the first occurrence to resolve.
     */
    boolean resolvesSharedChildrenInADeterministicContext() {
        return atLeast(11, 7, 0);
    }

    /**
     * A child the lock pins below a version a direct dependency names, which the child's range admits, is resolved
     * again to that version, from 11.8.0 (getDepsToResolve's findHigherDirectDepVersion); before, the pin is kept.
     */
    boolean movesAStalePinUpToADirectVersion() {
        return atLeast(11, 8, 0);
    }

    /**
     * A package whose manifest names no bin keeps the hasBin the lock gives it from 10.18.3 (pnpm/pnpm#10065), an
     * abbreviated packument holding no {@code directories}; before, hasBin comes from the manifest alone.
     */
    boolean keepsTheLockedHasBinOfAManifestWithoutBin() {
        return atLeast(11, 0, 0) || atLeast(10, 18, 3);
    }

    /**
     * A resolved package's {@code engines.runtime} becomes a {@code runtime:} dependency from 10.21.0
     * (pnpm/pnpm#10141); before, it is an engines field like any other.
     */
    boolean convertsTheEnginesRuntimeOfADependency() {
        return atLeast(11, 0, 0) || atLeast(10, 21, 0);
    }

    /**
     * The npm resolver serializes a packument's tarball URL as WHATWG URL does (a default port dropped, the host
     * lowercased) from 10.26.0 (pnpm/pnpm#10273); before, it takes the URL as the packument gives it.
     */
    boolean normalizesATarballUrl() {
        return atLeast(11, 0, 0) || atLeast(10, 26, 0);
    }

    /**
     * Where the registry has no version of a dependency, the npm resolver falls back on a workspace package within
     * the dependency's range from 10.31.0 (pnpm/pnpm#10704); before, it passes the install's update to the fallback,
     * which a dependency without a locked version has, and takes any version of the workspace package.
     */
    boolean fallsBackOnAWorkspacePackageWithinTheRange() {
        return atLeast(11, 0, 0) || atLeast(10, 31, 0);
    }

    /**
     * The install command passes getFetchFullMetadata's {@code supportedArchitectures.libc}, the root manifest's as a
     * fallback, from 10.14.0 (pnpm/pnpm#9745); before, the root manifest's {@code pnpm.supportedArchitectures.libc}
     * alone.
     */
    boolean fetchesFullMetadataForConfiguredLibc() {
        return atLeast(10, 14, 0);
    }

    /**
     * An occurrence of a package that does not resolve its children shares their missing peers only with an owner as
     * deep as it, from 11.9.0 (claimChildrenResolution); before, also with a shallower owner whose children are
     * resolved already, so that a deeper occurrence reports their missing peers to its own parents.
     */
    boolean sharesMissingPeersOfChildrenOnlyWithAnOwnerAsDeep() {
        return atLeast(11, 9, 0);
    }

    /**
     * An optional dependency whose resolution fails (but by a trust downgrade) is not skipped where the lock holds a
     * package of its name, an npm: alias's real one, in its range, the error rethrown with a hint where it has none,
     * from 11.11.0 (wantedLockfileContainsSatisfyingEntry, pnpm/pnpm#12853); before, it is skipped, and its locked
     * entries are left out.
     */
    boolean keepsAFailingOptionalDependencyTheLockResolves() {
        return atLeast(11, 11, 0);
    }

    /**
     * The peers an occurrence of a package reports missing are those of the package as its first occurrence resolved
     * it (peerDependenciesWithoutOwn): without its own dependencies and name, with its optional peers named only in
     * peerDependenciesMeta (range {@code *}), so that autoInstallPeers hoists such a peer the install holds and no
     * longer one that is also an optional dependency, from 11.15.0 (getMissingPeers of resolvedPkg); before, every
     * peer of this occurrence's manifest.
     */
    boolean takesMissingPeersFromTheResolvedPackage() {
        return atLeast(11, 15, 0);
    }

    /**
     * Peers are resolved a second time from the peer contexts the lock records, where their providers are still in
     * the graph, satisfy the ranges and no current manifest choice must win, from 11.5.2 (pnpm/pnpm#12083); before,
     * once, from the current graph alone.
     */
    boolean prefersThePeerContextsTheLockRecords() {
        return atLeast(11, 5, 2);
    }

    /**
     * A package reached by an edge without a lock entry of its own, such as an auto-installed peer, that the lock
     * holds prefers the versions the lock records for its children (pnpm/pnpm#15390), from 11.28.0; before, its
     * children are resolved without them.
     */
    boolean keepsTheLockedChildrenOfAPackageReachedUnlocked() {
        return atLeast(11, 28, 0);
    }

    /**
     * An {@code npm:} alias satisfies a locked reference of the package it names by the range after the name
     * (pnpm/pnpm#15390), from 11.28.0; before, the alias's whole specifier is no range, so the locked reference is
     * never reused.
     */
    boolean matchesALockedReferenceByTheRangeOfAnNpmAlias() {
        return atLeast(11, 28, 0);
    }

    /**
     * A plain range is satisfied only by a locked package of the alias's own name ({@code getRangeOfLockedPackage},
     * pnpm/pnpm#16658), from 11.28.6; before, a locked npm alias of another package satisfies it by its version.
     */
    boolean rejectsALockedPackageOfAnotherNameForAPlainRange() {
        return atLeast(11, 28, 6);
    }

    /**
     * A named-registry specifier is satisfied only by a locked package of the name it gives, else of the alias
     * ({@code getRangeOfNamedRegistrySpec}, pnpm/pnpm#17065), from 11.28.7; before, by the range after the name
     * whatever package is locked.
     */
    boolean checksTheNameANamedRegistrySpecifierNames() {
        return atLeast(11, 28, 7);
    }

    /**
     * The key of a registry package names the registry it resolves from: {@code name@prefix:version} where
     * {@code namedRegistries} declares a prefix for that registry, the smallest of several, however the dependency is
     * spelled; a locked package satisfies a specifier that resolves against the registry its key names, and a lock
     * with a key the configuration writes otherwise is resolved again (pnpm/pnpm#17259), from 11.28.9. Before, the
     * alias of a named-registry specifier qualifies the key, and no other specifier does.
     */
    boolean keysAPackageByTheRegistryItResolvesFrom() {
        return atLeast(11, 28, 9);
    }

    /**
     * The {@code publishConfig.directory} a project links from has the project's manifest in the check of a lock's
     * linked packages (pnpm/pnpm#15702), from 11.28.1; before, the directory's own package.json, which a build may not
     * have written.
     */
    boolean readsTheManifestOfALinkedPublishDirectory() {
        return atLeast(11, 28, 1);
    }

    /**
     * A {@code workspace:} path resolves like a workspace package (pnpm/pnpm#17297), from 11.28.9, so that the {@code
     * catalog:} specifiers of its package are read from the catalogs; before, like a {@code file:} path, whose are
     * left as they are written.
     */
    boolean resolvesAWorkspacePathAsAWorkspacePackage() {
        return atLeast(11, 28, 9);
    }

    /**
     * A relative {@code workspace:} path that an injected workspace package declares starts at that package
     * (pnpm/pnpm#17289), from 11.28.9; before, at the project the install resolves.
     */
    boolean resolvesAWorkspacePathFromTheInjectedPackage() {
        return atLeast(11, 28, 9);
    }

    /**
     * A lock is resolved again where a local directory that a registry package depends on, such as an override's
     * target, has changed (pnpm/pnpm#17493), from 11.28.10; before, only the directories that projects and other
     * directories depend on are checked.
     */
    boolean checksTheDirectoriesBeneathARegistryPackage() {
        return atLeast(11, 28, 10);
    }

    /**
     * With {@code excludeLinksFromLockfile}, a range that links a workspace package and has no entry in the lock
     * leaves the lock up to date (pnpm/pnpm#17463, pnpm/pnpm#17626), from 11.28.11; before, only a {@code link:}
     * specifier does.
     */
    boolean acceptsALockWithoutItsWorkspaceLinks() {
        return atLeast(11, 28, 11);
    }

    /**
     * A locked prerelease satisfies the {@code *} of an importer (pnpm/pnpm#17595), from 11.28.11; before, the lock is
     * resolved again, as no prerelease is in that range.
     */
    boolean acceptsAnyVersionOfAStarRange() {
        return atLeast(11, 28, 11);
    }

    /**
     * A relative {@code link:} or {@code file:} override starts at the workspace's directory where each project has
     * its own lock (pnpm/pnpm#17703), from 11.28.11; before, at the project's.
     */
    boolean startsOverridePathsAtTheWorkspaceRoot() {
        return atLeast(11, 28, 11);
    }

    /**
     * The directory of a project keeps that project's manifest where another project links it as its {@code
     * publishConfig.directory} ({@code getWorkspacePackagesByDirectory}), from 11.28.12; before, the project listed
     * last decides. See {@link #readsTheManifestOfALinkedPublishDirectory}.
     */
    boolean keepsAProjectsManifestInItsOwnDirectory() {
        return atLeast(11, 28, 12);
    }

    /**
     * A lock's link to a workspace package is up to date where the resolver picks the package's version for the range
     * (pnpm/pnpm#17706), from 11.28.12: a bare {@code workspace:} takes a prerelease, a version that is no semver
     * satisfies itself, and a link to a directory without a package.json satisfies nothing. Before, where the version
     * is in the range, or the range is {@code *}, {@code ^} or {@code ~}.
     */
    boolean judgesAWorkspaceRangeAsTheResolverDoes() {
        return atLeast(11, 28, 12);
    }

    /**
     * The path of a local specifier is compared with the lock's as the resolver normalizes it (pnpm/pnpm#17720), from
     * 11.28.12; before, as it is written, so that one with backslashes is resolved again each time.
     */
    boolean readsALocalPathAsTheResolverDoes() {
        return atLeast(11, 28, 12);
    }

    /**
     * A lock is resolved again where a package that a path declares has a {@code catalog:} dependency, which no
     * resolver accepts (pnpm/pnpm#17722), from 11.28.12; before, the catalog's entry decides whether it is up to date.
     */
    boolean refusesTheCatalogChildrenOfAPathDependency() {
        return atLeast(11, 28, 12);
    }

    /**
     * A lock is resolved again where a package that a path declares has a {@code catalog:} peer no dependency in
     * scope provides, and the catalog's entry no longer admits the package locked for it ({@code recordedPeersMatch},
     * pnpm/pnpm#18129), from 11.28.13; before, the peer's {@code catalog:} text alone is compared.
     */
    boolean checksTheCatalogPeersOfAPathDependency() {
        return atLeast(11, 28, 13);
    }

    /**
     * A path without a protocol that a local directory dependency declares is compared with the path the lock records
     * ({@code localSpecIsUpToDate}, pnpm/pnpm#18052), from 11.28.13; before, it is read as a range, which no local
     * reference satisfies.
     */
    boolean comparesTheBarePathOfALocalChild() {
        return atLeast(11, 28, 13);
    }

    /**
     * With {@code excludeLinksFromLockfile}, a {@code catalog:} dependency that links a workspace package is recorded
     * where its catalog's entry is a {@code workspace:} specifier, and a link that is left out no longer keeps the
     * lock's former entry (pnpm/pnpm#17850), from 11.28.12; before, the {@code catalog:} specifier itself decides, and
     * the former entry is copied.
     */
    boolean judgesAnExcludedLinkByItsCatalogEntry() {
        return atLeast(11, 28, 12);
    }

    /**
     * The dependencies of an injected workspace package prefer the versions the lock records for its project where the
     * lock has none for the package itself (pnpm/pnpm#17896), from 11.28.12; before, they are resolved anew.
     */
    boolean keepsTheProjectPinsOfAnInjectedPackage() {
        return atLeast(11, 28, 12);
    }

    /**
     * The latest Node.js release of a mirror's index is its first that is no prerelease (pnpm/pnpm#17492), from
     * 11.28.10; before, its first.
     */
    boolean takesTheFirstStableNodeReleaseAsTheLatest() {
        return atLeast(11, 28, 10);
    }

    /**
     * A range of Node.js releases takes its highest that is no prerelease, where the index has one
     * (pnpm/pnpm#17518), from 11.28.11; before, its highest of any.
     */
    boolean prefersAStableNodeReleaseInARange() {
        return atLeast(11, 28, 11);
    }

    /**
     * A Node.js version is read without its leading {@code v} before its release channel is picked
     * (pnpm/pnpm#18127), from 11.28.13; before, {@code v24.0.0-rc.1} is looked up among the stable releases.
     */
    boolean stripsTheLeadingVOfANodeVersion() {
        return atLeast(11, 28, 13);
    }

    /**
     * A package's locked Node.js runtime is kept where its version is in the range the package now asks for, and
     * reused only for the release channel it was locked from (pnpm/pnpm#17986), from 11.28.12; before, a runtime
     * whose range changed is resolved again, and a locked one is reused for any channel.
     */
    boolean keepsALockedRuntimeInItsRange() {
        return atLeast(11, 28, 12);
    }

    /**
     * An optional package that declares no platform takes one from its name only where the name holds an operating
     * system and a cpu or a libc (pnpm/pnpm#17776), from 11.28.12; before, an operating system is enough.
     */
    boolean infersAPlatformOnlyFromTheNameOfABinary() {
        return atLeast(11, 28, 12);
    }

    /**
     * A project's engines are checked apart from its platform (pnpm/pnpm#17789), from 11.28.12; before, a platform
     * that does not match, which only warns, hides engines that do not either.
     */
    boolean checksAProjectsEnginesApartFromItsPlatform() {
        return atLeast(11, 28, 12);
    }

    /**
     * The engines of a workspace project are checked against the Node.js version it downloads for itself, where no
     * setting names one (pnpm/pnpm#17849), from 11.28.12; before, against the one of the whole install.
     */
    boolean checksAProjectAgainstItsOwnRuntime() {
        return atLeast(11, 28, 12);
    }

    /**
     * The engines of a workspace project are checked against the Node.js version the lock records for it, else for
     * the workspace's root (pnpm/pnpm#18141), from 11.28.13; before, against the lower bound of its own range.
     */
    boolean checksAProjectAgainstItsLockedRuntime() {
        return atLeast(11, 28, 13);
    }

    /**
     * {@code nodeVersion} is that of the Node.js pnpm downloads, {@code engines.runtime}'s ahead of
     * {@code devEngines.runtime}'s, else an exact version of either (pnpm/pnpm#18141), from 11.28.13; before, the first
     * usable of {@code devEngines.runtime} and {@code engines.runtime} decides, even where it names no version.
     */
    boolean prefersTheNodeRuntimeOfEnginesOverDevEngines() {
        return atLeast(11, 28, 13);
    }

    /**
     * A package manager pin pnpm does not switch to is recorded in the env document as it is written and resolved from
     * there (pnpm/pnpm#17427), from 11.28.10; before, the running release is recorded as its own specifier.
     */
    boolean recordsThePinOfAPnpmItDoesNotSwitchTo() {
        return atLeast(11, 28, 10);
    }

    /**
     * An environment variable in a registry URL of the project's own files is an error (pnpm/pnpm#17764), from
     * 11.28.12; before, such a registry is left out.
     */
    boolean rejectsTheEnvironmentInARepositoryRegistryUrl() {
        return atLeast(11, 28, 12);
    }

    /**
     * An env document of lockfile format 13 is read (pnpm/pnpm#17886), from 11.28.12; before, it is as good as none.
     */
    boolean readsAnEnvDocumentOfTheNextFormat() {
        return atLeast(11, 28, 12);
    }

    /**
     * An invalid dependency name is reported with the project that declares it (pnpm/pnpm#17488), from 11.28.10;
     * before, with "The current package".
     */
    boolean namesTheProjectOfAnInvalidDependencyName() {
        return atLeast(11, 28, 10);
    }

    /**
     * A package of the default registry keeps a plain key whatever prefix names that registry, unless its own scope
     * routes elsewhere (pnpm/pnpm#17581), from 11.28.11; before, a prefix of the default registry qualifies it.
     */
    boolean keepsPlainKeysForTheDefaultRegistry() {
        return atLeast(11, 28, 11);
    }

    /**
     * Peer-dependent dedupe drops a variant only where each of its children is the other's, in rounds that go on while
     * one is dropped, and takes the variants of a cycle of packages a pair at a time (pnpm/pnpm#17669), from 11.28.11;
     * before, a variant may be dropped while its children are variants that end up apart.
     */
    boolean settlesChildVariantsBeforePeerDedupe() {
        return atLeast(11, 28, 11);
    }

    /**
     * Without dedupePeerDependents, a missing optional peer is taken only at a version of the importer's own graph, and
     * the lock's provider of a peer only where something in scope provides it (pnpm/pnpm#17726), from 11.28.12; before,
     * from any importer's.
     */
    boolean takesOptionalPeersFromTheImportersOwnGraph() {
        return atLeast(11, 28, 12);
    }

    /**
     * A candidate for a missing optional peer is rejected where the required peers it brings in would leave a peer
     * unmet ({@code acceptsOptionalPeerCandidate}, pnpm/pnpm#17770 and #17788), from 11.28.12; before, only where its
     * own peers reject what the importer provides.
     */
    boolean checksTheRequiredPeersOfAnOptionalPeerCandidate() {
        return atLeast(11, 28, 12);
    }

    /**
     * Dedupe does not give a project the optional peer whose candidate was rejected ({@code unboundOptionalPeers},
     * pnpm/pnpm#17787), from 11.28.12; before, the variant that leaves it unbound may be dropped for one that takes it.
     */
    boolean keepsARejectedOptionalPeerUnbound() {
        return atLeast(11, 28, 12);
    }

    /**
     * Ranges of a missing peer that do not intersect are joined under autoInstallPeersFromHighestMatch only where each
     * is a semver range, and a range they all share is kept whatever it is ({@code mergePkgsDeps}, pnpm/pnpm#17753),
     * from 11.28.12; before, any are joined, and one that is no semver range is dropped otherwise.
     */
    boolean joinsOnlySemverPeerRanges() {
        return atLeast(11, 28, 12);
    }

    /**
     * A missing peer whose range names a source, with a protocol or a path, is hoisted as written
     * ({@code pickMissingPeerSpec}, pnpm/pnpm#17753), from 11.28.12; before, a preferred version of its name may
     * replace it.
     */
    boolean hoistsAPeerOfASourceAsWritten() {
        return atLeast(11, 28, 12);
    }

    /**
     * The {@code catalog:} range of a package's peer is the catalog's ({@code getPeerSet}, pnpm/pnpm#17753), from
     * 11.28.12; before, it is hoisted as it is, which no resolver supports.
     */
    boolean resolvesTheCatalogRangesOfPeers() {
        return atLeast(11, 28, 12);
    }

    /**
     * A missing required peer that no version the install resolved satisfies is hoisted at a version the importer's
     * lock entries pin it at ({@code getRequiredPeerTiers}, pnpm/pnpm#18016), from 11.28.12; before, at the highest
     * the lock holds anywhere.
     */
    boolean prefersAnImportersPinOfARequiredPeer() {
        return atLeast(11, 28, 12);
    }

    /**
     * An auto-installed peer's pin that a project's range still records stays, unless a specifier that overlaps the
     * peer range names another version exactly ({@code findStalePeerPins}, pnpm/pnpm#18044), from 11.28.12; before,
     * any overlapping specifier that rejects it releases it.
     */
    boolean keepsAPeerPinAProjectsRangeRecords() {
        return atLeast(11, 28, 12);
    }

    /**
     * The peer versions the lock pins for an importer are read through the peers the install's packages take and the
     * providers whose own suffix a dep path leaves out, an importer the lock did not list taking those of every
     * package ({@code lockedPeerVersions.ts}, pnpm/pnpm#18045, pnpm/pnpm#18053), from 11.28.12; before, through the
     * peers each snapshot declares and the suffixes alone, such an importer having none.
     */
    boolean readsLockedPeerVersionsByResolvedManifests() {
        return atLeast(11, 28, 12);
    }

    /**
     * A peer provider the lock records for a package is kept only below dependencies that resolved as before, where it
     * has no dependencies or peers, its path being the one peer dedupe left it; and a direct dependency overrules it
     * only where the install adds or changes it ({@code pinLockedPeerProviders}, pnpm/pnpm#18045), from 11.28.12;
     * before, wherever the first occurrence of the provider kept its path, every direct dependency overruling it.
     */
    boolean retainsReachableLockedPeerContexts() {
        return atLeast(11, 28, 12);
    }

    /**
     * A package bound to a peer of its own name is its own peer only where the two are one package, with its patch
     * ({@code removeSelfPeer}, pnpm/pnpm#18047), from 11.28.12; before, whatever version of the name it is bound to.
     */
    boolean tellsASelfPeerByItsPackage() {
        return atLeast(11, 28, 12);
    }

    /**
     * Once every path has settled, the paths of packages whose peers form a cycle are derived again, each from the
     * peers its cycle is bound to ({@code finalizePeerContexts}, pnpm/pnpm#18048), from 11.28.12; before, packages
     * that differ only in what the cycle is bound to share one path.
     */
    boolean finalizesCyclicPeerContexts() {
        return atLeast(11, 28, 12);
    }

    /**
     * A peer provider the importer has only because another subtree's peer was hoisted binds an optional peer only
     * inside its range (pnpm/pnpm#18163), from 11.28.13; before, whatever its version.
     */
    boolean bindsAnOptionalPeerToAHoistedProviderInItsRange() {
        return atLeast(11, 28, 13);
    }

    /**
     * A {@code link:} or path dependency of a directory package is resolved from that package's directory
     * ({@code isRelativeToDeclaringManifest}, pnpm/pnpm#18052), from 11.28.13; before, from the lock's, as that of a
     * package of any other kind still is.
     */
    boolean resolvesTheLocalChildrenOfADirectoryPackageFromIt() {
        return atLeast(11, 28, 13);
    }

    /**
     * YAML files are read by js-yaml, the lock by 5.5.0 and every other file by 4.3.2, and the lock is written by a
     * serializer of pnpm's own (pnpm/pnpm#18247, pnpm/pnpm#18279), from 11.29.0; before, by the fork
     * {@code @zkochan/js-yaml}, which takes {@code 1_000} for a number.
     */
    boolean readsYamlWithTheUpstreamLibrary() {
        return atLeast(11, 29, 0);
    }

    /**
     * {@code remoteSideEffectsCache} and {@code sideEffectsCache} are validated ({@code ERR_PNPM_INVALID_SETTING}),
     * the former and the latter's {@code remote} holding nothing but {@code org}, {@code organization} and
     * {@code packages} ({@code ERR_PNPM_WORKSPACE_REMOTE_SIDE_EFFECTS_TRUST}), from 11.25.0; before, they are read as
     * they are.
     */
    boolean validatesTheSideEffectsCacheSettings() {
        return atLeast(11, 25, 0);
    }

    /**
     * {@code nodeDownloadMirrors} must be an object of strings where set ({@code ERR_PNPM_INVALID_SETTING}), from
     * 11.27.0; before, it is read as it is.
     */
    boolean validatesTheNodeDownloadMirrorsSetting() {
        return atLeast(11, 27, 0);
    }

    /**
     * A {@code pnpm_config_} variable of a URL that is none is ignored (pnpm/pnpm#16850), from 11.28.7; before, pnpm
     * fails with {@code Invalid URL}.
     */
    boolean ignoresAConfigVariableThatIsNoUrl() {
        return atLeast(11, 28, 7);
    }

    /**
     * A variable pnpm-workspace.yaml names that is not set fails as {@code ERR_PNPM_CONFIG_UNRESOLVED_ENV_VAR}
     * (pnpm/pnpm#10963), from 11.29.0; before, as an error without a code.
     */
    boolean namesAnUnresolvedVariableOfASetting() {
        return atLeast(11, 29, 0);
    }

    /**
     * pnpm-workspace.yaml's {@code otp} is left out before the environment is read into it (pnpm/pnpm#13626), from
     * 11.29.0; before, a variable it names must be set.
     */
    boolean ignoresAnOtpSetting() {
        return atLeast(11, 29, 0);
    }

    /**
     * An unscoped {@code tokenHelper} in an .npmrc is read and pinned to the registry like any other credential
     * (pnpm/pnpm#18319), from 11.29.0; before, it is ignored.
     */
    boolean readsAnUnscopedTokenHelper() {
        return atLeast(11, 29, 0);
    }

    /**
     * A {@code cafile}, or a registry's {@code cafile}, {@code certfile} or {@code keyfile}, of the project's .npmrc
     * takes nothing from the environment and is left out where it names a variable (pnpm/pnpm#18319), from 11.29.0.
     */
    boolean takesATlsFileKeyForACredential() {
        return atLeast(11, 29, 0);
    }

    /**
     * {@code strictSsl} must be a boolean, {@code localAddress} a string (pnpm/pnpm#18083) and {@code noProxy} a
     * boolean or a string (pnpm/pnpm#16535) where set, else {@code ERR_PNPM_INVALID_SETTING}, from 11.29.0; before,
     * they reach the fetcher as they are.
     */
    boolean validatesTheNetworkSettings() {
        return atLeast(11, 29, 0);
    }

    /**
     * {@code sideEffectsCache.exclude} is read, and must be an array of strings (pnpm/pnpm#18081), from 11.29.0.
     */
    boolean readsTheSideEffectsCacheExclude() {
        return atLeast(11, 29, 0);
    }

    /**
     * A {@code tasks} entry without a value fails as having none (pnpm/pnpm#16765), from 11.29.0; before, from
     * 11.25.0, as one that is no object.
     */
    boolean namesATaskWithoutAValue() {
        return atLeast(11, 29, 0);
    }

    /**
     * A blank {@code pnpm_config_} variable of a number is ignored (pnpm/pnpm#18245), from 11.29.0; before, it is 0.
     */
    boolean ignoresABlankNumericConfigVariable() {
        return atLeast(11, 29, 0);
    }

    /**
     * {@code minimumReleaseAge} is converted from a string and must be a finite, non-negative number
     * ({@code ERR_PNPM_INVALID_MINIMUM_RELEASE_AGE}, pnpm/pnpm#11232), from 11.29.0; before, it is computed with as it
     * is.
     */
    boolean validatesMinimumReleaseAge() {
        return atLeast(11, 29, 0);
    }

    /**
     * The lock's catalogs hold the entry a directory package's {@code catalog:} peer is taken from too, which no fast
     * update rewrites or drops ({@code directoryPeerCatalogs}, pnpm/pnpm#18324), from 11.29.0; before, the entries of
     * the projects' dependencies alone.
     */
    boolean recordsTheCatalogEntriesOfDirectoryPeers() {
        return atLeast(11, 29, 0);
    }

    /**
     * A directory package's {@code workspace:} or bare-path child is out of date where the lock links one the
     * settings inject, or the other way round ({@code usesInjectionSetting}, pnpm/pnpm#18119), from 11.29.0.
     */
    boolean checksWhetherALocalChildIsInjected() {
        return atLeast(11, 29, 0);
    }

    /**
     * A directory package's child of a plain or {@code npm:} range that the lock records as a directory is checked
     * against the workspace project there, which need have no package.json in its {@code publishConfig.directory}
     * ({@code linkedWorkspaceTargetSatisfies}, pnpm/pnpm#18203), from 11.29.0; before, it is always out of date.
     */
    boolean checksTheRangeOfALinkedWorkspaceChild() {
        return atLeast(11, 29, 0);
    }

    /**
     * A version no registry has that an override asks for fails naming the override
     * ({@code toOverrideNoMatchingVersionError}, pnpm/pnpm#13493), from 11.29.0; before, naming the dependency.
     */
    boolean namesTheOverrideOfAMissingVersion() {
        return atLeast(11, 29, 0);
    }

    /**
     * The projects graph follows the {@code overrides} ({@code createOverridesApplier}, pnpm/pnpm#14673), from 11.29.0;
     * before, the dependencies as the projects declare them.
     */
    boolean appliesTheOverridesToTheProjectsGraph() {
        return atLeast(11, 29, 0);
    }

    /**
     * {@code blockExoticSubdeps} is enforced on the lock an install reads, on the one it updates without resolving and
     * on the one it resolves (verifyLockfileExoticSubdeps, pnpm/pnpm#18271), from 11.29.0; before, only on a package
     * as it is resolved.
     */
    boolean blocksTheExoticSubdepsOfTheLock() {
        return atLeast(11, 29, 0);
    }

    /**
     * A package of a registry, a repository or a tarball URL may not depend on a place of the file system, nor have one
     * hoisted as its peer, unless the project's own configuration makes it
     * ({@code ERR_PNPM_LOCAL_SUBDEP_NOT_ALLOWED}, pnpm/pnpm#18272), from 11.29.0; before, it resolves.
     */
    boolean rejectsALocalDependencyOfANonLocalPackage() {
        return atLeast(11, 29, 0);
    }

    /**
     * The lock an install reads, the one it updates without resolving and, under {@code blockExoticSubdeps}, the one it
     * resolves are rejected where a package that is not local depends on a place of the file system the project's
     * configuration does not make it depend on ({@code ERR_PNPM_LOCAL_SUBDEP_NOT_ALLOWED}), and where a dependency path
     * and its resolution name different places ({@code ERR_PNPM_RESOLUTION_SHAPE_MISMATCH}), the former under
     * {@code trustLockfile} too (verifyLockfileLocalResolutions, pnpm/pnpm#18272), from 11.29.0; before, it is read as
     * it is.
     */
    boolean verifiesTheLocalResolutionsOfTheLock() {
        return atLeast(11, 29, 0);
    }

    /**
     * The names of the lock's packages are checked as its dependency aliases are, both under {@code trustLockfile} too
     * ({@code ERR_PNPM_INVALID_DEPENDENCY_NAME}, pnpm/pnpm#18256), from 11.29.0; before, only the aliases of a lock
     * that is verified ({@link #rejectsAnInvalidDependencyAliasInTheLock}).
     */
    boolean rejectsAnInvalidPackageNameInTheLock() {
        return atLeast(11, 29, 0);
    }

    /**
     * picomatch is patched to not repeat a wildcard in an extglob, {@code +(*)} (pnpm/pnpm#18195), from 11.29.0.
     */
    boolean patchesTheRepeatedWildcardsOfAnExtglob() {
        return atLeast(11, 29, 0);
    }

    /**
     * The version of a registry-qualified importer dependency is checked against a plain range
     * ({@code satisfiesPackageManifest}, pnpm/pnpm#17259), from 11.28.9; before, {@code prefix:version} is no version
     * and is not checked.
     */
    boolean checksTheRegistryQualifiedVersionOfAnImporter() {
        return atLeast(11, 28, 9);
    }

    /**
     * A locked entry keeps a failing optional dependency from being skipped only where it is from the registry the
     * specifier resolves against, a named-registry specifier's too ({@code wantedLockfileContainsSatisfyingEntry},
     * pnpm/pnpm#17365), from 11.28.9; before, any entry of the name and range does, and none does for a
     * named-registry specifier.
     */
    boolean keepsAFailingOptionalDependencyLockedFromItsRegistry() {
        return atLeast(11, 28, 9);
    }

    /**
     * A locked pin below a direct dependency's version in range moves up to the versions the importer's own direct
     * dependencies resolved to, else to a preferred version weighted at least as a direct dependency's and below a
     * locked one, never at the importer's depth; preferred weights add up (pnpm/pnpm#15382), from 11.28.0. Before,
     * only to a preferred version weighted exactly as a direct dependency's, which a version the lock holds never is,
     * and a preferred version keeps the first weight it is given.
     */
    boolean prefersTheImportersOwnDirectVersions() {
        return atLeast(11, 28, 0);
    }

    /**
     * Under autoInstallPeers, a dependency that is also an optional peer of its package is kept as a dependency
     * (pnpm/pnpm#15503), from 11.28.0; before, every dependency that is also a peer is left to the peer resolution.
     */
    boolean keepsADependencyThatIsAlsoAnOptionalPeer() {
        return atLeast(11, 28, 0);
    }

    /**
     * A package whose manifest pnpm does not have goes through the readPackage hooks without a version, a locked
     * {@code 0.0.0} not taken for one, and any manifest still without a version afterwards is {@code 0.0.0}
     * (pnpm/pnpm#15535), from 11.28.0; before, it is {@code 0.0.0} through the hooks, which a ranged selector matches.
     */
    boolean stampsAMissingVersionAfterTheHooks() {
        return atLeast(11, 28, 0);
    }

    /**
     * A linked dependency whose package.json has no version is {@code 0.0.0}, which a peer's range can admit, from
     * 11.28.0 (pnpm/pnpm#15472); before, it has no version, so it satisfies no peer.
     */
    boolean versionsALinkedDependencyAs000() {
        return atLeast(11, 28, 0);
    }

    // @pnpm/installing.package-requester src/packageRequester.ts

    /**
     * A path-shaped specifier opening with a scheme of two or more characters ({@code patch:}) whose directory is
     * missing fails with {@code ERR_PNPM_UNSUPPORTED_PROTOCOL} (local-resolver, pnpm/pnpm#16592), from 11.28.5;
     * before, it links the missing directory.
     */
    boolean rejectsAnUnsupportedProtocolOfAMissingDirectory() {
        return atLeast(11, 28, 5);
    }

    /**
     * A git-hosted tarball the install fetches for its manifest gives a resolution without an integrity the one it
     * was fetched with, under --lockfile-only too (a store that holds the tarball gives none), from 11.0.7
     * (gitHostedTarballFetcher, the change that marks git-hosted tarballs, {@link #marksGitHostedTarballs}); before,
     * it is written without one. pnpm 10 pins it from 10.33.4 (pnpm/pnpm#11491).
     */
    boolean pinsTheIntegrityOfAFetchedGitHostedTarball() {
        return !atLeast(11, 0, 0) ? atLeast(10, 33, 4) : atLeast(11, 0, 7);
    }

    /**
     * A resolution the resolver gives without an integrity, for a package it did not update, takes the locked one,
     * from 11.5.0 (pnpm/pnpm#12001); before, it has none.
     */
    boolean keepsALockedIntegrityTheResolverDoesNotGive() {
        return atLeast(11, 5, 0);
    }

    /**
     * A remote tarball whose resolution has no integrity is downloaded to fill it, under --lockfile-only too, from
     * 11.9.0 (the tarball fetcher's resolutionNeedsFetch); before, it is written without one.
     */
    boolean fetchesATarballToFillAMissingIntegrity() {
        return atLeast(11, 9, 0);
    }

    // @pnpm/installing.deps-resolver src/resolvePeers.ts

    /**
     * A cycle of peers one of the pending peers is in counts as cyclic, so that cached path promises do not wait on
     * each other, from 11.5.0 (pnpm/pnpm#11999); before, only a cycle the current package is in.
     */
    boolean cutsCyclesOfPendingPeers() {
        return atLeast(11, 5, 0);
    }

    /**
     * A parent package a node inherits is replaced by its own child's where it was resolved against another version
     * of a peer it shares with that child, from 11.5.1 (pnpm/pnpm#12079); before, only where the two do not match.
     */
    boolean replacesAnInheritedParentThatBreaksAPeerDiamond() {
        return atLeast(11, 5, 1);
    }

    /**
     * Variants of a package with as many dependencies are deduplicated in the order of their dep paths, from 11.5.3
     * (deduplicateDepPaths); before, in the order the variants were made.
     */
    boolean breaksPeerDedupeTiesByDepPath() {
        return atLeast(11, 5, 3);
    }

    /**
     * A peer provider a childless package keeps from the lock goes into a copy of its parents' scope, from 11.7.0;
     * before, into the scope it shares with its siblings, who take it as theirs.
     */
    boolean keepsALockedPeerInItsOwnScope() {
        return atLeast(11, 7, 0);
    }

    /**
     * A package reached again through a cycle, its children cut there, is neither pure nor cached for its later
     * occurrences, from 11.8.0 (pnpm/pnpm#5108); before, it is, and those occurrences lose their transitive peers.
     */
    boolean leavesACycleReentryUncached() {
        return atLeast(11, 8, 0);
    }

    /**
     * An npm-aliased child ({@code ts4: npm:typescript@4}) provides a peer of its real name to its siblings, from
     * 11.8.0 and before 9.1.1 (pnpm/pnpm#8060); between, only of its alias.
     */
    boolean providesPeersUnderAnAliasedChildsName() {
        return atLeast(11, 8, 0) || !atLeast(9, 1, 1);
    }

    /**
     * The peer providers autoInstallPeers attaches to a project for reuse (peers resolved inside a dependency's own
     * closure) are peer-resolved after the project's own direct dependencies, and only those that walk did not reach,
     * from 11.11.0 (pnpm/pnpm#4993); before, with them at once, so that a provider inside such a closure takes its
     * peers from the project.
     */
    boolean resolvesHoistedPeerProvidersAfterOwnDependencies() {
        return atLeast(11, 11, 0);
    }

    /**
     * A package's directory in the virtual store is safeJoinModulesDir's, which refuses a name
     * validate-npm-package-name rejects ({@code ERR_PNPM_INVALID_DEPENDENCY_NAME}, naming the directory's absolute
     * path), from 11.11.0; before, any name is joined as it is. pnpm 10 refuses it from 10.34.5 (pnpm/pnpm#12890),
     * with the validate-npm-package-name it bundles ({@link #validateNpmPackageName}).
     */
    boolean placesAPackageOnlyUnderAValidName() {
        return !atLeast(11, 0, 0) ? atLeast(10, 34, 5) : atLeast(11, 11, 0);
    }

    /**
     * An empty {@code bundledDependencies} or {@code bundleDependencies} array is left out of the package's snapshot,
     * from 11.19.0 (pnpm/pnpm#13148); before, written as {@code []}.
     */
    boolean omitsEmptyBundledDependencies() {
        return atLeast(11, 19, 0);
    }

    /**
     * A package whose resolution equals its locked one keeps the lock's {@code deprecated} where the metadata it is
     * rebuilt from has none (pnpm/pnpm#13878), from 11.22.0; before, it takes the metadata's.
     */
    boolean keepsTheRecordedDeprecationOfAnUnchangedResolution() {
        return atLeast(11, 22, 0);
    }

    /**
     * A git resolution's {@code integrity}, which nothing verifies, is left out of the lock (toLockfileResolution,
     * pnpm/pnpm#13748), from 11.22.0; before, written back.
     */
    boolean dropsTheIntegrityOfAGitResolution() {
        return atLeast(11, 22, 0);
    }

    /**
     * A {@code packageExtensions} that is no object of extensions, each of objects of strings and a
     * {@code peerDependenciesMeta} of objects with a boolean {@code optional}, is {@code ERR_PNPM_INVALID_SETTING} when
     * the config is read (pnpm/pnpm#13856), from 11.22.0; before, it is taken as it is.
     */
    boolean validatesThePackageExtensionsSetting() {
        return atLeast(11, 22, 0);
    }

    /**
     * A tarball URL whose scope slash is {@code %2f} is canonical, and left out of the lock, only on
     * registry.npmjs.org (tarball-url's isCanonicalRegistryTarballUrl, pnpm/pnpm#13541), from 11.23.0; before, on any
     * registry.
     */
    boolean keepsAnEncodedSlashOfAnotherRegistrysTarballUrl() {
        return atLeast(11, 23, 0);
    }

    /**
     * A packument's {@code time} that lacks a version it lists is dropped where the document is parsed
     * (dropIncompletePublishTimes, pnpm/pnpm#13750), from 11.23.0; before, the versions it lacks are immature.
     */
    boolean dropsAnIncompletePublishTimeMap() {
        return atLeast(11, 23, 0);
    }

    /**
     * {@code minimumReleaseAgeIgnoreMissingTime} skips the trust check of a packument without {@code time} too, and
     * the lock verification skips only a packument without {@code time}, failing a version a dated packument lacks
     * (pnpm/pnpm#14019), from 11.23.0; before, the trust check fails without it, and the verification skips any version
     * it cannot date.
     */
    boolean scopesTheMissingTimeToleranceToAnUndatedPackument() {
        return atLeast(11, 23, 0);
    }

    /**
     * An exotic subdependency of a workspace package is allowed under {@code blockExoticSubdeps} (pnpm/pnpm#13719),
     * from 11.23.0; before, refused as any other.
     */
    boolean allowsExoticDependenciesOfAWorkspacePackage() {
        return atLeast(11, 23, 0);
    }

    /**
     * A single string {@code minimumReleaseAgeExclude} or {@code trustPolicyExclude} is a one-entry list
     * (pnpm/pnpm#13737), from 11.23.0; before, its characters are the entries.
     */
    boolean readsASingleStringExcludeAsOneEntry() {
        return atLeast(11, 23, 0);
    }

    /**
     * A version-policy rule of the bare name matches every version even after rules of exact versions
     * (pnpm/pnpm#13738), from 11.23.0; before, those exact versions alone.
     */
    boolean matchesEveryVersionByABareRuleAfterExactOnes() {
        return atLeast(11, 23, 0);
    }

    /**
     * {@code pnpm_config_node_version} sets {@code nodeVersion} (pnpm/pnpm#13874), from 11.23.0; before, the
     * environment's {@code node-version} is not read.
     */
    boolean readsTheNodeVersionFromTheEnvironment() {
        return atLeast(11, 23, 0);
    }

    /**
     * {@code virtualStoreType} is read, an unknown value {@code ERR_PNPM_INVALID_SETTING} (pnpm/pnpm#13945), from
     * 11.23.0; before, the key is not read.
     */
    boolean readsTheVirtualStoreType() {
        return atLeast(11, 23, 0);
    }

    /**
     * The {@code tasks} setting is validated ({@code assertValidTasks}): each task an object of a positive integer
     * {@code concurrency} and a {@code dependsOn} of task names, an unknown field {@code ERR_PNPM_INVALID_SETTING},
     * from 11.25.0; before, it is not read.
     */
    boolean validatesTheTasksSetting() {
        return atLeast(11, 25, 0);
    }

    /**
     * A {@code tasks} entry's field the release does not read is left alone unless it differs from
     * {@code concurrency} or {@code dependsOn} only in case (pnpm/pnpm#15075), from 11.27.1; before, from 11.25.0,
     * any such field fails.
     */
    boolean toleratesATaskSettingItDoesNotRead() {
        return atLeast(11, 27, 1);
    }

    /**
     * An override selector, and each half of a {@code parent>child} one, is trimmed before it is parsed, and the lock's
     * {@code overrides} key is the trimmed one (pnpm/pnpm#15338), from 11.28.0; before, a name with surrounding
     * whitespace fails with ERR_PNPM_INVALID_SELECTOR and a range keeps it in the key.
     */
    boolean trimsAnOverrideSelector() {
        return atLeast(11, 28, 0);
    }

    /**
     * An override that removes a peer ({@code "-"}) also drops its {@code peerDependenciesMeta} entry
     * (pnpm/pnpm#15199), from 11.28.0; before, an optional peer declared only there stays one, which a sibling
     * project's dependency can then provide.
     */
    boolean dropsTheMetaOfAPeerAnOverrideRemoves() {
        return atLeast(11, 28, 0);
    }

    /**
     * On a full resolution, the target of an unscoped, unranged override the lock records but the settings no longer
     * have is resolved as if the lock held no version of it: neither its locked pins nor its locked versions as
     * preferred ones (pnpm/pnpm#15369), from 11.28.0; before, a locked version the range accepts stays.
     */
    boolean resolvesAgainTheTargetOfARemovedOverride() {
        return atLeast(11, 28, 0);
    }

    /**
     * Under {@code ignorePnpmfile}, the {@code pnpmfileChecksum} the lock records is not compared, so an otherwise
     * up-to-date lock is kept as it is, checksum and all, and only a resolution drops it (pnpm/pnpm#15603), from
     * 11.28.0; before, the checksum makes the lock outdated, and the full resolution drops it.
     */
    boolean keepsTheLockedPnpmfileChecksumUnderIgnorePnpmfile() {
        return atLeast(11, 28, 0);
    }

    /**
     * The lock's {@code untrackedPnpmfileReadPackageHook}, which records a global pnpmfile's readPackage hook, is read:
     * without such a hook, a lock that records the key is resolved again, never updated fast or kept as up to date,
     * and loses the key (pnpm/pnpm#15187), from 11.28.0; before, the key is one the release does not know, kept as it
     * is.
     */
    boolean tracksAnUntrackedPnpmfileReadPackageHook() {
        return atLeast(11, 28, 0);
    }

    /**
     * An override change composes with the other drift under an unchanged {@code catalog:} override, only catalog
     * drift going to the resolver (pnpm/pnpm#13979), from 11.23.0; before, any override or catalog drift under one
     * does.
     */
    boolean composesOverrideDriftUnderACatalogOverride() {
        return atLeast(11, 23, 0);
    }

    // @pnpm/installing.deps-resolver src/index.ts

    /**
     * Every project records its manifest's {@code dependenciesMeta}, one whose dependencies are all workspace links
     * too (updateLockfileImporters, pnpm/pnpm#16364), from 11.28.4; before, only a project with a dependency the
     * graph resolved.
     */
    boolean recordsTheDependenciesMetaOfEveryProject() {
        return atLeast(11, 28, 4);
    }

    /**
     * A project's direct dependency locked as {@code link:} keeps that reference where it now resolves to a
     * {@code file:} one and the install does not target it, from 11.19.0 (pnpm/pnpm#13112); before, it takes the
     * {@code file:} one.
     */
    boolean keepsTheLinkOfAnUntargetedWorkspaceDependency() {
        return atLeast(11, 19, 0);
    }

    /**
     * {@link #keepsTheLinkOfAnUntargetedWorkspaceDependency} only under {@code dedupeInjectedDeps}, from 11.22.0
     * (pnpm/pnpm#13755); before, whatever it is.
     */
    boolean keepsTheLinkOfAnUntargetedWorkspaceDependencyOnlyWhenDedupingInjectedDeps() {
        return atLeast(11, 22, 0);
    }

    /**
     * A project's direct dependency is recorded as it resolves, a {@code file:} injected copy even where the lock had
     * it as {@code link:} (pnpm/pnpm#17075), from 11.28.7; before,
     * {@link #keepsTheLinkOfAnUntargetedWorkspaceDependency}.
     */
    boolean recordsAWorkspaceDependencyAsItResolves() {
        return atLeast(11, 28, 7);
    }

    /**
     * In a workspace whose projects install into their own locks, a project's install leaves its unused patches to
     * one check over every project's lock once all of them installed ({@code verifyPatchesOfLockfiles},
     * pnpm/pnpm#17155), from 11.28.7; before, each project's install fails on the patches its own lock does not use.
     */
    boolean verifiesThePatchesOfUnsharedProjectsTogether() {
        return atLeast(11, 28, 7);
    }

    // @pnpm/installing.deps-resolver src/dedupeInjectedDeps.ts

    /**
     * An injected workspace project whose own project the install did not resolve is a link where its dep path has no
     * peers, children or not, from 11.8.0; before, where it has no children.
     */
    boolean dedupesAnUnresolvedInjectedTargetByItsPeers() {
        return atLeast(11, 8, 0);
    }

    /**
     * An injected workspace project is a link where each of its children is its own project's, or a node of the same
     * package that its own project's child of that alias is compatible with and has as many dependencies as (a peer
     * the injecting project does not give it), from 11.13.0 (getDedupeMap with depPathCompatibility.ts'
     * isCompatibleAndHasMoreDeps); before, only where each child is its own project's.
     */
    boolean dedupesAnInjectedChildTheTargetCovers() {
        return atLeast(11, 13, 0);
    }

    // @pnpm/installing.deps-installer src/install/index.ts (installSome's catalogMode)

    /**
     * A {@code runtime:} dependency is never saved to a catalog under catalogMode strict or prefer, from 11.5.2;
     * before, it is checked against the catalog as any other.
     */
    boolean keepsARuntimeDependencyOutOfTheCatalog() {
        return atLeast(11, 5, 2);
    }

    /**
     * catalogMode compares a wanted specifier with the catalog's as versions only, so a range is a mismatch, from
     * 11.5.2 (pnpm/pnpm#11570); before, a range passes to semver.eq, which throws {@code Invalid Version}.
     */
    boolean comparesCatalogSpecifiersAsVersionsOnly() {
        return atLeast(11, 5, 2);
    }

    /**
     * A missing peer's range, not only an exact version, takes the highest preferred version it satisfies, and where
     * none does, the range itself under autoInstallPeers or nothing, from 11.12.0 (hoistPeers); before, a range takes
     * the highest preferred version of any.
     */
    boolean hoistsAPeerInRange() {
        return atLeast(11, 12, 0);
    }

    /**
     * The workspace root's dependencies a missing peer may be hoisted as are a copy taken before any peer is hoisted,
     * each by the specifier it saves, else its wanted one, with those wanted but not resolved, from 11.12.0
     * (resolveDependencies.ts' getHoistableRootDeps); before, the root's own list as it grows, the peers hoisted into
     * it and the providers attached to it among them, a provider saving no specifier and standing before the root's
     * own dependency on its package where its alias sorts first.
     */
    boolean copiesTheRootDependenciesPeersAreHoistedAs() {
        return atLeast(11, 12, 0);
    }

    /**
     * Nodes whose peer paths wait on each other in a cycle are given their {@code name@version}, from 11.12.0
     * (breakDepPathAwaitCycles); before, pnpm waits for them forever.
     */
    boolean breaksPeerPathAwaitCycles() {
        return atLeast(11, 12, 0);
    }

    // @pnpm/deps.peer-range src/index.ts (ReadPackageHook), as validatePeerDependencies.ts, resolvePeers.ts and
    // hoistPeers.ts read it

    /**
     * A peer spec that is a dependency specifier ({@code npm:react@^18}, {@code <registry>:^1}, {@code file:} and
     * git ones) is no invalid project peer ({@code ERR_PNPM_INVALID_PEER_DEPENDENCY_SPECIFICATION}, whose hint names
     * them), and the range a peer is checked against, a locked one too, and a missing one hoisted by, is the one
     * getPeerVersionRange reads out of the spec, each {@code ||} part apart ({@code workspace:^1} gives {@code ^1},
     * {@code npm:x@^1} {@code ^1}, anything else any), from 11.14.0; before, the spec less a leading
     * {@code workspace:}, a hoisted peer's as it is.
     */
    boolean readsAPeerRangeOutOfItsSpecifier() {
        return atLeast(11, 14, 0);
    }

    // @pnpm/installing.deps-resolver src/hoistPeers.ts (ResolveDependencies.LOCKED_OPTIONAL_PEER_CANDIDATES)

    /**
     * A hoisted required peer takes a version only the lock holds only where no version this run resolved satisfies
     * its range (getLockfileOnlyVersions, pnpm/pnpm#16474), from 11.28.5; before, the highest preferred version.
     */
    boolean demotesALockfileOnlyPeerVersion() {
        return atLeast(11, 28, 5);
    }

    /**
     * An optional peer picked at the version a root {@code workspace:} dependency resolved to keeps that specifier,
     * so it links the workspace project (getOptionalPeerSpecifier, pnpm/pnpm#16707), from 11.28.6; before, the bare
     * version, which resolves from the registry.
     */
    boolean hoistsAnOptionalPeerAsTheRootsWorkspaceDependency() {
        return atLeast(11, 28, 6);
    }

    /**
     * A hoisted optional peer takes the highest version of the first tier that holds a candidate: the versions the
     * lock bound the importer's peers to that this run resolved too, then every version it resolved, then the locked
     * ones (getOptionalPeerTiers, getImporterLockedPeerVersions, pnpm/pnpm#17114, pnpm/pnpm#17124), from 11.28.7;
     * before, the highest of every version.
     */
    boolean picksAnOptionalPeerByLockfileTiers() {
        return atLeast(11, 28, 7);
    }

    /**
     * A version only the lock holds is a candidate for a missing optional peer, from 11.5.1 (pnpm/pnpm#12075). The
     * resolver asks it of the release or range the install runs as through
     * {@link ResolveDependencies#LOCKED_OPTIONAL_PEER_CANDIDATES}, computing both sides of a range that straddles it.
     */
    boolean countsLockedVersionsAsOptionalPeerCandidates() {
        return atLeast(11, 5, 1);
    }

    // the lockfile v6 of pnpm 8 (@pnpm/lockfile-file, LockfileReader, LockfileWriter, LockfileFormatConverters)

    /**
     * pnpm 8 reads and writes the lockfile v6 (lockfileVersion {@code '6.0'}, one packages map keyed
     * {@code /name@version(peers)}, alias refs {@code /name@version}), until 9.0.0, which writes the lockfile v9
     * (pnpm/pnpm#7470, #7700, #7752, #7861).
     */
    boolean writesALockfileV6() {
        return !atLeast(9, 0, 0);
    }

    /**
     * LOCKFILE_VERSION_V6 of @pnpm/constants is {@code '6.1'} from 8.6.0 (pnpm/pnpm#6557) and {@code '6.0'} again from
     * 8.6.2 (pnpm/pnpm#6664), so the releases between write lockfileVersion {@code '6.1'}.
     */
    boolean writesLockfileVersion61() {
        return atLeast(8, 6, 0) && !atLeast(8, 6, 2);
    }

    /**
     * The up-to-date check of @pnpm/core takes a {@code '6.1'} lock as up to date beside LOCKFILE_VERSION_V6 from
     * 8.6.2 (pnpm/pnpm#6664); before, only LOCKFILE_VERSION_V6 (and 5.4) is, {@code '6.1'} from 8.6.0 and
     * {@code '6.0'} before.
     */
    boolean takesALockfileV61AsUpToDate() {
        return atLeast(8, 6, 2);
    }

    /**
     * revertFromInlineSpecifiersFormat turns the dep paths of any {@code 6.x} lock to pnpm 8's own from 8.6.0
     * (pnpm/pnpm#6557); before, only those of a lock whose version is the number 6, so a {@code '6.1'} lock keeps
     * its lockfile v6 keys and refs and matches nothing of the resolution.
     */
    boolean revertsTheDepPathsOfALockfileV61() {
        return atLeast(8, 6, 0);
    }

    /**
     * normalizeLockfile of @pnpm/lockfile-file writes the lock of a project outside a workspace with its importer's
     * fields at the root and no importers, unless forceSharedFormat, until 9.0.0, which always writes importers
     * (pnpm/pnpm#7696).
     */
    boolean writesASingleProjectLockWithoutImporters() {
        return !atLeast(9, 0, 0);
    }

    /**
     * pnpm writes the lock's settings (autoInstallPeers, excludeLinksFromLockfile) from 8.6.0, whose sortLockfileKeys
     * sorts them second (pnpm/pnpm#6557); before, the lock has none, and sortLockfileKeys has no priority for them.
     */
    boolean writesTheLockfileSettings() {
        return atLeast(8, 6, 0);
    }

    /**
     * writeWantedLockfile dumps the lock with js-yaml's {@code lineWidth: -1}, never folding a line, from 8.15.2
     * (pnpm/pnpm 738d443d2, as 9.0.0); before, with {@code lineWidth: 1000}, so a block scalar wider than that less
     * its indent is written folded ({@code >-}).
     */
    boolean neverWrapsLockfileLines() {
        return atLeast(8, 15, 2);
    }

    /**
     * updateLockfile and prune-lockfile write a package's {@code dev} ({@code true} for a package only dev
     * dependencies reach, {@code false} for one only prod ones do) until 9.0.0 (pnpm/pnpm#7808).
     */
    boolean writesTheDevField() {
        return !atLeast(9, 0, 0);
    }

    /**
     * The lock records a package's {@code requiresBuild} (and a git-hosted package's {@code prepare}) until 9.0.0
     * (pnpm/pnpm#7710).
     */
    boolean writesRequiresBuild() {
        return !atLeast(9, 0, 0);
    }

    /**
     * The lock records the neverBuiltDependencies and onlyBuiltDependencies settings at its root, sorted, and
     * resolves in full when they change, until 9.0.0 (pnpm/pnpm#7710).
     */
    boolean writesBuiltDependencyListsToTheLock() {
        return !atLeast(9, 0, 0);
    }

    /**
     * pnpm reads a lockfile v9 from 9.0.0; before, its major is no wanted version ({@code 5.4} and
     * LOCKFILE_VERSION_V6), so readWantedLockfile throws LockfileBreakingChangeError, which readLockfiles warns about
     * as a broken lock and resolves without it.
     */
    boolean readsALockfileV9() {
        return atLeast(9, 0, 0);
    }

    /**
     * @zkochan/js-yaml writes a blank line between the pairs of a mapping keyed {@code snapshots} from 0.0.7, which
     * pnpm bundles from 9.0.0; 0.0.6 writes one only under {@code packages}, {@code importers} and the top level.
     */
    boolean dumpsBlankLinesUnderASnapshotsKey() {
        return atLeast(9, 0, 0);
    }

    // pnpm 8's lock-level settings and package fields (@pnpm/core src/install/index.ts, @pnpm/resolve-dependencies
    // src/updateLockfile.ts, @pnpm/prune-lockfile)

    /**
     * getOutdatedLockfileSetting compares the lock's settings.autoInstallPeers and settings.excludeLinksFromLockfile
     * with the config from 8.6.0 (pnpm/pnpm#6557); before, only overrides, the built-dependency lists,
     * packageExtensionsChecksum and patchedDependencies, so a changed setting resolves nothing anew.
     */
    boolean comparesTheLockfileSettings() {
        return atLeast(8, 6, 0);
    }

    /**
     * createObjectChecksum hashes the JSON of packageExtensions with its keys sorted deeply from 8.6.10
     * (pnpm/pnpm#6839); before, the JSON as the manifest orders it.
     */
    boolean sortsPackageExtensionsBeforeHashing() {
        return atLeast(8, 6, 10);
    }

    /**
     * cli-utils' packageIsInstallable checks the root's packageManager against the running pnpm from 9.0.0
     * (pnpm/pnpm#7635, #7734, #7853); pnpm 8 never reads the field, so the release that runs installs whatever it
     * names, with no ERR_PNPM_BAD_PM_VERSION or ERR_PNPM_OTHER_PM_EXPECTED.
     */
    boolean checksThePackageManagerField() {
        return atLeast(9, 0, 0);
    }

    /**
     * pnpm reads pnpm.ignoredOptionalDependencies, leaving those optional dependencies out of every manifest and
     * recording the list in the lock, from 9.0.0 (pnpm/pnpm#7714); pnpm 8 ignores the setting.
     */
    boolean readsIgnoredOptionalDependencies() {
        return atLeast(9, 0, 0);
    }

    /**
     * A locked package the install does not update is resolved from the registry at its locked version, under
     * --lockfile-only fetching no tarball, from 9.0.0 (pnpm/pnpm#7715); before, package-requester skips the resolution
     * of such a package unless it is optional, keeping its locked id and resolution, and reads its manifest from the
     * tarball it fetches: no deprecated, cpu or libc, and no installability check.
     */
    boolean resolvesALockedPackageFromTheRegistry() {
        return atLeast(9, 0, 0);
    }

    /**
     * updateLockfile keeps the dependencies and optionalDependencies a package's previous snapshot records under its
     * new ones (ramda's mergeRight) until 9.0.0 (pnpm/pnpm#7662), so an alias the package no longer resolves stays,
     * with the package it names.
     */
    boolean keepsAPackagesPreviousDependencies() {
        return !atLeast(9, 0, 0);
    }

    /**
     * updateLockfile lists a package's resolved optional peer under its snapshot's optionalDependencies from 9.0.0
     * (pnpm/pnpm#7918); before, only the children its manifest names as optionalDependencies go there, an optional
     * peer under dependencies.
     */
    boolean listsAResolvedOptionalPeerUnderOptionalDependencies() {
        return atLeast(9, 0, 0);
    }

    // pnpm 8's peers (@pnpm/resolve-dependencies src/resolvePeers.ts, src/resolveDependencies.ts)

    /**
     * resolvePeersOfNode suffixes a package's path with each peer's dependency path, the peers of a peer nested in it,
     * from 9.0.0 (pnpm/pnpm#7606, #7648); before, createPeersFolderSuffix takes each peer's name and version, so a
     * suffix is flat and no path waits on another's.
     */
    boolean nestsThePeersOfAPeerInTheSuffix() {
        return atLeast(9, 0, 0);
    }

    /**
     * resolveDependencies tracks and hoists missing peers under dedupe-peer-dependents too (hoistPeers) from 9.0.0
     * (pnpm/pnpm#7841); before, only under auto-install-peers.
     */
    boolean hoistsPeersUnderDedupePeerDependents() {
        return atLeast(9, 0, 0);
    }

    /**
     * resolveRootDependencies hoists a missing required peer at the highest version the lock and the resolved manifests
     * prefer (allPreferredVersions) from 9.0.0 (pnpm/pnpm#7812, #7841); before, at the peers' merged range.
     */
    boolean hoistsAMissingPeerAtAPreferredVersion() {
        return atLeast(9, 0, 0);
    }

    /**
     * getMissingPeers returns a package's optional peers too, which resolveRootDependencies hoists as optional
     * dependencies, from 9.0.0 (pnpm/pnpm#7830, #7837); before, it leaves out every peer peerDependenciesMeta marks
     * optional, so none is hoisted.
     */
    boolean tracksMissingOptionalPeers() {
        return atLeast(9, 0, 0);
    }

    // pnpm 8's config (@pnpm/config src/index.ts) and readPackage hook (@pnpm/hooks.read-package-hook)

    /**
     * link-workspace-packages defaults to true until 9.0.0, whose default is false (pnpm/pnpm#7485), so pnpm 8 links
     * a workspace project an importer's range takes in place of resolving it from the registry.
     */
    boolean linksWorkspacePackagesByDefault() {
        return !atLeast(9, 0, 0);
    }

    /**
     * createReadPackageHook adds createPeerDependencyPatcher, which rewrites every manifest's peers by
     * peerDependencyRules (ignoreMissing makes a peer optional, allowAny and allowedVersions widen its range), until
     * 9.0.0 (pnpm/pnpm#7758), whose rules only filter the peer issues.
     */
    boolean patchesPeerDependenciesByTheRules() {
        return !atLeast(9, 0, 0);
    }

    /**
     * pkgs-graph's createNode takes a project's peerDependencies into its edges from 8.15.6 (pnpm/pnpm#7821, the
     * backport of 9.0.0's), so a workspace project only named as a peer closes a cycle disallow-workspace-cycles
     * fails on; before, its edges are the dev, optional and prod dependencies.
     */
    boolean takesPeerDependenciesIntoTheProjectsGraph() {
        return atLeast(8, 15, 6);
    }

    /**
     * getNonDevWantedDependencies leaves out the dependencies {@code bundledDependencies} or
     * {@code bundleDependencies} names, all of them for {@code true}, and updateLockfile writes a boolean one, from
     * 8.13.1 (pnpm/pnpm#7412); before, only a {@code bundleDependencies} array is left out, and only an array written.
     */
    boolean readsBothBundledDependenciesSpellings() {
        return atLeast(8, 13, 1);
    }

    /**
     * updateLockfile writes {@code bundledDependencies} for an array or {@code true}, {@code bundledDependencies}
     * before {@code bundleDependencies}, from 8.15.1 (pnpm/pnpm#7580, the backport of 9.0.0's); before,
     * {@code bundledDependencies ?? bundleDependencies}, {@code false} too
     * ({@link #readsBothBundledDependenciesSpellings}).
     */
    boolean leavesOutAFalseBundledDependencies() {
        return atLeast(8, 15, 1);
    }

    /**
     * updateLockfile writes a package's {@code peerDependenciesMeta} from its peers, own dependencies left out, from
     * 8.15.2 (pnpm/pnpm#7583, the backport of 9.0.0's); before, from the manifest's {@code peerDependenciesMeta}, each
     * entry whose optional is truthy.
     */
    boolean derivesPeerDependenciesMetaFromThePeers() {
        return atLeast(8, 15, 2);
    }

    /**
     * readWorkspaceManifest validates pnpm-workspace.yaml ({@code ERR_PNPM_INVALID_WORKSPACE_CONFIGURATION}): an object
     * whose packages, if it has other keys, is an array of patterns, from 8.10.3 (pnpm/pnpm#7278); before,
     * find-packages takes its packages as they are, findPackages' own patterns for none.
     */
    boolean validatesTheWorkspaceManifest() {
        return atLeast(8, 10, 3);
    }

    /**
     * A pnpm-workspace.yaml that loads as null ({@code ---}) passes readWorkspaceManifest from 8.10.5 (pnpm/pnpm#7310);
     * in 8.10.3 and 8.10.4 it is no object ({@link #validatesTheWorkspaceManifest}).
     */
    boolean acceptsANullWorkspaceManifest() {
        return atLeast(8, 10, 5);
    }

    /**
     * referenceSatisfiesWantedSpec takes a locked reference for a specifier that is no range (a dist-tag, an npm:
     * alias) where an importer records that specifier, from 8.8.0 (pnpm/pnpm#7054); before, such a dependency is
     * resolved again.
     */
    boolean keepsALockedReferenceOfANonRangeSpecifier() {
        return atLeast(8, 8, 0);
    }

    /**
     * The overrides are the root manifest's {@code resolutions} with {@code pnpm.overrides} over them, from 8.9.0
     * (pnpm/pnpm#7174); before, {@code pnpm.overrides ?? resolutions}.
     */
    boolean mergesResolutionsWithOverrides() {
        return atLeast(8, 9, 0);
    }

    /**
     * disallow-workspace-cycles fails an install of cyclic workspace projects, from 8.9.0 (pnpm/pnpm#7144); before,
     * the setting is unknown and a cycle only warns.
     */
    boolean readsDisallowWorkspaceCycles() {
        return atLeast(8, 9, 0);
    }

    /**
     * The root manifest's {@code pnpm.supportedArchitectures} decides installability, from 8.10.0 (pnpm/pnpm#7214);
     * before, the host's platform alone.
     */
    boolean readsSupportedArchitectures() {
        return atLeast(8, 10, 0);
    }

    /**
     * npm-resolver's resolution and a locked one carry no {@code registry}, from 8.10.1 (pnpm/pnpm#7262); before, a
     * resolution without integrity, which the lock records as it is, keeps the package's registry.
     */
    boolean dropsTheRegistryFromResolutions() {
        return atLeast(8, 10, 1);
    }

    /**
     * resolution-mode defaults to {@code highest} from 8.7.0 (pnpm/pnpm#6987); before, to {@code lowest-direct}.
     */
    boolean resolvesHighestByDefault() {
        return atLeast(8, 7, 0);
    }

    /**
     * A version override matches a dependency whose range intersects its own, and the most specific is picked by
     * intersection, from 8.6.12 (pnpm/pnpm#6904); before, isSubRange: the dependency's range must be a subset of the
     * override's.
     */
    boolean matchesAnOverrideByIntersectingRanges() {
        return atLeast(8, 6, 12);
    }

    /**
     * resolveDependencies gives each subtree its own copy of the preferred versions it inherits, from 8.6.6
     * (pnpm/pnpm#6742); before, a shallow copy whose inner maps it shares, so a version one subtree picks is preferred
     * in every other.
     */
    boolean keepsTheVersionsOfASubtreeToItself() {
        return atLeast(8, 6, 6);
    }

    /**
     * resolvePeers' updateParentRefs never replaces a provider not under an alias, and lets one replace an aliased
     * provider, from 8.6.4 (pnpm/pnpm#6709); before, the provider of the higher version wins.
     */
    boolean prefersTheNonAliasedPeerProvider() {
        return atLeast(8, 6, 4);
    }

    /**
     * The auth header lookup tries a URL with a port again without it, from 8.6.4 (pnpm/pnpm#6708); before, a token
     * keyed by the host alone is not sent to it.
     */
    boolean looksUpAuthWithoutThePort() {
        return atLeast(8, 6, 4);
    }

    /**
     * The auth header lookup takes a URL's host without the default port it spells out ({@code :80}, {@code :443}),
     * from 8.6.11 (pnpm/pnpm#6864); before, url.parse keeps it, and the retry without the port is never made.
     */
    boolean looksUpAuthWithoutADefaultPort() {
        return atLeast(8, 6, 11);
    }

    /**
     * npm-resolver's package id is the package's registry host, so the lock keys a registry package relative to its
     * registry, from 8.11.0 (pnpm/pnpm#7318); before, the host of its tarball URL, which keys a package whose tarball
     * is on another host by that host.
     */
    boolean keysAPackageByItsRegistry() {
        return atLeast(8, 11, 0);
    }

    /**
     * The Basic credentials of a registry URL's userinfo win over the {@code .npmrc} token for that registry, from
     * 8.12.0 (pnpm/pnpm#7376); before, node-fetch hands the URL's auth to http.request, which sends it only without
     * an Authorization header.
     */
    boolean prefersTheRegistryUrlsCredentials() {
        return atLeast(8, 12, 0);
    }

    /**
     * The config reads exclude-links-from-lockfile from 8.6.0 (pnpm/pnpm#6570); before, the setting is no type of
     * getConfig's, so it is dropped and a {@code link:} dependency stays in the lock.
     */
    boolean readsExcludeLinksFromLockfile() {
        return atLeast(8, 6, 0);
    }

    /**
     * npm-resolver tells a workspace dependency on a name no workspace package has with WORKSPACE_PKG_NOT_FOUND from
     * 8.6.0 (pnpm/pnpm#6598); before, with NO_MATCHING_VERSION_INSIDE_WORKSPACE and the converted pref.
     */
    boolean reportsAWorkspacePackageNotFound() {
        return atLeast(8, 6, 0);
    }

    /**
     * resolvePeers misses the peers cache where a peer's provider is a {@code link:} node the dependencies tree does
     * not hold, from 8.6.0 (pnpm/pnpm#6561); before, it reads that node's resolvedPackage and crashes with a
     * TypeError.
     */
    boolean missesThePeersCacheForALinkedPeerProvider() {
        return atLeast(8, 6, 0);
    }

    /**
     * revertFromInlineSpecifiersFormat finds the peer suffix of a lockfile v6 key after its version from 8.1.1
     * (pnpm/pnpm#6349); before, at its first parenthesis, so a key whose scope has one keeps its v6 form, which
     * dependency-path rejects as an invalid relative dependency path.
     */
    boolean readsAParenthesisInALockedPackageName() {
        return atLeast(8, 1, 1);
    }

    /**
     * dedupe-peer-dependents compares the dep paths of two variants' children, re-sorts what is left and runs again
     * until nothing changes, from 8.6.1 (pnpm/pnpm#6606); before, it compares their children's aliases in one pass,
     * so a variant whose aliases another's include is merged into it even where their children differ.
     */
    boolean dedupesPeerDependentsByChildDepPaths() {
        return atLeast(8, 6, 1);
    }

    /**
     * semver-range-intersect, which merges the ranges of a missing peer, runs on node-semver 7 from 8.6.4 (pnpm/pnpm
     * 3c2c426d13, the root override {@code "semver@<7.5.2": ">=7.5.2"}); before, on 6.3.0, whose ranges take a
     * prerelease at their bounds otherwise, so the peer may be installed at another version or not at all.
     */
    boolean intersectsPeerRangesUnderSemver7() {
        return atLeast(8, 6, 4);
    }

    // yaml, whose document @pnpm/workspace.workspace-manifest-writer writes pnpm-workspace.yaml as
    // (WorkspaceManifestWriter, internal.lock.YamlDocument)

    /**
     * updateWorkspaceManifest writes a negative number with the fraction digits it was read with ({@code -1.50}), and
     * one whose form has an exponent as that form ({@code 0.00000010} as {@code 1e-7}), from 11.0.7 (yaml 2.8.4's
     * stringifyNumber, 2.9.0's from 11.2.0); before, yaml 2.8.3 pads only a number that starts with a digit, after an
     * exponent too ({@code -1.5}, {@code 1e-7.00000000}).
     */
    boolean padsTheFractionDigitsOfANegativeNumber() {
        return atLeast(11, 0, 7);
    }

    /**
     * updateWorkspaceManifest's yaml writes {@code -0} as it is, and no blank line after the key of an empty value
     * that has no comment after it, from 10.32.1 (yaml 2.8.2); 10.31.0 and 10.32.0 bundle yaml 2.8.1, which writes
     * {@code 0} and that blank line.
     */
    boolean writesNegativeZero() {
        return atLeast(10, 32, 1);
    }

    // semver

    /**
     * The node-semver pnpm 11 bundles: 7.8.5 from 11.9.0, whose {@code ~1.2} reaches down to {@code 1.2.0-0} under
     * {@code includePrerelease}; 7.8.4 from 11.7.0, which takes an x-range with a number after a wildcard
     * ({@code 1.x.3}) for no range and leaves a caret range below 1.0.0 without the {@code -0} includePrerelease adds;
     * 7.8.1 from 11.3.0, which strips build metadata from a whole range; 7.8.0 from 11.2.0, and before, 7.7.4, which
     * answers as 7.8.0 does (7.8.0 adds only {@code truncate}). pnpm 10 bundles 7.7.3 from 10.29.0 and 7.7.4 from
     * 10.31.0, which answer as 7.8.0 does; before, 7.6.2, 7.7.0, 7.7.1 or 7.7.2, which answer as 7.7.2 does and keep
     * a comparator's build metadata, so that {@code ^1+build} is no range. pnpm 8.15.2 to 8.15.5 bundle 7.5.4 and
     * 8.15.6 to 8.15.9 7.6.0, which answer as 7.7.2 does: 7.6.0 changes only coerce under includePrerelease, which
     * pnpm never calls, and 7.7.2 only how a range is formatted and cached, inc, and the order of alternatives inside
     * anchored patterns.
     */
    NodeSemver.Release semver() {
        return atLeast(11, 9, 0) ? NodeSemver.Release.V7_8_5 :
                atLeast(11, 7, 0) ? NodeSemver.Release.V7_8_4 :
                        atLeast(11, 3, 0) ? NodeSemver.Release.V7_8_1 :
                                atLeast(10, 29, 0) ? NodeSemver.Release.V7_8_0 : NodeSemver.Release.V7_7_2;
    }

    /**
     * What {@code answer} gives under the node-semver this release bundles ({@link #semver()}): where this is one of
     * several releases, their node-semvers' answers where they agree, the question where they do not.
     */
    <T> T underSemver(Function<NodeSemver.Release, T> answer) {
        if (releases.size() == 1) {
            return answer.apply(semver());
        }
        Set<NodeSemver.Release> asked = EnumSet.noneOf(NodeSemver.Release.class);
        Answer<T> first = null;
        for (int[] release : releases) {
            NodeSemver.Release semver = new PnpmRelease(name, Collections.singletonList(release)).semver();
            if (!asked.add(semver)) {
                continue;
            }
            Answer<T> next = Answer.of(() -> answer.apply(semver));
            if (first == null) {
                first = next;
            } else if (!first.same(next)) {
                return answer.apply(semver());
            }
        }
        return Objects.requireNonNull(first).get();
    }

    // a value or the error that came instead
    private static final class Answer<T> {
        private final @Nullable T value;
        private final @Nullable RuntimeException error;

        private Answer(@Nullable T value, @Nullable RuntimeException error) {
            this.value = value;
            this.error = error;
        }

        static <T> Answer<T> of(Supplier<T> compute) {
            try {
                return new Answer<>(compute.get(), null);
            } catch (RuntimeException e) {
                return new Answer<>(null, e);
            }
        }

        boolean same(Answer<T> other) {
            if (error != null || other.error != null) {
                return error != null && other.error != null && error.getClass() == other.error.getClass() &&
                       Objects.equals(error.getMessage(), other.error.getMessage());
            }
            return Objects.equals(value, other.value);
        }

        T get() {
            if (error != null) {
                throw error;
            }
            //noinspection DataFlowIssue
            return value;
        }
    }

    /**
     * The release's version, where pnpm names its own (its {@code packageManager.version}).
     *
     * @throws CannotKnow where this is one of several releases
     */
    public String version() {
        if (releases.size() > 1) {
            throw new CannotKnow("the pnpm release that installs the project, one of " + name + ", which pnpm names " +
                                 "here");
        }
        int[] release = releases.get(0);
        return release[0] + "." + release[1] + "." + release[2];
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof PnpmRelease && name.equals(((PnpmRelease) o).name);
    }

    @Override
    public int hashCode() {
        return name.hashCode();
    }

    /**
     * The version, or the range of releases it may be.
     */
    @Override
    public String toString() {
        return name;
    }
}
