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
package org.openrewrite.java.style;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.type.WritableTypeId;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.jsontype.TypeSerializer;
import lombok.AllArgsConstructor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.Setter;
import lombok.With;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.JavaPrinter;
import org.openrewrite.java.JavaStyle;
import org.openrewrite.java.internal.ImportComments;
import org.openrewrite.java.tree.*;
import org.openrewrite.marker.Markers;
import org.openrewrite.style.Style;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptySet;
import static java.util.Collections.singletonList;
import static java.util.stream.Collectors.*;
import static org.openrewrite.internal.ListUtils.concatAll;
import static org.openrewrite.internal.StreamUtils.distinctBy;

/**
 * A Java Style to define how imports are grouped and ordered. Additionally, this style provides configuration to dictate
 * how wildcard folding should be applied when multiple imports are in the same package or on the same, statically-imported
 * type.
 * <P><P>
 * The import layout consist of three properties:
 * <P><P>
 * <li>classCountToUseStarImport  - How many imports from the same package must be present before they should be collapsed into a star import. The default is 5.</li>
 * <li>nameCountToUseStarImport - How many static imports from the same type must be present before they should be collapsed into a static star import. The default is 3.</li>
 * <li>layout - An ordered list of import groupings which define exactly how imports should be organized within a compilation unit.</li>
 * <li>packagesToFold - An ordered list of packages which are folded when 1 or more types are in use.</li>
 */
@EqualsAndHashCode
@AllArgsConstructor(onConstructor_ = @__({@JsonCreator}))
@With
@Getter
@JsonDeserialize(using = Deserializer.class)
@JsonSerialize(using = Serializer.class)
public class ImportLayoutStyle implements JavaStyle {

    private final @Nullable Integer classCountToUseStarImport;

    private final @Nullable Integer nameCountToUseStarImport;

    private final @Nullable List<Block> layout;

    private final @Nullable List<Block> packagesToFold;

    public int getClassCountToUseStarImport() {
        return classCountToUseStarImport != null ? classCountToUseStarImport : 5;
    }

    public int getNameCountToUseStarImport() {
        return nameCountToUseStarImport != null ? nameCountToUseStarImport : 3;
    }

    public List<Block> getLayout() {
        return layout == null || layout.isEmpty() ? IntelliJ.importLayout().getLayout() : layout;
    }

    public List<Block> getPackagesToFold() {
        return packagesToFold != null ? packagesToFold : emptyList();
    }

    /**
     * Merges two ImportLayoutStyles by combining their non-null fields.
     * <p>
     * Different Checkstyle modules configure different aspects of import layout:
     * <ul>
     *   <li>{@code AvoidStarImport} configures star import thresholds but not layout</li>
     *   <li>{@code ImportOrder} and {@code CustomImportOrder} configure layout but not star import thresholds</li>
     * </ul>
     * This merge preserves explicitly configured (non-null) values from both styles rather than
     * discarding one entirely. For each field, the higher priority's value is used if non-null,
     * otherwise the lower priority's value is kept. Packages to fold are combined from both styles.
     */
    @Override
    public Style merge(Style higherPriority) {
        if (!(higherPriority instanceof ImportLayoutStyle)) {
            return this;
        }
        ImportLayoutStyle hp = (ImportLayoutStyle) higherPriority;

        return new ImportLayoutStyle(
                hp.classCountToUseStarImport != null ? hp.classCountToUseStarImport : this.classCountToUseStarImport,
                hp.nameCountToUseStarImport != null ? hp.nameCountToUseStarImport : this.nameCountToUseStarImport,
                hp.layout != null ? hp.layout : this.layout,
                concatAll(this.packagesToFold, hp.packagesToFold)
        );
    }

    /**
     * Adds a new import in a block that best represents the import layout style without
     * re-ordering any of the existing imports, i.e. a minimally invasive add.
     *
     * @param originalImports The import list before inserting.
     * @param toAdd           The import to add.
     * @param pkg             A package declaration, if one exists.
     * @return The import list with a new import added.
     */
    public List<JRightPadded<J.Import>> addImport(List<JRightPadded<J.Import>> originalImports,
                                                  J.Import toAdd, J.@Nullable Package pkg,
                                                  Collection<JavaType.FullyQualified> classpath) {
        return addImport(originalImports, toAdd, pkg, classpath, false);
    }

