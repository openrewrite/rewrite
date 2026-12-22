/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://docs.moderne.io/licensing/moderne-source-available-license
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.javascript;

import org.junit.jupiter.api.Test;
import org.junitpioneer.jupiter.ExpectedToFail;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.TreeVisitor;
import org.openrewrite.javascript.internal.NodeDependencyEdits;
import org.openrewrite.javascript.marker.NodeResolutionResult.PackageManager;
import org.openrewrite.json.JsonParser;

import java.lang.ref.Reference;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A dependency recipe's accumulator holds facts about the files it scans, not their text: on a monorepo whose lock is
 * most of its text, what the scan keeps stays a small part of what it read.
 */
class NodeDependencyEditsFootprintTest {

    private static final int MEMBERS = 200;
    private static final int LOCKED_PACKAGES = 4_000;

    @ExpectedToFail("the scan keeps the text of every lock, manifest and package-manager file")
    @Test
    void scanKeepsFactsNotText() {
        ExecutionContext ctx = new InMemoryExecutionContext();
        List<SourceFile> sources = monorepo(ctx);
        long read = 0;
        for (SourceFile sf : sources) {
            read += sf.printAll().length();
        }

        UpgradeDependencyVersion recipe = new UpgradeDependencyVersion("is-number", null, "^7.0.0");
        NodeDependencyEdits acc = recipe.getInitialValue(ctx);
        TreeVisitor<?, ExecutionContext> scanner = recipe.getScanner(acc);
        for (SourceFile sf : sources) {
            scanner.visit(sf, ctx);
        }

        long kept = retainedChars(acc);
        System.out.printf("scanned %d files, %,d chars; the accumulator keeps %,d chars (%.1f%%)%n",
                sources.size(), read, kept, 100.0 * kept / read);
        assertThat(kept).isLessThan(read / 20);
    }

    private static List<SourceFile> monorepo(ExecutionContext ctx) {
        List<SourceFile> sources = new ArrayList<>();
        StringBuilder lock = new StringBuilder("{\n  \"name\": \"mono\",\n  \"lockfileVersion\": 3,\n" +
                                               "  \"requires\": true,\n  \"packages\": {\n" +
                                               "    \"\": {\n      \"name\": \"mono\",\n" +
                                               "      \"workspaces\": [\n        \"packages/*\"\n      ]\n    }");
        for (int i = 0; i < MEMBERS; i++) {
            lock.append(",\n    \"packages/p").append(i).append("\": {\n      \"name\": \"p").append(i)
                    .append("\",\n      \"version\": \"1.0.0\",\n      \"dependencies\": {\n" +
                            "        \"is-number\": \"^7.0.0\"\n      }\n    }");
            sources.add(manifest(ctx, "packages/p" + i + "/package.json", "{\n  \"name\": \"p" + i +
                    "\",\n  \"version\": \"1.0.0\",\n  \"dependencies\": {\n    \"is-number\": \"^7.0.0\"\n  }\n}\n"));
        }
        for (int i = 0; i < LOCKED_PACKAGES; i++) {
            lock.append(",\n    \"node_modules/dep").append(i).append("\": {\n      \"version\": \"1.0.").append(i)
                    .append("\",\n      \"resolved\": \"https://registry.npmjs.org/dep").append(i)
                    .append("/-/dep").append(i).append("-1.0.").append(i).append(".tgz\",\n")
                    .append("      \"integrity\": \"sha512-").append(String.format("%086d", i)).append("==\",\n")
                    .append("      \"license\": \"MIT\"\n    }");
        }
        lock.append("\n  }\n}\n");
        sources.add(0, JsonParser.builder().build().parse(ctx, lock.toString()).findFirst().orElseThrow()
                .withSourcePath(Paths.get("package-lock.json")));
        sources.add(1, manifest(ctx, "package.json",
                "{\n  \"name\": \"mono\",\n  \"workspaces\": [\n    \"packages/*\"\n  ]\n}\n"));
        return sources;
    }

    private static SourceFile manifest(ExecutionContext ctx, String path, String text) {
        SourceFile sf = JsonParser.builder().build().parse(ctx, text).findFirst().orElseThrow()
                .withSourcePath(Paths.get(path));
        return sf.withMarkers(sf.getMarkers().add(Assertions.nodeResolutionResult(PackageManager.Npm,
                Assertions.dependency("is-number", "^7.0.0"))));
    }

    // the chars of every String reachable from the accumulator, through collections, arrays and this module's classes
    private static long retainedChars(Object root) {
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Object> todo = new ArrayDeque<>();
        todo.push(root);
        long chars = 0;
        while (!todo.isEmpty()) {
            Object o = todo.pop();
            if (!seen.add(o)) {
                continue;
            }
            if (o instanceof CharSequence) {
                chars += ((CharSequence) o).length();
            } else if (o instanceof Path) {
                // a path names a file, it holds none of its text
                continue;
            } else if (o instanceof Map) {
                for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet()) {
                    push(todo, e.getKey());
                    push(todo, e.getValue());
                }
            } else if (o instanceof Iterable) {
                for (Object e : (Iterable<?>) o) {
                    push(todo, e);
                }
            } else if (o instanceof Optional) {
                ((Optional<?>) o).ifPresent(e -> push(todo, e));
            } else if (o instanceof Reference) {
                push(todo, ((Reference<?>) o).get());
            } else if (o.getClass().isArray()) {
                if (!o.getClass().getComponentType().isPrimitive()) {
                    for (int i = 0; i < Array.getLength(o); i++) {
                        push(todo, Array.get(o, i));
                    }
                }
            } else if (!(o instanceof Enum) && inModule(o.getClass())) {
                for (Class<?> c = o.getClass(); inModule(c); c = c.getSuperclass()) {
                    for (Field f : c.getDeclaredFields()) {
                        if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) {
                            continue;
                        }
                        f.setAccessible(true);
                        try {
                            push(todo, f.get(o));
                        } catch (IllegalAccessException e) {
                            throw new IllegalStateException(e);
                        }
                    }
                }
            }
        }
        return chars;
    }

    private static boolean inModule(Class<?> c) {
        return c != null && c.getName().startsWith("org.openrewrite.javascript.");
    }

    private static void push(Deque<Object> todo, Object o) {
        if (o != null) {
            todo.push(o);
        }
    }
}
