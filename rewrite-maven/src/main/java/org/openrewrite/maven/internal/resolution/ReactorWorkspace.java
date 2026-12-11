/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.maven.internal.resolution;

import org.jspecify.annotations.Nullable;
import org.apache.maven.model.Model;
import org.apache.maven.model.io.DefaultModelReader;
import org.apache.maven.model.io.DefaultModelWriter;
import org.apache.maven.model.io.ModelReader;
import org.apache.maven.model.resolution.WorkspaceModelResolver;
import org.apache.maven.repository.internal.MavenWorkspaceReader;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.repository.WorkspaceRepository;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.Parent;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.ResolvedPom;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.function.Function;

/**
 * Gives Maven the other poms in the same build, the reactor. A parent, BOM or module in the project is then read from
 * its current XML instead of a repository. {@link #bumpEpoch()} runs after the poms change, so caches keyed on
 * {@link #epoch()} never serve an old model.
 */
public class ReactorWorkspace implements MavenWorkspaceReader, WorkspaceModelResolver {

    private final Map<Path, Pom> projectPoms;
    private final Map<Pom, Path> pathByPom;
    private final Map<GroupArtifactVersion, Pom> projectPomsByGav;

    /**
     * The current XML of the pom at a path. It gives {@code null} for a pom with no XML, which
     * {@link PomToModelConverter} converts instead.
     */
    private final Function<Path, byte @Nullable []> pomXmlSource;

    private final ModelReader modelReader = new DefaultModelReader();
    private final Map<Path, Model> modelCache = new HashMap<>();

    private volatile int epoch;

    public ReactorWorkspace(Map<Path, Pom> projectPoms, Function<Path, byte @Nullable []> pomXmlSource) {
        this(projectPoms, pomXmlSource, 0);
    }

    /**
     * @param initialEpoch the starting {@link #epoch()}. A workspace made after a re-resolution continues the count,
     *                     so caches keyed on the epoch never serve a model from before the change.
     */
    public ReactorWorkspace(Map<Path, Pom> projectPoms, Function<Path, byte @Nullable []> pomXmlSource, int initialEpoch) {
        this.projectPoms = projectPoms;
        this.pomXmlSource = pomXmlSource;
        this.epoch = initialEpoch;
        this.pathByPom = new IdentityHashMap<>();
        for (Map.Entry<Path, Pom> entry : projectPoms.entrySet()) {
            pathByPom.put(entry.getValue(), entry.getKey());
        }
        this.projectPomsByGav = projectPomsByGav(projectPoms);
    }

    @Override
    public WorkspaceRepository getRepository() {
        // The key holds the epoch. After bumpEpoch, the resolver sees a new workspace and does not reuse old models.
        return new WorkspaceRepository("default", "reactor-" + epoch);
    }

    /** A count that goes up each time the poms change. Caches put it in their keys. */
    public int epoch() {
        return epoch;
    }

    /** Whether these coordinates match a pom in the reactor. */
    public boolean isReactorMember(@Nullable String groupId, @Nullable String artifactId, @Nullable String version) {
        return match(groupId, artifactId, version) != null;
    }

    /** The reactor {@link Pom} that matches these coordinates, or {@code null} when none does. */
    public @Nullable Pom findReactorPom(@Nullable String groupId, @Nullable String artifactId, @Nullable String version) {
        return match(groupId, artifactId, version);
    }

    /** Call when the poms change. It raises the epoch and drops cached models, so the next build reads the new XML. */
    public synchronized void bumpEpoch() {
        epoch++;
        modelCache.clear();
    }

    @Override
    public @Nullable File findArtifact(Artifact artifact) {
        // Modules are not built into jars while parsing, so only a pom that exists on disk is served here. Poms that
        // live only in memory are served by findModel and resolveRawModel.
        if (!"pom".equals(artifact.getExtension())) {
            return null;
        }
        Pom pom = match(artifact.getGroupId(), artifact.getArtifactId(), artifact.getVersion());
        if (pom == null) {
            return null;
        }
        Path path = pathByPom.get(pom);
        if (path == null) {
            return null;
        }
        File file = path.toFile();
        return file.isFile() ? file : null;
    }

