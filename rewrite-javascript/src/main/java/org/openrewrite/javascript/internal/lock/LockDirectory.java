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
package org.openrewrite.javascript.internal.lock;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.LockFileRegeneration.Request;
import org.openrewrite.javascript.marker.NodeResolutionResult;
import org.openrewrite.javascript.marker.NodeResolutionResult.PackageManager;
import org.openrewrite.javascript.marker.NodeRuntime;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A regeneration's request seen from the lock's directory: manifests, package-manager files and held paths by path
 * relative to it ({@code ../} outside it), and the edited manifest's directory, where the package manager runs.
 */
@Getter
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
public final class LockDirectory {

    private static final Pattern ABOVE = Pattern.compile("(\\.\\./)+[^/]+");

    /**
     * The lock's directory relative to the repository's root; {@code ""} is the root.
     */
    private final String path;

    @Nullable
    private final String lock;

    /**
     * The project's manifests as edited, by directory, the edited one last.
     */
    private final Map<String, String> manifests;

    /**
     * The package-manager files the host read and the package.json of the directories above, by path.
     */
    private final Map<String, String> files;

    /**
     * Every path the host holds of the project and the directories above it; null when it has not said.
     */
    @Nullable
    private final Set<String> paths;

    /**
     * Where the package manager runs, relative to the lock: the edited manifest's directory, else the lock's own.
     */
    private final String runsIn;

    /**
     * The marker of the machine and package manager release that built the LST; null without one.
     */
    @Nullable
    private final NodeRuntime runtime;

    /**
     * Files beside the lock not in hand, as the package manager parses them, by path relative to it.
     */
    private final Map<String, Object> reads;

    /**
     * The marker's project npmrc, which it read from the repository's root ({@code readNpmrcConfigs(relativeTo ||
     * dir)}), stands in for the root's .npmrc when the host did not read that file itself.
     */
    public static LockDirectory of(Request request) {
        Path edited = request.getPackageJsonPath() == null ? Paths.get("package.json") : request.getPackageJsonPath();
        String editedDir = directory(edited);
        String path = editedDir;
        for (Path manifest : request.getManifests().keySet()) {
            String candidate = directory(manifest);
            if (contains(candidate, editedDir) && candidate.length() < path.length()) {
                path = candidate;
            }
        }
        Map<String, String> manifests = new LinkedHashMap<>();
        for (Map.Entry<Path, String> manifest : request.getManifests().entrySet()) {
            manifests.put(relative(path, directory(manifest.getKey())), manifest.getValue());
        }
        manifests.put(relative(path, editedDir), request.getPackageJson());

        Map<String, String> files = new LinkedHashMap<>();
        for (Map.Entry<Path, String> file : request.getPackageManagerFiles().entrySet()) {
            files.put(relative(path, normalize(file.getKey())), file.getValue());
        }
        String rootNpmrc = relative(path, ".npmrc");
        String markerNpmrc = projectNpmrc(request.getMarker());
        if (markerNpmrc != null && !files.containsKey(rootNpmrc)) {
            files.put(rootNpmrc, markerNpmrc);
        }

        Set<String> paths = null;
        if (request.getProjectPaths() != null) {
            paths = new LinkedHashSet<>();
            for (Path held : request.getProjectPaths()) {
                paths.add(relative(path, normalize(held)));
            }
        }
        Map<String, Object> reads = new LinkedHashMap<>();
        for (Map.Entry<Path, Object> read : request.getReads().entrySet()) {
            reads.put(relative(path, normalize(read.getKey())), read.getValue());
        }
        return new LockDirectory(path, request.getLock(), manifests, files, paths,
                request.isRunAtLockRoot() ? "" : relative(path, editedDir), request.getRuntime(), reads);
    }

    /**
     * The release of {@code pm} that built the LST, as {@link HostInputs#packageManagerVersion} gives it: what the
     * marker's package manager answered to {@code --version}, when that is {@code pm}, the one the request is for.
     */
    public @Nullable String packageManagerVersion(PackageManager pm) {
        return runtime != null && runtime.getPackageManager() == pm ? runtime.getPackageManagerVersion() : null;
    }

    /**
     * The name of the lock's directory; null at the repository's root, whose name the host does not know.
     */
    public @Nullable String name() {
        Path name = path.isEmpty() ? null : Paths.get(path).getFileName();
        return name == null ? null : name.toString();
    }

