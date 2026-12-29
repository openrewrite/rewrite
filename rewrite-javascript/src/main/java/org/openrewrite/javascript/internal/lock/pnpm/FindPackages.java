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
import org.openrewrite.javascript.internal.lock.Picomatch;
import org.openrewrite.javascript.internal.lock.PosixPath;
import org.openrewrite.javascript.internal.lock.RootRelativePath;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Port of @pnpm/workspace.projects-reader src/index.ts {@code findWorkspaceProjectsNoCheck} and src/findPackages.ts
 * (pnpm 11.2.2), with @pnpm/lockfile.fs {@code getLockfileImporterId}, over the directories holding a package.json.
 */
public final class FindPackages {

    private static final List<String> DEFAULT_IGNORE = Arrays.asList("**/node_modules/**", "**/bower_components/**",
            "**/test/**", "**/tests/**");
    private static final List<String> IGNORE = Arrays.asList("**/node_modules/**", "**/bower_components/**");
    private static final Picomatch.Options MICROMATCH_DOT = new Picomatch.Options(Picomatch.Release.V2_3_1, true,
            true);
    private static final Pattern POSIX_UNESCAPED_GLOB_SYMBOLS =
            Pattern.compile("[()\\[\\]{}*?|]|^!|[!+@](?=\\()|\\\\(?![()\\[\\]{}!*+?@|])");

    // a wildcard or a negation after the start of a repeated extglob, and maybe in it
    private static final Pattern REPEATED_WILDCARD = Pattern.compile("[+*]\\(.*(?:\\*|!\\().*\\)");

    private FindPackages() {
    }

    /**
     * {@code findWorkspaceProjectsNoCheck}: the project directories among the directories holding a package.json,
     * sorted as pnpm sorts them ({@code ""} is the root).
     */
    static List<String> findWorkspaceProjects(Collection<String> manifestDirs, List<String> patterns) {
        List<String> projects = findPackages(manifestDirs, patterns, IGNORE, true);
        projects.sort(KeySorting::lexCompare);
        return projects;
    }

    /**
     * {@link #findWorkspaceProjects(Collection, List)} as {@code release} finds them: from 11.28.0 the negated
     * patterns exclude dot directories too ({@link PnpmRelease#excludesDotDirectoriesByANegatedPattern}), and the
     * {@code modulesDir} configured for the workspace, or by packageConfigs for a project of {@code nameOf}'s name, is
     * no place for a project ({@link PnpmRelease#skipsTheModulesDirInDiscovery}).
     */
    static List<String> findWorkspaceProjects(Collection<String> manifestDirs, @Nullable List<String> patterns,
                                              @Nullable Object modulesDir,
                                              Map<String, @Nullable Object> modulesDirsByProjectName,
                                              Function<String, @Nullable Object> nameOf, PnpmRelease release) {
        if (!release.skipsTheModulesDirInDiscovery()) {
            List<String> projects = findPackages(manifestDirs, patterns, IGNORE, true, release);
            projects.sort(KeySorting::lexCompare);
            return projects;
        }
        Set<String> fixedIgnore = new LinkedHashSet<>(IGNORE);
        String defaultModulesDir = modulesDir instanceof String ? toProjectModulesDir((String) modulesDir) : null;
        Map<String, String> modulesDirs = new LinkedHashMap<>();
        for (Map.Entry<String, @Nullable Object> entry : modulesDirsByProjectName.entrySet()) {
            String dir = entry.getValue() instanceof String ? toProjectModulesDir((String) entry.getValue()) : null;
            if (dir != null) {
                modulesDirs.put(entry.getKey(), dir);
            }
        }
        Function<String, @Nullable String> modulesDirOf = project -> {
            Object name = nameOf.apply(project);
            return name instanceof String && modulesDirsByProjectName.containsKey(name) ?
                    modulesDirs.get(name) : defaultModulesDir;
        };
        Set<String> allModulesDirs = new LinkedHashSet<>();
        if (defaultModulesDir != null) {
            allModulesDirs.add(defaultModulesDir);
        }
        allModulesDirs.addAll(modulesDirs.values());
        List<String> initialIgnore = new ArrayList<>(fixedIgnore);
        for (String dir : allModulesDirs) {
            initialIgnore.add("**/" + convertPathToPattern(dir) + "/**");
        }
        List<String> projects = findPackages(manifestDirs, patterns, initialIgnore, true, release);
        if (!allModulesDirs.isEmpty()) {
            while (true) {
                List<String> ignore = new ArrayList<>(fixedIgnore);
                for (String project : projects) {
                    String dir = modulesDirOf.apply(project);
                    if (dir != null) {
                        ignore.add((project.isEmpty() ? "" : convertPathToPattern(project) + "/") +
                                   convertPathToPattern(dir) + "/**");
                    }
                }
                List<String> grown = addProjectsOutsideModulesDirs(projects,
                        findPackages(manifestDirs, patterns, ignore, true, release), modulesDirOf);
                if (grown == null) {
                    break;
                }
                projects = grown;
            }
        }
        projects.sort(KeySorting::lexCompare);
        return projects;
    }

    private static @Nullable String toProjectModulesDir(String modulesDir) {
        if (PosixPath.isAbsolute(modulesDir)) {
            throw new CannotKnow("whether the modulesDir " + modulesDir + " lies in the workspace (pnpm skips it " +
                                 "when looking for projects)");
        }
        String relativeToProject = RootRelativePath.normalize(modulesDir);
        return !relativeToProject.isEmpty() && !RootRelativePath.climbsAboveRoot(relativeToProject) &&
               !"node_modules".equals(relativeToProject) ? relativeToProject : null;
    }

