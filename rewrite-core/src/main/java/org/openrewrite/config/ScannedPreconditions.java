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
package org.openrewrite.config;

import lombok.RequiredArgsConstructor;
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Incubating;
import org.openrewrite.Recipe;
import org.openrewrite.SourceFile;

import java.nio.file.Path;
import java.util.*;

/**
 * Which files the YAML preconditions above a recipe hold for, recorded while scanning. It never keeps a file, so the
 * answer is unknown when a precondition depends on every source file.
 */
@Incubating(since = "8.145.0")
@RequiredArgsConstructor
public class ScannedPreconditions {
    private final Cursor rootCursor;
    private final ExecutionContext ctx;

    private final Map<DeclarativeRecipe, Map<Path, Answer>> answers = new IdentityHashMap<>();

    private enum Answer {
        MET, NOT_MET, UNKNOWN
    }

    /**
     * @param recipe The recipe scanning the file, as it appears in the recipe tree that is running.
     */
    public void scanned(Recipe recipe, SourceFile sourceFile) {
        Path path = sourceFile.getSourcePath();
        for (DeclarativeRecipe gate : DeclarativeRecipe.gates(recipe)) {
            answers.computeIfAbsent(gate, k -> new HashMap<>()).computeIfAbsent(path, k ->
                    !gate.preconditionsMet(sourceFile, false, rootCursor, ctx) ? Answer.NOT_MET :
                            gate.hasScanningPrecondition() ? Answer.UNKNOWN : Answer.MET);
        }
    }

    /**
     * @param ifUnknown What to return when a precondition depends on every source file.
     * @return False for a file that the recipe didn't scan.
     */
    public boolean isMet(Recipe recipe, Path path, boolean ifUnknown) {
        return DeclarativeRecipe.gates(recipe).stream()
                .map(gate -> answers.getOrDefault(gate, Collections.emptyMap()).getOrDefault(path, Answer.NOT_MET))
                .allMatch(answer -> answer == Answer.MET || ifUnknown && answer == Answer.UNKNOWN);
    }

    /**
     * Whether the preconditions hold for a file as it is now. Only call this once every file has been scanned.
     */
    public boolean isMet(Recipe recipe, SourceFile sourceFile) {
        return DeclarativeRecipe.gates(recipe).stream()
                .allMatch(gate -> gate.preconditionsMet(sourceFile, false, rootCursor, ctx) &&
                                  gate.preconditionsMet(sourceFile, true, rootCursor, ctx));
    }
}