    public @Nullable String file(String relativePath) {
        return files.get(relativePath);
    }

    /**
     * A file beside the lock not in hand, as the package manager parses it; null when it is not given so.
     */
    public @Nullable Object read(String relativePath) {
        return reads.get(relativePath);
    }

    /**
     * The files under {@code dir}, a directory relative to the lock's, by path relative to it.
     */
    public Map<String, String> filesUnder(String dir) {
        Map<String, String> under = new LinkedHashMap<>();
        for (Map.Entry<String, String> file : files.entrySet()) {
            String relative = under(dir, file.getKey());
            if (relative != null) {
                under.put(relative, file.getValue());
            }
        }
        return under;
    }

    /**
     * The paths under {@code dir}, a directory relative to the lock's, relative to it; null when the host has not
     * said which paths exist.
     */
    public @Nullable Set<String> pathsUnder(String dir) {
        if (paths == null) {
            return null;
        }
        Set<String> under = new LinkedHashSet<>();
        for (String held : paths) {
            String relative = under(dir, held);
            if (relative != null) {
                under.add(relative);
            }
        }
        return under;
    }

    /**
     * The paths the host holds directly in each directory above {@code dir}, a directory relative to the lock's, by
     * path relative to it ({@code ../package.json}); null when the host has not said which paths exist.
     */
    public @Nullable Set<String> pathsAbove(String dir) {
        if (paths == null) {
            return null;
        }
        Set<String> above = new LinkedHashSet<>();
        for (String held : paths) {
            String relative = above(dir, held);
            if (relative != null) {
                above.add(relative);
            }
        }
        return above;
    }

    /**
     * The files the host read directly in each directory above {@code dir}, a directory relative to the lock's, by
     * path relative to it ({@code ../package.json}).
     */
    public Map<String, String> filesAbove(String dir) {
        Map<String, String> above = new LinkedHashMap<>();
        for (Map.Entry<String, String> file : files.entrySet()) {
            String relative = above(dir, file.getKey());
            if (relative != null) {
                above.put(relative, file.getValue());
            }
        }
        return above;
    }

    /**
     * Whether the host holds the file at {@code path}, from the lock's directory ({@code ../yarn.lock}), read or not.
     */
    public boolean holds(String path) {
        return files.containsKey(path) || paths != null && paths.contains(path);
    }

    /**
     * The directory {@code depth} above the one the package manager runs in, relative to the lock's.
     */
    public String aboveRunsIn(int depth) {
        StringBuilder dir = new StringBuilder(runsIn);
        for (int up = 0; up < depth; up++) {
            dir.append("/..");
        }
        return RootRelativePath.normalize(dir.toString());
    }

    /**
     * The manifests under {@code dir}, a directory relative to the lock's, by directory relative to it.
     */
    public Map<String, String> manifestsUnder(String dir) {
        Map<String, String> under = new LinkedHashMap<>();
        for (Map.Entry<String, String> manifest : manifests.entrySet()) {
            String relative = manifest.getKey().equals(dir) ? "" : under(dir, manifest.getKey());
            if (relative != null) {
                under.put(relative, manifest.getValue());
            }
        }
        return under;
    }

    /**
     * The package.json of each directory above the lock's that the host holds, nearest first, keyed by the lock's
     * directory as seen from there ({@code packages/a}).
     */
    public Map<String, String> parentManifests() {
        return manifestsAbove("");
    }

    /**
     * The package.json of each directory above {@code dir}, a directory relative to the lock's, that the host holds,
     * nearest first, keyed by {@code dir} as seen from there.
     */
    public Map<String, String> manifestsAbove(String dir) {
        Map<String, String> parents = new LinkedHashMap<>();
        String[] within = dir.isEmpty() ? new String[0] : dir.split("/");
        for (int up = 1; up <= within.length; up++) {
            String ancestor = String.join("/", Arrays.asList(within).subList(0, within.length - up));
            String manifest = manifests.containsKey(ancestor) ? manifests.get(ancestor) :
                    files.get(ancestor.isEmpty() ? "package.json" : ancestor + "/package.json");
            if (manifest != null) {
                parents.put(String.join("/", Arrays.asList(within).subList(within.length - up, within.length)),
                        manifest);
            }
        }
        String[] segments = path.isEmpty() ? new String[0] : path.split("/");
        StringBuilder up = new StringBuilder();
        for (int depth = 1; depth <= segments.length; depth++) {
            up.append("../");
            String manifest = files.get(up + "package.json");
            if (manifest != null) {
                StringBuilder below = new StringBuilder();
                for (int i = segments.length - depth; i < segments.length; i++) {
                    below.append(below.length() == 0 ? "" : "/").append(segments[i]);
                }
                parents.put(below + (dir.isEmpty() ? "" : "/" + dir), manifest);
            }
        }
        return parents;
    }

