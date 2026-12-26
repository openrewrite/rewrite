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
package org.openrewrite.java.internal;

import org.openrewrite.Parser;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Lombok runs on a parse's inputs, never on the classes javac reads from the sourcepath. A class that uses Lombok and
 * is read from there lacks the members Lombok generates, so whatever refers to them is typed as if they didn't exist.
 * <p>
 * This keeps track of the sourcepath files that use Lombok and that a parse reaches, so they can be passed as inputs
 * Lombok processes but that are neither attributed nor returned. Which classes a parse reaches depends on what Lombok
 * generates in the ones it has reached, so a parser tries again until no new one turns up. What an attempt reached is
 * known only once its trees are mapped: mapping reaches further than attribution, into the members of every class it
 * maps and into Javadoc references.
 */
public final class SourcepathLombok {

    private SourcepathLombok() {
    }

    /**
     * Whether any file under the sourcepath mentions Lombok. When none does, a parse needs no second attempt.
     */
    public static boolean anyUsesLombok(Collection<Path> sourcepath) {
        for (Path root : sourcepath) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (java.util.stream.Stream<Path> files = Files.walk(root)) {
                if (files.anyMatch(f -> f.toString().endsWith(".java") && Files.isRegularFile(f) && usesLombok(f))) {
                    return true;
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return false;
    }

    /**
     * The sourcepath files that use Lombok and that a parse of some inputs has reached so far.
     */
    public static final class Reach {
        private final Set<Path> taken = new HashSet<>();
        private final Map<Path, Boolean> usesLombok = new HashMap<>();
        private final List<Parser.Input> context = new ArrayList<>();

        public Reach(List<Parser.Input> inputs) {
            for (Parser.Input input : inputs) {
                taken.add(normalize(input.getPath()));
            }
        }

        /**
         * @return the files to pass as inputs that are processed but neither attributed nor returned
         */
        public List<Parser.Input> context() {
            return context;
        }

        /**
         * @param read the source files a parse with the current context entered classes from, its inputs aside
         * @return whether any of them uses Lombok and is not yet in the context, in which case it is now
         */
        public boolean grew(Set<Path> read) {
            List<Path> more = new ArrayList<>();
            for (Path r : read) {
                Path p = normalize(r);
                if (!taken.contains(p) && usesLombok.computeIfAbsent(p, SourcepathLombok::usesLombok)) {
                    more.add(p);
                }
            }
            if (more.isEmpty()) {
                return false;
            }
            Collections.sort(more);
            for (Path p : more) {
                taken.add(p);
                context.add(Parser.Input.fromFile(p));
            }
            return true;
        }
    }

    private static Path normalize(Path p) {
        return p.toAbsolutePath().normalize();
    }

    /**
     * Whether a file mentions Lombok at all. A file that mentions it without using it costs time, never correctness.
     */
    private static boolean usesLombok(Path p) {
        try {
            return new String(Files.readAllBytes(p), StandardCharsets.UTF_8).contains("lombok");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
