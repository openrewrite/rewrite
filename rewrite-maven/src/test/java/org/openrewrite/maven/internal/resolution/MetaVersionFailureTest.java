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

import okhttp3.mockwebserver.MockResponse;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.maven.internal.resolution.SyntheticHarness.dependencies;
import static org.openrewrite.maven.internal.resolution.SyntheticHarness.rootPom;

class MetaVersionFailureTest {

    // The status tells whoever reads the failure to fix the repository's credentials
    @Test
    void metadataARepositoryRefusedIsReportedWithItsStatus() {
        try (MockMavenRepo repo = new MockMavenRepo()) {
            repo.serve("/org/example/lib/maven-metadata.xml", request -> new MockResponse().setResponseCode(401));
            SyntheticHarness.Session session =
              new SyntheticHarness.Session(ctx -> ctx.setRepositories(List.of(repo.repo("mock"))));

            session.resolve(rootPom(dependencies("org.example:lib:RELEASE")));

            assertThat(session.errors).isNotEmpty();
            assertThat(session.errors).anyMatch(e -> String.valueOf(e.getMessage()).contains(repo.url() + ": HTTP 401"));
        }
    }
}
