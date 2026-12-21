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
package org.openrewrite.maven.marketplace;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.ipc.http.HttpUrlConnectionSender;
import org.openrewrite.marketplace.RecipeBundle;
import org.openrewrite.marketplace.RecipeClassLoader;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.utilities.MavenArtifactDownloader;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MavenRecipeBundleResolverTest {

    // The partial result that a failed resolution keeps is not a recipe's classpath
    @Test
    void aRepositoryErrorReadsAsAnUnresolvedRecipe() throws IOException {
        try (MockWebServer repository = new MockWebServer()) {
            repository.setDispatcher(new okhttp3.mockwebserver.Dispatcher() {
                @Override
                public MockResponse dispatch(okhttp3.mockwebserver.RecordedRequest request) {
                    return new MockResponse().setResponseCode(500);
                }
            });
            repository.start();
            InMemoryExecutionContext ctx = new InMemoryExecutionContext();
            HttpSenderExecutionContextView.view(ctx).setHttpSender(new HttpUrlConnectionSender());
            MavenExecutionContextView.view(ctx)
                    .setAddCentralRepository(false)
                    .setAddLocalRepository(false)
                    .setRepositories(List.of(MavenRepository.builder()
                            .id("broken").uri(repository.url("/").toString()).build()));
            MavenArtifactDownloader downloader = new MavenArtifactDownloader(
                    SharedArtifactCache.get(), null, new HttpUrlConnectionSender(), t -> {
            }, ctx);

            MavenRecipeBundleResolver resolver = new MavenRecipeBundleResolver(ctx, downloader, RecipeClassLoader::new);
            RecipeBundle bundle = new RecipeBundle("maven", "org.example:recipes", "1.0", null, null);

            assertThatThrownBy(() -> resolver.resolve(bundle).read())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Unable to resolve recipe org.example:recipes:1.0");
        }
    }
}
