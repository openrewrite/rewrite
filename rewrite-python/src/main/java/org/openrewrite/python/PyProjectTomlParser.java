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
import org.openrewrite.ParseWarning;
import org.openrewrite.Parser;
import org.openrewrite.SourceFile;
import org.openrewrite.python.internal.InstalledEnvParser;
import org.openrewrite.python.internal.PyProjectHelper;
import org.openrewrite.python.internal.PythonDependencyParser;
import org.openrewrite.python.internal.PdmLockParser;
import org.openrewrite.python.internal.PoetryLockParser;
import org.openrewrite.python.internal.PythonResolutionLinker;
import org.openrewrite.python.internal.UvLockParser;
import org.openrewrite.python.marker.PythonResolutionResult;
import org.openrewrite.python.marker.PythonResolutionResult.ResolvedDependency;
import org.openrewrite.toml.TomlParser;
import org.openrewrite.toml.tree.Toml;
import org.openrewrite.toml.tree.TomlValue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.openrewrite.Tree.randomId;


/**
 * Parser for pyproject.toml files that delegates to TomlParser and attaches a
 * {@link PythonResolutionResult} marker with dependency metadata.
 * <p>
 * When the file declares dependencies but neither a lock file nor the dependency environment resolves
 * them, the file also carries a {@link ParseWarning} saying so.
 */
public class PyProjectTomlParser implements Parser {

    private final TomlParser tomlParser = new TomlParser();

    @Nullable
    private final Path installedEnv;

    /**
     * Why the host could not provision the dependency environment, when it knows.
     */
    @Nullable
    private final String provisioningFailure;

    public PyProjectTomlParser() {
        this((Path) null);
    }

    /**
     * @param installedEnv the project's dependency environment, which the marker resolves against when no
     *                     lock file exists, or null to leave such a marker unresolved
     */
    public PyProjectTomlParser(@Nullable Path installedEnv) {
        this(installedEnv, null);
    }

    /**
     * @param installedEnv        the project's dependency environment, which the marker resolves against when no
     *                            lock file exists, or null to leave such a marker unresolved
     * @param provisioningFailure why the environment could not be provisioned, such as
     *                            {@link DependencyWorkspace.Result#getFailure()}, added to the {@link ParseWarning}
     *                            of a file whose dependencies stay unresolved
     */
    public PyProjectTomlParser(@Nullable Path installedEnv, @Nullable String provisioningFailure) {
        this.installedEnv = installedEnv;
        this.provisioningFailure = provisioningFailure;
    }

    /**
     * @deprecated Use {@link #PyProjectTomlParser(Path)}. The parser runs no {@code uv} process of its own.
     */
    @Deprecated
    public PyProjectTomlParser(Map<String, String> subprocessEnvironment, @Nullable Path installedEnv) {
        this(installedEnv);
    }

    @Override
    public Stream<SourceFile> parseInputs(Iterable<Input> sources, @Nullable Path relativeTo, ExecutionContext ctx) {
        return tomlParser.parseInputs(sources, relativeTo, ctx).map(sf -> {
            if (!(sf instanceof Toml.Document)) {
                return sf;
            }
            Toml.Document doc = (Toml.Document) sf;
            PythonResolutionResult marker = PythonDependencyParser.createMarker(doc, relativeTo);
            if (marker == null) {
                return sf;
            }

            PythonResolutionResult resolved = resolveDependencies(marker, doc, relativeTo);
            if (resolved == null) {
                doc = doc.withMarkers(doc.getMarkers().addIfAbsent(marker));
                return declaresDependencies(marker) || declaresPoetryDependencies(doc) ? doc.withMarkers(doc.getMarkers().add(unresolvedWarning())) : doc;
            }

            return doc.withMarkers(doc.getMarkers().addIfAbsent(resolved));
        });
    }

    /**
     * The marker resolved against a lock file or the dependency environment, the marker as it is when
     * a lock file exists but resolves nothing, or null when nothing resolved it.
     */
    private @Nullable PythonResolutionResult resolveDependencies(PythonResolutionResult marker,
                                                                 Toml.Document doc,
                                                                 @Nullable Path relativeTo) {
        Path sourcePath = doc.getSourcePath();
        Path pyprojectDir;
        if (relativeTo != null) {
            pyprojectDir = relativeTo.resolve(sourcePath).getParent();
        } else {
            pyprojectDir = sourcePath.getParent();
        }

        if (pyprojectDir == null) {
            return resolveAgainstInstalledEnv(marker);
        }

        PythonResolutionResult.PackageManager pm = marker.getPackageManager();
        List<ResolvedDependency> resolvedDeps;
        boolean lockPresent;
        if (pm == PythonResolutionResult.PackageManager.Poetry) {
            lockPresent = Files.exists(pyprojectDir.resolve("poetry.lock"));
            resolvedDeps = PoetryLockParser.findAndParse(pyprojectDir, relativeTo);
        } else if (pm == PythonResolutionResult.PackageManager.Pdm) {
            lockPresent = Files.exists(pyprojectDir.resolve("pdm.lock"));
            resolvedDeps = PdmLockParser.findAndParse(pyprojectDir, relativeTo);
        } else {
            lockPresent = Files.exists(pyprojectDir.resolve("uv.lock"));
            resolvedDeps = UvLockParser.findAndParse(pyprojectDir, relativeTo);
            pm = PythonResolutionResult.PackageManager.Uv;
        }
        if (!resolvedDeps.isEmpty()) {
            return PythonResolutionLinker.applyPyproject(marker, resolvedDeps, pm);
        }
        if (lockPresent) {
            // A lock file exists but yielded nothing — it stays authoritative; don't re-resolve.
            return marker;
        }

        // No lock file: installed dists are ground truth for any package manager
        return resolveAgainstInstalledEnv(marker);
    }