    public List<JRightPadded<J.Import>> addImport(List<JRightPadded<J.Import>> originalImports,
                                                  J.Import toAdd, J.@Nullable Package pkg,
                                                  Collection<JavaType.FullyQualified> classpath,
                                                  boolean classpathDirty) {
        JRightPadded<J.Import> paddedToAdd = new JRightPadded<>(toAdd, Space.EMPTY, Markers.EMPTY);

        if (originalImports.isEmpty()) {
            paddedToAdd = pkg == null ? paddedToAdd : paddedToAdd.withElement(paddedToAdd.getElement().withPrefix(Space.format("\n\n")));
            paddedToAdd = isPackageAlwaysFolded(getPackagesToFold(), paddedToAdd.getElement()) ? paddedToAdd.withElement(paddedToAdd.getElement().withQualid(
                    paddedToAdd.getElement().getQualid().withName(
                            paddedToAdd.getElement().getQualid().getName().withSimpleName("*")
                    )
            )) : paddedToAdd;
            return singletonList(paddedToAdd);
        }

        // Do not add the import if it is already present.
        JavaType addedType = paddedToAdd.getElement().getQualid().getType();
        for (JRightPadded<J.Import> originalImport : originalImports) {
            if (addedType != null && TypeUtils.isOfType(addedType, originalImport.getElement().getQualid().getType())) {
                return originalImports;
            }
        }

        // The ideal ordering below folds an import into an existing star import of its own package, so it cannot place it
        int coveringStar = indexOfCoveringStarImport(originalImports, paddedToAdd);
        if (coveringStar >= 0) {
            return addAfterCoveringStarImport(originalImports, paddedToAdd, coveringStar);
        }

        // don't star fold just yet, because we are only going to star fold adjacent imports along with
        // the import to add at most. we don't even want to star fold other non-adjacent imports in the same
        // block that should be star folded according to the layout style (minimally invasive change).
        List<JRightPadded<J.Import>> ideallyOrdered =
                new ImportLayoutStyle(Integer.MAX_VALUE, Integer.MAX_VALUE, getLayout(), getPackagesToFold())
                        .orderImports(ListUtils.concat(originalImports, paddedToAdd), new HashSet<>());

        JRightPadded<J.Import> before = null;
        JRightPadded<J.Import> after = null;

        Block addToBlock = block(paddedToAdd);
        int insertPosition = 0;

        for (int i = 0; i < ideallyOrdered.size(); i++) {
            JRightPadded<J.Import> anImport = ideallyOrdered.get(i);
            if (anImport.getElement().isScope(paddedToAdd.getElement())) {
                before = i > 0 ? ideallyOrdered.get(i - 1) : null;
                after = i + 1 < ideallyOrdered.size() ? ideallyOrdered.get(i + 1) : null;
                if (before != null) {
                    // Use the "before" import to determine insertion point.
                    // Find the import in the original list to establish insertion position.
                    for (int j = 0; j < originalImports.size(); j++) {
                        if (after != null && after.getElement().equals(originalImports.get(j).getElement()) && addToBlock.accept(after)) {
                            insertPosition = j;
                            break;
                        } else if (before.getElement().equals(originalImports.get(j).getElement())) {
                            insertPosition = j + 1;
                            after = insertPosition < originalImports.size() ? originalImports.get(insertPosition) : null;
                            break;
                        }
                    }
                } else if (after != null) {
                    // Otherwise, "after" as the basis for the insertion.
                    // Find the import in the original list to establish insertion position.
                    for (int j = 0; j < originalImports.size(); j++) {
                        if (after.getElement().equals(originalImports.get(j).getElement())) {
                            insertPosition = j;
                            before = j > 0 ? originalImports.get(insertPosition - 1) : null;
                            break;
                        }
                    }
                }
                break;
            }
        }

        AtomicBoolean isNewBlock = new AtomicBoolean(false);
        boolean movedFirstPrefix = false;
        if (!(insertPosition == 0 && pkg == null)) {
            if (before == null) {
                //noinspection ConstantValue
                if (pkg != null) {
                    Space prefix = originalImports.get(0).getElement().getPrefix();
                    paddedToAdd = paddedToAdd.withElement(paddedToAdd.getElement().withPrefix(prefix));
                    movedFirstPrefix = true;
                }
            } else if (block(before) != addToBlock) {
                boolean isFound = false;
                for (int j = insertPosition; j < originalImports.size(); j++) {
                    if (block(originalImports.get(j)) == addToBlock) {
                        insertPosition = j;
                        after = originalImports.get(j);
                        isFound = true;
                        break;
                    }
                }
                isNewBlock.set(!isFound);
                paddedToAdd = paddedToAdd.withElement(paddedToAdd.getElement().withPrefix(Space.format("\n\n")));
            } else {
                paddedToAdd = paddedToAdd.withElement(paddedToAdd.getElement().withPrefix(Space.format("\n")));
            }
        }

        // Walk both directions from the insertion point, looking for imports that are in the same block and have the
        // same package/outerclassname.
        AtomicInteger starFoldFrom = new AtomicInteger(insertPosition);
        AtomicInteger starFoldTo = new AtomicInteger(insertPosition);
        AtomicBoolean starFold = new AtomicBoolean(false);
        int sameCount = 1; // start at 1 to account for the import being added.

        for (int i = insertPosition; i < originalImports.size(); i++) {
            JRightPadded<J.Import> anImport = originalImports.get(i);
            if (block(anImport) == addToBlock && packageOrOuterClassName(anImport)
                    .equals(packageOrOuterClassName(paddedToAdd))) {
                starFoldTo.set(i + 1);
                sameCount++;
            } else {
                break;
            }
        }

        for (int i = insertPosition - 1; i >= 0; i--) {
            JRightPadded<J.Import> anImport = originalImports.get(i);
            if (block(anImport) == addToBlock && packageOrOuterClassName(anImport)
                    .equals(packageOrOuterClassName(paddedToAdd))) {
                starFoldFrom.set(i);
                sameCount++;
            } else {
                break;
            }
        }

        if (((paddedToAdd.getElement().isStatic() && getNameCountToUseStarImport() <= sameCount) ||
             (!paddedToAdd.getElement().isStatic() && getClassCountToUseStarImport() <= sameCount) ||
             isPackageAlwaysFolded(getPackagesToFold(), paddedToAdd.getElement())) &&
            isPackageFoldable(originalImports, paddedToAdd, pkg, classpath, classpathDirty)) {
            starFold.set(true);
            if (insertPosition != starFoldFrom.get()) {
                // if we're adding to the middle of a group of imports that are getting star folded,
                // adopt the prefix of the first import in this group.
                paddedToAdd = paddedToAdd.withElement(paddedToAdd.getElement().withPrefix(
                        originalImports.get(starFoldFrom.get()).getElement().getPrefix()
                ));
            }
        }

        if (starFold.get()) {
            paddedToAdd = paddedToAdd.withElement(paddedToAdd.getElement().withQualid(
                    paddedToAdd.getElement().getQualid().withName(
                            paddedToAdd.getElement().getQualid().getName().withSimpleName("*")
                    )
            ));
            after = starFoldTo.get() < originalImports.size() ?
                    originalImports.get(starFoldTo.get()) : null;
        }

        if (after != null) {
            // Ideal ordering is only used to find the insertion point. Retain comments and
            // their whitespace from the original follower, unless its prefix moved to the first import.
            int followerIndex = starFold.get() ? starFoldTo.get() : insertPosition;
            JRightPadded<J.Import> originalAfter = followerIndex < originalImports.size() ? originalImports.get(followerIndex) : after;
            if (!movedFirstPrefix && originalAfter.getElement().isScope(after.getElement()) &&
                    !originalAfter.getElement().getPrefix().getComments().isEmpty()) {
                after = originalAfter;
            } else if (block(after) == addToBlock) {
                after = after.withElement(after.getElement().withPrefix(Space.format("\n")));
            } else if (!isNewBlock.get() && after.getElement().getPrefix().getLastWhitespace().chars()
                    .filter(c -> c == '\n').count() < 2) {
                after = after.withElement(after.getElement().withPrefix(Space.format("\n\n")));
            }
        }

        JRightPadded<J.Import> finalToAdd = paddedToAdd;
        JRightPadded<J.Import> finalAfter = after;
        return ListUtils.flatMap(originalImports, (i, anImport) -> {
            if (starFold.get() && i >= starFoldFrom.get() && i < starFoldTo.get()) {
                return i == starFoldFrom.get() ?
                        finalToAdd /* only add the star import once */ :
                        null;
            } else if (finalAfter != null && anImport.getElement().isScope(finalAfter.getElement())) {
                if (starFold.get()) {
                    // The added import is always folded, and is the first package occurrence in the imports.
                    if (starFoldFrom.get() == starFoldTo.get()) {
                        return Arrays.asList(finalToAdd, finalAfter);
                    } else {
                        return finalAfter;
                    }
                } else if (isNewBlock.get()) {
                    return anImport.getElement().isStatic() && !finalToAdd.getElement().isStatic() ?
                            Arrays.asList(finalToAdd, finalAfter) : Arrays.asList(finalAfter, finalToAdd);
                } else {
                    return Arrays.asList(finalToAdd, finalAfter);
                }
            } else if (i == originalImports.size() - 1 && (finalAfter == null)) {
                return Arrays.asList(anImport, finalToAdd);
            }
            return anImport;
        });
    }

