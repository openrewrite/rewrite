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
package org.openrewrite.maven.internal;

import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenDownloadingExceptions;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.maven.tree.ResolvedPom;
import org.openrewrite.maven.tree.Scope;

import java.util.List;
import java.util.Map;

import static java.util.Collections.emptyList;

/**
 * Resolves poms with Maven's model builder and Maven Resolver. The implementation runs in a
 * {@link MavenResolverClassLoader}, so that it always uses the Maven classes rewrite-maven bundles.
 */
public interface MavenResolution {

    static MavenResolution get() {
        return MavenResolverClassLoader.resolution();
    }

    /**
     * @param mavenVersion the version of Maven that builds the project, or null when unknown. It picks the super POM
     *                     and whether the dependency management of dependencies applies.
     */
    default ResolvedPom effectivePom(Pom requested, Iterable<String> activeProfiles, @Nullable String mavenVersion,
                                     MavenPomDownloader downloader, ExecutionContext ctx) throws MavenDownloadingException {
        return effectivePom(requested, activeProfiles, mavenVersion, emptyList(), downloader, ctx);
    }

    /**
     * @param mavenVersion        the version of Maven that builds the project, or null when unknown. It picks the super POM.
     * @param initialRepositories repositories the caller adds to those the pom and the settings declare. A Gradle
     *                            recipe passes the repositories of the Gradle project this way.
     */
    ResolvedPom effectivePom(Pom requested, Iterable<String> activeProfiles, @Nullable String mavenVersion,
                             @Nullable List<MavenRepository> initialRepositories, MavenPomDownloader downloader,
                             ExecutionContext ctx) throws MavenDownloadingException;

    /**
     * Collects the dependency graph once and returns it for all four scopes.
     */
    Map<Scope, List<ResolvedDependency>> dependencyGraph(ResolvedPom pom, Iterable<String> activeProfiles,
                                                         MavenPomDownloader downloader, ExecutionContext ctx)
            throws MavenDownloadingExceptions;

    /**
     * One scope of {@link #dependencyGraph}.
     */
    List<ResolvedDependency> dependencyGraphScope(ResolvedPom pom, Scope scope, MavenPomDownloader downloader,
                                                  ExecutionContext ctx) throws MavenDownloadingExceptions;

    /**
     * The direct dependencies in one scope, without collecting their transitive dependencies.
     */
    List<ResolvedDependency> directDependencies(ResolvedPom pom, Scope scope, MavenPomDownloader downloader,
                                                ExecutionContext ctx) throws MavenDownloadingExceptions;
}
