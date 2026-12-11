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
package org.openrewrite.maven.internal;

import dev.failsafe.Failsafe;
import dev.failsafe.FailsafeException;
import dev.failsafe.RetryPolicy;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Timer;
import lombok.Getter;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.ipc.http.ProxyStatus;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.MavenSettings;
import org.openrewrite.maven.cache.MavenPomCache;
import org.openrewrite.maven.tree.*;
import org.openrewrite.semver.Semver;

import java.io.*;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.util.Collections.*;
import static java.util.Objects.requireNonNull;
import static org.openrewrite.internal.ListUtils.concatAll;

@SuppressWarnings("OptionalAssignedToNull")
public class MavenPomDownloader {
    private static final RetryPolicy<Object> retryPolicy = RetryPolicy.builder()
            .handle(SocketTimeoutException.class, TimeoutException.class)
            .handleIf(throwable -> throwable instanceof UncheckedIOException && throwable.getCause() instanceof SocketTimeoutException)
            .withDelay(Duration.ofMillis(500))
            .withJitter(0.1)
            .withMaxRetries(5)
            .build();

    /**
     * Repository reachability probes retry a timeout once rather than five times. Each probe of a host that accepts
     * connections but never answers would otherwise wait out six timeouts before normalization moved on.
     */
    private static final RetryPolicy<Object> probeRetryPolicy = RetryPolicy.builder(retryPolicy.getConfig())
            .withMaxRetries(1)
            .build();

    private static final Duration THROTTLE_COOLDOWN = Duration.ofSeconds(60);

    /**
     * The RFC 9209 proxy error types for a next hop that was never reached, as opposed to one that was reached and
     * then failed to answer in time ({@code connection_read_timeout}, {@code http_response_*}).
     */
    private static final Set<String> NEXT_HOP_NOT_REACHED = new HashSet<>(Arrays.asList(
            "dns_timeout",
            "dns_error",
            "destination_not_found",
            "destination_unavailable",
            "destination_ip_unroutable",
            "connection_refused",
            "connection_timeout"));

    private static final Pattern SNAPSHOT_TIMESTAMP = Pattern.compile("^(.*-)?([0-9]{8}\\.[0-9]{6}-[0-9]+)$");

    private static final String SNAPSHOT = "SNAPSHOT";
    private static final String LATEST = "LATEST";
    private static final String RELEASE = "RELEASE";
    private static final List<String> NAMED_VERSIONS = Arrays.asList(LATEST, RELEASE);


    private final MavenPomCache mavenCache;
    private final Map<Path, Pom> projectPoms;
    private final Map<GroupArtifactVersion, Pom> projectPomsByGav;
    private final MavenExecutionContextView ctx;
    private final HttpSender httpSender;

    @Nullable
    private MavenSettings mavenSettings;

    private Collection<MavenRepositoryMirror> mirrors;

    @Nullable
    private List<String> activeProfiles;

    private boolean addCentralRepository;
    private boolean addLocalRepository;

    /**
     * @param projectPoms    Other POMs in this project.
     * @param ctx            The execution context, which potentially contain Maven settings customization
     *                       and {@link HttpSender} customization.
     * @param mavenSettings  The Maven settings to use, if any. This argument overrides any Maven settings
     *                       set on the execution context.
     * @param activeProfiles The active profiles to use, if any. This argument overrides any active profiles
     *                       set on the execution context.
     */
    public MavenPomDownloader(Map<Path, Pom> projectPoms,
                              ExecutionContext ctx,
                              @Nullable MavenSettings mavenSettings,
                              @Nullable List<String> activeProfiles) {
        this(projectPoms, HttpSenderExecutionContextView.view(ctx).getHttpSender(), ctx);
        this.mavenSettings = mavenSettings != null ? mavenSettings : MavenExecutionContextView.view(ctx).getSettings();
        this.mirrors = this.ctx.getMirrors(mavenSettings);
        this.activeProfiles = activeProfiles;
    }

    /**
     * A MavenPomDownloader for non-maven contexts where there are no project poms or assumption that maven central
     * is implicitly added as a repository. In a Maven contexts, a non-empty projectPoms should be specified to
     * {@link #MavenPomDownloader(Map, ExecutionContext)} for accurate results.
     *
     * @param ctx The execution context, which potentially contain Maven settings customization and {@link HttpSender} customization.
     */
    public MavenPomDownloader(ExecutionContext ctx) {
        this(emptyMap(), HttpSenderExecutionContextView.view(ctx).getHttpSender(), ctx);
        this.addCentralRepository = Boolean.TRUE.equals(MavenExecutionContextView.view(ctx).getAddCentralRepository());
        this.addLocalRepository = Boolean.TRUE.equals(MavenExecutionContextView.view(ctx).getAddLocalRepository());
    }

    /**
     * @param projectPoms Other POMs in this project.
     * @param ctx         The execution context, which potentially contain Maven settings customization
     *                    and {@link HttpSender} customization.
     */
    public MavenPomDownloader(Map<Path, Pom> projectPoms, ExecutionContext ctx) {
        this(projectPoms, HttpSenderExecutionContextView.view(ctx).getHttpSender(), ctx);
    }

    /**
     * @param projectPoms Project poms on disk.
     * @param httpSender  The HTTP sender.
     * @param ctx         The execution context.
     */
    private MavenPomDownloader(Map<Path, Pom> projectPoms, HttpSender httpSender, ExecutionContext ctx) {
        this.projectPoms = projectPoms;
        this.projectPomsByGav = projectPomsByGav(projectPoms);
        this.httpSender = httpSender;
        this.ctx = MavenExecutionContextView.view(ctx);
        this.mavenSettings = this.ctx.getSettings();
        this.mavenCache = this.ctx.getPomCache();
        this.addCentralRepository = !Boolean.FALSE.equals(MavenExecutionContextView.view(ctx).getAddCentralRepository());
        this.addLocalRepository = !Boolean.FALSE.equals(MavenExecutionContextView.view(ctx).getAddLocalRepository());
        this.mirrors = this.ctx.getMirrors(this.ctx.getSettings());
    }

    byte[] sendRequest(HttpSender.Request request) throws IOException, HttpSenderResponseException {
        return sendRequest(request, retryPolicy);
    }

    private byte[] sendRequest(HttpSender.Request request, RetryPolicy<Object> policy)
            throws IOException, HttpSenderResponseException {
        long start = System.nanoTime();
        try {
            return Failsafe.with(policy).get(() -> {
                try (HttpSender.Response response = httpSender.send(request)) {
                    if (!response.isSuccessful()) {
                        throw new HttpSenderResponseException(null, response.getCode(),
                                new String(response.getBodyAsBytes()), ProxyStatus.parse(response.getHeaders()));
                    }
                    return response.getBodyAsBytes();
                }
            });
        } catch (FailsafeException failsafeException) {
            if (failsafeException.getCause() instanceof HttpSenderResponseException) {
                HttpSenderResponseException e = (HttpSenderResponseException) failsafeException.getCause();
                if (e.isThrottled()) {
                    String endpoint = endpointOrNull(URI.create(request.getUrl().toString()));
                    if (endpoint != null) {
                        ctx.getThrottledEndpoints().put(endpoint, Instant.now().plus(THROTTLE_COOLDOWN));
                    }
                }
                throw e;
            }
            throw failsafeException;
        } catch (UncheckedIOException e) {
            throw e.getCause();
        } finally {
            this.ctx.recordResolutionTime(Duration.ofNanos(System.nanoTime() - start));
        }
    }

    /**
     * Whether the repository's endpoint answered HTTP 429 recently enough that it is still cooling down.
     */
    private boolean throttled(MavenRepository repo) {
        Map<String, Instant> throttled = ctx.getThrottledEndpoints();
        if (throttled.isEmpty()) {
            return false;
        }
        String endpoint = endpointOrNull(URI.create(repo.getUri()));
        Instant until = endpoint == null ? null : throttled.get(endpoint);
        if (until == null) {
            return false;
        }
        if (Instant.now().isBefore(until)) {
            return true;
        }
        throttled.remove(endpoint, until);
        return false;
    }

    private Map<GroupArtifactVersion, Pom> projectPomsByGav(Map<Path, Pom> projectPoms) {
        Map<GroupArtifactVersion, Pom> result = new HashMap<>();
        for (Pom projectPom : projectPoms.values()) {
            List<Pom> ancestryWithinProject = getAncestryWithinProject(projectPom, projectPoms);
            Map<String, String> mergedProperties = mergeProperties(ancestryWithinProject);
            GroupArtifactVersion gav = new GroupArtifactVersion(
                    ResolvedPom.placeholderHelper.replacePlaceholders(projectPom.getGroupId(), mergedProperties::get),
                    ResolvedPom.placeholderHelper.replacePlaceholders(projectPom.getArtifactId(), mergedProperties::get),
                    ResolvedPom.placeholderHelper.replacePlaceholders(projectPom.getVersion(), mergedProperties::get)
            );
            result.put(gav, projectPom);
        }
        return result;
    }

