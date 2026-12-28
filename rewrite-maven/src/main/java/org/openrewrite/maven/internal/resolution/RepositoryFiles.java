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

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.metadata.Metadata;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.spi.connector.layout.RepositoryLayoutProvider;
import org.eclipse.aether.spi.connector.transport.GetTask;
import org.eclipse.aether.spi.connector.transport.Transporter;
import org.eclipse.aether.spi.connector.transport.TransporterProvider;
import org.eclipse.aether.transfer.NoRepositoryLayoutException;
import org.eclipse.aether.transfer.NoTransporterException;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.URI;

/**
 * Reads poms and metadata from repositories into memory. Maven Resolver itself can only download to a file.
 */
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class RepositoryFiles {

    /** The session config property that holds the session's {@link RepositoryFiles}. */
    static final String SESSION_KEY = "openrewrite.repositoryFiles";

    private final TransporterProvider transporters;
    private final RepositoryLayoutProvider layouts;

    static RepositoryFiles from(RepositorySystemSession session) {
        Object value = session.getConfigProperties().get(SESSION_KEY);
        if (!(value instanceof RepositoryFiles)) {
            throw new IllegalStateException("no RepositoryFiles in session config property '" + SESSION_KEY + "'");
        }
        return (RepositoryFiles) value;
    }

    /**
     * @throws FileNotFoundException When the repository says that it doesn't have the artifact.
     */
    byte[] read(RepositorySystemSession session, RemoteRepository repository, Artifact artifact) throws IOException {
        try {
            return read(session, repository, layouts.newRepositoryLayout(session, repository).getLocation(artifact, false));
        } catch (NoRepositoryLayoutException e) {
            throw new IOException(e);
        }
    }

    /**
     * @throws FileNotFoundException When the repository says that it doesn't have the metadata.
     */
    byte[] read(RepositorySystemSession session, RemoteRepository repository, Metadata metadata) throws IOException {
        try {
            return read(session, repository, layouts.newRepositoryLayout(session, repository).getLocation(metadata, false));
        } catch (NoRepositoryLayoutException e) {
            throw new IOException(e);
        }
    }

    private byte[] read(RepositorySystemSession session, RemoteRepository repository, URI location) throws IOException {
        try (Transporter transporter = transporters.newTransporter(session, repository)) {
            GetTask task = new GetTask(location);
            try {
                transporter.get(task);
            } catch (Exception e) {
                if (transporter.classify(e) == Transporter.ERROR_NOT_FOUND) {
                    throw (IOException) new FileNotFoundException(location + " not found in " + repository.getId())
                            .initCause(e);
                }
                throw e instanceof IOException ? (IOException) e : new IOException(e);
            }
            return task.getDataBytes();
        } catch (NoTransporterException e) {
            throw new IOException(e);
        }
    }
}