    /**
     * How many directories the lock's is below the repository's root.
     */
    public int depth() {
        return path.isEmpty() ? 0 : path.split("/").length;
    }

    /**
     * {@code dir}, a directory relative to the lock's, relative to the repository's root.
     */
    public String fromRoot(String dir) {
        if (isPlain(dir) && isPlain(path)) {
            return path.isEmpty() ? dir : dir.isEmpty() ? path : path + "/" + dir;
        }
        return normalize(Paths.get(path.isEmpty() ? "." : path).resolve(dir.isEmpty() ? "." : dir));
    }

    // relativePath from dir when it is directly in a directory above dir
    private @Nullable String above(String dir, String relativePath) {
        String root = fromRoot(dir);
        String file = fromRoot(relativePath);
        if (isPlain(root) && isPlain(file)) {
            String parent = file.substring(0, Math.max(file.lastIndexOf('/'), 0));
            if (root.equals(parent) || !contains(parent, root)) {
                return null;
            }
            StringBuilder up = new StringBuilder();
            for (int depth = segments(parent); depth < segments(root); depth++) {
                up.append("../");
            }
            return up.append(file, parent.isEmpty() ? 0 : parent.length() + 1, file.length()).toString();
        }
        String relative = relative(root, file);
        return ABOVE.matcher(relative).matches() ? relative : null;
    }

    private @Nullable String under(String dir, String relativePath) {
        String root = fromRoot(dir);
        String file = fromRoot(relativePath);
        if (root.isEmpty()) {
            return file.startsWith("../") ? null : file;
        }
        return file.startsWith(root + "/") ? file.substring(root.length() + 1) : null;
    }

    private static int segments(String dir) {
        return dir.isEmpty() ? 0 : dir.split("/").length;
    }

    // a path as normalize would leave it, told without the file system's own, as it is asked of every path a host
    // holds for every manifest
    private static boolean isPlain(String path) {
        return !path.startsWith("/") && !path.endsWith("/") && !path.endsWith(".") && path.indexOf('\\') < 0 &&
               path.indexOf(':') < 0 && !path.contains("./") && !path.contains("//");
    }

    private static String normalize(Path file) {
        String path = file.toString();
        if (isPlain(path)) {
            return path;
        }
        String normalized = rootRelative(file).toString().replace('\\', '/');
        return ".".equals(normalized) ? "" : normalized;
    }

    private static String directory(Path file) {
        Path dir = rootRelative(file).getParent();
        return dir == null ? "" : dir.toString().replace('\\', '/');
    }

    /**
     * An absolute source path, as a test's temporary directory gives, is seen from the file system's root, which then
     * stands in for the repository's.
     */
    private static Path rootRelative(Path file) {
        Path normalized = file.normalize();
        Path root = normalized.getRoot();
        return root == null ? normalized : root.relativize(normalized);
    }

    private static boolean contains(String dir, String other) {
        return dir.isEmpty() || other.equals(dir) || other.startsWith(dir + "/");
    }

    private static String relative(String root, String file) {
        if (isPlain(root) && isPlain(file) && contains(root, file)) {
            return root.isEmpty() ? file : file.equals(root) ? "" : file.substring(root.length() + 1);
        }
        String relative = Paths.get(root).relativize(Paths.get(file)).toString().replace('\\', '/');
        return ".".equals(relative) ? "" : relative;
    }

    private static @Nullable String projectNpmrc(@Nullable NodeResolutionResult marker) {
        if (marker == null || marker.getNpmrcConfigs() == null) {
            return null;
        }
        for (NodeResolutionResult.Npmrc npmrc : marker.getNpmrcConfigs()) {
            if (npmrc.getScope() == NodeResolutionResult.NpmrcScope.Project) {
                return Ini.encode(npmrc.getProperties());
            }
        }
        return null;
    }
}