    private Map<String, String> mergeProperties(final List<Pom> pomAncestry) {
        Map<String, String> mergedProperties = new HashMap<>();
        for (Pom pom : pomAncestry) {
            for (Map.Entry<String, String> property : pom.getProperties().entrySet()) {
                mergedProperties.putIfAbsent(
                        property.getKey(),
                        // null property values like `<sha1 />` are treated as empty strings to avoid showing in URLs
                        Objects.toString(property.getValue(), ""));
            }
        }
        return mergedProperties;
    }

    private List<Pom> getAncestryWithinProject(Pom projectPom, Map<Path, Pom> projectPoms) {
        Pom parentPom = getParentWithinProject(projectPom, projectPoms);
        if (parentPom == null) {
            return singletonList(projectPom);
        } else {
            return ListUtils.concat(projectPom, getAncestryWithinProject(parentPom, projectPoms));
        }
    }

    private @Nullable Pom getParentWithinProject(Pom projectPom, Map<Path, Pom> projectPoms) {
        Parent parent = projectPom.getParent();
        if (parent == null || projectPom.getSourcePath() == null) {
            return null;
        }
        String relativePath = parent.getRelativePath();
        // An explicit empty <relativePath/> means "do not look for the parent locally"
        if (relativePath != null && relativePath.isEmpty()) {
            return null;
        }
        if (relativePath == null) {
            relativePath = "../pom.xml";
        }
        // Maven resolves <relativePath> to a directory + /pom.xml when it doesn't
        // already point to a file. Match that behaviour so that directory-style
        // relative paths like "../my-parent" resolve correctly.
        Path resolvedRelativePath = relativePath(relativePath);
        if (resolvedRelativePath == null) {
            return null;
        }
        if (!relativePath.endsWith(".xml")) {
            resolvedRelativePath = resolvedRelativePath.resolve("pom.xml");
        }
        Path parentPath = projectPom.getSourcePath()
                .resolve("..")
                .resolve(resolvedRelativePath)
                .normalize();
        Pom parentPom = projectPoms.get(parentPath);
        return parentPom != null && parentPom.getGav().getGroupId().equals(parent.getGav().getGroupId()) &&
               parentPom.getGav().getArtifactId().equals(parent.getGav().getArtifactId()) ? parentPom : null;
    }

    /**
     * A {@code <relativePath>} that Maven rejects, or that is otherwise not a valid path on this file system, cannot
     * point to a pom in the project.
     */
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

    public MavenMetadata downloadMetadata(GroupArtifact groupArtifact, @Nullable ResolvedPom containingPom, List<MavenRepository> repositories) throws MavenDownloadingException {
        return downloadMetadata(new GroupArtifactVersion(groupArtifact.getGroupId(), groupArtifact.getArtifactId(), null),
                containingPom,
                repositories);
    }

    public MavenMetadata downloadMetadata(GroupArtifactVersion gav, @Nullable ResolvedPom containingPom, List<MavenRepository> repositories) throws MavenDownloadingException {
        if (gav.getGroupId() == null) {
            throw new MavenDownloadingException("Missing group id.", null, gav);
        }

        if (containingPom != null) {
            gav = containingPom.getValues(gav);
        }

        ctx.getResolutionListener().downloadMetadata(gav);

        Timer.Sample sample = Timer.start();
        Timer.Builder timer = Timer.builder("rewrite.maven.download").tag("type", "metadata");

        MavenMetadata mavenMetadata = null;
        Iterable<MavenRepository> normalizedRepos = distinctNormalizedRepositories(repositories, containingPom, gav.getVersion());
        Map<MavenRepository, String> repositoryResponses = new LinkedHashMap<>();
        List<String> attemptedUris = new ArrayList<>();
        for (MavenRepository repo : normalizedRepos) {
            ctx.getResolutionListener().repository(repo, containingPom);
            attemptedUris.add(repo.getUri());
            Optional<MavenMetadata> result = mavenCache.getMavenMetadata(URI.create(repo.getUri()), gav);
            if (result == null) {
                // Not in the cache, attempt to download it.
                boolean cacheEmptyResult = false;
                try {
                    String scheme = URI.create(repo.getUri()).getScheme();
                    String baseUri = repo.getUri() + (repo.getUri().endsWith("/") ? "" : "/") +
                                     requireNonNull(gav.getGroupId()).replace('.', '/') + '/' +
                                     gav.getArtifactId() + '/' +
                                     (gav.getVersion() == null || NAMED_VERSIONS.contains(gav.getVersion().toUpperCase()) ? "" : gav.getVersion() + '/');

                    if ("file".equals(scheme)) {
                        // A maven repository can be expressed as a URI with a file scheme
                        Path path = Paths.get(URI.create(baseUri + "maven-metadata-local.xml"));
                        if (Files.exists(path)) {
                            MavenMetadata parsed = MavenMetadata.parse(Files.readAllBytes(path));
                            if (parsed != null) {
                                result = Optional.of(parsed);
                            }
                        }
                    } else {
                        byte[] responseBody = requestAsAuthenticatedOrAnonymous(repo, baseUri + "maven-metadata.xml");
                        MavenMetadata parsed = MavenMetadata.parse(responseBody);
                        if (parsed != null) {
                            result = Optional.of(parsed);
                        }
                    }
                } catch (HttpSenderResponseException e) {
                    repositoryResponses.put(repo, e.getMessage());
                    if (e.isClientSideException()) {
                        //If we have a 400-404, cache an empty result.
                        cacheEmptyResult = true;
                    }
                } catch (IOException e) {
                    repositoryResponses.put(repo, e.getMessage());
                }

                if (result == null) {
                    // If no result was found in the repository, attempt to derive the metadata from the repository.
                    try {
                        MavenMetadata derivedMeta = deriveMetadata(gav, repo);
                        if (derivedMeta != null) {
                            Counter.builder("rewrite.maven.derived.metadata")
                                    .tag("repositoryUri", repo.getUri())
                                    .tag("group", gav.getGroupId() == null ? "" : gav.getGroupId())
                                    .tag("artifact", gav.getArtifactId())
                                    .register(Metrics.globalRegistry)
                                    .increment();
                            result = Optional.of(derivedMeta);
                        }
                    } catch (HttpSenderResponseException | MavenDownloadingException | IOException e) {
                        repositoryResponses.put(repo, e.getMessage());
                    }
                }
                if (result == null && cacheEmptyResult) {
                    // If there was no fatal failure while attempting to find metadata and there was no metadata retrieved
                    // from the current repo, cache an empty result.
                    mavenCache.putMavenMetadata(URI.create(repo.getUri()), gav, null);
                }
            } else if (!result.isPresent()) {
                repositoryResponses.put(repo, "Did not attempt to download because of a previous failure to retrieve from this repository.");
            }

            // Merge metadata from repository and cache metadata result.
            if (result != null && result.isPresent()) {
                if (mavenMetadata == null) {
                    mavenMetadata = result.get();
                } else {
                    mavenMetadata = mergeMetadata(mavenMetadata, result.get());
                }
                mavenCache.putMavenMetadata(URI.create(repo.getUri()), gav, result.get());
            }
        }

        if (mavenMetadata == null) {
            sample.stop(timer.tags("outcome", "unavailable").register(Metrics.globalRegistry));
            ctx.getResolutionListener().downloadError(gav, attemptedUris, null);
            throw new MavenDownloadingException("Unable to download metadata.", null, gav)
                    .setRepositoryResponses(repositoryResponses);
        }

        sample.stop(timer.tags("outcome", "success").register(Metrics.globalRegistry));
        return mavenMetadata;
    }

