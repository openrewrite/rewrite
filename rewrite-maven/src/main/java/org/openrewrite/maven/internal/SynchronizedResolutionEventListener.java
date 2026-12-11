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
import org.openrewrite.maven.tree.*;

import java.util.List;

/**
 * Passes events on one at a time. Maven Resolver reads poms on several threads, but listeners were written for one.
 */
public class SynchronizedResolutionEventListener implements ResolutionEventListener {
    private final ResolutionEventListener delegate;

    public SynchronizedResolutionEventListener(ResolutionEventListener delegate) {
        this.delegate = delegate;
    }

    @Override
    public void downloadMetadata(GroupArtifactVersion gav) {
        synchronized (delegate) {
            delegate.downloadMetadata(gav);
        }
    }

    @Override
    public void download(GroupArtifactVersion gav) {
        synchronized (delegate) {
            delegate.download(gav);
        }
    }

    @Override
    public void downloadSuccess(ResolvedGroupArtifactVersion gav, @Nullable ResolvedPom containing) {
        synchronized (delegate) {
            delegate.downloadSuccess(gav, containing);
        }
    }

    @Override
    public void downloadError(GroupArtifactVersion gav, List<String> attemptedUris, @Nullable Pom containing) {
        synchronized (delegate) {
            delegate.downloadError(gav, attemptedUris, containing);
        }
    }

    @Override
    public void repository(MavenRepository mavenRepository, @Nullable ResolvedPom containing) {
        synchronized (delegate) {
            delegate.repository(mavenRepository, containing);
        }
    }

    @Override
    public void repositoryAccessFailed(String uri, Throwable e) {
        synchronized (delegate) {
            delegate.repositoryAccessFailed(uri, e);
        }
    }

    @Override
    public void repositoryAccessFailedPreviously(String uri) {
        synchronized (delegate) {
            delegate.repositoryAccessFailedPreviously(uri);
        }
    }
}