    private static @Nullable List<String> addProjectsOutsideModulesDirs(List<String> known, List<String> found,
                                                                        Function<String, @Nullable String> modulesDirOf) {
        Set<String> knownDirs = new LinkedHashSet<>(known);
        Map<String, String> ownedModulesDirs = new LinkedHashMap<>();
        List<String> all = new ArrayList<>(known);
        all.addAll(found);
        for (String project : all) {
            String modulesDir = modulesDirOf.apply(project);
            if (modulesDir != null) {
                ownedModulesDirs.put(project, RootRelativePath.join(project, modulesDir));
            }
        }
        List<String> grown = new ArrayList<>(known);
        for (String project : found) {
            if (!knownDirs.contains(project) && !isInsideOwnedModulesDir(project, ownedModulesDirs)) {
                grown.add(project);
            }
        }
        return grown.size() == known.size() ? null : grown;
    }

    private static boolean isInsideOwnedModulesDir(String dir, Map<String, String> ownedModulesDirs) {
        if (dir.isEmpty()) {
            return false;
        }
        for (String ancestor = RootRelativePath.dirname(dir); ; ancestor = RootRelativePath.dirname(ancestor)) {
            String modulesDir = ownedModulesDirs.get(ancestor);
            if (modulesDir != null && dir.startsWith(modulesDir + "/")) {
                return true;
            }
            if (ancestor.isEmpty()) {
                return false;
            }
        }
    }

    // tinyglobby's convertPathToPattern on POSIX (escapePosixPath)
    private static String convertPathToPattern(String path) {
        return POSIX_UNESCAPED_GLOB_SYMBOLS.matcher(path).replaceAll("\\\\$0");
    }

    /**
     * The projects of the workspace whose pnpm-workspace.yaml {@link WorkspaceManifest#readWorkspaceManifest} read as
     * {@code workspaceManifest}, among the directories holding a manifest, as getConfig reads its packages.
     */
    public static List<String> workspaceProjects(@Nullable Map<String, @Nullable Object> workspaceManifest,
                                                 Collection<String> manifestDirs) {
        return findWorkspaceProjects(manifestDirs, PnpmOptions.workspacePackagePatterns(workspaceManifest,
                PnpmRelease.PORTED));
    }

    /**
     * {@code findPackages}: the directories whose package.json the patterns match, deduplicated, by directory.
     */
    static List<String> findPackages(Collection<String> manifestDirs, @Nullable List<String> patterns,
                                     @Nullable List<String> ignorePatterns, boolean includeRoot) {
        return findPackages(manifestDirs, patterns, ignorePatterns, includeRoot, PnpmRelease.PORTED);
    }

    /**
     * {@link #findPackages(Collection, List, List, boolean)}, from 11.28.0 without the manifests a
     * negated pattern matches with dot directories ({@code excludeManifests}).
     */
    static List<String> findPackages(Collection<String> manifestDirs, @Nullable List<String> patterns,
                                     @Nullable List<String> ignorePatterns, boolean includeRoot,
                                     PnpmRelease release) {
        List<String> ignore = ignorePatterns == null ? DEFAULT_IGNORE : ignorePatterns;
        List<String> manifestPaths = new ArrayList<>();
        for (String dir : manifestDirs) {
            manifestPaths.add(dir.isEmpty() ? "package.json" : dir + "/package.json");
        }
        List<String> allPatterns = patterns == null ? Arrays.asList(".", "**") : patterns;
        for (String pattern : allPatterns) {
            if (REPEATED_WILDCARD.matcher(pattern).find() && release.patchesTheRepeatedWildcardsOfAnExtglob()) {
                throw new CannotKnow("the projects the workspace pattern \"" + pattern + "\" matches (pnpm patches " +
                                     "how picomatch repeats a wildcard)");
            }
        }
        List<String> paths = Tinyglobby.glob(normalizePatterns(allPatterns), ignore, manifestPaths);
        if (release.excludesDotDirectoriesByANegatedPattern()) {
            paths.removeIf(createManifestExclusionMatcher(allPatterns));
        }
        if (includeRoot) {
            paths.addAll(Tinyglobby.glob(normalizePatterns(Collections.singletonList(".")), ignore, manifestPaths));
        }
        List<String> dirs = new ArrayList<>();
        for (String path : paths) {
            dirs.add(RootRelativePath.dirname(path));
        }
        dirs.sort(KeySorting::lexCompare);
        return new ArrayList<>(new LinkedHashSet<>(dirs));
    }

    // @pnpm/workspace.package-patterns createManifestExclusionMatcher (11.28.0), micromatch 4.0.8's isMatch with dot
    static Predicate<String> createManifestExclusionMatcher(List<String> patterns) {
        List<String> excluded = new ArrayList<>();
        for (String pattern : patterns) {
            if (pattern.startsWith("!") && !pattern.startsWith("/", 1)) {
                excluded.add(PosixPath.normalize(pattern.substring(1)));
            }
        }
        if (excluded.isEmpty()) {
            return manifestPath -> false;
        }
        return Picomatch.matcher(normalizePatterns(excluded), MICROMATCH_DOT);
    }

    private static List<String> normalizePatterns(List<String> patterns) {
        List<String> normalized = new ArrayList<>();
        for (String pattern : patterns) {
            normalized.add(pattern.replaceFirst("/?\\z", "/package.{json,yaml,json5}"));
        }
        return normalized;
    }

    /**
     * {@code getLockfileImporterId}: {@code .} for the lock's own directory.
     */
    static String getLockfileImporterId(String rootDir) {
        return rootDir.isEmpty() ? "." : rootDir;
    }
}
