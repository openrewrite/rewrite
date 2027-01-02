/*
 * Copyright 2020 the original author or authors.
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

import lombok.RequiredArgsConstructor;
import org.intellij.lang.annotations.Language;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.internal.ParentInference;
import org.openrewrite.maven.internal.RawPom;
import org.openrewrite.maven.internal.PomXmlRegistry;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.Parent;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.ResolvedPom;
import org.openrewrite.tree.ParseError;
import org.openrewrite.xml.XmlParser;
import org.openrewrite.xml.tree.Xml;

import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

import static java.util.Collections.*;
import static java.util.stream.Collectors.toList;
import static org.openrewrite.Tree.randomId;

@RequiredArgsConstructor
public class MavenParser implements Parser {

    private final Collection<String> activeProfiles;
    private final Map<String, String> properties;
    private final boolean skipDependencyResolution;
    private final @Nullable String mavenVersion;

    /**
     * Kept for callers compiled before {@code mavenVersion} was added. Poms resolve as they do in Maven 3.9.
     */
    public MavenParser(Collection<String> activeProfiles, Map<String, String> properties,
                       boolean skipDependencyResolution) {
        this(activeProfiles, properties, skipDependencyResolution, null);
    }

    @Override
    public Stream<SourceFile> parse(@Language("xml") String... sources) {
        return parse(new InMemoryExecutionContext(), sources);
    }

    @Override
    public Stream<SourceFile> parse(ExecutionContext ctx, @Language("xml") String... sources) {
        return Parser.super.parse(ctx, sources);
    }

    private static class MavenXmlParser extends XmlParser {
        @Override
        public boolean accept(Path path) {
            return super.accept(path) || path.toString().endsWith(".pom");
        }
    }

    @Override
    public Stream<SourceFile> parseInputs(Iterable<Input> sources, @Nullable Path relativeTo,
                                          ExecutionContext ctx) {
        List<SourceFile> parsed = new ArrayList<>();

        Map<Xml.Document, Pom> projectPoms = new LinkedHashMap<>();
        Map<Path, Pom> projectPomsByPath = new HashMap<>();
        Map<Xml.Document, Input> inferred = new LinkedHashMap<>();
        for (Input source : sources) {
            Path pomPath = source.getRelativePath(relativeTo);
            try {
                RawPom rawPom = RawPom.parse(source.getSource(ctx), null);

                SourceFile sourceFile = new MavenXmlParser()
                        .parseInputs(singletonList(source), relativeTo, ctx)
                        .iterator().next();

                if (sourceFile instanceof Xml.Document) {
                    Xml.Document xml = (Xml.Document) sourceFile;
                    if (ParentInference.isNeeded(xml)) {
                        // Holds its place until the parent is known
                        projectPoms.put(xml, null);
                        inferred.put(xml, source);
                        continue;
                    }

                    Pom pom = withInjectedProperties(rawPom.toPom(pomPath, null));
                    projectPoms.put(xml, pom);
                    projectPomsByPath.put(pomPath, pom);
                    // Resolution reads this pom from the bytes of its printed document.
                    PomXmlRegistry.put(ctx, pom, xml.printAll().getBytes(StandardCharsets.UTF_8));
                } else {
                    parsed.add(sourceFile);
                }
            } catch (Throwable t) {
                ctx.getOnError().accept(t);
                parsed.add(ParseError.build(this, source, relativeTo, ctx, t));
            }
        }

        while (!inferred.isEmpty()) {
            // A parent can have an inferred parent itself, so start with one whose parent is known
            Xml.Document xml = inferred.keySet().stream()
                    .filter(it -> ParentInference.findParent(it, it.getSourcePath(), projectPomsByPath) != null)
                    .findFirst()
                    .orElseGet(() -> inferred.keySet().iterator().next());
            Input source = inferred.remove(xml);
            try {
                byte[] xmlBytes = ParentInference.writeOut(xml, xml.getSourcePath(), projectPomsByPath)
                        .printAll().getBytes(StandardCharsets.UTF_8);
                Pom pom = withInjectedProperties(ParentInference.toPom(xmlBytes, xml.getSourcePath(), null));
                projectPoms.put(xml, pom);
                projectPomsByPath.put(xml.getSourcePath(), pom);
                PomXmlRegistry.put(ctx, pom, xmlBytes);
            } catch (Throwable t) {
                projectPoms.remove(xml);
                ctx.getOnError().accept(t);
                parsed.add(ParseError.build(this, source, relativeTo, ctx, t));
            }
        }

        MavenPomDownloader downloader = new MavenPomDownloader(projectPomsByPath, ctx);
        PomXmlRegistry.setInjectedProperties(ctx, properties);
        PomXmlRegistry.setProjectRoot(ctx, relativeTo);

        MavenExecutionContextView mavenCtx = MavenExecutionContextView.view(ctx);
        MavenSettings sanitizedSettings = mavenCtx.getSettings() == null ? null : mavenCtx.getSettings()
                .withServers(null);
        List<String> effectivelyActiveProfiles = Stream.concat(mavenCtx.getActiveProfiles().stream(), activeProfiles.stream()).collect(toList());

        for (Map.Entry<Xml.Document, Pom> docToPom : projectPoms.entrySet()) {
            try {
                ResolvedPom resolvedPom = docToPom.getValue()
                        .resolve(effectivelyActiveProfiles, mavenVersion, downloader, ctx);
                // The resolved pom also lists profiles that a <file> activation turned on.
                // Store them all so re-resolution keeps them.
                List<String> modelActiveProfiles = new ArrayList<>();
                resolvedPom.getActiveProfiles().forEach(modelActiveProfiles::add);
                MavenResolutionResult model = new MavenResolutionResult(randomId(),
                        null,
                        resolvedPom,
                        emptyList(),
                        null,
                        emptyMap(),
                        sanitizedSettings,
                        modelActiveProfiles,
                        properties);
                if (!skipDependencyResolution) {
                    model = model.resolveDependencies(downloader, ctx);
                }
                parsed.add(docToPom.getKey().withMarkers(docToPom.getKey().getMarkers().compute(model, (old, n) -> n)));
            } catch (MavenDownloadingExceptions e) {
                Xml.Document doc = docToPom.getKey();
                if (e.getPartialResult() != null) {
                    // Keep the model with every scope that resolved. The failure is reported below.
                    doc = doc.withMarkers(doc.getMarkers().compute(e.getPartialResult(), (old, n) -> n));
                }
                if (e.getExceptions().size() == 1) {
                    // If there is only a single MavenDownloadingException, report just that as no additional debugging value is gleaned from its wrapper
                    MavenDownloadingException e2 = e.getExceptions().get(0);
                    String message = e2.warn(doc).printAll(); // Shows any underlying MavenDownloadingException
                    parsed.add(doc.withMarkers(doc.getMarkers().add(ParseExceptionResult.build(this, e2, message))));
                    ctx.getOnError().accept(e2);
                } else {
                    String message = e.warn(doc).printAll(); // Shows any underlying MavenDownloadingException
                    parsed.add(doc.withMarkers(doc.getMarkers().add(ParseExceptionResult.build(this, e, message))));
                    ctx.getOnError().accept(e);
                }
            } catch (MavenDownloadingException e) {
                String message = e.warn(docToPom.getKey()).printAll(); // Shows any underlying MavenDownloadingException
                parsed.add(docToPom.getKey().withMarkers(docToPom.getKey().getMarkers().add(ParseExceptionResult.build(this, e, message))));
                ctx.getOnError().accept(e);
            } catch (UncheckedIOException e) {
                parsed.add(docToPom.getKey().withMarkers(docToPom.getKey().getMarkers().add(ParseExceptionResult.build(this, e))));
                ctx.getOnError().accept(e);
            }
        }

        for (int i = 0; i < parsed.size(); i++) {
            SourceFile maven = parsed.get(i);
            Optional<MavenResolutionResult> maybeResolutionResult = maven.getMarkers().findFirst(MavenResolutionResult.class);
            if (!maybeResolutionResult.isPresent()) {
                continue;
            }
            MavenResolutionResult resolutionResult = maybeResolutionResult.get();
            List<MavenResolutionResult> modules = new ArrayList<>(0);
            for (SourceFile possibleModule : parsed) {
                if (possibleModule == maven) {
                    continue;
                }
                Optional<MavenResolutionResult> maybeModuleResolutionResult = possibleModule.getMarkers().findFirst(MavenResolutionResult.class);
                if (!maybeModuleResolutionResult.isPresent()) {
                    continue;
                }
                MavenResolutionResult moduleResolutionResult = maybeModuleResolutionResult.get();
                Parent parent = moduleResolutionResult.getPom().getRequested().getParent();
                if (parent != null &&
                    resolutionResult.getPom().getGroupId().equals(resolutionResult.getPom().getValue(parent.getGroupId())) &&
                    resolutionResult.getPom().getArtifactId().equals(resolutionResult.getPom().getValue(parent.getArtifactId())) &&
                    Objects.equals(resolutionResult.getPom().getValue(resolutionResult.getPom().getVersion()), resolutionResult.getPom().getValue(parent.getVersion()))) {
                    moduleResolutionResult.unsafeSetParent(resolutionResult);
                    modules.add(moduleResolutionResult);
                }
            }

            if (!modules.isEmpty()) {
                resolutionResult.unsafeSetModules(modules);
            }
        }

        return parsed.stream();
    }

    private Pom withInjectedProperties(Pom pom) {
        if (pom.getProperties().isEmpty()) {
            pom = pom.withProperties(new LinkedHashMap<>());
        }
        pom.getProperties().putAll(properties);
        return pom;
    }

    @Override
    public boolean accept(Path path) {
        return "pom.xml".equals(path.toString()) || path.toString().endsWith(".pom");
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder extends Parser.Builder {
        private final Collection<String> activeProfiles = new HashSet<>();
        private final Map<String, String> properties = new HashMap<>();
        private boolean skipDependencyResolution;
        private @Nullable String mavenVersion;

        public Builder() {
            super(Xml.Document.class);
        }

        public Builder skipDependencyResolution(boolean skip) {
            skipDependencyResolution = skip;
            return this;
        }

        /**
         * @param profiles Profile ids to activate, using the same notation as {@code mvn -P}: an id prefixed with
         *                 {@code !} or {@code -} deactivates that profile instead, suppressing it even when it
         *                 would have activated itself.
         */
        public Builder activeProfiles(@Nullable String... profiles) {
            //noinspection ConstantConditions
            if (profiles != null) {
                addAll(this.activeProfiles, profiles);
            }
            return this;
        }

        /**
         * Parse poms the way a {@code mvn} invocation that picks up this {@code .mvn/maven.config} would.
         */
        public Builder mavenConfig(MavenConfig mavenConfig) {
            this.activeProfiles.addAll(mavenConfig.getActiveProfiles());
            for (String inactiveProfile : mavenConfig.getInactiveProfiles()) {
                this.activeProfiles.add("!" + inactiveProfile);
            }
            this.properties.putAll(mavenConfig.getProperties());
            return this;
        }

        /**
         * @param mavenVersion The Maven version that builds the project, such as the one its Maven wrapper names.
         *                     Maven 3.10 and later add default encoding and output timestamp properties to every
         *                     project. Maven 4 also applies the {@code <dependencyManagement>} of a dependency's pom
         *                     to that dependency's own transitive dependencies. When null, poms resolve as they do in
         *                     Maven 3.9.
         */
        public Builder mavenVersion(@Nullable String mavenVersion) {
            this.mavenVersion = mavenVersion;
            return this;
        }

        public Builder property(@Nullable String key, @Nullable String value) {
            //noinspection ConstantConditions
            if (key != null && value != null) {
                this.properties.put(key, value);
            }
            return this;
        }

        @Override
        public MavenParser build() {
            return new MavenParser(activeProfiles, properties, skipDependencyResolution, mavenVersion);
        }

        @Override
        public String getDslName() {
            return "maven";
        }
    }

    @Override
    public Path sourcePathFromSourceText(Path prefix, String sourceCode) {
        return prefix.resolve("pom.xml");
    }
}