    private Block block(JRightPadded<J.Import> anImport) {
        for (Block block : getLayout()) {
            if (block.accept(anImport)) {
                return block;
            }
        }
        throw new IllegalStateException("Expected to find a block to fit import into.");
    }

    /**
     * This method will order and group a list of imports producing a new list that conforms to the rules defined
     * by the import layout style.
     *
     * @param originalImports A list of potentially unordered imports.
     * @return A list of imports that are grouped and ordered.
     */
    private static boolean isPackageFoldable(List<JRightPadded<J.Import>> originalImports, JRightPadded<J.Import> toAdd,
                                             J.@Nullable Package pkg, Collection<JavaType.FullyQualified> classpath,
                                             boolean classpathDirty) {
        List<JRightPadded<J.Import>> withAdded = new ArrayList<>(originalImports);
        withAdded.add(toAdd);
        return new ImportLayoutConflictDetection(classpath, withAdded, classpathDirty, packageName(pkg), emptySet())
                .isPackageFoldable(packageOrOuterClassName(toAdd));
    }

    public List<JRightPadded<J.Import>> orderImports(List<JRightPadded<J.Import>> originalImports, Collection<JavaType.FullyQualified> classpath) {
        return orderImports(originalImports, classpath, false);
    }

    public List<JRightPadded<J.Import>> orderImports(List<JRightPadded<J.Import>> originalImports, Collection<JavaType.FullyQualified> classpath, boolean classpathDirty) {
        return orderImports(originalImports, classpath, classpathDirty, null);
    }

