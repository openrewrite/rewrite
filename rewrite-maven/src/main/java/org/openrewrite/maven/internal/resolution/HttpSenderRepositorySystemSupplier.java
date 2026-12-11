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

import org.eclipse.aether.spi.connector.filter.RemoteRepositoryFilterSource;
import org.eclipse.aether.spi.connector.transport.TransporterFactory;
import org.eclipse.aether.supplier.RepositorySystemSupplier;
import org.eclipse.aether.transport.file.FileTransporterFactory;

import java.util.HashMap;
import java.util.Map;

/**
 * Maven Resolver's standard {@link RepositorySystemSupplier} with two changes. {@link HttpSenderTransporterFactory} is
 * the only HTTP transport. Repository filters are off, because they download extra files that Maven 3.9 does not.
 * {@link CollectRepositorySystemSupplier} extends this class, so it gets the same changes.
 */
public class HttpSenderRepositorySystemSupplier extends RepositorySystemSupplier {

    @Override
    protected Map<String, TransporterFactory> createTransporterFactories() {
        Map<String, TransporterFactory> factories = new HashMap<>();
        factories.put(FileTransporterFactory.NAME, new FileTransporterFactory());
        // No Apache transport, so HttpSenderTransporter handles every http and https request.
        factories.put("openrewrite-http", new HttpSenderTransporterFactory());
        return factories;
    }

    @Override
    protected Map<String, RemoteRepositoryFilterSource> createRemoteRepositoryFilterSources() {
        return new HashMap<>();
    }
}
