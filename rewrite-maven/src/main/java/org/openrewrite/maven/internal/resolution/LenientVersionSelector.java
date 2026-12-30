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

import org.eclipse.aether.RepositoryException;
import org.eclipse.aether.collection.UnsolvableVersionConflictException;
import org.eclipse.aether.util.graph.transformer.ConfigurableVersionSelector;
import org.eclipse.aether.util.graph.transformer.ConflictResolver;

/**
 * Selects versions nearest first, as Maven does. When the version ranges in a conflict can't all be met, Maven fails
 * the whole collect, and every scope with it. AndroidX poms pin their siblings to exact versions such as
 * {@code [1.7.0]}, so Android graphs often have such conflicts, which Gradle resolves. This selector then keeps the
 * nearest candidate instead.
 */
class LenientVersionSelector extends ConflictResolver.VersionSelector {

    private final ConfigurableVersionSelector.Nearest nearest = new ConfigurableVersionSelector.Nearest();
    private final ConfigurableVersionSelector strict = new ConfigurableVersionSelector(nearest);

    @Override
    public void selectVersion(ConflictResolver.ConflictContext context) throws RepositoryException {
        try {
            strict.selectVersion(context);
        } catch (UnsolvableVersionConflictException e) {
            ConflictResolver.ConflictItem winner = null;
            for (ConflictResolver.ConflictItem candidate : context.getItems()) {
                if (winner == null || nearest.isBetter(candidate, winner)) {
                    winner = candidate;
                }
            }
            context.setWinner(winner);
        }
    }
}