    public List<JRightPadded<J.Import>> orderImports(List<JRightPadded<J.Import>> originalImports, Collection<JavaType.FullyQualified> classpath, boolean classpathDirty, @Nullable Cursor cursor) {
        LayoutState layoutState = new LayoutState();
        layoutState.importComments = cursor == null ? null : cursor.getNearestMessage(ImportComments.CURSOR_MESSAGE_KEY);
        JavaSourceFile sourceFile = cursor == null ? null : cursor.firstEnclosing(JavaSourceFile.class);
        ImportLayoutConflictDetection importLayoutConflictDetection = new ImportLayoutConflictDetection(classpath, originalImports, classpathDirty,
                sourceFile == null ? null : packageName(sourceFile.getPackageDeclaration()),
                sourceFile == null ? emptySet() : sourceFile.getTypesInUse().getTypesInUse());
        List<JRightPadded<J.Import>> orderedImports = new ArrayList<>();

        List<Block> effectiveLayout = getLayout();
        // Divide the blocks into those that accept imports from any package ("catchalls") and those that accept imports from only specific packages
        Map<Boolean, List<Block>> blockGroups = effectiveLayout.stream()
                .collect(partitioningBy(Block.AllOthers.class::isInstance));
        List<Block> noCatchalls = blockGroups.get(false);
        List<Block> onlyCatchalls = blockGroups.get(true);

        // Allocate imports to blocks, preferring to put imports into non-catchall blocks
        nextImport:
        for (JRightPadded<J.Import> anImport : originalImports) {
            for (Block block : noCatchalls) {
                if (block.accept(anImport)) {
                    layoutState.claimImport(block, anImport);
                    continue nextImport;
                }
            }

            for (Block block : onlyCatchalls) {
                if (block.accept(anImport)) {
                    layoutState.claimImport(block, anImport);
                    continue nextImport;
                }
            }
        }

        int importIndex = 0;
        int extraLineSpaceCount = 0;
        String prevWhitespace = "";
        for (Block block : effectiveLayout) {
            if (block instanceof Block.BlankLines) {
                extraLineSpaceCount = 0;
                for (int i = 0; i < ((Block.BlankLines) block).getCount(); i++) {
                    extraLineSpaceCount += 1;
                }
            } else {
                List<JRightPadded<J.Import>> blockOrdering = block.orderedImports(layoutState, getClassCountToUseStarImport(), getNameCountToUseStarImport(), importLayoutConflictDetection, getPackagesToFold());
                for (JRightPadded<J.Import> orderedImport : blockOrdering) {
                    boolean whitespaceContainsCRLF = orderedImport.getElement().getPrefix().getWhitespace().contains("\r\n");
                    Space prefix;
                    if (importIndex == 0) {
                        prefix = orderedImport.getElement().getPrefix()
                                .withWhitespace(originalImports.get(0).getElement().getPrefix().getWhitespace());
                    } else {
                        // Preserve the existing newline character type of either CRLF or LF.
                        // Classic Mac OS new line return '\r' is replaced by '\n'.
                        String newLineCharacters = whitespaceContainsCRLF ||
                                StringUtils.isNullOrEmpty(orderedImport.getElement().getPrefix().getWhitespace()) &&
                                        "\r\n".equals(prevWhitespace) ? "\r\n" : "\n";

                        StringBuilder newWhitespace = new StringBuilder(newLineCharacters);
                        for (int i = 0; i < extraLineSpaceCount; i++) {
                            newWhitespace.append(newLineCharacters);
                        }
                        prefix = orderedImport.getElement().getPrefix().withWhitespace(newWhitespace.toString());
                    }

                    if (!orderedImport.getElement().getPrefix().equals(prefix)) {
                        orderedImports.add(orderedImport.withElement(orderedImport.getElement()
                                .withPrefix(prefix)));
                    } else {
                        orderedImports.add(orderedImport);
                    }
                    // Imports with null or empty whitespace will be set to the previous prefix.
                    prevWhitespace = whitespaceContainsCRLF ? "\r\n" : "\n";
                    extraLineSpaceCount = 0;
                    importIndex++;
                }
            }
        }

        return orderedImports;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {
        private final List<Block> blocks = new ArrayList<>();
        private final List<Block> packagesToFold = new ArrayList<>();
        private int classCountToUseStarImport = 5;
        private int nameCountToUseStarImport = 3;

        public Builder importAllOthers() {
            blocks.add(new Block.AllOthers(false));
            return this;
        }

        public Builder importStaticAllOthers() {
            blocks.add(new Block.AllOthers(true));
            return this;
        }

        public Builder importAllOthersInflow() {
            blocks.add(new Block.AllOthers(false, true));
            return this;
        }

        public Builder blankLine() {
            if (!blocks.isEmpty() &&
                    blocks.get(blocks.size() - 1) instanceof Block.BlankLines) {
                ((Block.BlankLines) blocks.get(blocks.size() - 1)).count++;
            } else {
                blocks.add(new Block.BlankLines());
            }
            return this;
        }

        public Builder importPackage(String packageWildcard, Boolean withSubpackages) {
            blocks.add(new Block.ImportPackage(false, packageWildcard, withSubpackages));
            return this;
        }

        public Builder importPackage(String packageWildcard) {
            return importPackage(packageWildcard, true);
        }

        public Builder staticImportPackage(String packageWildcard, Boolean withSubpackages) {
            blocks.add(new Block.ImportPackage(true, packageWildcard, withSubpackages));
            return this;
        }

        public Builder staticImportPackage(String packageWildcard) {
            return staticImportPackage(packageWildcard, true);
        }

        public Builder packageToFold(String packageWildcard, Boolean withSubpackages) {
            packagesToFold.add(new Block.ImportPackage(false, packageWildcard, withSubpackages));
            return this;
        }

        public Builder packageToFold(String packageWildcard) {
            return packageToFold(packageWildcard, true);
        }

        public Builder staticPackageToFold(String packageWildcard, Boolean withSubpackages) {
            packagesToFold.add(new Block.ImportPackage(true, packageWildcard, withSubpackages));
            return this;
        }

        public Builder staticPackageToFold(String packageWildcard) {
            return staticPackageToFold(packageWildcard, true);
        }

        public Builder classCountToUseStarImport(int classCountToUseStarImport) {
            this.classCountToUseStarImport = classCountToUseStarImport;
            return this;
        }

        public Builder nameCountToUseStarImport(int nameCountToUseStarImport) {
            this.nameCountToUseStarImport = nameCountToUseStarImport;
            return this;
        }

        public ImportLayoutStyle build() {
            boolean hasInflowBlock = blocks.stream().anyMatch(it -> it instanceof Block.AllOthers && ((Block.AllOthers) it).isInflow());
            assert (hasInflowBlock || blocks.stream().anyMatch(it -> it instanceof Block.AllOthers && ((Block.AllOthers) it).isStatic()))
                    : "There must be at least one block that accepts all static imports, but no such block was found in the specified layout";
            assert (hasInflowBlock || blocks.stream().anyMatch(it -> it instanceof Block.AllOthers && !((Block.AllOthers) it).isStatic()))
                    : "There must be at least one block that accepts all non-static imports, but no such block was found in the specified layout";

            for (Block block : blocks) {
                if (block instanceof Block.AllOthers) {
                    ((Block.AllOthers) block).setPackageImports(blocks.stream()
                            .filter(b -> b.getClass().equals(Block.ImportPackage.class))
                            .map(Block.ImportPackage.class::cast)
                            .collect(toList()));
                }
            }
            return new ImportLayoutStyle(classCountToUseStarImport, nameCountToUseStarImport, blocks, packagesToFold);
        }
    }

    /**
     * The in-progress state of a single layout operation.
     */
    public static class LayoutState {
        Map<Block, List<JRightPadded<J.Import>>> imports = new HashMap<>();
        @Nullable
        ImportComments importComments;

        public void claimImport(Block block, JRightPadded<J.Import> import_) {
            imports.computeIfAbsent(block, b -> new ArrayList<>()).add(import_);
        }

        public List<JRightPadded<J.Import>> getImports(Block block) {
            return imports.getOrDefault(block, emptyList());
        }
    }

    public static boolean isPackageAlwaysFolded(List<Block> packagesToFold, J.Import checkImport) {
        boolean isPackageFolded = false;
        String anImportName = checkImport.getQualid().printTrimmed(new JavaPrinter<>());
        for (Block block : packagesToFold) {
            Block.ImportPackage importPackage = (Block.ImportPackage) block;
            if (checkImport.isStatic() == importPackage.isStatic()) {
                if (importPackage.packageWildcard.matcher(anImportName).matches()) {
                    isPackageFolded = true;
                }
            }
        }
        return isPackageFolded;
    }

    public static class ImportLayoutConflictDetection {
        private final Collection<JavaType.FullyQualified> classpath;
        private final List<JRightPadded<J.Import>> originalImports;
        private final boolean classpathDirty;
        private final @Nullable String ownPackage;
        private final Set<JavaType> typesInUse;
        private final Set<String> jvmClasspathNames = new HashSet<>();
        private @Nullable Set<String> containsClassNameConflict = null;

        ImportLayoutConflictDetection(Collection<JavaType.FullyQualified> classpath, List<JRightPadded<J.Import>> originalImports) {
            this(classpath, originalImports, false);
        }

        ImportLayoutConflictDetection(Collection<JavaType.FullyQualified> classpath, List<JRightPadded<J.Import>> originalImports, boolean classpathDirty) {
            this(classpath, originalImports, classpathDirty, null, emptySet());
        }

        ImportLayoutConflictDetection(Collection<JavaType.FullyQualified> classpath, List<JRightPadded<J.Import>> originalImports,
                                      boolean classpathDirty, @Nullable String ownPackage, Set<JavaType> typesInUse) {
            this.classpath = classpath;
            this.originalImports = originalImports;
            this.classpathDirty = classpathDirty;
            this.ownPackage = ownPackage;
            this.typesInUse = typesInUse;
        }

        /**
         * Checks if folding the package will create a namespace conflict with any other classes that have already been imported.
         * It reads the classpath on a list's first use, so callers test the cheap conditions first.
         *
         * @param packageName package that qualifies for folding into a '*'.
         * @return folding the package will not create any namespace conflicts.
         */
        public boolean isPackageFoldable(String packageName) {
            if (classpathDirty) {
                // Classpath is known stale after an in-run dependency mutation: refuse to fold into a star
                // because we cannot prove the fold is unambiguous.
                return false;
            }
            if (containsClassNameConflict == null) {
                containsClassNameConflict = new HashSet<>();
                ClasspathIndex index = ClasspathIndex.of(classpath);
                Set<String> javaLangClassNames;
                if (index == null) {
                    setJVMClassNames();
                    javaLangClassNames = jvmClasspathNames;
                } else {
                    javaLangClassNames = index.javaLangClassNames;
                }

                Map<String, Set<String>> nameToPackages = mapNamesInPackageToPackages(index);
                for (String className : nameToPackages.keySet()) {
                    if (nameToPackages.get(className).size() > 1 || javaLangClassNames.contains(className)) {
                        containsClassNameConflict.addAll(nameToPackages.get(className));
                    }
                }
                addOwnPackageConflicts(index, containsClassNameConflict);
            }
            return classpath.isEmpty() || !containsClassNameConflict.contains(packageName);
        }

        /**
         * A type of the file's own package takes a simple name before a wildcard import does, so a type imported by
         * that name has to keep its own import.
         */
        private void addOwnPackageConflicts(@Nullable ClasspathIndex index, Set<String> conflicts) {
            if (ownPackage == null) {
                return;
            }
            Map<String, Set<String>> importedTypes = new HashMap<>();
            for (JRightPadded<J.Import> anImport : originalImports) {
                J.Import import_ = anImport.getElement();
                String packageName = packageOrOuterClassName(anImport);
                if (!isStar(import_) && !ownPackage.equals(packageName)) {
                    importedTypes.computeIfAbsent(import_.getQualid().getSimpleName(), n -> new HashSet<>(3)).add(packageName);
                }
            }
            if (index != null) {
                for (String className : index.classNamesByPackage.getOrDefault(ownPackage, emptyList())) {
                    conflicts.addAll(importedTypes.getOrDefault(className, emptySet()));
                }
                return;
            }
            for (JavaType.FullyQualified type : classpath) {
                if (ownPackage.equals(type.getPackageName())) {
                    conflicts.addAll(importedTypes.getOrDefault(type.getClassName(), emptySet()));
                }
            }
        }

        private void setJVMClassNames() {
            for (JavaType.FullyQualified fqn : classpath) {
                // first check `getFullyQualifiedName()` to avoid unnecessary allocations
                if (fqn.getFullyQualifiedName().startsWith("java.lang.") && "java.lang".equals(fqn.getPackageName())) {
                    jvmClasspathNames.add(fqn.getClassName());
                }
            }
        }

        private Map<String, Set<String>> mapNamesInPackageToPackages(@Nullable ClasspathIndex index) {
            Map<String, Set<String>> nameToPackages = new HashMap<>();
            Set<String> checkPackageForClasses = new HashSet<>();

            for (JRightPadded<J.Import> anImport : originalImports) {
                checkPackageForClasses.add(packageOrOuterClassName(anImport));
                nameToPackages.computeIfAbsent(anImport.getElement().getClassName(), p -> new HashSet<>(3))
                                .add(anImport.getElement().getPackageName());
            }

            // The source set's own member types are not on the classpath, but the ones this file uses are in use
            for (JavaType type : typesInUse) {
                if (type instanceof JavaType.FullyQualified) {
                    addMemberTypeName((JavaType.FullyQualified) type, checkPackageForClasses, nameToPackages);
                }
            }

            if (index != null) {
                for (String packageOrType : checkPackageForClasses) {
                    for (String className : index.classNamesByPackage.getOrDefault(packageOrType, emptyList())) {
                        nameToPackages.computeIfAbsent(className, p -> new HashSet<>(3)).add(packageOrType);
                    }
                    for (String memberType : index.memberTypeNamesByOwner.getOrDefault(packageOrType, emptyList())) {
                        nameToPackages.computeIfAbsent(memberType, p -> new HashSet<>(3)).add(packageOrType);
                    }
                    for (int position : index.positionsByName.getOrDefault(packageOrType, ClasspathIndex.NONE)) {
                        JavaType.FullyQualified type = ((List<JavaType.FullyQualified>) classpath).get(position);
                        // A type whose package is imported contributes its class name above, not its static members
                        if (!checkPackageForClasses.contains(type.getPackageName())) {
                            addStaticMemberNames(type, packageOrType, nameToPackages);
                        }
                    }
                }
                return nameToPackages;
            }

            for (JavaType.FullyQualified classGraphFqn : classpath) {
                String packageName = classGraphFqn.getPackageName();
                if (checkPackageForClasses.contains(packageName)) {
                    String className = classGraphFqn.getClassName();
                    nameToPackages.computeIfAbsent(className, p -> new HashSet<>(3)).add(packageName);
                } else if (checkPackageForClasses.contains(classGraphFqn.getFullyQualifiedName())) {
                    addStaticMemberNames(classGraphFqn, classGraphFqn.getFullyQualifiedName(), nameToPackages);
                }
                addMemberTypeName(classGraphFqn, checkPackageForClasses, nameToPackages);
            }
            return nameToPackages;
        }

        private static void addMemberTypeName(JavaType.FullyQualified type, Set<String> checkPackageForClasses,
                                              Map<String, Set<String>> nameToPackages) {
            String owner = ownerName(type);
            if (owner != null && checkPackageForClasses.contains(owner)) {
                nameToPackages.computeIfAbsent(simpleName(type), p -> new HashSet<>(3)).add(owner);
            }
        }

        private static void addStaticMemberNames(JavaType.FullyQualified type, String typeName,
                                                 Map<String, Set<String>> nameToPackages) {
            for (JavaType.Variable member : type.getMembers()) {
                if (member.hasFlags(Flag.Static)) {
                    nameToPackages.computeIfAbsent(member.getName(), p -> new HashSet<>(3)).add(typeName);
                }
            }
            for (JavaType.Method method : type.getMethods()) {
                if (method.hasFlags(Flag.Static)) {
                    nameToPackages.computeIfAbsent(method.getName(), p -> new HashSet<>(3)).add(typeName);
                }
            }
        }
    }

    /**
     * The class names of each package and the positions of each fully qualified name in one classpath list, so that
     * the conflict check for a file looks up its imported packages. It holds names and positions, so it keeps no
     * type alive.
     */
    private static final class ClasspathIndex {
        private static final int[] NONE = new int[0];

        // Classpath lists seen recently, by identity
        private static final Seen[] seen = new Seen[8];
        private static int next;

        final Map<String, List<String>> classNamesByPackage = new HashMap<>();
        final Map<String, int[]> positionsByName = new HashMap<>();
        final Map<String, List<String>> memberTypeNamesByOwner = new HashMap<>();
        final Set<String> javaLangClassNames = new HashSet<>();

        private ClasspathIndex(List<JavaType.FullyQualified> classpath) {
            for (int i = 0; i < classpath.size(); i++) {
                JavaType.FullyQualified type = classpath.get(i);
                String packageName = type.getPackageName();
                classNamesByPackage.computeIfAbsent(packageName, p -> new ArrayList<>()).add(type.getClassName());
                positionsByName.merge(type.getFullyQualifiedName(), new int[]{i}, ClasspathIndex::concat);
                String owner = ownerName(type);
                if (owner != null) {
                    memberTypeNamesByOwner.computeIfAbsent(owner, o -> new ArrayList<>()).add(simpleName(type));
                }
                if ("java.lang".equals(packageName)) {
                    javaLangClassNames.add(type.getClassName());
                }
            }
        }

        private static int[] concat(int[] a, int[] b) {
            int[] both = Arrays.copyOf(a, a.length + b.length);
            System.arraycopy(b, 0, both, a.length, b.length);
            return both;
        }

        /**
         * The index of this classpath, or null the first time a list is seen, when one scan is cheaper than an
         * index that might never be used again. Only a random-access list gets one, since the index refers to its
         * elements by position.
         */
        static @Nullable ClasspathIndex of(Collection<JavaType.FullyQualified> classpath) {
            if (!(classpath instanceof List) || !(classpath instanceof RandomAccess) || classpath.isEmpty()) {
                return null;
            }
            List<JavaType.FullyQualified> list = (List<JavaType.FullyQualified>) classpath;
            Seen entry;
            synchronized (seen) {
                entry = find(list);
                if (entry == null) {
                    remember(new Seen(list));
                    return null;
                }
                if (entry.index != null || entry.building) {
                    // While another thread builds the index, this one scans
                    return entry.index;
                }
                entry.building = true;
            }
            ClasspathIndex index = null;
            try {
                index = new ClasspathIndex(list);
                return index;
            } finally {
                synchronized (seen) {
                    entry.index = index;
                    entry.building = false;
                }
            }
        }

        // Drops every entry whose list is gone, or has changed size since it was seen
        private static @Nullable Seen find(List<JavaType.FullyQualified> list) {
            Seen found = null;
            for (int i = 0; i < seen.length; i++) {
                Seen entry = seen[i];
                if (entry == null) {
                    continue;
                }
                List<JavaType.FullyQualified> seenList = entry.classpath.get();
                if (seenList == null || seenList == list && seenList.size() != entry.size) {
                    seen[i] = null;
                } else if (seenList == list) {
                    found = entry;
                }
            }
            return found;
        }

        private static void remember(Seen entry) {
            for (int i = 0; i < seen.length; i++) {
                if (seen[i] == null) {
                    seen[i] = entry;
                    return;
                }
            }
            seen[next] = entry;
            next = (next + 1) % seen.length;
        }

        /**
         * A classpath list seen recently, with its size then and, from its second use on, its index.
         */
        private static final class Seen {
            final WeakReference<List<JavaType.FullyQualified>> classpath;
            final int size;

            @Nullable
            ClasspathIndex index;

            boolean building;

            Seen(List<JavaType.FullyQualified> classpath) {
                this.classpath = new WeakReference<>(classpath);
                this.size = classpath.size();
            }
        }
    }

    /**
     * A block represents a grouping of imports based on matching rules. The block provides a mechanism for matching
     * and storing J.Imports that belong to the block.
     */
    public interface Block {

        /**
         * This method will determine if the passed in import is a match for the rules defined on the block. If the
         * import is matched, it will be internally stored in the block.
         *
         * @param anImport The import to be compared against the block's matching rules.
         * @return {@code true} if the import was a match
         */
        boolean accept(JRightPadded<J.Import> anImport);

        /**
         * @return Imports belonging to this block, folded appropriately.
         */
        List<JRightPadded<J.Import>> orderedImports(LayoutState layoutState, int classCountToUseStarImport, int nameCountToUseStarImport, ImportLayoutConflictDetection importLayoutConflictDetection, List<Block> packagesToFold);

        /**
         * A specialized block implementation to act as a blank line separator between import groupings.
         */
        class BlankLines implements Block {
            private int count = 1;

            private int getCount() {
                return count;
            }

            @Override
            public boolean accept(JRightPadded<J.Import> anImport) {
                return false;
            }

            @Override
            public List<JRightPadded<J.Import>> orderedImports(LayoutState layoutState, int classCountToUseStarImport, int nameCountToUseStartImport, ImportLayoutConflictDetection importLayoutConflictDetection, List<Block> packagesToFold) {
                return emptyList();
            }

            @Override
            public String toString() {
                return "<blank line>" + (count > 1 ? " (x" + count + ")" : "");
            }
        }

        @SuppressWarnings("deprecation")
        class ImportPackage implements Block {

            // VisibleForTesting
            final static Comparator<JRightPadded<J.Import>> IMPORT_SORTING = (i1, i2) -> {
                String[] import1 = i1.getElement().getQualid().printTrimmed().split("\\.");
                String[] import2 = i2.getElement().getQualid().printTrimmed().split("\\.");

                for (int i = 0; i < Math.min(import1.length, import2.length); i++) {
                    int diff = import1[i].compareTo(import2[i]);
                    if (diff != 0) {
                        return diff;
                    }
                }

                if (import1.length == import2.length) {
                    return 0;
                }

                return import1.length > import2.length ? 1 : -1;
            };

            private final Boolean statik;
            @Getter
            private final Pattern packageWildcard;

            public ImportPackage(Boolean statik, String packageWildcard, boolean withSubpackages) {
                this.statik = statik;
                this.packageWildcard = Pattern.compile(packageWildcard
                        .replace(".", "\\.")
                        .replace("*", withSubpackages ? ".+" : "[^.]+"));
            }

            public boolean isStatic() {
                return statik;
            }

            @Override
            public boolean accept(JRightPadded<J.Import> anImport) {
                return accepts(
                        anImport.getElement().isStatic(),
                        anImport.getElement().getQualid().printTrimmed());
            }

            boolean accepts(boolean isStatic, String qualifiedName) {
                return isStatic == statik && packageWildcard.matcher(qualifiedName).matches();
            }

            @Override
            public List<JRightPadded<J.Import>> orderedImports(LayoutState layoutState, int classCountToUseStarImport, int nameCountToUseStarImport, ImportLayoutConflictDetection importLayoutConflictDetection, List<Block> packagesToFold) {
                List<JRightPadded<J.Import>> imports = layoutState.getImports(this);

                Map<String, List<JRightPadded<J.Import>>> groupedImports = imports
                        .stream()
                        .sorted(IMPORT_SORTING)
                        .collect(groupingBy(
                                ImportLayoutStyle::packageOrOuterClassName,
                                LinkedHashMap::new, // Use an ordered map to preserve sorting
                                toList()
                        ));

                List<JRightPadded<J.Import>> ordered = new ArrayList<>(imports.size());

                for (List<JRightPadded<J.Import>> importGroup : groupedImports.values()) {
                    JRightPadded<J.Import> toStar = importGroup.get(0);
                    int threshold = toStar.getElement().isStatic() ? nameCountToUseStarImport : classCountToUseStarImport;
                    boolean starImportExists = importGroup.stream()
                            .anyMatch(it -> "*".equals(it.getElement().getQualid().getSimpleName()));

                    if ((isPackageAlwaysFolded(packagesToFold, toStar.getElement()) || importGroup.size() >= threshold || (starImportExists && importGroup.size() > 1)) &&
                            importLayoutConflictDetection.isPackageFoldable(packageOrOuterClassName(toStar))) {

                        J.FieldAccess qualid = toStar.getElement().getQualid();
                        J.Identifier name = qualid.getName();

                        Set<String> typeNamesInThisGroup = importGroup.stream()
                                .map(im -> im.getElement().getClassName())
                                .collect(toSet());

                        Optional<String> oneOfTheTypesIsInAnotherGroupToo = groupedImports.values().stream()
                                .filter(group -> group != importGroup)
                                .flatMap(group -> group.stream()
                                        .filter(im -> typeNamesInThisGroup.contains(im.getElement().getClassName())))
                                .map(im -> im.getElement().getTypeName())
                                .findAny();

                        if (starImportExists || !oneOfTheTypesIsInAnotherGroupToo.isPresent()) {
                            ordered.add(toStar.withElement(ImportComments.foldComments(importGroup, layoutState.importComments)
                                    .withQualid(qualid.withName(name.withSimpleName("*")))));
                            continue;
                        }
                    }

                    Predicate<JRightPadded<J.Import>> predicate = distinctBy(t -> t.getElement().printTrimmed(new JavaPrinter<>()));
                    for (JRightPadded<J.Import> importJRightPadded : importGroup) {
                        if (predicate.test(importJRightPadded) || layoutState.importComments != null &&
                                layoutState.importComments.hasTrailingComments(importJRightPadded.getElement())) {
                            ordered.add(importJRightPadded);
                        }
                    }
                }

                // interleaves inner classes and outer classes back together which are separated into different groups
                // above for the sake of determining whether groups of outer class or inner class imports need to be star
                // folded/unfolded
                ordered.sort(IMPORT_SORTING);

                return ordered;
            }

            @Override
            public String toString() {
                return "import " + (statik ? "static " : "") + packageWildcard;
            }
        }

        class AllOthers extends Block.ImportPackage {
            private final boolean statik;
            @Getter
            private final boolean inflow;
            @Setter
            private Collection<ImportPackage> packageImports = emptyList();

            public AllOthers(boolean statik) {
                this(statik, false);
            }

            public AllOthers(boolean statik, boolean inflow) {
                super(statik, "*", true);
                this.statik = statik;
                this.inflow = inflow;
            }

            @Override
            public boolean isStatic() {
                return statik;
            }

            @Override
            boolean accepts(boolean isStatic, String qualifiedName) {
                for (ImportPackage pi : packageImports) {
                    if (pi.accepts(isStatic, qualifiedName)) {
                        return false;
                    }
                }
                return inflow || isStatic == statik;
            }

            @Override
            public String toString() {
                return inflow ? "import all other imports (inflow)" :
                        "import " + (statik ? "static " : "") + "all other imports";
            }
        }
    }

    @Override
    public String toString() {
        StringBuilder s = new StringBuilder();
        s.append("classWildcards=")
                .append(getClassCountToUseStarImport())
                .append(", staticWildcards=")
                .append(getNameCountToUseStarImport())
                .append('\n');
        for (Block block : getLayout()) {
            s.append(block).append("\n");
        }
        return s.toString();
    }

    private List<JRightPadded<J.Import>> addAfterCoveringStarImport(List<JRightPadded<J.Import>> imports,
                                                                    JRightPadded<J.Import> toAdd, int coveringStar) {
        String packageName = toAdd.getElement().getPackageName();
        Block blockOfToAdd = block(toAdd);
        int position = coveringStar + 1;
        while (position < imports.size() &&
               isExplicitInPackage(imports.get(position), packageName, blockOfToAdd) &&
               Block.ImportPackage.IMPORT_SORTING.compare(imports.get(position), toAdd) < 0) {
            position++;
        }
        if (position == imports.size()) {
            return ListUtils.concat(imports, toAdd.withElement(toAdd.getElement().withPrefix(Space.format("\n"))));
        }

        JRightPadded<J.Import> follower = imports.get(position);
        Space followerPrefix = follower.getElement().getPrefix();
        List<Comment> comments = followerPrefix.getComments();
        int onPreviousLine = ImportComments.endOfLineCommentCount(followerPrefix);
        Space prefix;
        Space newFollowerPrefix;
        if (onPreviousLine > 0) {
            Comment last = comments.get(onPreviousLine - 1);
            String newline = last.getSuffix().contains("\r\n") ? "\r\n" : "\n";
            prefix = followerPrefix.withComments(ListUtils.mapLast(comments.subList(0, onPreviousLine),
                    comment -> comment.withSuffix(newline)));
            newFollowerPrefix = Space.build(last.getSuffix(), comments.subList(onPreviousLine, comments.size()));
        } else if (comments.isEmpty() && StringUtils.hasLineBreak(followerPrefix.getWhitespace()) &&
                   isExplicitInPackage(follower, packageName, blockOfToAdd)) {
            prefix = followerPrefix;
            newFollowerPrefix = Space.format("\n");
        } else {
            prefix = Space.format("\n");
            newFollowerPrefix = followerPrefix;
        }
        JRightPadded<J.Import> newFollower = follower.withElement(follower.getElement().withPrefix(newFollowerPrefix));
        return ListUtils.insert(
                ListUtils.map(imports, anImport -> anImport == follower ? newFollower : anImport),
                toAdd.withElement(toAdd.getElement().withPrefix(prefix)),
                position);
    }

    private boolean isExplicitInPackage(JRightPadded<J.Import> anImport, String packageName, Block block) {
        return !anImport.getElement().isStatic() &&
               !isStar(anImport.getElement()) &&
               packageName.equals(anImport.getElement().getPackageName()) &&
               block(anImport) == block;
    }

    private static int indexOfCoveringStarImport(List<JRightPadded<J.Import>> imports, JRightPadded<J.Import> toAdd) {
        if (toAdd.getElement().isStatic() || isStar(toAdd.getElement())) {
            return -1;
        }
        String owner = packageOrOuterClassName(toAdd);
        for (int i = 0; i < imports.size(); i++) {
            JRightPadded<J.Import> anImport = imports.get(i);
            if (!anImport.getElement().isStatic() && isStar(anImport.getElement()) &&
                owner.equals(packageOrOuterClassName(anImport))) {
                return i;
            }
        }
        return -1;
    }

    private static String packageName(J.@Nullable Package pkg) {
        return pkg == null ? "" : pkg.getPackageName();
    }

    private static boolean isStar(J.Import anImport) {
        return "*".equals(anImport.getQualid().getSimpleName());
    }

    /**
     * The type declaring this member type, named as {@link #packageOrOuterClassName} names a static import's owner,
     * since a static import on demand of the owner imports its member types too. Null for a top-level type.
     */
    private static @Nullable String ownerName(JavaType.FullyQualified type) {
        String fqn = type.getFullyQualifiedName();
        int separator = fqn.lastIndexOf('$');
        return separator < 0 ? null : fqn.substring(0, separator);
    }

    private static String simpleName(JavaType.FullyQualified type) {
        String fqn = type.getFullyQualifiedName();
        return fqn.substring(fqn.lastIndexOf('$') + 1);
    }

    private static String packageOrOuterClassName(JRightPadded<J.Import> anImport) {
        String typeName = anImport.getElement().getTypeName();
        if (anImport.getElement().isStatic()) {
            // Group by the owner of the imported member, not the imported type itself.
            // Modifier.Keyword and Modifier.Keyword.* import from different owners.
            Expression owner = anImport.getElement().getQualid().getTarget();
            JavaType.FullyQualified ownerType = TypeUtils.asFullyQualified(owner.getType());
            return ownerType == null ? owner.printTrimmed(new JavaPrinter<>()) : ownerType.getFullyQualifiedName();
        } else {
            if (typeName.contains("$")) {
                return typeName.substring(0, typeName.lastIndexOf('$')).replace('$', '.');
            }
            return anImport.getElement().getPackageName();
        }
    }
}

class Deserializer extends JsonDeserializer<ImportLayoutStyle> {
    @Override
    public ImportLayoutStyle deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
        ImportLayoutStyle.Builder builder = ImportLayoutStyle.builder();
        for (String currentField = null; p.hasCurrentToken() && p.getCurrentToken() != JsonToken.END_OBJECT; p.nextToken()) {
            switch (p.currentToken()) {
                case FIELD_NAME:
                    currentField = p.currentName();
                    break;
                case VALUE_STRING:
                    if ("layout".equals(currentField)) {
                        String block = p.getText().trim();
                        if ("<blank line>".equals(block)) {
                            builder.blankLine();
                        } else if (block.startsWith("import ")) {
                            block = block.substring("import ".length());
                            boolean statik = false;
                            if (block.startsWith("static")) {
                                statik = true;
                                block = block.substring("static ".length());
                            }
                            if ("all other imports (inflow)".equals(block)) {
                                builder.importAllOthersInflow();
                            } else if ("all other imports".equals(block)) {
                                if (statik) {
                                    builder.importStaticAllOthers();
                                } else {
                                    builder.importAllOthers();
                                }
                            } else {
                                boolean withSubpackages = !block.contains(" without subpackages");
                                block = withSubpackages ? block : block.substring(0, block.indexOf(" without subpackage"));
                                if (statik) {
                                    builder.staticImportPackage(block, withSubpackages);
                                } else {
                                    builder.importPackage(block, withSubpackages);
                                }
                            }
                        } else {
                            throw new IllegalArgumentException("Syntax error in layout block [" + block + "]");
                        }
                    } else if ("packagesToFold".equals(currentField)) {
                        String block = p.getText().trim();
                        if (block.startsWith("import ")) {
                            block = block.substring("import ".length());
                            boolean statik = false;
                            if (block.startsWith("static")) {
                                statik = true;
                                block = block.substring("static ".length());
                            }
                            boolean withSubpackages = !block.contains(" without subpackages");
                            block = withSubpackages ? block : block.substring(0, block.indexOf(" without subpackage"));
                            if (statik) {
                                builder.staticPackageToFold(block, withSubpackages);
                            } else {
                                builder.packageToFold(block, withSubpackages);
                            }
                        }
                    } else {
                        break;
                    }
                    break;
                case VALUE_NUMBER_INT:
                    if ("classCountToUseStarImport".equals(currentField)) {
                        builder.classCountToUseStarImport(p.getValueAsInt());
                    } else if ("nameCountToUseStarImport".equals(currentField)) {
                        builder.nameCountToUseStarImport(p.getValueAsInt());
                    }
                    break;
            }
        }

