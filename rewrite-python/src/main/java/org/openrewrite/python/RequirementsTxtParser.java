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
package org.openrewrite.python;

import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.ParseExceptionResult;
import org.openrewrite.ParseWarning;
import org.openrewrite.Parser;
import org.openrewrite.SourceFile;
import org.openrewrite.python.internal.DependencyManifest;
import org.openrewrite.python.internal.InstalledEnvParser;
import org.openrewrite.python.internal.PyProjectHelper;
import org.openrewrite.python.internal.PythonDependencyParser;
import org.openrewrite.python.internal.pep508.Pep508Requirement;
import org.openrewrite.python.marker.PythonResolutionResult;
import org.openrewrite.python.marker.PythonResolutionResult.Dependency;
import org.openrewrite.python.marker.PythonResolutionResult.PackageManager;
import org.openrewrite.python.marker.PythonResolutionResult.ResolvedDependency;
import org.openrewrite.text.PlainText;
import org.openrewrite.text.PlainTextParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static java.util.Collections.*;
import static org.openrewrite.Tree.randomId;

/**
 * Parser for requirements.txt files that delegates to {@link PlainTextParser} and attaches a
 * {@link PythonResolutionResult} marker with the dependencies the file declares, resolved against
 * the project's dependency environment.
 * <p>
 * When there is no environment to resolve against, the marker still lists the declared requirements,
 * each with a null {@link Dependency#getResolved()}, and the file carries a {@link ParseWarning} saying
 * that its dependencies could not be resolved.
 */
public class RequirementsTxtParser implements Parser {

    private static final Pattern FILENAME_PATTERN = Pattern.compile(
            "requirements(-[\\w-]+)?\\.(txt|in)"
    );
    private static final Pattern INCLUDE = Pattern.compile("(?:-r|--requirement)(?:\\s*=\\s*|\\s+)?(\\S+)");
    private static final Pattern INLINE_COMMENT = Pattern.compile("\\s+#.*$");
    private static final Pattern LOCAL_ARCHIVE = Pattern.compile(
            "(?i)[^\\s;\\[]+\\.(whl|zip|tar\\.gz|tgz|tar\\.bz2|tar\\.xz|egg)(\\s*[;\\[].*)?");
    private static final Pattern REQUIREMENT_OPTION = Pattern.compile("\\s+--[a-zA-Z].*$");

    private final PlainTextParser plainTextParser = new PlainTextParser();
    private final Map<String, String> subprocessEnvironment;

    @Nullable
    private final Path installedEnv;

    /**
     * Why the host could not provision the dependency environment, when it knows.
     */
    @Nullable
    private final String provisioningFailure;

    /**
     * Whether each file gets an environment installed from its own requirements.
     */
    private final boolean installsEnv;

    public RequirementsTxtParser() {
        this(emptyMap());
    }

    /**
     * @param subprocessEnvironment environment for the {@code uv} processes that install each file's requirements
     */
    public RequirementsTxtParser(Map<String, String> subprocessEnvironment) {
        this.subprocessEnvironment = subprocessEnvironment;
        this.installedEnv = null;
        this.provisioningFailure = null;
        this.installsEnv = true;
    }

    /**
     * @param installedEnv the project's dependency environment, which the markers resolve against, or null
     *                     when it could not be provisioned, which leaves the declared dependencies unresolved
     */
    public RequirementsTxtParser(@Nullable Path installedEnv) {
        this(installedEnv, null);
    }

    /**
     * @param installedEnv        the project's dependency environment, which the markers resolve against, or null
     *                            when it could not be provisioned, which leaves the declared dependencies unresolved
     * @param provisioningFailure why the environment could not be provisioned, such as
     *                            {@link DependencyWorkspace.Result#getFailure()}, added to the {@link ParseWarning}
     *                            of each file whose dependencies stay unresolved
     */
    public RequirementsTxtParser(@Nullable Path installedEnv, @Nullable String provisioningFailure) {
        this.subprocessEnvironment = emptyMap();
        this.installedEnv = installedEnv;
        this.provisioningFailure = provisioningFailure;
        this.installsEnv = false;
    }