    private @Nullable PythonResolutionResult resolveAgainstInstalledEnv(PythonResolutionResult marker) {
        if (installedEnv != null) {
            List<ResolvedDependency> installed = InstalledEnvParser.parse(installedEnv);
            if (!installed.isEmpty()) {
                return PythonResolutionLinker.applyPyproject(marker, installed, marker.getPackageManager());
            }
        }
        return null;
    }

    private static boolean declaresDependencies(PythonResolutionResult marker) {
        if (!marker.getDependencies().isEmpty() || !marker.getBuildRequires().isEmpty()) {
            return true;
        }
        for (List<PythonResolutionResult.Dependency> optional : marker.getOptionalDependencies().values()) {
            if (!optional.isEmpty()) {
                return true;
            }
        }
        for (List<PythonResolutionResult.Dependency> group : marker.getDependencyGroups().values()) {
            if (!group.isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the file declares dependencies in Poetry's own tables, which the marker does not list:
     * {@code [tool.poetry.dependencies]} other than {@code python}, {@code [tool.poetry.dev-dependencies]}
     * or a {@code [tool.poetry.group.<name>.dependencies]}, each also as an inline table under its parent.
     */
    private static boolean declaresPoetryDependencies(Toml.Document doc) {
        for (TomlValue value : doc.getValues()) {
            if (!(value instanceof Toml.Table) || ((Toml.Table) value).getName() == null) {
                continue;
            }
            Toml.Table table = (Toml.Table) value;
            String name = table.getName().getName();
            if (isPoetryDependencyTable(name) && declaresPackage(table)) {
                return true;
            }
            if ("tool.poetry".equals(name) || name.startsWith("tool.poetry.group.")) {
                for (Toml entry : table.getValues()) {
                    if (entry instanceof Toml.KeyValue && ((Toml.KeyValue) entry).getValue() instanceof Toml.Table) {
                        Toml.KeyValue kv = (Toml.KeyValue) entry;
                        String key = PyProjectHelper.extractKeyName(kv);
                        if (key != null && isPoetryDependencyTable(name + "." + key) && declaresPackage((Toml.Table) kv.getValue())) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    private static boolean isPoetryDependencyTable(String name) {
        return "tool.poetry.dependencies".equals(name) ||
               "tool.poetry.dev-dependencies".equals(name) ||
               name.startsWith("tool.poetry.group.") && name.endsWith(".dependencies");
    }

    private static boolean declaresPackage(Toml.Table table) {
        for (Toml entry : table.getValues()) {
            if (entry instanceof Toml.KeyValue) {
                Toml.KeyValue kv = (Toml.KeyValue) entry;
                if (!"python".equals(PyProjectHelper.extractKeyName(kv))) {
                    return true;
                }
            }
        }
        return false;
    }

    private ParseWarning unresolvedWarning() {
        String message = installedEnv == null ?
                "The dependency environment could not be provisioned and no lock file resolves the dependencies, " +
                "so they are declared-only and unresolved." :
                "The dependency environment holds no installed distributions and no lock file resolves the dependencies, " +
                "so they are declared-only and unresolved.";
        if (provisioningFailure != null && !provisioningFailure.trim().isEmpty()) {
            message += " " + provisioningFailure.trim();
        }
        return new ParseWarning(randomId(), message);
    }

    @Override
    public boolean accept(Path path) {
        return path.endsWith("pyproject.toml");
    }

    @Override
    public Path sourcePathFromSourceText(Path prefix, String sourceCode) {
        return prefix.resolve("pyproject.toml");
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder extends Parser.Builder {

        Builder() {
            super(Toml.Document.class);
        }

        @Override
        public PyProjectTomlParser build() {
            return new PyProjectTomlParser();
        }

        @Override
        public String getDslName() {
            return "pyproject.toml";
        }
    }
}
