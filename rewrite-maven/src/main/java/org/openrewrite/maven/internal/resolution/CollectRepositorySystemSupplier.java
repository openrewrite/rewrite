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

import org.eclipse.aether.impl.ArtifactDescriptorReader;
import org.eclipse.aether.impl.MetadataResolver;
import org.eclipse.aether.impl.VersionResolver;

/**
 * The {@code RepositorySystem} that collects dependencies. It extends {@link HttpSenderRepositorySystemSupplier}, so
 * it uses the same transport as the system that builds models. It adds {@link PomArtifactDescriptorReader} to read
 * poms, {@link PinnedVersionResolver} for pinned snapshots, and {@link RegionMetadataResolver} to cache metadata.
 */
class CollectRepositorySystemSupplier extends HttpSenderRepositorySystemSupplier {

    @Override
    protected ArtifactDescriptorReader createArtifactDescriptorReader() {
        return new PomArtifactDescriptorReader();
    }

    @Override
    protected VersionResolver createVersionResolver() {
        return new PinnedVersionResolver(super.createVersionResolver());
    }

    @Override
    protected MetadataResolver createMetadataResolver() {
        return new RegionMetadataResolver(super.createMetadataResolver());
    }
}