    @Override
    public Stream<SourceFile> parseInputs(Iterable<Input> sources, @Nullable Path relativeTo, ExecutionContext ctx) {
        return plainTextParser.parseInputs(sources, relativeTo, ctx).map(sf -> {
            if (!(sf instanceof PlainText)) {
                return sf.withMarkers(sf.getMarkers().add(ParseExceptionResult.build(this, new UnsupportedOperationException(), "Creating a PythonResolutionResult can only be done for PlainText LST elements.")));
            }
            PlainText text = (PlainText) sf;

            Path originalFilePath = relativeTo == null ? null : relativeTo.resolve(text.getSourcePath());
            List<Dependency> declared = declaredRequirements(text.getText(), originalFilePath, new HashSet<>());
            Path env = installedEnv;
            if (installsEnv) {
                env = DependencyWorkspace.install(DependencyManifest.RequirementsFiles,
                        setupPy -> DependencyManifest.ofRequirementsFile(text.getText(), originalFilePath,
                                subprocessEnvironment, setupPy),
                        DependencyWorkspace.Options.builder().environment(subprocessEnvironment).build()).getEnv();
                if (env == null) {
                    return text.withMarkers(text.getMarkers()
                            .add(ParseExceptionResult.build(this, new UnsupportedOperationException(),
                                    "Failed to create the PythonResolutionResult due to a failure to install the requirement file. " +
                                            "Perhaps you are missing `uv` in the environment or trying to build a requirement text file containing dependencies which are not available?"))
                            .addIfAbsent(marker(text, declared, emptyList(), null)));
                }
            }

            List<ResolvedDependency> resolvedDeps = env == null ? emptyList() : InstalledEnvParser.parse(env);
            if (resolvedDeps.isEmpty()) {
                PlainText unresolved = text.withMarkers(text.getMarkers().addIfAbsent(marker(text, declared, emptyList(), null)));
                // An env that holds nothing is right for a file whose every requirement is
                // conditional on an environment marker, such as `six ; python_version < '3.0'`.
                boolean expectsInstalls = env == null ? !declared.isEmpty() :
                        declared.stream().anyMatch(d -> d.getMarker() == null);
                return expectsInstalls ? unresolved.withMarkers(unresolved.getMarkers().add(unresolvedWarning(env))) : unresolved;
            }

            Set<String> declaredNames = new HashSet<>();
            for (Dependency d : declared) {
                declaredNames.add(PythonResolutionResult.normalizeName(d.getName()));
            }
            List<Dependency> deps = declaredDependencies(resolvedDeps, declaredNames);
            Set<String> inEnv = new HashSet<>();
            for (Dependency d : deps) {
                inEnv.add(PythonResolutionResult.normalizeName(d.getName()));
            }
            for (Dependency d : declared) {
                // Declared requirements the env does not hold stay in the marker, unresolved
                if (!inEnv.contains(PythonResolutionResult.normalizeName(d.getName()))) {
                    deps.add(d);
                }
            }

            return text.withMarkers(text.getMarkers().addIfAbsent(marker(text, deps, resolvedDeps, PackageManager.Uv)));
        });
    }

    private ParseWarning unresolvedWarning(@Nullable Path env) {
        String message = env == null ?
                "The dependency environment could not be provisioned, so the dependencies are declared-only and unresolved." :
                "The dependency environment holds no installed distributions, so the dependencies are declared-only and unresolved.";
        if (provisioningFailure != null && !provisioningFailure.trim().isEmpty()) {
            message += " " + provisioningFailure.trim();
        }
        return new ParseWarning(randomId(), message);
    }

    private static PythonResolutionResult marker(PlainText text, List<Dependency> dependencies,
                                                 List<ResolvedDependency> resolvedDependencies,
                                                 @Nullable PackageManager packageManager) {
        return new PythonResolutionResult(
                randomId(),
                null,
                null,
                null,
                null,
                text.getSourcePath().toString(),
                null,
                null,
                emptyList(),
                dependencies,
                emptyMap(),
                emptyMap(),
                emptyList(),
                emptyList(),
                resolvedDependencies,
                packageManager,
                null
        );
    }

    /**
     * Convert resolved dependencies into declared (direct) dependencies.
     * When the dependency graph is linked, only root packages (those not depended on by any
     * other package) are included.
     * When the graph is unlinked (all {@code dependencies} fields are null), all packages
     * are treated as direct so that client code traversing {@code getDependencies()} finds every package.
     */
    public static List<Dependency> dependenciesFromResolved(List<ResolvedDependency> resolved) {
        return dependenciesFromResolved(resolved, emptySet());
    }

    public static List<Dependency> dependenciesFromResolved(List<ResolvedDependency> resolved,
                                                            Set<String> declaredPackageNames) {
        Set<String> transitive = new HashSet<>();
        for (ResolvedDependency r : resolved) {
            if (r.getDependencies() != null) {
                for (ResolvedDependency dep : r.getDependencies()) {
                    transitive.add(PythonResolutionResult.normalizeName(dep.getName()));
                }
            }
        }

        List<Dependency> deps = new ArrayList<>();
        for (ResolvedDependency r : resolved) {
            String normalizedName = PythonResolutionResult.normalizeName(r.getName());
            if (transitive.isEmpty() ||
                    !transitive.contains(normalizedName) ||
                    declaredPackageNames.contains(normalizedName)) {
                deps.add(new Dependency(r.getName(), "==" + r.getVersion(), null, null, r));
            }
        }
        return deps;
    }