    /**
     * This method will attempt to generate the metadata by navigating the repository's directory structure.
     * Currently, the only repository I can find that has missing maven-metadata.xml is Nexus. Both Artifactory
     * and JitPack appear to always publish the metadata. So this method is currently tailored towards Nexus and how
     * it publishes html index pages.
     *
     * @param gav  The artifact coordinates that will be derived.
     * @param repo The repository that will be queried for directory results
     * @return Metadata or null if the metadata cannot be derived.
     */
    private @Nullable MavenMetadata deriveMetadata(GroupArtifactVersion gav, MavenRepository repo) throws HttpSenderResponseException, IOException, MavenDownloadingException {
        if ((repo.getDeriveMetadataIfMissing() != null && !repo.getDeriveMetadataIfMissing()) || gav.getVersion() != null || throttled(repo)) {
            // Do not derive metadata if we cannot navigate/browse the artifacts.
            // Do not derive metadata if a specific version has been defined.
            // Do not derive metadata from an endpoint that has just answered 429 to the metadata request.
            return null;
        }

        String scheme = URI.create(repo.getUri()).getScheme();
        String uri = repo.getUri() + (repo.getUri().endsWith("/") ? "" : "/") +
                     requireNonNull(gav.getGroupId()).replace('.', '/') + '/' +
                     gav.getArtifactId() + '/';

        try {
            MavenMetadata.Versioning versioning;
            if ("file".equals(scheme)) {
                versioning = directoryToVersioning(uri, gav);
            } else {
                // Only compute the metadata for http-based repositories.
                String responseBody = new String(requestAsAuthenticatedOrAnonymous(repo, uri));
                versioning = htmlIndexToVersioning(responseBody, uri);
            }

            if (versioning == null) {
                return null;
            } else {
                return new MavenMetadata(versioning);
            }
        } catch (HttpSenderResponseException e) {
            if (e.isClientSideException() && e.getResponseCode() != null && e.getResponseCode() != 404) {
                // If access was denied, do not attempt to derive metadata from this repository in the future.
                repo.setDeriveMetadataIfMissing(false);
            }
            throw e;
        }
    }

