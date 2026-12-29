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

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.apache.maven.model.building.ModelBuildingResult;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.ResolvedGroupArtifactVersion;

import java.util.Collections;
import java.util.Map;

/**
 * What {@link EffectiveModelBuilder#build} returns. It holds either a {@link ModelBuildingResult} or the failure that
 * {@link ModelBuildingErrors} made from Maven's error, never both. {@code servedBy} records the repository that
 * served each pom that was read.
 */
@Value
public class ModelBuildingOutcome {

    @Nullable ModelBuildingResult result;

    @Nullable Throwable failure;

    Map<ResolvedGroupArtifactVersion, MavenRepository> servedBy;

    Map<ResolvedGroupArtifactVersion, byte[]> reactorPomBytes;

    Map<ResolvedGroupArtifactVersion, Pom> reactorPoms;

    public boolean isSuccess() {
        return result != null;
    }

    public static ModelBuildingOutcome success(ModelBuildingResult result,
                                               Map<ResolvedGroupArtifactVersion, MavenRepository> servedBy) {
        return success(result, servedBy, Collections.emptyMap(), Collections.emptyMap());
    }

    public static ModelBuildingOutcome success(ModelBuildingResult result,
                                               Map<ResolvedGroupArtifactVersion, MavenRepository> servedBy,
                                               Map<ResolvedGroupArtifactVersion, byte[]> reactorPomBytes,
                                               Map<ResolvedGroupArtifactVersion, Pom> reactorPoms) {
        return new ModelBuildingOutcome(result, null, servedBy, reactorPomBytes, reactorPoms);
    }

    public static ModelBuildingOutcome failure(Throwable failure,
                                               Map<ResolvedGroupArtifactVersion, MavenRepository> servedBy) {
        return failure(failure, servedBy, Collections.emptyMap(), Collections.emptyMap());
    }

    public static ModelBuildingOutcome failure(Throwable failure,
                                               Map<ResolvedGroupArtifactVersion, MavenRepository> servedBy,
                                               Map<ResolvedGroupArtifactVersion, byte[]> reactorPomBytes,
                                               Map<ResolvedGroupArtifactVersion, Pom> reactorPoms) {
        return new ModelBuildingOutcome(null, failure, servedBy, reactorPomBytes, reactorPoms);
    }
}
