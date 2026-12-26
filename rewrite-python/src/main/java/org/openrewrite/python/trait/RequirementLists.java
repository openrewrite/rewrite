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
package org.openrewrite.python.trait;

import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.marker.SearchResult;
import org.openrewrite.python.internal.PyProjectHelper;
import org.openrewrite.python.marker.PythonResolutionResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import static java.util.Collections.*;
import static org.openrewrite.Tree.randomId;

/**
 * A file with no lock that lists PEP 508 requirements for setuptools or tox. An edit changes the lists it has, and
 * adds none.
 */
interface RequirementLists extends PythonDependencyFile {

    /**
     * @param edit takes the requirements of one list, and returns what each of them becomes
     */
    PythonDependencyFile withLists(@Nullable String scope, @Nullable String groupName,
                                   Function<List<String>, List<List<String>>> edit);

    /**
     * The file's marker, or one that knows of no dependency where the parser left it without.
     */
    static PythonResolutionResult markerOf(SourceFile file) {
        return file.getMarkers().findFirst(PythonResolutionResult.class).orElseGet(() -> new PythonResolutionResult(
                randomId(), null, null, null, null, file.getSourcePath().toString(), null, null, emptyList(), emptyList(),
                emptyMap(), emptyMap(), emptyList(), emptyList(), emptyList(), null, null));
    }

    /**
     * @param edit takes a requirement of {@code packageName}, and returns null to drop it
     */
    static PythonDependencyFile edit(RequirementLists file, String packageName, @Nullable String scope,
                                     @Nullable String groupName, UnaryOperator<@Nullable String> edit) {
        return file.withLists(scope, groupName, requirements -> {
            List<List<String>> edited = new ArrayList<>();
            for (String requirement : requirements) {
                String becomes = RequirementEdit.declares(requirement, packageName) ? edit.apply(requirement) : requirement;
                edited.add(becomes == null ? emptyList() : singletonList(becomes));
            }
            return edited;
        });
    }

    @Override
    default PythonDependencyFile withRequirementEdit(RequirementEdit edit) {
        return withLists(null, null, requirements -> edit.applyTo(requirements));
    }

    @Override
    default PythonDependencyFile withUpgradedVersions(Map<String, String> upgrades, @Nullable String scope, @Nullable String groupName) {
        PythonDependencyFile file = this;
        for (Map.Entry<String, String> upgrade : upgrades.entrySet()) {
            file = edit((RequirementLists) file, upgrade.getKey(), scope, groupName, requirement ->
                    PythonDependencyFile.rewritePep508Spec(requirement, nameOf(requirement), upgrade.getValue()));
        }
        return file;
    }

    @Override
    default PythonDependencyFile withRemovedDependencies(Set<String> packageNames, @Nullable String scope, @Nullable String groupName) {
        PythonDependencyFile file = this;
        for (String packageName : packageNames) {
            file = edit((RequirementLists) file, packageName, scope, groupName, requirement -> null);
        }
        return file;
    }

    @Override
    default PythonDependencyFile withChangedDependency(String oldPackageName, String newPackageName, @Nullable String newVersion,
                                                       @Nullable String scope, @Nullable String groupName) {
        String constraint = newVersion == null ? null : PyProjectHelper.normalizeVersionConstraint(newVersion);
        return newVersion != null && constraint == null ? this : edit(this, oldPackageName, scope, groupName, requirement -> {
            String renamed = newPackageName + requirement.substring(nameOf(requirement).length());
            return constraint == null ? renamed : PythonDependency.withPep508Version(renamed, newPackageName, constraint);
        });
    }

    static String nameOf(String requirement) {
        String name = PyProjectHelper.extractPackageName(requirement);
        return name == null ? "" : name;
    }

    @Override
    default PythonDependencyFile withAddedDependencies(Map<String, String> additions, @Nullable String scope, @Nullable String groupName) {
        return this;
    }

    @Override
    default String whyNotAdded(@Nullable String scope, @Nullable String groupName) {
        return "a dependency is added to " + getTree().getSourcePath().getFileName() + " only beside another";
    }

    @Override
    default PythonDependencyFile withPinnedTransitiveDependencies(Map<String, String> pins, @Nullable String scope, @Nullable String groupName) {
        return this;
    }

    PythonDependencyFile withTree(SourceFile tree);

    @Override
    default PythonDependencyFile withDependencySearchMarkers(Map<String, String> packageMessages, @Nullable String scope,
                                                             @Nullable String groupName, ExecutionContext ctx) {
        SourceFile found = getTree();
        for (Map.Entry<String, String> message : packageMessages.entrySet()) {
            found = lists(message.getKey()) ? SearchResult.found(found, message.getValue()) : found;
        }
        return found == getTree() ? this : withTree(found);
    }
}