        return builder.build();
    }
}

class Serializer extends JsonSerializer<ImportLayoutStyle> {

    @Override
    public void serializeWithType(ImportLayoutStyle value, JsonGenerator gen, SerializerProvider serializers, TypeSerializer typeSer) throws IOException {
        WritableTypeId typeId = typeSer.typeId(value, JsonToken.START_OBJECT);
        typeSer.writeTypePrefix(gen, typeId);
        serializeFields(value, gen);
        typeSer.writeTypeSuffix(gen, typeId);
    }

    @Override
    public void serialize(ImportLayoutStyle value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
        gen.writeStartObject();
        serializeFields(value, gen);
        gen.writeEndObject();
    }

    private void serializeFields(ImportLayoutStyle value, JsonGenerator gen) throws IOException {
        gen.writeNumberField("classCountToUseStarImport", value.getClassCountToUseStarImport());
        gen.writeNumberField("nameCountToUseStarImport", value.getNameCountToUseStarImport());

        @SuppressWarnings("SuspiciousToArrayCall") String[] blocks = value.getLayout().stream()
                .map(block -> {
                    if (block instanceof ImportLayoutStyle.Block.BlankLines) {
                        return "<blank line>";
                    } else if (block instanceof ImportLayoutStyle.Block.AllOthers) {
                        ImportLayoutStyle.Block.AllOthers allOthers = (ImportLayoutStyle.Block.AllOthers) block;
                        if (allOthers.isInflow()) {
                            return "import all other imports (inflow)";
                        }
                        return "import " + (allOthers.isStatic() ? "static " : "") +
                                "all other imports";
                    } else if (block instanceof ImportLayoutStyle.Block.ImportPackage) {
                        ImportLayoutStyle.Block.ImportPackage importPackage = (ImportLayoutStyle.Block.ImportPackage) block;
                        String withSubpackages = importPackage.getPackageWildcard().pattern().contains("[^.]+") ? " without subpackages" : "";
                        return "import " + (importPackage.isStatic() ? "static " : "") + importPackage.getPackageWildcard().pattern()
                                .replace("\\.", ".")
                                .replace(".+", "*")
                                .replace("[^.]+", "*") + withSubpackages;
                    }
                    return new UnsupportedOperationException("Unknown block type " + block.getClass().getName());
                })
                .toArray(String[]::new);

        @SuppressWarnings("SuspiciousToArrayCall") String[] packagesToFold = value.getPackagesToFold().stream()
                .map(block -> {
                    if (block instanceof ImportLayoutStyle.Block.ImportPackage) {
                        ImportLayoutStyle.Block.ImportPackage importPackage = (ImportLayoutStyle.Block.ImportPackage) block;
                        String withSubpackages = importPackage.getPackageWildcard().pattern().contains("[^.]+") ? " without subpackages" : "";
                        return "import " + (importPackage.isStatic() ? "static " : "") + importPackage.getPackageWildcard().pattern()
                                .replace("\\.", ".")
                                .replace(".+", "*")
                                .replace("[^.]+", "*")  + withSubpackages;
                    }
                    return new UnsupportedOperationException("Unknown block type " + block.getClass().getName());
                })
                .toArray(String[]::new);

        gen.writeArrayFieldStart("layout");
        gen.writeArray(blocks, 0, blocks.length);
        gen.writeEndArray();

        gen.writeArrayFieldStart("packagesToFold");
        gen.writeArray(packagesToFold, 0, packagesToFold.length);
        gen.writeEndArray();
    }
}