    private MavenMetadata.@Nullable Versioning directoryToVersioning(String uri, GroupArtifactVersion gav) throws MavenDownloadingException {
        Path dir = Paths.get(URI.create(uri));
        if (Files.exists(dir)) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
                List<String> versions = new ArrayList<>();
                for (Path path : stream) {
                    if (Files.isDirectory(path) && hasPomFile(dir, path, gav)) {
                        versions.add(path.getFileName().toString());
                    }
                }
                return new MavenMetadata.Versioning(versions, null, null, null, null, null);
            } catch (IOException e) {
                throw new MavenDownloadingException("Unable to derive metadata from file repository. " + e.getMessage(), null, gav);
            }
        }
        return null;
    }

    private MavenMetadata.@Nullable Versioning htmlIndexToVersioning(String responseBody, String uri) {
        // A very primitive approach, this just finds hrefs with trailing "/",
        List<String> versions = new ArrayList<>();
        int start = responseBody.indexOf("<a href=\"");
        while (start > 0) {
            start += 9;
            int end = responseBody.indexOf("\"", start);
            if (end < 0) {
                break;
            }
            String href = responseBody.substring(start, end).trim();
            if (!href.startsWith("../") && href.endsWith("/")) {
                //Only look for hrefs that have directories (the directory names are the versions)
                versions.add(hrefToVersion(href, uri));
            }

            start = responseBody.indexOf("<a href=\"", end);
        }
        if (versions.isEmpty()) {
            return null;
        }

        return new MavenMetadata.Versioning(versions, null, null, null, null, null);
    }

    String hrefToVersion(String href, String rootUri) {
        String version;
        if (href.startsWith(rootUri)) {
            //intentionally length + 1 to exclude "/"
            version = href.substring(rootUri.length());
        } else {
            version = href;
        }

        if (version.endsWith("/")) {
            return version.substring(0, version.length() - 1);
        } else {
            return version;
        }
    }

    protected MavenMetadata mergeMetadata(MavenMetadata m1, MavenMetadata m2) {
        return new MavenMetadata(new MavenMetadata.Versioning(
                mergeVersions(m1.getVersioning().getVersions(), m2.getVersioning().getVersions()),
                concatAll(m1.getVersioning().getSnapshotVersions(), m2.getVersioning().getSnapshotVersions()),
                maxSnapshot(m1.getVersioning().getSnapshot(), m2.getVersioning().getSnapshot()),
                maxLastUpdated(m1.getVersioning().getLastUpdated(), m2.getVersioning().getLastUpdated()),
                Semver.max(m1.getVersioning().getLatest(), m2.getVersioning().getLatest()),
                Semver.max(m1.getVersioning().getRelease(), m2.getVersioning().getRelease())
        ));
    }

    private @Nullable ZonedDateTime maxLastUpdated(@Nullable ZonedDateTime left, @Nullable ZonedDateTime right) {
        return left == null ? right : right == null ? left : left.compareTo(right) >= 0 ? left : right;
    }

    private List<String> mergeVersions(List<String> versions1, List<String> versions2) {
        Set<String> merged = new HashSet<>(versions1);
        merged.addAll(versions2);
        return new ArrayList<>(merged);
    }

    private MavenMetadata.@Nullable Snapshot maxSnapshot(MavenMetadata.@Nullable Snapshot s1, MavenMetadata.@Nullable Snapshot s2) {
        // apparently the snapshot timestamp is not always present in the metadata
        if (s1 == null || s1.getTimestamp() == null) {
            return s2;
        } else if (s2 == null || s2.getTimestamp() == null) {
            return s1;
        } else {
            return (s1.getTimestamp().compareTo(s2.getTimestamp())) >= 0 ? s1 : s2;
        }
    }

    public Pom download(GroupArtifactVersion gav,
                        @Nullable String relativePath,
                        @Nullable ResolvedPom containingPom,
                        List<MavenRepository> repositories) throws MavenDownloadingException {
        if (gav.getGroupId() == null || gav.getArtifactId() == null || gav.getVersion() == null) {
            if (containingPom != null) {
                ctx.getResolutionListener().downloadError(gav, emptyList(), containingPom.getRequested());
            }
            throw new MavenDownloadingException("Group id, artifact id, or version are missing.", null, gav);
        }

        ctx.getResolutionListener().download(gav);

        // The pom being examined might be from a remote repository or a local filesystem.
        // First try to match the requested download with one of the project POMs.
        Pom projectPomWithResolvedVersion = projectPomsByGav.get(gav);
        if (projectPomWithResolvedVersion != null) {
            return projectPomWithResolvedVersion;
        }

        // The requested gav might itself have an unresolved placeholder in the version, so also check raw values
        for (Pom projectPom : projectPoms.values()) {
            if (!projectPom.getGroupId().equals(gav.getGroupId()) ||
                !projectPom.getArtifactId().equals(gav.getArtifactId())) {
                continue;
            }

            if (projectPom.getVersion().equals(gav.getVersion())) {
                return projectPom;
            }

            Map<String, String> mergedProperties = mergeProperties(getAncestryWithinProject(projectPom, projectPoms));
            String versionWithReplacements = ResolvedPom.placeholderHelper.replacePlaceholders(gav.getVersion(), mergedProperties::get);
            if (projectPom.getVersion().equals(versionWithReplacements)) {
                return projectPom;
            }
        }

        // An explicit empty <relativePath/> means "do not look for the parent locally"
        if (containingPom != null && containingPom.getRequested().getSourcePath() != null &&
                !(relativePath != null && relativePath.isEmpty())) {
            // Maven POM §4.0.0 specifies that <relativePath> defaults to ".." when omitted.
            // See DefaultModelBuilder#readParentLocally in maven-model-builder.
            String effectiveRelativePath = relativePath == null ? ".." : relativePath;
            Path relativePathToParent = relativePath(effectiveRelativePath);
            if (relativePathToParent != null) {
                Path folderContainingPom = containingPom.getRequested().getSourcePath().getParent();
                if (folderContainingPom != null) {
                    Pom maybeLocalPom = projectPoms.get(folderContainingPom.resolve(relativePathToParent.resolve("pom.xml"))
                            .normalize());
                    // Even poms published to remote repositories still contain relative paths to their parent poms.
                    // Like Maven 3's DefaultModelBuilder#readParentLocally, check groupId, artifactId,
                    // and version to guard against a relative path like ".." or "../.." coincidentally
                    // resolving to an unrelated local pom. The version check is relaxed when it contains
                    // unresolved placeholders (e.g. ${project.version}) that only the parent can resolve.
                    if (maybeLocalPom != null &&
                            gav.getGroupId().equals(maybeLocalPom.getGroupId()) &&
                            gav.getArtifactId().equals(maybeLocalPom.getArtifactId()) &&
                            (gav.getVersion().equals(maybeLocalPom.getVersion()) || gav.getVersion().contains("${"))) {
                        return maybeLocalPom;
                    }
                }
            }
        }

        GroupArtifactVersion originalGav = gav;
        gav = resolveNamedVersion(gav, containingPom, repositories, ctx);
        String versionMaybeDatedSnapshot = datedSnapshotVersion(gav, containingPom, repositories, ctx);
        gav = handleSnapshotTimestampVersion(gav);

        if (gav.getVersion().contains("${")) {
            throw new MavenDownloadingException("Unable to download POM " + gav +
                    ". Version contains unresolved property placeholder.", null, originalGav);
        }

        Iterable<MavenRepository> normalizedRepos = distinctNormalizedRepositories(repositories, containingPom, gav.getVersion());

        Timer.Sample sample = Timer.start();
        Timer.Builder timer = Timer.builder("rewrite.maven.download").tag("type", "pom");

        Map<MavenRepository, String> repositoryResponses = new LinkedHashMap<>();
        List<String> uris = new ArrayList<>();

        // Keep the repo and resolved GAV of the found JAR to avoid throwing if JAR is found
        MavenRepository foundJarInRepo = null;
        ResolvedGroupArtifactVersion foundResolvedGav = null;

        for (MavenRepository repo : normalizedRepos) {
            ctx.getResolutionListener().repository(repo, containingPom);
            //noinspection DataFlowIssue
            if (!repositoryAcceptsVersion(repo, gav.getVersion(), containingPom)) {
                continue;
            }

            ResolvedGroupArtifactVersion resolvedGav = new ResolvedGroupArtifactVersion(
                    repo.getUri(), gav.getGroupId(), gav.getArtifactId(), gav.getVersion(), versionMaybeDatedSnapshot);
            Optional<Pom> result = mavenCache.getPom(resolvedGav);

            if (result == null) {
                URI uri = URI.create(repo.getUri() + (repo.getUri().endsWith("/") ? "" : "/") +
                                     requireNonNull(gav.getGroupId()).replace('.', '/') + '/' +
                                     gav.getArtifactId() + '/' +
                                     gav.getVersion() + '/' +
                                     gav.getArtifactId() + '-' + versionMaybeDatedSnapshot + ".pom");
                uris.add(uri.toString());
                if ("file".equals(uri.getScheme())) {
                    Path inputPath = Paths.get(gav.getGroupId(), gav.getArtifactId(), gav.getVersion());

                    try {
                        File pomFile = new File(uri);
                        File jarFile = pomFile.toPath().resolveSibling(gav.getArtifactId() + '-' + versionMaybeDatedSnapshot + ".jar").toFile();
                        boolean jarFileExists = jarFile.exists();
                        boolean pomFileExists = pomFile.exists();
                        //NOTE:
                        // - The pom may exist without a .jar artifact if the pom packaging is "pom"
                        // - The jar may exist without a pom, if manually installed
                        if (!pomFileExists && !jarFileExists) {
                            continue;
                        }

                        // If non-empty JAR found in local repo keep the repo and resolved GAV
                        if (foundJarInRepo == null && jarFile.length() > 0) {
                            foundJarInRepo = repo;
                            foundResolvedGav = resolvedGav;
                        }

                        if (pomFileExists) {
                            byte[] pomFileBody = Files.readAllBytes(pomFile.toPath());
                            RawPom rawPom = RawPom.parse(new ByteArrayInputStream(pomFileBody), Objects.equals(versionMaybeDatedSnapshot, gav.getVersion()) ? null : versionMaybeDatedSnapshot);
                            File moduleFile = pomFile.toPath().resolveSibling(gav.getArtifactId() + '-' + versionMaybeDatedSnapshot + ".module").toFile();
                            if (moduleFile.isFile() && isPublishedWithGradleMetadata(pomFileBody)) {
                                try (FileInputStream moduleStream = new FileInputStream(moduleFile)) {
                                    addGradleModulePlatforms(rawPom, moduleStream);
                                } catch (IOException | UncheckedIOException ignored) {
                                    // The module only supplements the pom, so an unreadable one must not make the pom unavailable
                                }
                            }
                            Pom pom = rawPom.toPom(inputPath, repo).withGav(resolvedGav);

                            if (pom.getPackaging() == null || pom.hasJarPackaging()) {
                                if (!jarFileExists || jarFile.length() == 0) {
                                    // The jar has not been downloaded, making this dependency unusable.
                                    continue;
                                }
                            }

                            if (repo.getUri().equals(MavenRepository.MAVEN_LOCAL_DEFAULT.getUri())) {
                                // so that the repository path is the same regardless of username
                                pom = pom.withRepository(MavenRepository.MAVEN_LOCAL_USER_NEUTRAL);
                            }

                            if (!Objects.equals(versionMaybeDatedSnapshot, pom.getVersion())) {
                                pom = pom.withGav(pom.getGav().withDatedSnapshotVersion(versionMaybeDatedSnapshot));
                            }
                            mavenCache.putPom(resolvedGav, pom);
                            ctx.getResolutionListener().downloadSuccess(resolvedGav, containingPom);
                            sample.stop(timer.tags("outcome", "from maven local").register(Metrics.globalRegistry));
                            return pom;
                        } else {
                            // Record the absense of the pom file
                            ctx.getResolutionListener().downloadError(gav, uris, (containingPom == null) ? null : containingPom.getRequested());
                        }
                    } catch (IOException | UncheckedIOException e) {
                        // unable to read the pom from a file-based repository.
                        repositoryResponses.put(repo, e.getMessage());
                    }
                } else {
                    try {
                        try {
                            byte[] pomResponseBody = requestAsAuthenticatedOrAnonymous(repo, uri.toString());

                            Path inputPath = Paths.get(gav.getGroupId(), gav.getArtifactId(), gav.getVersion());
                            RawPom rawPom = RawPom.parse(
                                    new ByteArrayInputStream(pomResponseBody),
                                    Objects.equals(versionMaybeDatedSnapshot, gav.getVersion()) ? null : versionMaybeDatedSnapshot
                            );
                            try {
                                if (isPublishedWithGradleMetadata(pomResponseBody)) {
                                    // Some artifacts do not have the bom as dependency listed, we need to add it by fetching the gradle metadata module.
                                    // It isn't strictly correct to do this from a maven standpoint, but helps with emulating Gradle dependency resolution
                                    byte[] moduleBody = requestAsAuthenticatedOrAnonymous(repo, uri.toString().replaceFirst("\\.pom$", ".module"));
                                    addGradleModulePlatforms(rawPom, new ByteArrayInputStream(moduleBody));
                                }
                            } catch (HttpSenderResponseException e) {
                                // Some repositories return 401 when no `.module` url is found (eg. virtual repo that is accessed unauthenticated)
                                // As the retrieval of module is not critical for the pom, we're swallowing if we can reach the other server / it is a timeout.
                                if (!e.isServerReached() && !e.isClientSideException()) {
                                    throw e;
                                }
                            }
                            Pom pom = rawPom.toPom(inputPath, repo).withGav(resolvedGav);
                            if (!Objects.equals(versionMaybeDatedSnapshot, pom.getVersion())) {
                                pom = pom.withGav(pom.getGav().withDatedSnapshotVersion(versionMaybeDatedSnapshot));
                            }
                            mavenCache.putPom(resolvedGav, pom);
                            ctx.getResolutionListener().downloadSuccess(resolvedGav, containingPom);
                            sample.stop(timer.tags("outcome", "downloaded").register(Metrics.globalRegistry));
                            return pom;
                        } catch (HttpSenderResponseException e) {
                            repositoryResponses.put(repo, e.getMessage());
                            // When `pom` is not found, try to see if `jar` exists for the same GAV
                            if (!e.isClientSideException() || !jarExistsForPomUri(repo, uri.toString())) {
                                throw e;
                            }

                            // JAR has been found but not the POM. Keep the repo and GAV if not already kept
                            if (foundJarInRepo == null) {
                                foundJarInRepo = repo;
                                foundResolvedGav = resolvedGav;
                            }

                            // Record the absense of the pom file
                            ctx.getResolutionListener().downloadError(gav, uris, (containingPom == null) ? null : containingPom.getRequested());

                        }
                    } catch (HttpSenderResponseException e) {
                        repositoryResponses.put(repo, e.getMessage());
                        if (e.isClientSideException()) {
                            //If the exception is a common, client-side exception, cache an empty result.
                            mavenCache.putPom(resolvedGav, null);
                        }
                    } catch (IOException | UncheckedIOException e) {
                        repositoryResponses.put(repo, e.getMessage());
                    }
                }
            } else if (result.isPresent()) {
                sample.stop(timer.tags("outcome", "cached").register(Metrics.globalRegistry));
                return result.get();
            } else {
                repositoryResponses.put(repo, "Did not attempt to download because of a previous failure to retrieve from this repository.");
            }
        }

        if (foundJarInRepo != null && foundResolvedGav != null) {
            // IF JAR has been found return the artificially created POM not to throw exception
            RawPom rawPom = rawPomFromGav(gav);
            Path inputPath = Paths.get(gav.getGroupId(), gav.getArtifactId(), gav.getVersion());
            Pom pom = rawPom.toPom(inputPath, foundJarInRepo).withGav(foundResolvedGav);
            if (!Objects.equals(versionMaybeDatedSnapshot, pom.getVersion())) {
                pom = pom.withGav(pom.getGav().withDatedSnapshotVersion(versionMaybeDatedSnapshot));
            }
            mavenCache.putPom(foundResolvedGav, pom);
            ctx.getResolutionListener().downloadSuccess(foundResolvedGav, containingPom);
            sample.stop(timer.tags("outcome", "downloaded").register(Metrics.globalRegistry));
            return pom;
        } else {
            ctx.getResolutionListener().downloadError(gav, uris, (containingPom == null) ? null : containingPom.getRequested());
            sample.stop(timer.tags("outcome", "unavailable").register(Metrics.globalRegistry));
            throw new MavenDownloadingException("Unable to download POM: " + gav + '.', null, originalGav)
                    .setRepositoryResponses(repositoryResponses);
        }
    }

    private RawPom rawPomFromGav(GroupArtifactVersion gav) {
        return new RawPom(null, null, gav.getGroupId(), gav.getArtifactId(), gav.getVersion(), null,
                null, null, null, "jar", null, null, null,
                null, null, null, null, null, null, null);
    }

    /**
     * Gets the base version from snapshot timestamp version.
     */
    private GroupArtifactVersion handleSnapshotTimestampVersion(GroupArtifactVersion gav) {
        Matcher m = SNAPSHOT_TIMESTAMP.matcher(requireNonNull(gav.getVersion()));
        if (m.matches()) {
            String baseVersion;
            if (m.group(1) != null) {
                baseVersion = m.group(1) + SNAPSHOT;
            } else {
                baseVersion = SNAPSHOT;
            }
            return gav.withVersion(baseVersion);
        }
        return gav;
    }

    private @Nullable String datedSnapshotVersion(GroupArtifactVersion gav, @Nullable ResolvedPom containingPom, List<MavenRepository> repositories, ExecutionContext ctx) {
        if (gav.getVersion() != null && gav.getVersion().endsWith("-SNAPSHOT")) {
            for (ResolvedGroupArtifactVersion pinnedSnapshotVersion : new MavenExecutionContextView(ctx).getPinnedSnapshotVersions()) {
                if (pinnedSnapshotVersion.getDatedSnapshotVersion() != null &&
                    pinnedSnapshotVersion.getGroupId().equals(gav.getGroupId()) &&
                    pinnedSnapshotVersion.getArtifactId().equals(gav.getArtifactId()) &&
                    pinnedSnapshotVersion.getVersion().equals(gav.getVersion())) {
                    return pinnedSnapshotVersion.getDatedSnapshotVersion();
                }
            }

            MavenMetadata mavenMetadata;
            try {
                mavenMetadata = downloadMetadata(gav, containingPom, repositories);
            } catch (MavenDownloadingException e) {
                //This can happen if the artifact only exists in the local maven cache. In this case, just return the original
                return gav.getVersion();
            }

            // Find the newest <snapshotVersion> with a matching classifier - the latest snapshot may not have artifacts for all classifiers.
            List<MavenMetadata.SnapshotVersion> snapshotVersions = mavenMetadata.getVersioning().getSnapshotVersions();
            if (snapshotVersions != null) {
                // Try to get requested classifier (this is unfortunately not present in 'gav' structure)
                String classifier = getClassifierFromContainingPom(gav, containingPom);
                MavenMetadata.SnapshotVersion snapshotVersion = snapshotVersions.stream()
                        .sorted(Comparator.comparing(MavenMetadata.SnapshotVersion::getUpdated).reversed())
                        .filter(s -> Objects.equals(s.getClassifier(), classifier))
                        .findFirst()
                        .orElse(null);
                if (snapshotVersion != null) {
                    return snapshotVersion.getValue();
                }
            }

            // Replace SNAPSHOT suffix with timestamp and build number
            MavenMetadata.Snapshot snapshot = mavenMetadata.getVersioning().getSnapshot();
            if (snapshot != null && snapshot.getTimestamp() != null) {
                return gav.getVersion().replaceFirst("SNAPSHOT$", snapshot.getTimestamp() + "-" + snapshot.getBuildNumber());
            }
        }

        return gav.getVersion();
    }

    private GroupArtifactVersion resolveNamedVersion(GroupArtifactVersion gav, @Nullable ResolvedPom containingPom, List<MavenRepository> repositories, ExecutionContext ctx) {
        if (gav.getVersion() == null) {
            return gav;
        }
        String version = gav.getVersion().toUpperCase();
        if (NAMED_VERSIONS.contains(version)) {
            MavenMetadata mavenMetadata;
            try {
                mavenMetadata = downloadMetadata(gav, containingPom, repositories);
            } catch (MavenDownloadingException e) {
                //This can happen if the artifact only exists in the local maven cache. In this case, just return the original
                return gav;
            }

            if (RELEASE.equals(version)) {
                return gav.withVersion(mavenMetadata.getVersioning().getRelease());
            } else if (LATEST.equals(version)) {
                return gav.withVersion(mavenMetadata.getVersioning().getLatest());
            }
        }
        return gav;
    }

    Iterable<MavenRepository> distinctNormalizedRepositories(
            List<MavenRepository> repositories,
            @Nullable ResolvedPom containingPom,
            @Nullable String acceptsVersion) {
        // Temporary guard for the introduction of pluginRepositories to ResolvedPom,
        //  which on older LSTs will be null.
        //noinspection ConstantValue
        if (repositories == null) {
            repositories = emptyList();
        }

        // Create a list of raw repository suppliers in the correct order
        Map<@Nullable String, MavenRepository> repositoriesById = new LinkedHashMap<>();

        // Add local repository if needed
        if (addLocalRepository) {
            repositoriesById.put("local", ctx.getLocalRepository());
        }

        // Add repositories from maven settings
        for (MavenRepository repo : ctx.getRepositories(mavenSettings, activeProfiles)) {
            repositoriesById.put(repo.getId(), repo);
        }

        // Add repositories passed as parameter
        for (MavenRepository repo : repositories) {
            repositoriesById.put(repo.getId(), repo);
        }

        // Add Maven Central if needed
        if (addCentralRepository && !repositoriesById.containsKey("central")) {
            repositoriesById.put("central", MavenRepository.MAVEN_CENTRAL);
        }

        // Return lazy iterable
        return () -> new Iterator<MavenRepository>() {
            private final Iterator<MavenRepository> repoIterator = repositoriesById.values().iterator();
            private final Set<String> seen = new HashSet<>();
            private @Nullable MavenRepository next;

            private @Nullable MavenRepository findNext() {
                while (repoIterator.hasNext()) {
                    MavenRepository repo = repoIterator.next();
                    MavenRepository normalized = normalizeRepository(repo, ctx, containingPom);

                    if (normalized != null &&
                        (acceptsVersion == null || repositoryAcceptsVersion(normalized, acceptsVersion, containingPom)) &&
                        seen.add(uriKey(normalized))) {
                        if (throttled(normalized)) {
                            ctx.getResolutionListener().repositoryAccessFailedPreviously(normalized.getUri());
                            continue;
                        }
                        return normalized;
                    }
                }
                return null;
            }

            @Override
            public boolean hasNext() {
                if (next != null) {
                    return true;
                }
                return (next = findNext()) != null;
            }

            @Override
            public MavenRepository next() {
                MavenRepository result = next;
                if (result == null) {
                    throw new NoSuchElementException();
                }
                next = null;
                return result;
            }
        };
    }

    public @Nullable MavenRepository normalizeRepository(MavenRepository originalRepository, MavenExecutionContextView ctx, @Nullable ResolvedPom containingPom) {
        Optional<MavenRepository> result = null;
        MavenRepository repository = originalRepository;
        if (containingPom != null) {
            // Parameter substitution in case a repository is defined like "${ARTIFACTORY_URL}/repo"
            repository = repository.withUri(containingPom.getValue(repository.getUri()));
        }
        repository = applyAuthenticationToRepository(applyMirrors(repository));

        // Normalize file URIs early, before the knownToExist check, so that all
        // downstream URI.create() calls receive a properly encoded file:// URI.
        if (!repository.getUri().contains("${") && repository.getUri().regionMatches(true, 0, "file:", 0, 5)) {
            repository = repository.withUri(normalizeFileUri(repository.getUri()));
        }

        try {
            if (repository.isKnownToExist()) {
                return repository;
            }

            // If a repository URI contains an unresolved property placeholder, do not continue.
            // There is also an edge case in which this condition is transient during `resolveParentPropertiesAndRepositoriesRecursively()`
            // and therefore, we do not want to cache a null normalization result.
            if (repository.getUri().contains("${")) {
                ctx.getResolutionListener().repositoryAccessFailed(repository.getUri(),
                        new IllegalArgumentException("Repository " + repository.getUri() + " contains an unresolved property placeholder."));
                return null;
            }

            // Skip blocked repositories
            // https://github.com/openrewrite/rewrite/issues/3141
            if (repository.getUri().contains("0.0.0.0")) {
                ctx.getResolutionListener().repositoryAccessFailed(repository.getUri(),
                        new IllegalArgumentException("Repository " + repository.getUri() + " has invalid IP address."));
                return null;
            }

            URI uri = URI.create(repository.getUri());
            if ("file".equals(uri.getScheme())) {
                return repository;
            }
            result = mavenCache.getNormalizedRepository(repository);
            if (result == null) {
                if (!repository.getUri().toLowerCase().startsWith("http")) {
                    // can be s3 among potentially other types for which there is a maven wagon implementation
                    ctx.getResolutionListener().repositoryAccessFailed(repository.getUri(), new IllegalArgumentException("Repository " + repository.getUri() + " is not HTTP(S)."));
                    mavenCache.putNormalizedRepository(repository, null);
                    return null;
                }
                // An endpoint that has already failed to connect during this run is skipped rather
                // than re-probed. The same dead repository is frequently declared (often under
                // different ids) by many transitive POMs; the per-repository normalization cache
                // does not dedupe those, so without this each one costs a full connection timeout.
                // The key is the host:port the connection targets (not the full URI): a connection
                // failure happens before any path is sent, so it is independent of the path, and so
                // the same dead host declared under different paths or ids is deduped too.
                String endpoint = endpointOrNull(uri);
                if (endpoint != null && ctx.getUnreachableEndpoints().contains(endpoint)) {
                    ctx.getResolutionListener().repositoryAccessFailedPreviously(repository.getUri());
                    return null;
                }
                MavenRepository normalized = null;
                try {
                    normalized = normalizeRepository(repository);
                } catch (Throwable e) {
                    // normalizeRepository(repository) only throws once the endpoint is unreachable on
                    // every probed URL, so remember it and skip the endpoint for the rest of the run.
                    if (endpoint != null) {
                        ctx.getUnreachableEndpoints().add(endpoint);
                    }
                    ctx.getResolutionListener().repositoryAccessFailed(repository.getUri(), e);
                }

                mavenCache.putNormalizedRepository(repository, normalized);
                result = Optional.ofNullable(normalized);
            } else if (!result.isPresent()) {
                ctx.getResolutionListener().repositoryAccessFailedPreviously(repository.getUri());
            }
        } catch (Exception e) {
            ctx.getResolutionListener().repositoryAccessFailed(repository.getUri(), e);
            ctx.getOnError().accept(e);
            mavenCache.putNormalizedRepository(repository, null);
        }

        return result == null || !result.isPresent() ? null : applyAuthenticationToRepository(result.get());
    }

    @Nullable
    MavenRepository normalizeRepository(MavenRepository repository) throws Throwable {
        // Always prefer to use https, fallback to http only if https isn't available
        // URLs are case-sensitive after the domain name, so it can be incorrect to lowerCase() a whole URL
        // This regex accepts any capitalization of the letters in "http"
        String originalUrl = repository.getUri();
        String httpsUri = normalizedRepositoryUri(originalUrl);

        ReachabilityResult reachability = reachable(repository, HttpSender.Method.OPTIONS, httpsUri);
        if (reachability.isSuccess()) {
            return repository.withUri(httpsUri);
        }
        reachability = reachable(repository, HttpSender.Method.HEAD, httpsUri);
        if (reachability.isReachable()) {
            return repository.withUri(httpsUri);
        }
        if (!originalUrl.equals(httpsUri)) {
            reachability = reachable(repository, HttpSender.Method.OPTIONS, originalUrl);
            if (reachability.isSuccess()) {
                return repository.withUri(originalUrl);
            }
            reachability = reachable(repository, HttpSender.Method.HEAD, originalUrl);
            if (reachability.isReachable()) {
                return repository.withUri(originalUrl);
            }
        }
        // Won't be null if server is unreachable
        throw Objects.requireNonNull(reachability.throwable);
    }

    /**
     * The URI form {@link #normalizeRepository(MavenRepository)} prefers: https over http, with a trailing
     * slash so artifact paths can be appended directly. Since that is the form a reachable repository is
     * normalized to, it is also the URI recorded on the POMs it serves. Exposed so callers keyed on that URI
     * — a {@link org.openrewrite.maven.cache.MavenPomCache} matching a downloaded POM back to the repository
     * declaration it came from, for one — can derive it without reimplementing the rule and drifting from it.
     */
    public static String normalizedRepositoryUri(String uri) {
        String httpsUri = uri.toLowerCase().startsWith("http:") ?
                uri.replaceFirst("[hH][tT][tT][pP]://", "https://") :
                uri;
        return httpsUri.endsWith("/") ? httpsUri : httpsUri + "/";
    }

    /**
     * Probes {@code url} to establish whether the repository host answers at all. Anonymous first, as every
     * other request is, but a host that refuses unauthenticated requests without answering them — a connection
     * reset or a dropped TLS handshake rather than a 401 — must not be written off as unreachable until tried
     * with credentials. A repository declared to be behind authentication is often exactly such a host, so when
     * credentials are configured the probe is retried with them before concluding the repository is unreachable.
     */
    private ReachabilityResult reachable(MavenRepository repository, HttpSender.Method method, String url) {
        ReachabilityResult anonymous = reachable(applyTimeoutToRequest(repository, httpSender.newRequest(url).withMethod(method)));
        if (anonymous.isReachable() || anonymous.getReachability() == Reachability.PROXY_COULD_NOT_CONNECT ||
            !hasAuthentication(repository)) {
            return anonymous;
        }
        ReachabilityResult authenticated = reachable(applyAuthenticationAndTimeoutToRequest(repository, httpSender.newRequest(url).withMethod(method)));
        return authenticated.isReachable() ? authenticated : anonymous;
    }

    @Value
    private static class ReachabilityResult {
        Reachability reachability;
        @Nullable
        Throwable throwable;

        private static ReachabilityResult success() {
            return new ReachabilityResult(Reachability.SUCCESS, null);
        }

        public boolean isReachable() {
            return reachability == Reachability.SUCCESS || reachability == Reachability.ERROR;
        }

        public boolean isSuccess() {
            return reachability == Reachability.SUCCESS;
        }
    }

    enum Reachability {
        SUCCESS,
        ERROR,
        PROXY_COULD_NOT_CONNECT,
        UNREACHABLE
    }

    private ReachabilityResult reachable(HttpSender.Request.Builder request) {
        HttpSender.Request built = request.build();
        try {
            sendRequest(built, probeRetryPolicy);
            return ReachabilityResult.success();
        } catch (Throwable t) {
            if (t instanceof HttpSenderResponseException) {
                HttpSenderResponseException e = (HttpSenderResponseException) t;
                // response was returned from the server, but it was not a 200 OK. The server therefore exists.
                if (e.isServerReached()) {
                    return new ReachabilityResult(proxyCouldNotConnect(built.getUrl(), e) ?
                            Reachability.PROXY_COULD_NOT_CONNECT : Reachability.ERROR, t);
                }
            }
            return new ReachabilityResult(Reachability.UNREACHABLE, t);
        }
    }

    /**
     * Whether a proxy answered on its own behalf that it never reached {@code requested}'s host. That is the same
     * event as failing to connect to the host directly. Only a 502 or 504 qualifies, and only through a
     * {@code Proxy-Status} member naming that host as its next hop: an aggregating repository may report one of
     * its upstreams failing alongside an answer of its own, and that must not count against the aggregator.
     */
    static boolean proxyCouldNotConnect(URL requested, HttpSenderResponseException e) {
        Integer code = e.getResponseCode();
        if (code == null || (code != 502 && code != 504)) {
            return false;
        }
        for (ProxyStatus member : e.getProxyStatus()) {
            if (NEXT_HOP_NOT_REACHED.contains(member.getError()) &&
                member.getNextHop() != null && isNextHop(requested, member.getNextHop())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isNextHop(URL requested, String nextHop) {
        URI hop;
        try {
            hop = new URI(nextHop.contains("://") ? nextHop : "//" + nextHop);
        } catch (URISyntaxException e) {
            return false;
        }
        if (hop.getHost() == null || !hop.getHost().equalsIgnoreCase(requested.getHost())) {
            return false;
        }
        int hopPort = portOrDefault(hop.getPort(), hop.getScheme());
        int requestedPort = portOrDefault(requested.getPort(), requested.getProtocol());
        return hopPort == -1 || requestedPort == -1 || hopPort == requestedPort;
    }

    private static int portOrDefault(int port, @Nullable String scheme) {
        if (port != -1) {
            return port;
        } else if ("https".equalsIgnoreCase(scheme)) {
            return 443;
        } else if ("http".equalsIgnoreCase(scheme)) {
            return 80;
        }
        return -1;
    }

    private static boolean isPublishedWithGradleMetadata(byte[] pom) {
        return new String(pom, StandardCharsets.UTF_8).contains("published-with-gradle-metadata");
    }

    private static void addGradleModulePlatforms(RawPom rawPom, InputStream module) {
        for (Dependency dependency : RawGradleModule.parse(module).getDependencies("apiElements", "platform", "enforcedPlatform")) {
            String category = dependency.getAttributes().get("org.gradle.category");
            // Platform and enforcedPlatform dependencies are BOMs that should be in dependencyManagement,
            // not regular dependencies - they only provide version constraints
            if (dependency.getVersion() == null ||
                    !("platform".equalsIgnoreCase(category) || "enforcedPlatform".equalsIgnoreCase(category))) {
                continue;
            }
            if (rawPom.getDependencyManagement() == null || rawPom.getDependencyManagement().getDependencies() == null) {
                rawPom.setDependencyManagement(new RawPom.DependencyManagement(new RawPom.Dependencies()));
            }
            List<RawPom.Dependency> managed = requireNonNull(rawPom.getDependencyManagement().getDependencies()).getDependencies();
            String groupId = dependency.getGroupId() == null ? "" : dependency.getGroupId();
            if (managed.stream().noneMatch(m -> "import".equals(m.getScope()) &&
                    groupId.equals(m.getGroupId()) && dependency.getArtifactId().equals(m.getArtifactId()))) {
                managed.add(new RawPom.Dependency(groupId, dependency.getArtifactId(), dependency.getVersion(), "import", "pom", null, null, null));
            }
        }
    }

    private boolean jarExistsForPomUri(MavenRepository repo, String pomUrl) {
        String jarUrl = pomUrl.replaceAll("\\.pom$", ".jar");
        // If this host has already required authentication in this session, authenticate preemptively rather
        // than paying another anonymous round-trip. Otherwise probe anonymously first.
        String endpoint = endpointOrNull(URI.create(jarUrl));
        boolean preemptive = hasAuthentication(repo) && endpoint != null &&
                             ctx.getAuthenticationRequiredEndpoints().contains(endpoint);
        try {
            try {
                return Failsafe.with(retryPolicy).get(() -> {
                    HttpSender.Request request = preemptive ?
                            applyAuthenticationAndTimeoutToRequest(repo, httpSender.head(jarUrl)).build() :
                            applyTimeoutToRequest(repo, httpSender.head(jarUrl)).build();
                    try (HttpSender.Response response = httpSender.send(request)) {
                        return response.isSuccessful();
                    }
                });
            } catch (FailsafeException failsafeException) {
                Throwable cause = failsafeException.getCause();
                if (cause instanceof HttpSenderResponseException && !preemptive && hasAuthentication(repo) &&
                    ((HttpSenderResponseException) cause).isClientSideException()) {
                    return Failsafe.with(retryPolicy).get(() -> {
                        HttpSender.Request authenticated = applyAuthenticationAndTimeoutToRequest(repo, httpSender.head(jarUrl)).build();
                        try (HttpSender.Response response = httpSender.send(authenticated)) {
                            boolean successful = response.isSuccessful();
                            if (successful && endpoint != null) {
                                // Remember so later requests to this host authenticate preemptively
                                ctx.getAuthenticationRequiredEndpoints().add(endpoint);
                            }
                            return successful;
                        }
                    });
                }
            }
        } catch (Throwable e) {
            // Not interested in exceptions downloading the jar; we'll throw the original exception for the pom
        }
        return false;
    }


    /**
     * Replicates Apache Maven's DeferredCredentialsProvider behavior: request anonymously first and only send
     * credentials once the server challenges the anonymous request with a 4xx.
     */
    private byte[] requestAsAuthenticatedOrAnonymous(MavenRepository repo, String uriString) throws HttpSenderResponseException, IOException {
        // If this host has already required authentication in this session, authenticate preemptively rather
        // than paying another anonymous round-trip. Otherwise request anonymously first.
        String endpoint = endpointOrNull(URI.create(uriString));
        if (hasAuthentication(repo) && endpoint != null && ctx.getAuthenticationRequiredEndpoints().contains(endpoint)) {
            return sendRequest(applyAuthenticationAndTimeoutToRequest(repo, httpSender.get(uriString)).build());
        }
        try {
            return sendRequest(applyTimeoutToRequest(repo, httpSender.get(uriString)).build());
        } catch (HttpSenderResponseException e) {
            if (hasAuthentication(repo) && e.isClientSideException()) {
                return retryRequestWithCredentials(repo, uriString, e);
            } else {
                throw e;
            }
        }
    }

    private byte[] retryRequestWithCredentials(MavenRepository repo, String uriString, HttpSenderResponseException anonymousException) throws HttpSenderResponseException, IOException {
        boolean challenged = anonymousException.isAuthenticationChallenge();
        try {
            byte[] responseBody = sendRequest(applyAuthenticationAndTimeoutToRequest(repo, httpSender.get(uriString)).build());
            if (challenged) {
                rememberAuthenticationRequired(uriString);
            }
            return responseBody;
        } catch (HttpSenderResponseException retryException) {
            if (retryException.isAccessDenied()) {
                throw anonymousException;
            }
            if (challenged && retryException.isServerReached()) {
                rememberAuthenticationRequired(uriString);
            }
            throw retryException;
        }
    }

    /**
     * Call only once a 401 has been answered with credentials the endpoint did not refuse — the same two halves
     * Apache HttpClient's {@code AuthCache} arms on, the layer Maven Resolver's auth cache is built on. A 401 must
     * have happened, or the endpoint never asked for credentials and recording it would attach them to every later
     * request to a server that serves anonymously. The credentialed request, though, need only avoid a fresh
     * challenge and not succeed: resolution asks every repository in the list for every artifact, so most
     * credentialed requests to any one repository answer 404, and arming on a 200 alone would leave this set empty
     * for as long as a repository serves nothing but misses — every one of which then pays another anonymous
     * round-trip.
     */
    private void rememberAuthenticationRequired(String uriString) {
        String endpoint = endpointOrNull(URI.create(uriString));
        if (endpoint != null) {
            ctx.getAuthenticationRequiredEndpoints().add(endpoint);
        }
    }

    /**
     * Returns a Maven Repository with any applicable credentials as sourced from the ExecutionContext
     */
    private MavenRepository applyAuthenticationToRepository(MavenRepository repository) {
        return MavenRepositoryCredentials.apply(ctx.getCredentials(mavenSettings), repository);
    }

    /**
     * Applies connect/read timeouts from the repository and any matching server configuration, without sending
     * any credentials or configured HTTP headers. Used for anonymous-first requests.
     */
    private HttpSender.Request.Builder applyTimeoutToRequest(MavenRepository repository, HttpSender.Request.Builder request) {
        if (mavenSettings != null && mavenSettings.getServers() != null) {
            request.withConnectTimeout(repository.getTimeout() == null ? Duration.ofSeconds(10) : repository.getTimeout());
            request.withReadTimeout(repository.getTimeout() == null ? Duration.ofSeconds(30) : repository.getTimeout());
            for (MavenSettings.Server server : mavenSettings.getServers().getServers()) {
                if (server.getId().equals(repository.getId()) && server.getConfiguration() != null) {
                    MavenSettings.ServerConfiguration configuration = server.getConfiguration();
                    if (configuration.getTimeout() != null) {
                        request.withConnectTimeout(Duration.ofMillis(configuration.getTimeout()));
                        request.withReadTimeout(Duration.ofMillis(configuration.getTimeout()));
                    }
                }
            }
        }
        return request;
    }

    /**
     * Returns a request builder with timeouts, any configured HTTP headers, and an Authorization header when the
     * repository specifies credentials. Only used to retry once an anonymous request has been challenged with a 4xx.
     */
    private HttpSender.Request.Builder applyAuthenticationAndTimeoutToRequest(MavenRepository repository, HttpSender.Request.Builder request) {
        applyTimeoutToRequest(repository, request);
        for (MavenSettings.HttpHeader header : resolveHttpHeaders(repository)) {
            request.withHeader(header.getName(), header.getValue());
        }
        if (hasCredentials(repository)) {
            return request.withBasicAuthentication(repository.getUsername(), repository.getPassword());
        }
        return request;
    }

    /**
     * Whether an authenticated request to this repository would differ from an anonymous one at all, and so
     * whether retrying with authentication after a 4xx is worth a round-trip. A {@code <server>} may carry
     * only {@code <httpHeaders>} (a bearer token or PAT) with no username or password, which authenticates
     * just as much as basic credentials do. Mirrors {@code MavenArtifactDownloader#hasAuthentication}.
     */
    private boolean hasAuthentication(MavenRepository repository) {
        return hasCredentials(repository) || !resolveHttpHeaders(repository).isEmpty();
    }

    private List<MavenSettings.HttpHeader> resolveHttpHeaders(MavenRepository repository) {
        if (mavenSettings != null && mavenSettings.getServers() != null) {
            for (MavenSettings.Server server : mavenSettings.getServers().getServers()) {
                MavenSettings.ServerConfiguration configuration = server.getConfiguration();
                if (server.getId().equals(repository.getId()) && configuration != null &&
                    configuration.getHttpHeaders() != null) {
                    return configuration.getHttpHeaders();
                }
            }
        }
        return emptyList();
    }

    private static boolean hasCredentials(MavenRepository repository) {
        return repository.getUsername() != null && repository.getPassword() != null;
    }

    private static @Nullable String endpointOrNull(URI uri) {
        String host = uri.getHost();
        return host == null ? null : host + ':' + uri.getPort();
    }

    /**
     * Repositories are deduplicated by the URI that would be asked rather than by id: the id is Maven's
     * override key, but two declarations of one URL under different ids would cost a request each.
     */
    private static String uriKey(MavenRepository repository) {
        String uri = repository.getUri();
        if (uri.endsWith("/")) {
            uri = uri.substring(0, uri.length() - 1);
        }
        // Scheme and host are case-insensitive; the path is not
        int authorityStart = uri.indexOf("://");
        if (authorityStart < 0) {
            return uri;
        }
        int pathStart = uri.indexOf('/', authorityStart + 3);
        return pathStart < 0 ? uri.toLowerCase() : uri.substring(0, pathStart).toLowerCase() + uri.substring(pathStart);
    }

    private MavenRepository applyMirrors(MavenRepository repository) {
        return MavenRepositoryMirror.apply(mirrors, repository);
    }

    @Getter
    public static class HttpSenderResponseException extends Exception {
        @Nullable
        private final Integer responseCode;

        private final String body;

        private final List<ProxyStatus> proxyStatus;

        public HttpSenderResponseException(@Nullable Throwable cause, @Nullable Integer responseCode,
                                           String body) {
            this(cause, responseCode, body, emptyList());
        }

        public HttpSenderResponseException(@Nullable Throwable cause, @Nullable Integer responseCode,
                                           String body, List<ProxyStatus> proxyStatus) {
            super(cause);
            this.responseCode = responseCode;
            this.body = body;
            this.proxyStatus = proxyStatus;
        }

        /**
         * All 400s are considered client-side exceptions, but we only want to cache ones that are unlikely to change
         * if requested again in order to save on time spent making HTTP calls.
         * <br/>
         * For 408 TIMEOUT, 425 TOO_EARLY, and 429 TOO_MANY_REQUESTS, these are likely to change if not cached.
         */
        public boolean isClientSideException() {
            if (responseCode == null || responseCode < 400 || responseCode > 499) {
                return false;
            }
            return responseCode != 408 && responseCode != 425 && responseCode != 429;
        }

        @Override
        public String getMessage() {
            return responseCode == null ?
                    requireNonNull(getCause()).getMessage() :
                    "HTTP " + responseCode + ProxyStatus.render(proxyStatus);
        }

        public boolean isAccessDenied() {
            return responseCode != null && 400 < responseCode && responseCode <= 403;
        }

        /**
         * Only a 401 asks for credentials: a 403 is a decision about credentials already sent, and a 407 asks on
         * the proxy's behalf, which repository credentials would not answer.
         */
        public boolean isAuthenticationChallenge() {
            return responseCode != null && responseCode == 401;
        }

        public boolean isThrottled() {
            return responseCode != null && responseCode == 429;
        }

        // Any response code below 100 implies that no connection was made. Sometimes 0 or -1 is used for connection failures.
        // 408 is sometimes used for connection timeouts as well. So we cannot assume that a 408 means the server is reached
        public boolean isServerReached() {
            return responseCode != null && responseCode >= 100 && responseCode != 408;
        }
    }

    public boolean repositoryAcceptsVersion(MavenRepository repo, String version, @Nullable ResolvedPom containingPom) {

        if (version.endsWith("-SNAPSHOT")) {
            String snapshotsRaw = containingPom == null ? repo.getSnapshots() : containingPom.getValue(repo.getSnapshots());
            return snapshotsRaw == null || Boolean.parseBoolean(snapshotsRaw.trim());
        } else if ("https://repo.spring.io/milestone".equalsIgnoreCase(repo.getUri())) {
            // special case this repository since it will be so commonly used
            return version.matches(".*(M|RC)\\d+$");
        }

        String releasesRaw = containingPom == null ? repo.getReleases() : containingPom.getValue(repo.getReleases());
        return releasesRaw == null || Boolean.parseBoolean(releasesRaw.trim());
    }

    /**
     * Check if <tt>dir</tt> has a folder named <tt>versionPath</tt> and a pom file for the artifact.
     * Maven might have tried to download the artifact before and failed, so the folder might exist but contains only
     * a <tt>artifact-version.pom.lastUpdated</tt> file, indicating last time maven attempted to download the artifact.
     *
     * @param dir         root directory of the artifact
     * @param versionPath version path of the artifact
     * @param gav         the artifact
     * @return <tt>true</tt> if the artifact has a pom file, <tt>false</tt> otherwise.
     */
    private static boolean hasPomFile(Path dir, Path versionPath, GroupArtifactVersion gav) {
        String artifactPomFile = gav.getArtifactId() + "-" + versionPath.getFileName() + ".pom";
        return Files.exists(dir.resolve(versionPath.resolve(artifactPomFile)));
    }

    /**
     * Retrieves the classifier of a dependency from a provided resolved POM, if it exists.
     *
     * @param gav           The group, artifact, and version information of the dependency to locate.
     * @param containingPom The resolved POM that potentially contains the dependency information.
     *                      If null, the method will return null.
     * @return The classifier of the dependency within the provided POM, or null if no matching
     * dependency or classifier is found.
     */
    private static @Nullable String getClassifierFromContainingPom(GroupArtifactVersion gav, @Nullable ResolvedPom containingPom) {
        if (containingPom != null) {
            for (Dependency dep : containingPom.getRequestedDependencies()) {
                if (Objects.equals(dep.getGroupId(), gav.getGroupId())) {
                    if (Objects.equals(dep.getArtifactId(), gav.getArtifactId())) {
                        return dep.getClassifier();
                    }
                }
            }
        }
        return null;
    }

    /**
     * Normalizes a file:// URI so that non-ASCII characters are percent-encoded
     * and Windows backslashes are converted to forward slashes. Already-encoded
     * URIs pass through unchanged (idempotent).
     */
    static String normalizeFileUri(String uri) {
        String path;
        try {
            // getPath() decodes %C3%BC → ü, ensuring re-encoding is idempotent
            path = URI.create(uri).getPath();
        } catch (IllegalArgumentException e) {
            // Malformed (e.g. Windows backslashes) — extract path manually
            path = uri.substring(5).replaceFirst("^/+", "/");
        }

        path = path.replace('\\', '/');
        boolean trailingSlash = path.endsWith("/");
        if (!path.startsWith("/")) {
            path = "/" + path;
        }

        try {
            String normalized = new URI("file", "", path, null).toASCIIString();
            return trailingSlash && !normalized.endsWith("/") ? normalized + "/" : normalized;
        } catch (URISyntaxException e) {
            return uri;
        }
    }
}
