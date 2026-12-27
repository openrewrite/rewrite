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

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.lang.ref.PhantomReference;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Private directories for Maven Resolver's local repositories and the metadata files resolution writes. Maven Resolver
 * stores the parent and BOM poms it downloads there, and later sessions of the same owner read them back, so each
 * directory lives exactly as long as its owner, a handle an {@code ExecutionContext} holds. Once the owner is garbage
 * collected, the next call to {@link #create} deletes its directory.
 * <p>
 * Every directory sits under one root per class loader in {@code java.io.tmpdir}, which a shutdown hook deletes. A JVM
 * that dies without running its hooks then leaves one directory, not one per {@code ExecutionContext}.
 * <p>
 * {@link java.io.File#deleteOnExit()} cannot do this job. It deletes only a directory that is empty when the JVM
 * exits, and a long-running process never exits.
 */
final class ScratchDirectories {
    private static final ReferenceQueue<Object> COLLECTED = new ReferenceQueue<>();

    // Keeps each reference reachable until its owner is collected, as a reference no one holds is never enqueued
    private static final Set<Scratch> LIVE = ConcurrentHashMap.newKeySet();

    private static @Nullable Path root;

    private ScratchDirectories() {
    }

    /**
     * Creates a directory that is deleted, with everything in it, once {@code owner} is garbage collected. The owner
     * must outlive every use of the directory, so it should be the object that holds the returned path.
     */
    static Path create(Object owner, String prefix) throws IOException {
        deleteCollected();
        Path dir = Files.createTempDirectory(root(), prefix);
        LIVE.add(new Scratch(owner, dir));
        return dir;
    }

    /**
     * Deletes the directories whose owners have been garbage collected.
     */
    private static void deleteCollected() {
        Reference<?> ref;
        while ((ref = COLLECTED.poll()) != null) {
            Scratch scratch = (Scratch) ref;
            LIVE.remove(scratch);
            deleteRecursively(scratch.dir);
        }
    }

    private static synchronized Path root() throws IOException {
        if (root == null) {
            Path created = Files.createTempDirectory("rewrite-maven-scratch-");
            try {
                Runtime.getRuntime().addShutdownHook(new Thread(() -> deleteRecursively(created),
                        "rewrite-maven-scratch-cleanup"));
            } catch (IllegalStateException shuttingDown) {
                // Nothing will run after this resolution, so there is no later chance to delete it either
            }
            root = created;
        } else if (!Files.isDirectory(root)) {
            // Something such as systemd-tmpfiles removed it while this JVM ran
            Files.createDirectories(root);
        }
        return root;
    }

    private static void deleteRecursively(Path path) {
        try {
            Files.walkFileTree(path, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException e) {
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, @Nullable IOException e) throws IOException {
                    Files.deleteIfExists(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // Best effort. What is left stays under the root, which the shutdown hook deletes.
        }
    }

    private static final class Scratch extends PhantomReference<Object> {
        final Path dir;

        Scratch(Object owner, Path dir) {
            super(owner, COLLECTED);
            this.dir = dir;
        }
    }
}
