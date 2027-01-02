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

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.SourceFile;
import org.openrewrite.python.marker.PythonResolutionResult;
import org.openrewrite.text.PlainText;
import org.openrewrite.trait.SimpleTraitMatcher;

import java.util.List;
import java.util.function.Function;

/**
 * A setup.cfg, whose {@code [options]} and {@code [options.extras_require]} list requirements for setuptools.
 */
@Value
public class SetupCfgFile implements RequirementLists {

    Cursor cursor;
    PythonResolutionResult marker;

    private static boolean holdsRequirements(String section, String key) {
        return "options.extras_require".equals(section) ||
               "options".equals(section) && SetupPyFile.REQUIREMENT_ARGUMENTS.contains(key);
    }

    private static boolean isInScope(String section, String key, @Nullable String scope, @Nullable String groupName) {
        return "options".equals(section) ? scope == null || scope.equals(key) :
                (scope == null || "extras_require".equals(scope)) && (groupName == null || groupName.equals(key));
    }

    private IniRequirements requirements() {
        return IniRequirements.of(((PlainText) getTree()).getText(), SetupCfgFile::holdsRequirements);
    }

    @Override
    public boolean lists(String packageName) {
        return requirements().requirements().stream().anyMatch(r -> RequirementEdit.declares(r, packageName));
    }

    @Override
    public PythonDependencyFile withLists(@Nullable String scope, @Nullable String groupName,
                                          Function<List<String>, List<List<String>>> edit) {
        String edited = requirements().edited((section, key) -> isInScope(section, key, scope, groupName), edit);
        return edited == null ? this : withTree(((PlainText) getTree()).withText(edited));
    }

    @Override
    public SetupCfgFile withTree(SourceFile tree) {
        return new SetupCfgFile(new Cursor(cursor.getParentOrThrow(), tree), marker);
    }

    public static class Matcher extends SimpleTraitMatcher<SetupCfgFile> {
        @Override
        protected @Nullable SetupCfgFile test(Cursor cursor) {
            Object value = cursor.getValue();
            return value instanceof PlainText && "setup.cfg".equals(((PlainText) value).getSourcePath().getFileName().toString()) ?
                    new SetupCfgFile(cursor, RequirementLists.markerOf((PlainText) value)) : null;
        }
    }
}