    @Override
    public List<String> findVersions(Artifact artifact) {
        Set<String> versions = new LinkedHashSet<>();
        for (Map.Entry<GroupArtifactVersion, Pom> entry : projectPomsByGav.entrySet()) {
            GroupArtifactVersion gav = entry.getKey();
            if (Objects.equals(gav.getGroupId(), artifact.getGroupId()) &&
                Objects.equals(gav.getArtifactId(), artifact.getArtifactId()) &&
                gav.getVersion() != null) {
                versions.add(gav.getVersion());
            }
        }
        return new ArrayList<>(versions);
    }

    @Override
    public @Nullable Model findModel(Artifact artifact) {
        Pom pom = match(artifact.getGroupId(), artifact.getArtifactId(), artifact.getVersion());
        if (pom == null && !Objects.equals(artifact.getVersion(), artifact.getBaseVersion())) {
            pom = match(artifact.getGroupId(), artifact.getArtifactId(), artifact.getBaseVersion());
        }
        return pom == null ? null : readModel(pom);
    }

    @Override
    public @Nullable Model resolveRawModel(String groupId, String artifactId, String versionId) {
        Pom pom = match(groupId, artifactId, versionId);
        return pom == null ? null : readModel(pom);
    }

    @Override
    public @Nullable Model resolveEffectiveModel(String groupId, String artifactId, String versionId) {
        // Only raw models are served here. Returning null lets the model builder build the effective model itself.
        return null;
    }

