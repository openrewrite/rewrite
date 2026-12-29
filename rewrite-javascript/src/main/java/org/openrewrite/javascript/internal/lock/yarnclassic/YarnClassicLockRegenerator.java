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
package org.openrewrite.javascript.internal.lock.yarnclassic;

import lombok.Builder;
import lombok.Singular;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.LockFileRegeneration.Failure;
import org.openrewrite.javascript.internal.LockFileRegeneration.InstallRoot;
import org.openrewrite.javascript.internal.LockFileRegeneration.Reason;
import org.openrewrite.javascript.internal.LockFileRegeneration.Result;
import org.openrewrite.javascript.internal.lock.CannotKnow;
import org.openrewrite.javascript.internal.lock.Host;
import org.openrewrite.javascript.internal.lock.JsError;
import org.openrewrite.javascript.internal.lock.LocaleCompare;
import org.openrewrite.javascript.internal.lock.LockOnlyInstall;
import org.openrewrite.javascript.internal.lock.RegistrySource;
import org.openrewrite.javascript.internal.lock.Rejected;
import org.openrewrite.javascript.internal.lock.SharedError;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A lock-only {@code yarn install} (yarn 1.22.22, and each release of {@link YarnClassicReleases#PROVEN} beside it),
 * run as cli/index.js runs it: {@link Cli}, {@link Config}, {@link Install}.
 */
public final class YarnClassicLockRegenerator {

    private static final LockOnlyInstall INSTALL = LockOnlyInstall.YARN;
    private static final Pattern CONFIG_FILE = Pattern.compile("(\\.\\./)*\\.(yarnrc|yarnrc\\.yml|npmrc)");

    /**
     * What the engine is given for a Yarn classic project.
     */
    @Value
    @Builder(toBuilder = true)
    public static class Inputs {
        /**
         * The yarn.lock as the project holds it; null when the project has none.
         */
        @Nullable
        String lock;

        /**
         * The project's manifests by location: {@code ""} the root, {@code packages/a} a workspace member.
         */
        @Singular
        Map<String, String> manifests;

        /**
         * The .yarnrc, .yarnrc.yml and .npmrc files of the project's directory, the directories above it and those from
         * {@link #cwd} up, and the package.json of the directories above, by path from the root.
         */
        @Singular
        Map<String, String> configFiles;

        /**
         * The files of the user's home directory yarn reads, by name ({@code .npmrc}, {@code .yarnrc}): the host's
         * registry configuration is its .npmrc.
         */
        @Singular
        Map<String, String> homeFiles;

        /**
         * The paths the project holds relative to its root, and the files of the directories above it
         * ({@code ../.npmrc}), when the host says; a config file among them the host did not read is unknown.
         */
        @Nullable
        Set<String> paths;

        /**
         * The project's directory from the repository's root ({@code mid/app}, {@code ""} at the root), when the
         * host says; yarn looks above it for a workspace root that lists the project.
         */
        @Nullable
        String directory;

        /**
         * The directory yarn runs in relative to the root ({@code packages/a}), {@code ""} the root's: a workspace
         * member whose own lock yarn passes over for the root's.
         */
        @Builder.Default
        String cwd = "";

        /**
         * The environment yarn runs in; null when the host does not know it.
         */
        @Nullable
        Map<String, String> env;

        /** Host request settings only, which yarn's mergeEnv reads where the environment is unknown. */
        @Builder.Default
        Map<String, String> networkEnvironment = java.util.Collections.emptyMap();

        @Builder.Default
        Host host = Host.UNKNOWN;

        /**
         * The release that built the LST, as its {@code NodeRuntime} marker records it
         * ({@link YarnClassicReleases#installedAs}); null where the host recorded none.
         */
        @Nullable
        YarnClassicRelease release;

        /**
         * The release that installs: the one that built the LST, 1.22.22 where the host recorded none.
         */
        YarnClassicRelease installsAs() {
            return release == null ? YarnClassicRelease.PORTED : release;
        }

        /**
         * The config files by their path from the directory yarn runs in.
         */
        Map<String, String> configFilesFromCwd() {
            if (cwd.isEmpty()) {
                return configFiles;
            }
            Map<String, String> files = new LinkedHashMap<>();
            for (Map.Entry<String, String> file : configFiles.entrySet()) {
                String path = fromCwd(file.getKey());
                if (path != null) {
                    files.put(path, file.getValue());
                }
            }
            return files;
        }

        /**
         * A path from the root as a path from {@link #cwd}, when it sits in cwd or a directory above it.
         */
        @Nullable
        String fromCwd(String path) {
            int slash = path.lastIndexOf('/');
            String dir = slash < 0 || path.startsWith("../") ? "" : path.substring(0, slash);
            if (!dir.isEmpty() && !cwd.equals(dir) && !cwd.startsWith(dir + "/")) {
                return null;
            }
            return Config.up(segments(cwd) - segments(dir)) + (dir.isEmpty() ? path :
                    path.substring(slash + 1));
        }

        private static int segments(String location) {
            return location.isEmpty() ? 0 : location.split("/").length;
        }

        /**
         * How many directories above the project's the inputs reach: the repository's root when the host says
         * where the project sits in it, else the deepest file given.
         */
        int reach() {
            if (directory != null) {
                return directory.isEmpty() ? 0 : directory.split("/").length;
            }
            Set<String> files = new LinkedHashSet<>(configFiles.keySet());
            if (paths != null) {
                files.addAll(paths);
            }
            return Config.depth(files);
        }

        /**
         * path.relative from the directory {@code depth} levels above the project's to the project's.
         */
        String relativePath(int depth) {
            if (directory == null) {
                throw new CannotKnow("whether the workspaces of " + Config.up(depth) + "package.json " +
                                     "list this project, whose directory in the repository the host did not give");
            }
            String[] segments = directory.split("/");
            return String.join("/", Arrays.asList(segments).subList(segments.length - depth, segments.length));
        }

        /**
         * The inputs of the directory {@code depth} levels above the project's, where yarn runs, without the
         * project's lock.
         */
        Inputs rootedAt(int depth) {
            String below = relativePath(depth);
            String[] segments = Objects.requireNonNull(directory).split("/");
            InputsBuilder rooted = toBuilder().lock(null).cwd("").clearManifests().clearConfigFiles()
                    .directory(String.join("/", Arrays.asList(segments).subList(0, segments.length - depth)));
            for (Map.Entry<String, String> manifest : manifests.entrySet()) {
                String location = ProjectFiles.location(below, manifest.getKey());
                if (location != null) {
                    rooted.manifest(location, manifest.getValue());
                }
            }
            for (Map.Entry<String, String> file : configFiles.entrySet()) {
                String path = ProjectFiles.location(below, file.getKey());
                if (path != null) {
                    rooted.configFile(path, file.getValue());
                }
            }
            if (paths != null) {
                Set<String> rootedPaths = new LinkedHashSet<>();
                for (String path : paths) {
                    String location = ProjectFiles.location(below, path);
                    if (location != null) {
                        rootedPaths.add(location);
                    }
                }
                rooted.paths(rootedPaths);
            }
            return rooted.build();
        }

        // declared so that javadoc, which reads the source before Lombok, finds it
        public static class InputsBuilder {
        }
    }

    private final Inputs inputs;
    private final RegistrySource registry;

    public YarnClassicLockRegenerator(Inputs inputs, RegistrySource registry) {
        this.inputs = inputs;
        this.registry = registry;
    }

    /**
     * The lock yarn writes for the edited manifests over the project's lock, or the failure, after a second install
     * over the written lock changed nothing.
     */
    public Result regenerate() {
        String lock = inputs.getLock();
        if (lock == null) {
            return Result.failure(INSTALL.failure(Rejected.discardsLock("the project has no yarn.lock")));
        }
        String written;
        try {
            written = install(lock);
        } catch (RuntimeException e) {
            return Result.failure(failure(e));
        }
        return INSTALL.verify(written, this::install, this::failure);
    }

    /**
     * One install over a lock: the lock the project holds afterwards.
     */
    String install(String lock) {
        Inputs these = lock.equals(inputs.getLock()) ? inputs : inputs.toBuilder().lock(lock).build();
        requireConfigFiles(these);
        Map<String, @Nullable Object> flags;
        try {
            flags = start(these);
        } catch (Cli.HandedOver e) {
            return lock;
        }
        Config config = new Config(these, flags);
        Map<String, Object> network = config.networkSettings();
        for (String key : java.util.Arrays.asList("proxy", "httpsProxy", "cafile", "ca", "cert", "key", "networkTimeout")) {
            if (flags.containsKey(key)) {
                network.put(key, flags.get(key));
            }
        }
        network.putAll(Rc.networkSettings(Rc.getRcConfigForCwd(
                these.configFilesFromCwd(), these.getHomeFiles(), these.installsAs())));
        String saved = new Install(these, config, flags, registry.withNetworkSettings("Yarn Classic", network)).run();
        return saved == null ? lock : saved;
    }

    /**
     * cli/index.js {@code start} and {@code main}: the flags the .yarnrc chain gives the install.
     */
    static Map<String, @Nullable Object> start(Inputs inputs) {
        Map<String, @Nullable Object> rc;
        try {
            rc = Rc.getRcConfigForCwd(inputs.configFilesFromCwd(), inputs.getHomeFiles(), inputs.installsAs());
        } catch (Cli.Crash e) {
            throw e;
        } catch (JsError e) {
            throw new Cli.Crash(e);
        } catch (MessageError e) {
            throw new Cli.Crash(new JsError(JsError.ERROR, String.valueOf(e.getMessage())));
        }
        Cli cli = new Cli(inputs);
        cli.start(rc);
        cli.main();
        return Rc.getRcArgs(rc, inputs.installsAs());
    }

    // every install reads the config files of the directory it runs in and of each directory above it
    private static void requireConfigFiles(Inputs inputs) {
        Set<String> paths = inputs.getPaths();
        if (paths == null) {
            return;
        }
        Map<String, String> configFiles = inputs.configFilesFromCwd();
        for (String path : paths) {
            String fromCwd = inputs.fromCwd(path);
            if (fromCwd != null && CONFIG_FILE.matcher(fromCwd).matches() && !configFiles.containsKey(fromCwd)) {
                throw CannotKnow.unread(path);
            }
        }
    }

    /**
     * Where yarn run in the project's directory installs and writes its lock, a {@code --focus} install's too; a walk
     * that fails, which {@link #regenerate()} reports, stops here. findWorkspaceRoot matches the path from the nearest
     * manifest with workspaces against its patterns as written, which {@code ./webview} does not match, so yarn run
     * there installs the project alone; resolveWorkspaces at that root globs them without the {@code ./} and installs
     * the project there too, only when run there.
     */
    public static InstallRoot installRoot(Inputs inputs) {
        try {
            Map<String, @Nullable Object> flags = start(inputs);
            boolean looseSemver = !Js.truthy(flags.get("strictSemver"));
            int workspaceRoot = Config.findWorkspaceRoot(inputs, looseSemver);
            if (workspaceRoot >= 0) {
                return InstallRoot.at(workspaceRoot);
            }
            int nearest = inputs.getCwd().isEmpty() ? Config.nearestWorkspaceManifest(inputs, looseSemver) : -1;
            Set<String> listed = nearest > 0 ? workspaces(inputs.rootedAt(nearest)) : null;
            return listed != null && listed.contains(inputs.relativePath(nearest)) ?
                    InstallRoot.whenRunAt(nearest) : InstallRoot.HERE;
        } catch (RuntimeException e) {
            return InstallRoot.STOPS_HERE;
        }
    }

    /**
     * The workspaces yarn run in the project's directory installs, by location: {@code resolveWorkspaces} of the
     * manifest there, which globs each pattern without its leading {@code ./}; none where yarn refuses the root's
     * workspaces, and null where the manifest makes no workspace root.
     */
    private static @Nullable Set<String> workspaces(Inputs inputs) {
        String text = inputs.getManifests().get("");
        if (text == null || !inputs.getCwd().isEmpty()) {
            return null;
        }
        Object json = Fs.readJson("package.json", text);
        if (json instanceof Map && !Js.truthy(((Map<?, ?>) json).get("workspaces"))) {
            return null;
        }
        Config config = new Config(inputs, start(inputs));
        Manifest root = NormalizeManifest.normalizeManifest(Config.manifest(json, "_registry"), "", "", true,
                config.isLooseSemver(), config.getRelease());
        if (!Config.isWorkspaceRoot(root, config.getRelease())) {
            return null;
        }
        Set<String> locations = new LinkedHashSet<>();
        try {
            for (WorkspaceLayout.Workspace workspace : config.resolveWorkspaces(root).values()) {
                locations.add(workspace.getLoc());
            }
        } catch (MessageError e) {
            return Collections.emptySet();
        }
        return locations;
    }

    private Failure failure(RuntimeException e) {
        return INSTALL.failure(outcome(e, inputs.installsAs()));
    }

    private static RuntimeException outcome(RuntimeException e, YarnClassicRelease release) {
        if (e instanceof LocaleCompare.UnknownOrder) {
            return new CannotKnow("the order yarn finds the workspaces in: " + e.getMessage());
        }
        if (e instanceof MessageError) {
            MessageError error = (MessageError) e;
            String message = String.valueOf(error.getMessage());
            return error.isRewrapped() ? Rejected.crashes(reasonFor(message), null, report(error, release)) :
                    Rejected.rejects(reasonFor(message), report(error, release));
        }
        // the registry's 404 is its verdict, as in every port; yarn's own plain Errors (a TTY question) have no code
        if (e instanceof NpmRegistry.NotFound) {
            return Rejected.rejects(SharedError.PACKAGE_NOT_FOUND, ((NpmRegistry.NotFound) e).getPackageName(),
                    unexpectedError((JsError) e, release));
        }
        // start's catch prints the stack of what ends yarn before main reports
        if (e instanceof Cli.Crash) {
            Cli.Crash crash = (Cli.Crash) e;
            Reason reason = crash.isSyntaxError() ? Reason.MALFORMED_MANIFEST : Reason.RESOLUTION_REQUIRED;
            return Rejected.crashes(reason, null, crash.toString());
        }
        if (e instanceof JsError) {
            JsError error = (JsError) e;
            Reason reason = error.isSyntaxError() ? Reason.MALFORMED_MANIFEST : Reason.RESOLUTION_REQUIRED;
            return Rejected.crashes(reason, null, unexpectedError(error, release));
        }
        return e;
    }

    /**
     * cli/index.js {@code main}'s report of an error that is no MessageError: its stack, whose first line is the
     * error's name and message; {@code onUnexpectedError}'s {@code An unexpected error occurred: "<message>".} before
     * 1.22.20. Yarn 1.22.20 reports none; its words are the error's.
     */
    static String unexpectedError(JsError error, YarnClassicRelease release) {
        return release.reportsUnexpectedErrors() ? Lang.format(release, "An unexpected error occurred: $0.",
                String.valueOf(error.getMessage())) : error.toString();
    }

    /**
     * cli/index.js {@code main}'s report of one of yarn's own errors: its message, or, where {@code instanceof
     * MessageError} fails it (1.4.0 to 1.5.1), {@code onUnexpectedError}'s words.
     */
    static String report(MessageError error, YarnClassicRelease release) {
        String message = String.valueOf(error.getMessage());
        return release.tellsItsErrorsByClass() ? message : Lang.format(release, "An unexpected error occurred: $0.", message);
    }

    private static Reason reasonFor(String message) {
        if (message.startsWith("Couldn't find any versions for") || message.startsWith("No valid versions found")) {
            return SharedError.NO_MATCHING_VERSION.getReason();
        }
        if (message.startsWith("Couldn't find package")) {
            return SharedError.PACKAGE_NOT_FOUND.getReason();
        }
        if (message.startsWith("Can't install from a lockfile of version")) {
            return Reason.UNSUPPORTED_LOCKFILE_VERSION;
        }
        if (message.startsWith("Can't add ")) {
            return Reason.MALFORMED_LOCK;
        }
        if (message.startsWith("package.json: ") || message.contains("workspaces") ||
            message.contains("Workspaces") || message.contains("nohoist") ||
            message.startsWith("There are more than one workspace with name")) {
            return Reason.MALFORMED_MANIFEST;
        }
        return Reason.RESOLUTION_REQUIRED;
    }
}
