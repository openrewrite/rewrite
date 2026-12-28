/*
 * Copyright 2022 the original author or authors.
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
package org.openrewrite.maven;

import org.openrewrite.ExecutionContext;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.marker.JavaSourceSet;
import org.openrewrite.marker.BuildTool;
import org.openrewrite.maven.internal.MavenParsingException;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.internal.ParentInference;
import org.openrewrite.maven.internal.MissingDependencyPoms;
import org.openrewrite.maven.internal.PomXmlRegistry;
import org.openrewrite.maven.internal.RawPom;
import org.openrewrite.maven.tree.*;
import org.openrewrite.xml.tree.Xml;

import java.io.ByteArrayInputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;

import static java.util.Collections.emptyList;

public class UpdateMavenModel<P> extends MavenVisitor<P> {

    @Override
    public Xml visitDocument(Xml.Document document, P p) {
        if (!(p instanceof ExecutionContext)) {
            throw new IllegalArgumentException("UpdateMavenModel must be provided an ExecutionContext");
        }
        ExecutionContext ctx = (ExecutionContext) p;

        MavenResolutionResult originalResolutionResult = getResolutionResult();
        MavenResolutionResult resolutionResult = refreshParentChain(ctx, originalResolutionResult, new HashSet<>());
        Pom beforeEdit = resolutionResult.getPom().getRequested();
        Map<Path, Pom> projectPoms = resolutionResult.getProjectPoms();
        byte[] xmlBytes;

        // Re-parse the edited document so every Pom field (dependencies, dependencyManagement, profiles,
        // GAV, packaging, modules, properties, etc.) stays in lockstep with the XML that Maven's model builder reads.
        Pom requested;
        try {
            if (beforeEdit.getSourcePath() != null && ParentInference.isNeeded(document)) {
                xmlBytes = ParentInference.writeOut(document, beforeEdit.getSourcePath(), projectPoms)
                        .printAll().getBytes(StandardCharsets.UTF_8);
                requested = ParentInference.toPom(xmlBytes, beforeEdit.getSourcePath(), beforeEdit.getRepository());
            } else {
                xmlBytes = document.printAll().getBytes(StandardCharsets.UTF_8);
                requested = RawPom.parse(new ByteArrayInputStream(xmlBytes), null)
                        .toPom(beforeEdit.getSourcePath(), beforeEdit.getRepository());
            }
        } catch (MavenParsingException | UncheckedIOException e) {
            // A recipe can leave the pom invalid between two edits. Keep the old model until valid again.
            return document;
        }
        // for backwards compatibility with ASTs that were serialized before userProperties was added
        //noinspection ConstantValue
        if (resolutionResult.getUserProperties() != null && !resolutionResult.getUserProperties().isEmpty()) {
            Map<String, String> mergedProperties = new LinkedHashMap<>(requested.getProperties());
            mergedProperties.putAll(resolutionResult.getUserProperties());
            requested = requested.withProperties(mergedProperties);
        }
        if (requested.equals(beforeEdit)) {
            requested = beforeEdit;
        }

        Path sourcePath = requested.getSourcePath();
        if (sourcePath != null) {
            projectPoms.put(sourcePath, requested);
        }
        // Resolution reads the edited document's bytes. Bumping the epoch clears the cached models, so they are
        // built again from the new bytes.
        Runnable rollbackEdit = PomXmlRegistry.replace(ctx, beforeEdit, requested, xmlBytes);
        Runnable rollbackResolved = null;
        PomXmlRegistry.setInjectedProperties(ctx, resolutionResult.getUserProperties());
        PomXmlRegistry.bumpEpoch(ctx);
        MavenPomDownloader downloader = downloader(ctx, projectPoms);
        Set<MavenResolutionResult> fresh = Collections.newSetFromMap(new IdentityHashMap<>());
        MavenResolutionResult withPom;
        try {
            ResolvedPom pom = withMavenVersion(resolutionResult.getPom().withRequested(requested), document);
            withPom = resolvePom(ctx, resolutionResult.withPom(pom), projectPoms, downloader, fresh);
            Pom resolvedRequested = withPom.getPom().getRequested();
            if (!resolvedRequested.equals(requested)) {
                rollbackResolved = PomXmlRegistry.replace(ctx, requested, resolvedRequested, xmlBytes);
            }
        } catch (MavenDownloadingExceptions e) {
            rollbackEdit.run();
            PomXmlRegistry.bumpEpoch(ctx);
            return e.warn(document);
        } catch (MavenParsingException e) {
            // A recipe can leave the pom invalid between two edits, such as renaming a managed version before its
            // dependency. Keep the old model until a later edit makes the pom valid again.
            rollbackEdit.run();
            PomXmlRegistry.bumpEpoch(ctx);
            return document;
        }
        MavenResolutionResult updated;
        try {
            updated = withPom.resolveDependencies(downloader, ctx);
        } catch (MavenDownloadingExceptions e) {
            // The pom itself resolved, so the recipes that run next see its new properties, managed versions and
            // dependencies, rather than a model of the pom before this change.
            // A direct dependency without a version is often a step between edits, such as before a later edit adds
            // the managed version to a parent. It gets no warning.
            MavenResolutionResult partial = withCollected(withPom, e);
            relinkModules(partial, fresh);
            MavenExecutionContextView.view(ctx).updateResolutionResult(originalResolutionResult, partial);
            markDirtyForAmbiguityRecipes(ctx, document, partial);
            Xml.Document warned = onlyMissingVersions(e) ? document : e.warn(document);
            return warned.withMarkers(warned.getMarkers().computeByType(resolutionResult,
                    (original, ignored) -> partial));
        } catch (MavenParsingException e) {
            if (rollbackResolved != null) {
                rollbackResolved.run();
            }
            rollbackEdit.run();
            PomXmlRegistry.bumpEpoch(ctx);
            return document;
        }
        relinkModules(updated, fresh);
        MavenExecutionContextView.view(ctx).updateResolutionResult(originalResolutionResult, updated);
        markDirtyForAmbiguityRecipes(ctx, document, updated);
        Xml.Document warned = MissingDependencyPoms.warn(ctx, document);
        return warned.withMarkers(warned.getMarkers().computeByType(resolutionResult,
                (original, ignored) -> updated));
    }

    private static MavenResolutionResult refreshParentChain(ExecutionContext ctx, MavenResolutionResult current, Set<UUID> visited) {
        if (!visited.add(current.getId())) {
            return current;
        }
        MavenResolutionResult parent = current.getParent();
        if (parent == null) {
            return current;
        }
        MavenResolutionResult latestParent = MavenExecutionContextView.view(ctx).getResolutionResult(parent);
        MavenResolutionResult refreshedParent = refreshParentChain(ctx, latestParent, visited);
        return refreshedParent == parent ? current : current.withParent(refreshedParent);
    }

    private static void relinkModules(MavenResolutionResult parent, Set<MavenResolutionResult> fresh) {
        for (MavenResolutionResult module : parent.getModules()) {
            if (fresh.contains(module)) {
                module.unsafeSetParent(parent);
                relinkModules(module, fresh);
            }
        }
    }

    /**
     * Record that this pom's project — and every aggregated child module's project — has had its
     * resolved dependency set rewritten. Ambiguity-sensitive consumer recipes
     * ({@code OrderImports}, {@code ChangePackage}, {@code ChangeType}) read this registry and fall
     * back to the safe path when their {@code JavaSourceSet} classpath snapshot may be stale.
     */
    private void markDirtyForAmbiguityRecipes(ExecutionContext ctx, Xml.Document document, MavenResolutionResult updated) {
        JavaSourceSet.markDirty(ctx, document);
        markModulesRecursive(ctx, updated);
    }

    private static void markModulesRecursive(ExecutionContext ctx, MavenResolutionResult result) {
        for (MavenResolutionResult module : result.getModules()) {
            String moduleName = module.getPom().getRequested().getName();
            if (moduleName == null || moduleName.isEmpty()) {
                moduleName = module.getPom().getArtifactId();
            }
            if (moduleName != null && !moduleName.isEmpty()) {
                JavaSourceSet.markDirty(ctx, moduleName);
            }
            markModulesRecursive(ctx, module);
        }
    }

    /**
     * Gives the model the dependencies that the pom asks for now, though some of them could not be downloaded.
     */
    private static MavenResolutionResult withCollected(MavenResolutionResult result, MavenDownloadingExceptions e) {
        Set<GroupArtifact> failed = new HashSet<>();
        for (MavenDownloadingException exception : e.getExceptions()) {
            failed.add(new GroupArtifact(exception.getRoot().getGroupId(), exception.getRoot().getArtifactId()));
        }
        Map<Scope, List<ResolvedDependency>> dependencies = new LinkedHashMap<>(result.getDependencies());
        e.getCollected().forEach((scope, collected) -> dependencies.merge(scope, collected,
                (last, now) -> keepFailed(result.getPom(), scope, failed, last, now)));
        return result.withDependencies(dependencies);
    }

    /**
     * A direct dependency that failed keeps what it last resolved to, unless the pom now asks for another version of
     * it or excludes something else from it.
     */
    private static List<ResolvedDependency> keepFailed(ResolvedPom pom, Scope scope, Set<GroupArtifact> failed,
                                                       List<ResolvedDependency> last, List<ResolvedDependency> now) {
        // A failure of the pom itself doesn't tell which dependency it came from, so it could be any of them
        boolean anyFailed = failed.contains(new GroupArtifact(pom.getGroupId(), pom.getArtifactId()));
        Map<GroupArtifactClassifierType, ResolvedDependency> merged = new LinkedHashMap<>();
        for (ResolvedDependency d : now) {
            if (d.isDirect()) {
                merged.put(key(d), d);
            }
        }
        boolean kept = false;
        for (ResolvedDependency d : last) {
            if (!d.isDirect() || !anyFailed && !failed.contains(new GroupArtifact(d.getGroupId(), d.getArtifactId()))) {
                continue;
            }
            ResolvedDependency collected = merged.get(key(d));
            if (collected == null ? isRequested(pom, scope, d) :
                    d.getVersion().equals(collected.getVersion()) && exclusions(d).equals(exclusions(collected))) {
                merged.put(key(d), collected == null ? d : d.withRequested(collected.getRequested()));
                kept = true;
            }
        }
        if (!kept) {
            return now;
        }
        // Add the transitive dependencies. As in Maven, the nearest one wins.
        Set<ResolvedDependency> inScope = new HashSet<>(last);
        inScope.addAll(now);
        Queue<ResolvedDependency> queue = new ArrayDeque<>(merged.values());
        while (!queue.isEmpty()) {
            for (ResolvedDependency d : queue.remove().getDependencies()) {
                if (inScope.contains(d) && merged.putIfAbsent(key(d), d) == null) {
                    queue.add(d);
                }
            }
        }
        return new ArrayList<>(merged.values());
    }

    private static boolean isRequested(ResolvedPom pom, Scope scope, ResolvedDependency dependency) {
        for (Dependency requested : pom.getRequestedDependencies()) {
            if (dependency.getGroupId().equals(pom.getValue(requested.getGroupId())) &&
                    dependency.getArtifactId().equals(pom.getValue(requested.getArtifactId())) &&
                    Scope.fromName(pom.getValue(requested.getScope())).isDirectlyIncludedIn(scope)) {
                return true;
            }
        }
        return false;
    }

    private static List<GroupArtifact> exclusions(ResolvedDependency d) {
        List<GroupArtifact> exclusions = d.getRequested().getExclusions();
        return exclusions == null ? emptyList() : exclusions;
    }

    private static GroupArtifactClassifierType key(ResolvedDependency d) {
        return new GroupArtifactClassifierType(d.getGroupId(), d.getArtifactId(), d.getClassifier(), d.getType());
    }

    // True when every failure is for a direct dependency that has no version
    private static boolean onlyMissingVersions(MavenDownloadingExceptions e) {
        for (MavenDownloadingException exception : e.getExceptions()) {
            if (exception.getFailedOn().getVersion() != null) {
                return false;
            }
        }
        return !e.getExceptions().isEmpty();
    }

    // A Maven BuildTool marker names the Maven version that builds the project. UpdateMavenWrapper keeps it current.
    private static ResolvedPom withMavenVersion(ResolvedPom pom, Xml.Document document) {
        return document.getMarkers().findFirst(BuildTool.class)
                .filter(buildTool -> buildTool.getType() == BuildTool.Type.Maven)
                .map(buildTool -> pom.withMavenVersion(buildTool.getVersion()))
                .orElse(pom);
    }

    private MavenPomDownloader downloader(ExecutionContext ctx, Map<Path, Pom> projectPoms) {
        return new MavenPomDownloader(projectPoms, ctx,
                MavenExecutionContextView.view(ctx).effectiveSettings(getResolutionResult()),
                getResolutionResult().getActiveProfiles());
    }

    private MavenResolutionResult updateResult(ExecutionContext ctx, MavenResolutionResult resolutionResult,
                                               Map<Path, Pom> projectPoms, Set<MavenResolutionResult> fresh) throws MavenDownloadingExceptions {
        MavenPomDownloader downloader = downloader(ctx, projectPoms);
        MavenResolutionResult resolved = resolvePom(ctx, resolutionResult, projectPoms, downloader, fresh);
        try {
            resolved = resolved.resolveDependencies(downloader, ctx);
        } catch (MavenDownloadingExceptions e) {
            // The module still inherits its parent's new properties, managed versions and dependencies, such as when
            // the parent stopped managing the version of one of the module's own dependencies.
            resolved = withCollected(resolved, e);
        }
        fresh.add(resolved);
        return resolved;
    }

    /**
     * Resolves the pom and re-resolves its modules, but not its own dependencies.
     */
    private MavenResolutionResult resolvePom(ExecutionContext ctx, MavenResolutionResult resolutionResult, Map<Path, Pom> projectPoms,
                                             MavenPomDownloader downloader, Set<MavenResolutionResult> fresh) throws MavenDownloadingExceptions {
        try {
            ResolvedPom resolved = resolutionResult.getPom().resolve(ctx, downloader);
            return resolutionResult
                    .withPom(resolved)
                    // Re-resolve modules best-effort: a module that is transiently unresolvable mid-recipe keeps
                    // its previous resolution rather than discarding this pom's own valid update.
                    .withModules(ListUtils.map(resolutionResult.getModules(), module -> {
                        MavenResolutionResult currentModule = MavenExecutionContextView.view(ctx).getResolutionResult(module);
                        Pom before = currentModule.getPom().getRequested();
                        Pom requested = ParentInference.follow(before, resolved.getRequested());
                        Runnable rollback = requested == before ? null :
                                replaceModule(ctx, before, requested, resolved.getRequested(), projectPoms);
                        try {
                            return updateResult(ctx, currentModule.withPom(currentModule.getPom()
                                    .withRequested(requested)
                                    .withMavenVersion(resolved.getMavenVersion())), projectPoms, fresh);
                        } catch (MavenDownloadingExceptions | MavenParsingException e) {
                            if (rollback != null) {
                                rollback.run();
                            }
                            return currentModule;
                        }
                    }));
        } catch (MavenDownloadingException e) {
            throw MavenDownloadingExceptions.append(null, e);
        }
    }

    private static Runnable replaceModule(ExecutionContext ctx, Pom before, Pom requested, Pom parent, Map<Path, Pom> projectPoms) {
        byte[] xml = PomXmlRegistry.get(ctx, before);
        if (requested.getSourcePath() != null) {
            projectPoms.put(requested.getSourcePath(), requested);
        }
        return PomXmlRegistry.replace(ctx, before, requested, xml == null ? null : ParentInference.follow(xml, parent));
    }
}
