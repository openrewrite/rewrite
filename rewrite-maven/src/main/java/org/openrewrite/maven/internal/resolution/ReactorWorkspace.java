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

import lombok.Getter;
import org.jspecify.annotations.Nullable;
import org.apache.maven.artifact.versioning.ArtifactVersion;
import org.apache.maven.artifact.versioning.DefaultArtifactVersion;
import org.apache.maven.artifact.versioning.InvalidVersionSpecificationException;
import org.apache.maven.artifact.versioning.VersionRange;
import org.apache.maven.model.InputSource;
import org.apache.maven.model.Model;
import org.apache.maven.model.io.DefaultModelReader;
import org.apache.maven.model.io.DefaultModelWriter;
import org.apache.maven.model.io.ModelReader;
import org.apache.maven.model.resolution.WorkspaceModelResolver;
import org.apache.maven.repository.internal.MavenWorkspaceReader;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.repository.WorkspaceRepository;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.tree.GroupArtifact;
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
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Gives Maven the other poms in the same build, the reactor. A parent, BOM or module in the project is then read from
 * its current XML instead of a repository. {@link #bumpEpoch()} runs after the poms change, so caches keyed on
 * {@code epoch} never serve an old model.
 */
public class ReactorWorkspace implements MavenWorkspaceReader, WorkspaceModelResolver {

    @Getter
    private final Map<Path, Pom> projectPoms;
    private final Map<Pom, Path> pathByPom;
    private final Map<GroupArtifactVersion, Pom> projectPomsByGav;

    /**
     * The XML printed from a reactor pom. It gives {@code null} for a pom with no XML, which
     * {@link PomToModelConverter} converts instead. It takes the pom a lookup matched, so the XML read always agrees
     * with the pom that lookups such as {@link #findReactorPom} return.
     */
    private final Function<Pom, byte @Nullable []> pomXmlSource;

    private final ModelReader modelReader = new DefaultModelReader();
    private final Map<Path, Model> modelCache = new HashMap<>();

    /** Each reactor pom a lookup has matched, by its path. */
    private final Map<Path, Pom> served = new ConcurrentHashMap<>();

    /** Coordinates that missed this workspace, so a cache hit is rejected if another workspace has them. */
    private final Set<GroupArtifactVersion> missed = ConcurrentHashMap.newKeySet();

    /** Group/artifact pairs queried via {@link #findVersions(Artifact)}. */
    private final Set<GroupArtifact> versionLookups = ConcurrentHashMap.newKeySet();

    /** A count that goes up each time the poms change. Caches put it in their keys. */
    @Getter
    private volatile int epoch;

    public ReactorWorkspace(Map<Path, Pom> projectPoms, Function<Pom, byte @Nullable []> pomXmlSource) {
        this(projectPoms, pomXmlSource, 0);
    }

    /**
     * @param initialEpoch the starting {@code epoch}. A workspace made after a re-resolution continues the count, so
     * caches keyed on the epoch never serve a model from before the change.
     */
    public ReactorWorkspace(Map<Path, Pom> projectPoms, Function<Pom, byte @Nullable []> pomXmlSource, int initialEpoch) {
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

    /** Whether these coordinates match a pom in the reactor. */
    public boolean isReactorMember(@Nullable String groupId, @Nullable String artifactId, @Nullable String version) {
        return match(groupId, artifactId, version) != null;
    }

    /** The reactor {@link Pom} that matches these coordinates, or {@code null} when none does. */
    public @Nullable Pom findReactorPom(@Nullable String groupId, @Nullable String artifactId, @Nullable String version) {
        Pom pom = match(groupId, artifactId, version);
        if (pom == null && groupId != null && artifactId != null && version != null) {
            pom = serve(matchRange(groupId, artifactId, version));
        }
        return pom;
    }

    /** Call when the poms change. It raises the epoch and drops cached models, so the next build reads the new XML. */
    public synchronized void bumpEpoch() {
        epoch++;
        modelCache.clear();
    }

    /**
     * Frees the cached models and deletes the files they were read from. Call it only once no build uses this
     * workspace. {@link #servedSamePoms} does not need them.
     */
    public synchronized void releaseModels() {
        for (Model model : modelCache.values()) {
            if (model.getPomFile() != null) {
                //noinspection ResultOfMethodCallIgnored
                model.getPomFile().delete();
            }
        }
        modelCache.clear();
    }

    /**
     * Whether {@code otherProjectPoms} would answer every reactor lookup this workspace performed identically —
     * matching the same pom at every served path, and still missing every coordinate that missed here.
     */
    public boolean servedSamePoms(Map<Path, Pom> otherProjectPoms) {
        for (Map.Entry<Path, Pom> entry : served.entrySet()) {
            Pom current = otherProjectPoms.get(entry.getKey());
            if (current != entry.getValue() && !entry.getValue().equals(current)) {
                return false;
            }
        }
        if ((!missed.isEmpty() || !versionLookups.isEmpty()) &&
                otherProjectPoms != this.projectPoms && !otherProjectPoms.equals(this.projectPoms)) {
            ReactorWorkspace probe = new ReactorWorkspace(otherProjectPoms, p -> null, epoch);
            if (!otherProjectPoms.isEmpty()) {
                for (GroupArtifactVersion gav : missed) {
                    if (probe.findMatch(gav.getGroupId(), gav.getArtifactId(), gav.getVersion()) != null ||
                            (gav.getGroupId() != null && gav.getArtifactId() != null && gav.getVersion() != null &&
                                    probe.matchRange(gav.getGroupId(), gav.getArtifactId(), gav.getVersion()) != null)) {
                        return false;
                    }
                }
            }
            for (GroupArtifact ga : versionLookups) {
                if (!versionsFor(ga.getGroupId(), ga.getArtifactId())
                        .equals(probe.versionsFor(ga.getGroupId(), ga.getArtifactId()))) {
                    return false;
                }
            }
        }
        return true;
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
        versionLookups.add(new GroupArtifact(artifact.getGroupId(), artifact.getArtifactId()));
        return new ArrayList<>(versionsFor(artifact.getGroupId(), artifact.getArtifactId()));
    }

    private Set<String> versionsFor(@Nullable String groupId, @Nullable String artifactId) {
        Set<String> versions = new LinkedHashSet<>();
        for (Map.Entry<GroupArtifactVersion, Pom> entry : projectPomsByGav.entrySet()) {
            GroupArtifactVersion gav = entry.getKey();
            if (Objects.equals(gav.getGroupId(), groupId) &&
                Objects.equals(gav.getArtifactId(), artifactId) &&
                gav.getVersion() != null) {
                versions.add(gav.getVersion());
            }
        }
        return versions;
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
        if (pom == null) {
            pom = serve(matchRange(groupId, artifactId, versionId));
        }
        return pom == null ? null : readModel(pom);
    }

    /**
     * The highest reactor pom whose version is in a requested range. Maven's
     * {@code DefaultModelBuilder#readParentLocally} accepts a local parent whose version is in the range, and checks
     * the version again itself.
     */
    private @Nullable Pom matchRange(String groupId, String artifactId, String versionId) {
        VersionRange range;
        try {
            range = VersionRange.createFromVersionSpec(versionId);
        } catch (InvalidVersionSpecificationException e) {
            return null;
        }
        if (range == null || !range.hasRestrictions()) {
            return null;
        }
        Pom highest = null;
        ArtifactVersion highestVersion = null;
        for (Map.Entry<GroupArtifactVersion, Pom> entry : projectPomsByGav.entrySet()) {
            GroupArtifactVersion gav = entry.getKey();
            if (!groupId.equals(gav.getGroupId()) || !artifactId.equals(gav.getArtifactId()) ||
                gav.getVersion() == null) {
                continue;
            }
            ArtifactVersion version = new DefaultArtifactVersion(gav.getVersion());
            if (range.containsVersion(version) && (highestVersion == null || version.compareTo(highestVersion) > 0)) {
                highest = entry.getValue();
                highestVersion = version;
            }
        }
        return highest;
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
        byte[] bytes = pomXmlSource.apply(pom);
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
        Pom matched = serve(findMatch(groupId, artifactId, version));
        if (matched == null && artifactId != null) {
            missed.add(new GroupArtifactVersion(groupId, artifactId, version));
        }
        return matched;
    }

    private @Nullable Pom serve(@Nullable Pom pom) {
        if (pom != null) {
            Path path = pathByPom.get(pom);
            if (path != null) {
                served.put(path, pom);
            }
        }
        return pom;
    }

    private @Nullable Pom findMatch(@Nullable String groupId, @Nullable String artifactId, @Nullable String version) {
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
        byte[] bytes = pomXmlSource.apply(pom);
        Model model = null;
        try {
            if (bytes != null) {
                // Track input locations, as Maven does for the models it reads, so that EffectivePomMapper can
                // trace an entry a child inherits back to its declaration in this pom.
                InputSource source = new InputSource();
                try (InputStream in = new ByteArrayInputStream(bytes)) {
                    model = modelReader.read(in, Collections.singletonMap(ModelReader.INPUT_SOURCE, source));
                }
                source.setModelId(EffectivePomMapper.rawId(model));
                source.setLocation(path.toString());
                // The model builder reads a workspace parent from model.getPomFile(), so the XML needs a real file.
                // The model cache writes it once per workspace and epoch.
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
        return MavenPomDownloader.findLocalParent(projectPoms, projectPom.getSourcePath(), parent.getRelativePath(),
                parent.getGroupId(), parent.getArtifactId());
    }
}