    /**
     * The XML of the reactor pom with these coordinates, or {@code null} when none matches.
     * {@link PomCacheModelResolver} uses it for BOM imports, because Maven asks the workspace for an import only
     * through {@link #resolveEffectiveModel}, which returns null. A pom with no XML is converted and printed.
     */
    public byte @Nullable [] reactorPomXml(@Nullable String groupId, @Nullable String artifactId, @Nullable String version) {
        Pom pom = match(groupId, artifactId, version);
        if (pom == null) {
            return null;
        }
        Path path = pathByPom.get(pom);
        byte[] bytes = path == null ? null : pomXmlSource.apply(path);
        if (bytes != null) {
            return bytes;
        }
        try {
            return printModel(new PomToModelConverter().convert(pom));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Matches the interpolated coordinates first. Otherwise the raw group and artifact must match. The version must
     * then equal the pom's raw version, as written or with the pom's properties filled in.
     */
    private @Nullable Pom match(@Nullable String groupId, @Nullable String artifactId, @Nullable String version) {
        Pom exact = projectPomsByGav.get(new GroupArtifactVersion(groupId, artifactId, version));
        if (exact != null) {
            return exact;
        }
        for (Pom pom : projectPoms.values()) {
            if (!Objects.equals(pom.getGroupId(), groupId) || !Objects.equals(pom.getArtifactId(), artifactId)) {
                continue;
            }
            if (Objects.equals(pom.getVersion(), version)) {
                return pom;
            }
            if (version != null) {
                Map<String, String> mergedProperties = mergeProperties(getAncestryWithinProject(pom));
                String versionWithReplacements =
                        ResolvedPom.placeholderHelper.replacePlaceholders(version, mergedProperties::get);
                if (Objects.equals(pom.getVersion(), versionWithReplacements)) {
                    return pom;
                }
            }
        }
        return null;
    }

    private synchronized @Nullable Model readModel(Pom pom) {
        Path path = pathByPom.get(pom);
        if (path == null) {
            return null;
        }
        if (modelCache.containsKey(path)) {
            Model cached = modelCache.get(path);
            return cached == null ? null : cached.clone();
        }
        byte[] bytes = pomXmlSource.apply(path);
        Model model = null;
        try {
            if (bytes != null) {
                try (InputStream in = new ByteArrayInputStream(bytes)) {
                    model = modelReader.read(in, Collections.emptyMap());
                }
                // The model builder reads a workspace parent from model.getPomFile(), so the XML needs a real file.
                // The model cache writes it once per epoch.
                model.setPomFile(materialize(bytes));
            } else {
                // A Pom.builder() pom has no XML. Convert it, then print it to a file for the same reason.
                model = new PomToModelConverter().convert(pom);
                model.setPomFile(materialize(printModel(model)));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        // Hand out a clone, because the model builder changes the raw model it gets. A changed cached copy would send
        // the next resolution to the repository.
        modelCache.put(path, model);
        return model == null ? null : model.clone();
    }

    private static File materialize(byte[] bytes) throws IOException {
        File file = Files.createTempFile("rewrite-reactor-", ".pom.xml").toFile();
        file.deleteOnExit();
        Files.write(file.toPath(), bytes);
        return file;
    }

    private static byte[] printModel(Model model) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new DefaultModelWriter().write(out, Collections.emptyMap(), model);
        return out.toByteArray();
    }

    private Map<GroupArtifactVersion, Pom> projectPomsByGav(Map<Path, Pom> projectPoms) {
        Map<GroupArtifactVersion, Pom> result = new HashMap<>();
        for (Pom projectPom : projectPoms.values()) {
            Map<String, String> mergedProperties = mergeProperties(getAncestryWithinProject(projectPom));
            result.put(new GroupArtifactVersion(
                    ResolvedPom.placeholderHelper.replacePlaceholders(projectPom.getGroupId(), mergedProperties::get),
                    ResolvedPom.placeholderHelper.replacePlaceholders(projectPom.getArtifactId(), mergedProperties::get),
                    ResolvedPom.placeholderHelper.replacePlaceholders(projectPom.getVersion(), mergedProperties::get)
            ), projectPom);
        }
        return result;
    }

    private Map<String, String> mergeProperties(List<Pom> pomAncestry) {
        Map<String, String> mergedProperties = new HashMap<>();
        for (Pom pom : pomAncestry) {
            for (Map.Entry<String, String> property : pom.getProperties().entrySet()) {
                mergedProperties.putIfAbsent(property.getKey(), Objects.toString(property.getValue(), ""));
            }
        }
        return mergedProperties;
    }

    private List<Pom> getAncestryWithinProject(Pom projectPom) {
        Pom parentPom = getParentWithinProject(projectPom);
        if (parentPom == null) {
            return Collections.singletonList(projectPom);
        }
        List<Pom> ancestry = new ArrayList<>();
        ancestry.add(projectPom);
        ancestry.addAll(getAncestryWithinProject(parentPom));
        return ancestry;
    }

    private @Nullable Pom getParentWithinProject(Pom projectPom) {
        Parent parent = projectPom.getParent();
        if (parent == null || projectPom.getSourcePath() == null) {
            return null;
        }
        String relativePath = parent.getRelativePath();
        // An explicit empty <relativePath/> means "do not look for the parent locally".
        if (relativePath != null && relativePath.isEmpty()) {
            return null;
        }
        if (relativePath == null) {
            relativePath = "../pom.xml";
        }
        Path resolvedRelativePath = relativePath(relativePath);
        if (resolvedRelativePath == null) {
            return null;
        }
        if (!relativePath.endsWith(".xml")) {
            resolvedRelativePath = resolvedRelativePath.resolve("pom.xml");
        }
        Path parentPath = projectPom.getSourcePath().resolve("..").resolve(resolvedRelativePath).normalize();
        Pom parentPom = projectPoms.get(parentPath);
        return parentPom != null &&
               parentPom.getGav().getGroupId().equals(parent.getGav().getGroupId()) &&
               parentPom.getGav().getArtifactId().equals(parent.getGav().getArtifactId()) ? parentPom : null;
    }

    // A relativePath that Maven rejects, or that this file system can't read as a path, can't point to a project pom
    private static @Nullable Path relativePath(String relativePath) {
        if (Parent.hasIllegalRelativePathCharacter(relativePath)) {
            return null;
        }
        try {
            return Paths.get(relativePath);
        } catch (InvalidPathException e) {
            return null;
        }
    }
}
