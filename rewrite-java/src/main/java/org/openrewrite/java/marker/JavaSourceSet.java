/*
 * Copyright 2021 the original author or authors.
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
package org.openrewrite.java.marker;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.AccessLevel;
import lombok.EqualsAndHashCode;
import lombok.Setter;
import lombok.ToString;
import lombok.Value;
import lombok.With;
import lombok.experimental.NonFinal;
import org.jspecify.annotations.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Heavyweight;
import org.openrewrite.Incubating;
import org.openrewrite.PathUtils;
import org.openrewrite.SourceFile;
import org.openrewrite.java.internal.JavaTypeFactory;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.marker.SourceSet;
import org.openrewrite.scheduling.RecipeRunCycle;

import java.beans.ConstructorProperties;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.function.Function;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import static org.openrewrite.Tree.randomId;
import static org.openrewrite.internal.StringUtils.matchesGlob;

@Value
@EqualsAndHashCode(onlyExplicitlyIncluded = true)
@With
public class JavaSourceSet implements SourceSet, Heavyweight {
    @EqualsAndHashCode.Include
    UUID id;

    String name;

    List<JavaType.FullyQualified> classpath;

    /**
     * Mapping of a String taking the form "group:artifact:version" to the types provided by that artifact.
     * Does not include java standard library types.
     */
    Map<String, List<JavaType.FullyQualified>> gavToTypes;

    /**
     * Factory used to parse {@link org.openrewrite.java.JavaTemplate} snippets applied
     * inside source files in this source set. When attached, the factory's type
     * resolution shares canonical {@link JavaType.Class} instances with the surrounding
     * source file's parser rather than minting duplicates.
     * <p>
     * Transient and never serialized; consumers fall back to a fresh factory when null.
     */
    @NonFinal
    @Setter
    @With(AccessLevel.NONE)
    @JsonIgnore
    @ToString.Exclude
    transient @Nullable JavaTypeFactory typeFactory;

    public JavaSourceSet(UUID id, String name,
                         List<JavaType.FullyQualified> classpath,
                         Map<String, List<JavaType.FullyQualified>> gavToTypes) {
        this(id, name, classpath, gavToTypes, null);
    }

    @ConstructorProperties({"id", "name", "classpath", "gavToTypes", "typeFactory"})
    public JavaSourceSet(UUID id, String name,
                         List<JavaType.FullyQualified> classpath,
                         Map<String, List<JavaType.FullyQualified>> gavToTypes,
                         @Nullable JavaTypeFactory typeFactory) {
        this.id = id;
        this.name = name;
        this.classpath = classpath;
        this.gavToTypes = gavToTypes;
        this.typeFactory = typeFactory;
    }

    /**
     * Registry of project names whose dependencies have been mutated by an earlier recipe in
     * the current run, leaving their {@link #getClasspath() classpath} potentially stale. The
     * {@code org.openrewrite.maven.*} prefix is required by
     * {@link org.openrewrite.CursorValidatingExecutionContextView}'s allowlist for cross-recipe
     * ExecutionContext mutation; the registry itself is not Maven-specific.
     */
    private static final String DIRTY_CTX_KEY = "org.openrewrite.maven.dirtyJavaProjects";

    /**
     * @return the set of project names that have been marked dirty in the current recipe run,
     * or {@code null} when no project has been marked dirty. Returned set is the internal
     * registry; callers must not mutate it.
     */
    public static @Nullable Set<String> dirtyProjects(ExecutionContext ctx) {
        return ctx.getMessage(DIRTY_CTX_KEY);
    }

    /**
     * Whether a source file's classpath may be stale because a dependency-mutating recipe ran
     * earlier in this recipe run. When {@code sourceFile} carries a {@link ProjectIdentity}
     * marker the check is project-scoped; otherwise it falls back to "any project in the run is
     * dirty" so ambiguity-sensitive decisions still take the safe path conservatively.
     * <p>
     * This is a static accessor (not an instance method) so that callers which can't find a
     * {@link JavaSourceSet} on the source file can still consult the registry — the dirty signal
     * is project-scoped, not source-set-scoped.
     */
    public static boolean isDirty(ExecutionContext ctx, @Nullable SourceFile sourceFile) {
        Set<String> dirty = ctx.getMessage(DIRTY_CTX_KEY);
        if (dirty == null || dirty.isEmpty()) {
            return false;
        }
        if (sourceFile == null) {
            return true;
        }
        return sourceFile.getMarkers().findFirst(ProjectIdentity.class)
                .map(p -> dirty.contains(p.getProjectName()))
                .orElse(true);
    }

    /**
     * Producer-side: mark {@code projectName} as having had its classpath invalidated by a
     * dependency mutation earlier in this recipe run. Ambiguity-sensitive consumer recipes read
     * the registry via {@link #isDirty(ExecutionContext, SourceFile)} and take the safe path
     * when the project is dirty.
     */
    public static void markDirty(ExecutionContext ctx, String projectName) {
        ctx.putMessageInSet(DIRTY_CTX_KEY, projectName);
    }

    /**
     * Producer-side: mark the project identified by {@code sourceFile}'s {@link ProjectIdentity}
     * marker as dirty. No-op when {@code sourceFile} is {@code null} or has no project marker.
     */
    public static void markDirty(ExecutionContext ctx, @Nullable SourceFile sourceFile) {
        if (sourceFile == null) {
            return;
        }
        sourceFile.getMarkers().findFirst(ProjectIdentity.class)
                .ifPresent(p -> markDirty(ctx, p.getProjectName()));
    }

    private static final String DECLARED_TYPES_CTX_KEY = "org.openrewrite.java.declaredTypeChanges";

    /**
     * Records that the current recipe may rename types that source files declare, on this file or on one the run comes
     * to later. A run takes each file through all of its recipes before the next, so a recipe after this one reads
     * files before the declaring one is renamed. {@link #currentWithPending} tells it of the names that may still come.
     * <p>
     * Call it on every source file the recipe is run on, also on those it leaves alone, and before it changes any. A
     * recipe that starts a rename only on some files gives no sign of it on the files before the first of them.
     *
     * @param rename   identifies the rename, with its {@link Object#equals}, among those of the current recipe
     * @param newNames the new names by old of those that the rename may change among the names a source set lists
     */
    @Incubating(since = "8.143.0")
    public static void startRenamingDeclaredTypes(ExecutionContext ctx, Object rename,
                                                  Function<NavigableSet<String>, Map<String, String>> newNames) {
        RecipeRunCycle<?> cycle = ctx.getMessage(ExecutionContext.CURRENT_CYCLE);
        if (cycle != null) {
            declaredTypeChanges(ctx).start(cycle.getCycle(), cycle.getRecipePosition(), rename, newNames);
        }
    }

    /**
     * Records that the current recipe renamed types that a source file declares. Where a source set lists the types it
     * declares, the marker of each of its files names every one of them. Renaming one on those markers would change
     * every file of the source set, and of each that depends on it, so the markers stay as they are, and
     * {@link #current} gives recipes after this one the new names, on the files they visit from here on.
     *
     * @param renamed the new fully qualified names by old one, with those of nested types
     */
    @Incubating(since = "8.143.0")
    public static void renameDeclaredTypes(ExecutionContext ctx, Map<String, String> renamed) {
        RecipeRunCycle<?> cycle = ctx.getMessage(ExecutionContext.CURRENT_CYCLE);
        if (cycle != null && !renamed.isEmpty()) {
            declaredTypeChanges(ctx).rename(cycle.getCycle(), cycle.getRecipePosition(), renamed);
        }
    }

    /**
     * Records that the current recipe adds source files that declare types; see {@link #renameDeclaredTypes}. A
     * generated file isn't in any source set yet, so every source set lists the types from here on.
     *
     * @param added the fully qualified names of the types
     */
    @Incubating(since = "8.143.0")
    public static void addDeclaredTypes(ExecutionContext ctx, Collection<String> added) {
        RecipeRunCycle<?> cycle = ctx.getMessage(ExecutionContext.CURRENT_CYCLE);
        if (cycle != null && !added.isEmpty()) {
            declaredTypeChanges(ctx).add(cycle.getCycle(), cycle.getRecipePosition(), added);
        }
    }

    private static DeclaredTypeChanges declaredTypeChanges(ExecutionContext ctx) {
        return ctx.computeMessageIfAbsent(DECLARED_TYPES_CTX_KEY, k -> new DeclaredTypeChanges());
    }

    /**
     * The source set of a file as far as the run knows it: its {@link JavaSourceSet} marker, with the types that
     * recipes before the current one renamed or added so far. Read the classpath from here rather than from the
     * marker, which keeps the names from before the run. The result is for reading, and doesn't belong on a source file.
     * <p>
     * A type whose declaring file the run hasn't come to still has its old name here. Where a missing name would make
     * a change unsafe, use {@link #currentWithPending}.
     *
     * @return empty where the source file has no marker
     */
    @Incubating(since = "8.143.0")
    public static Optional<JavaSourceSet> current(SourceFile sourceFile, ExecutionContext ctx) {
        return current(sourceFile, ctx, false);
    }

    /**
     * Like {@link #current}, and lists besides each type the names that a rename started in this run may still give it.
     * It is for a reader that has to know that no type has a name, such as one that decides whether an import can go
     * or whether two wildcard imports conflict. A name that is listed may never come to be, so don't conclude from
     * it that the type exists.
     *
     * @return empty where the source file has no marker
     */
    @Incubating(since = "8.143.0")
    public static Optional<JavaSourceSet> currentWithPending(SourceFile sourceFile, ExecutionContext ctx) {
        return current(sourceFile, ctx, true);
    }

    private static Optional<JavaSourceSet> current(SourceFile sourceFile, ExecutionContext ctx, boolean withPending) {
        Optional<JavaSourceSet> sourceSet = sourceFile.getMarkers().findFirst(JavaSourceSet.class);
        DeclaredTypeChanges changes = ctx.getMessage(DECLARED_TYPES_CTX_KEY);
        RecipeRunCycle<?> cycle = ctx.getMessage(ExecutionContext.CURRENT_CYCLE);
        return changes == null || cycle == null ? sourceSet :
                sourceSet.map(s -> changes.read(s, cycle.getCycle(), cycle.getRecipePosition(), withPending));
    }

    /**
     * Add types for the given GAV key to this source set's classpath and gavToTypes mapping.
     *
     * @param gavKey a "group:artifact:version" string
     * @param types  the types provided by the artifact
     * @return a new JavaSourceSet with the types added
     */
    public JavaSourceSet addTypesForGav(String gavKey, List<JavaType.FullyQualified> types) {
        List<JavaType.FullyQualified> existing = gavToTypes.get(gavKey);
        if (existing != null && existing.equals(types)) {
            return this;
        }

        List<JavaType.FullyQualified> newClasspath = new ArrayList<>(classpath);
        newClasspath.addAll(types);

        Map<String, List<JavaType.FullyQualified>> newGavToTypes = new LinkedHashMap<>(gavToTypes);
        newGavToTypes.put(gavKey, types);

        return withClasspath(newClasspath).withGavToTypes(newGavToTypes);
    }

    /**
     * Remove all types associated with the given GAV key from this source set's classpath and gavToTypes mapping.
     *
     * @param gavKey a "group:artifact:version" string
     * @return a new JavaSourceSet with the types removed, or this instance if the key is not present
     */
    public JavaSourceSet removeTypesForGav(String gavKey) {
        if (gavToTypes.isEmpty() || !gavToTypes.containsKey(gavKey)) {
            return this;
        }
        Set<JavaType.FullyQualified> oldTypesSet = new HashSet<>(gavToTypes.get(gavKey));

        List<JavaType.FullyQualified> newClasspath = new ArrayList<>(classpath.size());
        for (JavaType.FullyQualified type : classpath) {
            if (!oldTypesSet.contains(type)) {
                newClasspath.add(type);
            }
        }

        Map<String, List<JavaType.FullyQualified>> newGavToTypes = new LinkedHashMap<>(gavToTypes);
        newGavToTypes.remove(gavKey);

        return withClasspath(newClasspath).withGavToTypes(newGavToTypes);
    }

    /**
     * Remove types from this source set whose GAV keys match the given groupId and artifactId glob patterns.
     *
     * @param groupIdPattern    glob pattern for groupId matching
     * @param artifactIdPattern glob pattern for artifactId matching
     * @return a new JavaSourceSet with matching types removed, or this instance if no keys match
     */
    public JavaSourceSet removeTypesMatching(String groupIdPattern, String artifactIdPattern) {
        if (gavToTypes.isEmpty()) {
            return this;
        }
        Set<String> keysToRemove = new HashSet<>();
        for (String key : gavToTypes.keySet()) {
            String[] parts = key.split(":");
            if (parts.length >= 2 &&
                matchesGlob(parts[0], groupIdPattern) &&
                matchesGlob(parts[1], artifactIdPattern)) {
                keysToRemove.add(key);
            }
        }
        if (keysToRemove.isEmpty()) {
            return this;
        }
        Set<JavaType.FullyQualified> typesToRemove = new HashSet<>();
        for (String key : keysToRemove) {
            typesToRemove.addAll(gavToTypes.get(key));
        }
        List<JavaType.FullyQualified> newClasspath = new ArrayList<>(classpath.size());
        for (JavaType.FullyQualified type : classpath) {
            if (!typesToRemove.contains(type)) {
                newClasspath.add(type);
            }
        }
        Map<String, List<JavaType.FullyQualified>> newGavToTypes = new LinkedHashMap<>(gavToTypes);
        for (String key : keysToRemove) {
            newGavToTypes.remove(key);
        }
        return withClasspath(newClasspath).withGavToTypes(newGavToTypes);
    }

    /**
     * Apply a transformation to the {@link JavaSourceSet} marker on a source file and replace it if changed.
     *
     * @param sf        the source file to update
     * @param transform a function that takes the current JavaSourceSet and returns an updated one
     * @return the source file with the updated marker, or unchanged if no JavaSourceSet is present or the transform is a no-op
     */
    public static SourceFile updateOnSourceFile(SourceFile sf, Function<JavaSourceSet, JavaSourceSet> transform) {
        Optional<JavaSourceSet> maybeSourceSet = sf.getMarkers().findFirst(JavaSourceSet.class);
        if (!maybeSourceSet.isPresent()) {
            return sf;
        }
        JavaSourceSet updated = transform.apply(maybeSourceSet.get());
        if (updated != maybeSourceSet.get()) {
            return sf.withMarkers(sf.getMarkers().setByType(updated));
        }
        return sf;
    }

    /**
     * Apply a transformation to the {@link JavaSourceSet} marker on a source file, using a cache keyed by
     * {@link JavaProject} ID and source set name to avoid redundant recomputation across files in the same source set.
     *
     * @param sf        the source file to update
     * @param cache     a mutable map used to cache updated JavaSourceSets across calls
     * @param transform a function that takes the current JavaSourceSet and returns an updated one
     * @return the source file with the updated marker, or unchanged if no JavaSourceSet/JavaProject is present
     */
    public static SourceFile updateOnSourceFile(SourceFile sf, Map<String, JavaSourceSet> cache,
                                                Function<JavaSourceSet, JavaSourceSet> transform) {
        Optional<JavaProject> maybeJp = sf.getMarkers().findFirst(JavaProject.class);
        Optional<JavaSourceSet> maybeSourceSet = sf.getMarkers().findFirst(JavaSourceSet.class);
        if (!maybeJp.isPresent() || !maybeSourceSet.isPresent()) {
            return sf;
        }
        String cacheKey = maybeJp.get().getId().toString() + ":" + maybeSourceSet.get().getName();
        JavaSourceSet cached = cache.get(cacheKey);
        if (cached != null) {
            if (cached == maybeSourceSet.get()) {
                return sf;
            }
            return sf.withMarkers(sf.getMarkers().setByType(cached));
        }
        JavaSourceSet updated = transform.apply(maybeSourceSet.get());
        if (updated != maybeSourceSet.get()) {
            cache.put(cacheKey, updated);
            return sf.withMarkers(sf.getMarkers().setByType(updated));
        }
        return sf;
    }

    /**
     * Extract type information from the provided classpath.
     */
    public static JavaSourceSet build(String sourceSetName, Collection<Path> classpath) {
        List<JavaType.FullyQualified> types = getJavaStandardLibraryTypes();
        Map<String, List<JavaType.FullyQualified>> gavToTypes = new LinkedHashMap<>();
        for (Path path : classpath) {
            List<JavaType.FullyQualified> typesFromPath = typesFromPath(path, null);

            types.addAll(typesFromPath);
            String gav = gavFromPath(path);
            if (gav != null) {
                gavToTypes.put(gav, typesFromPath);
            }
        }
        return new JavaSourceSet(randomId(), sourceSetName, types, gavToTypes);
    }

    /**
     * Assuming the provided path is to a jar file in a local maven repository or Gradle cache, derive the GAV coordinate from it.
     * If no GAV can be determined returns null.
     */
    static @Nullable String gavFromPath(Path path) {
        String pathStr = PathUtils.separatorsToUnix(path.toString());
        List<String> pathParts = Arrays.asList(pathStr.split("/"));
        // Example maven path: ~/.m2/repository/org/openrewrite/rewrite-core/8.32.0/rewrite-core-8.32.0.jar
        // Example gradle path: ~/.gradle/caches/modules-2/files-2.1/org.openrewrite/rewrite-core/8.32.0/64ddcc371f1bf29593b4b27e907757d5554d1a83/rewrite-core-8.32.0.jar
        // Example typetable path: ~/.rewrite/classpath/.tt/org/junit/jupiter/junit-jupiter-api/6.0.0-RC3

        // Either of these directories may be relocated, so a fixed index is unreliable
        String groupId = null;
        String artifactId = null;
        String version = null;
        try {
            if (pathStr.contains("modules-2/files-2.1") && pathParts.size() >= 5) {
                groupId = pathParts.get(pathParts.size() - 5);
                artifactId = pathParts.get(pathParts.size() - 4);
                version = pathParts.get(pathParts.size() - 3);
            } else if (pathParts.contains(".tt")) {
                int ttIndex = pathParts.indexOf(".tt");
                int last = pathParts.size() - 1;
                // Legacy layout ends at the version directory; post-#7528 layout adds
                // a trailing <artifact>-<version>.jar file inside the version directory.
                int versionIndex = pathParts.get(last).endsWith(".jar") ? last - 1 : last;
                int artifactIndex = versionIndex - 1;
                if (artifactIndex - (ttIndex + 1) >= 1) {
                    groupId = String.join(".", pathParts.subList(ttIndex + 1, artifactIndex));
                    artifactId = pathParts.get(artifactIndex);
                    version = pathParts.get(versionIndex);
                }
            } else if (pathParts.size() >= 4) {
                version = pathParts.get(pathParts.size() - 2);
                artifactId = pathParts.get(pathParts.size() - 3);
                // Unknown how many of the next several path parts will together comprise the groupId
                // Maven repository root will have a "repository.xml" file
                StringBuilder groupIdBuilder = new StringBuilder();
                int i = pathParts.size() - 3;
                while (i > 0) {
                    Path maybeRepositoryRoot = Paths.get(String.join("/", pathParts.subList(0, i)));
                    if (maybeRepositoryRoot.endsWith("repository") || Files.exists(maybeRepositoryRoot.resolve("repository.xml"))) {
                        groupId = groupIdBuilder.substring(1); // Trim off the preceding "."
                        break;
                    }
                    groupIdBuilder.insert(0, "." + pathParts.get(i - 1));
                    i--;
                }
            }
        } catch (Exception e) {
            return null;
        }
        if (groupId == null || artifactId == null || version == null) {
            return null;
        }
        return groupId + ":" + artifactId + ":" + version;
    }


    // Worth caching as there is typically substantial overlap in dependencies in use within the same repository
    // Even a single module project will typically have at least two source sets, main and test
    public static List<JavaType.FullyQualified> typesFromPath(Path path, @Nullable String acceptPackage) {
        List<JavaType.FullyQualified> types = new ArrayList<>();
        try {
            forEachClass(path, acceptPackage, (className, classFile) -> types.add(JavaType.ShallowClass.build(className)));
        } catch (IOException e) {
            // Partial results better than no results
        }
        return types;
    }

    private interface ClassFileVisitor {
        void visit(String className, ClassFileOpener classFile) throws IOException;
    }

    private interface ClassFileOpener {
        InputStream open() throws IOException;
    }

    private static void forEachClass(Path path, @Nullable String acceptPackage, ClassFileVisitor visitor) throws IOException {
        // Paths will be to either directories of class files or jar files
        if (Files.isRegularFile(path)) {
            try (JarFile jarFile = new JarFile(path.toFile())) {
                Enumeration<JarEntry> entries = jarFile.entries();
                while (entries.hasMoreElements()) {
                    JarEntry entry = entries.nextElement();
                    String className = classNameOf(entry.getName(), acceptPackage);
                    if (className != null) {
                        visitor.visit(className, () -> jarFile.getInputStream(entry));
                    }
                }
            }
        } else {
            Files.walkFileTree(path, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    String className = classNameOf(path.relativize(file).toString(), acceptPackage);
                    if (className != null) {
                        visitor.visit(className, () -> Files.newInputStream(file));
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        }
    }

    private static @Nullable String classNameOf(String entryName, @Nullable String acceptPackage) {
        if (!entryName.endsWith(".class") || isMetaInfEntry(entryName)) {
            return null;
        }
        String className = entryName.substring(0, entryName.length() - ".class".length()).replace('/', '.');
        boolean inPackage = acceptPackage == null || className.startsWith(acceptPackage + ".");
        return inPackage && isDeclarable(className) ? className : null;
    }

    /**
     * Per the JAR specification {@code META-INF/} is reserved for metadata (manifests, services, multi-release
     * versioned entries, etc.) and never contains application classes. Any {@code .class} file under this directory
     * would otherwise yield an FQN like {@code META-INF.versions.9.foo.Bar} that collides with the base-path entry in
     * downstream consumers that dedupe by FQN.
     */
    static boolean isMetaInfEntry(String entryName) {
        String normalized = entryName.replace('\\', '/');
        return normalized.startsWith("META-INF/");
    }

    private static List<JavaType.FullyQualified> typesFrom(List<String> typeNames) {
        List<JavaType.FullyQualified> types = new ArrayList<>(typeNames.size());
        for (String typeName : typeNames) {
            types.add(JavaType.ShallowClass.build(typeName));
        }
        return types;
    }

    private static List<JavaType.FullyQualified> getJavaStandardLibraryTypes() {
        return typesFrom(JavaStandardLibrary.TYPE_NAMES);
    }

    private static class JavaStandardLibrary {
        // Only the field lives here: JDK 8 runs every call into a class still being initialized on a slow path
        static final List<String> TYPE_NAMES = scanJavaStandardLibrary();
    }

    /**
     * The public {@code java.*} types of the running JDK, from {@code rt.jar} on Java 8 and every {@code jrt:/} module on 9+.
     */
    private static List<String> scanJavaStandardLibrary() {
        Set<String> publicTypes = new LinkedHashSet<>();
        ClassFileVisitor collectPublic = (className, classFile) -> {
            try (InputStream is = classFile.open()) {
                if (isPublic(className, is)) {
                    publicTypes.add(className);
                }
            }
        };
        try {
            Path rtJar = Paths.get(System.getProperty("java.home"), "lib", "rt.jar");
            if (Files.isRegularFile(rtJar)) {
                forEachClass(rtJar, "java", collectPublic);
            } else {
                try (DirectoryStream<Path> modules = Files.newDirectoryStream(
                        FileSystems.getFileSystem(URI.create("jrt:/")).getPath("/modules"))) {
                    for (Path module : modules) {
                        forEachClass(module, "java", collectPublic);
                    }
                }
            }
        } catch (IOException e) {
            // Partial results better than no results
        }

        List<String> typeNames = new ArrayList<>(publicTypes.size());
        for (String typeName : publicTypes) {
            if (isEnclosedByPublicTypes(typeName, publicTypes)) {
                typeNames.add(typeName);
            }
        }
        return typeNames;
    }

    /**
     * A nested class's declared visibility is only recorded in its InnerClasses entry, not its own access flags.
     */
    private static boolean isPublic(String className, InputStream classFile) throws IOException {
        ClassReader classReader;
        try {
            classReader = new ClassReader(classFile);
        } catch (IllegalArgumentException e) {
            // Class file version newer than this ASM supports; keeping the type beats failing the whole scan
            return true;
        }
        int[] access = {classReader.getAccess()};
        if (className.indexOf('$') != -1) {
            String internalName = classReader.getClassName();
            classReader.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visitInnerClass(String name, @Nullable String outerName, @Nullable String innerName, int innerAccess) {
                    if (name.equals(internalName)) {
                        access[0] = innerAccess;
                    }
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG);
        }
        return (access[0] & Opcodes.ACC_PUBLIC) != 0 && (access[0] & Opcodes.ACC_SYNTHETIC) == 0;
    }

    private static boolean isEnclosedByPublicTypes(String className, Set<String> publicTypes) {
        for (int i = className.indexOf('$'); i != -1; i = className.indexOf('$', i + 1)) {
            if (!publicTypes.contains(className.substring(0, i))) {
                return false;
            }
        }
        return true;
    }

    static boolean isDeclarable(String className) {
        int dotIndex = Math.max(className.lastIndexOf("."), className.lastIndexOf('$'));
        return dotIndex != -1 && dotIndex < className.length() - 1 && Character.isJavaIdentifierStart(className.charAt(dotIndex + 1));
    }
}