    /**
     * The declared packages the env holds, in the env's order. A file names only its own dependencies,
     * although the env, which several requirements files may share, holds those of all of them.
     */
    public static List<Dependency> declaredDependencies(List<ResolvedDependency> resolved,
                                                        Set<String> declaredPackageNames) {
        List<Dependency> deps = new ArrayList<>();
        for (ResolvedDependency r : resolved) {
            if (declaredPackageNames.contains(PythonResolutionResult.normalizeName(r.getName()))) {
                deps.add(new Dependency(r.getName(), "==" + r.getVersion(), null, null, r));
            }
        }
        return deps;
    }

    /**
     * The requirements a file declares, unresolved, in the order it declares them, with those of the
     * files it includes with {@code -r} where it includes them. A name declared on several lines, such as
     * under different environment markers, appears once for each. Lines that are not requirements, such
     * as options, URLs and local paths, declare nothing.
     */
    static List<Dependency> declaredRequirements(String content, @Nullable Path file, Set<Path> visited) {
        List<Dependency> requirements = new ArrayList<>();
        Path dir = file == null ? null : file.getParent();
        for (String line : logicalLines(content)) {
            Matcher include = INCLUDE.matcher(line);
            if (include.matches()) {
                if (dir != null) {
                    Path included = dir.resolve(include.group(1)).normalize();
                    if (Files.isRegularFile(included) && visited.add(included)) {
                        try {
                            String includedContent = new String(Files.readAllBytes(included), StandardCharsets.UTF_8);
                            requirements.addAll(declaredRequirements(includedContent, included, visited));
                        } catch (IOException ignored) {
                            // An unreadable include declares nothing
                        }
                    }
                }
                continue;
            }
            Dependency requirement = parseRequirement(line);
            if (requirement != null) {
                requirements.add(requirement);
            }
        }
        return requirements;
    }

    /**
     * The lines of a requirements file as pip reads them: continuations joined, comments dropped,
     * blank lines skipped.
     */
    private static List<String> logicalLines(String content) {
        List<String> lines = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String line : content.split("\\r?\\n")) {
            if (line.endsWith("\\")) {
                current.append(line, 0, line.length() - 1);
                continue;
            }
            current.append(line);
            String logical = current.toString().trim();
            current.setLength(0);
            if (logical.startsWith("#")) {
                continue;
            }
            logical = INLINE_COMMENT.matcher(logical).replaceFirst("").trim();
            if (!logical.isEmpty()) {
                lines.add(logical);
            }
        }
        if (current.length() > 0 && !current.toString().trim().startsWith("#")) {
            String logical = INLINE_COMMENT.matcher(current.toString().trim()).replaceFirst("").trim();
            if (!logical.isEmpty()) {
                lines.add(logical);
            }
        }
        return lines;
    }

    private static @Nullable Dependency parseRequirement(String line) {
        if (line.startsWith("-")) {
            return null;
        }
        // Per-requirement options such as --hash follow the requirement itself
        String spec = REQUIREMENT_OPTION.matcher(line).replaceFirst("").trim();
        if (Pep508Requirement.parse(spec) == null &&
            (spec.startsWith(".") || spec.contains("/") || spec.contains("\\"))) {
            // A URL or a local path, which names no distribution until it is built.
            // Other lines PEP 508 rejects, such as those with legacy versions, still name one.
            return null;
        }
        if (LOCAL_ARCHIVE.matcher(spec).matches()) {
            // A wheel or source archive beside the file, such as foo-1.0-py3-none-any.whl, which
            // reads as a PEP 508 name although it is a file name
            return null;
        }
        return PythonDependencyParser.parsePep508(spec);
    }

    public static Set<String> parseDeclaredPackageNames(String requirementsTxtContent) {
        Set<String> names = new HashSet<>();
        for (String line : requirementsTxtContent.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("-")) {
                continue;
            }
            String name = PyProjectHelper.extractPackageName(trimmed);
            if (name != null) {
                names.add(PythonResolutionResult.normalizeName(name));
            }
        }
        return names;
    }

    @Override
    public boolean accept(Path path) {
        return isRequirementsFile(path);
    }

    public static boolean isRequirementsFile(Path path) {
        return FILENAME_PATTERN.matcher(path.getFileName().toString()).matches();
    }

    @Override
    public Path sourcePathFromSourceText(Path prefix, String sourceCode) {
        return prefix.resolve("requirements.txt");
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder extends Parser.Builder {

        Builder() {
            super(PlainText.class);
        }

        @Override
        public RequirementsTxtParser build() {
            return new RequirementsTxtParser();
        }

        @Override
        public String getDslName() {
            return "requirements.txt";
        }
    }
}
