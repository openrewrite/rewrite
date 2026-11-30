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
package org.openrewrite.java.table;

import com.fasterxml.jackson.annotation.JsonIgnoreType;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Column;
import org.openrewrite.DataTable;
import org.openrewrite.Recipe;

@JsonIgnoreType
public class AutodetectedStyleVotes extends DataTable<AutodetectedStyleVotes.Row> {

    public AutodetectedStyleVotes(Recipe recipe) {
        super(recipe,
                "Autodetected style votes",
                "How the evidence for each autodetected Java style setting splits across a repository's files.");
    }

    @Value
    public static class Row {
        @Column(displayName = "Setting",
                description = "The style setting, named after the `Autodetect` statistic it is inferred from.")
        String setting;

        @Column(displayName = "Chosen value",
                description = "The value `Autodetect` infers when every Java source file is sampled together. " +
                              "`default` means the evidence cancelled out and the IntelliJ default applies.")
        String chosen;

        @Column(displayName = "Ingested value",
                description = "The value in the `Autodetect` marker the LST was built with, where it can be read back.")
        @Nullable
        String ingested;

        @Column(displayName = "Chosen share",
                description = "The percentage of all occurrences that support the chosen value.")
        double chosenShare;

        @Column(displayName = "Files with evidence",
                description = "The number of files with at least one occurrence for this setting.")
        int filesWithEvidence;

        @Column(displayName = "Files for chosen",
                description = "The number of files whose own majority agrees with the chosen value. For the import " +
                              "layout, the number of files whose imports already follow it.")
        int filesForChosen;

        @Column(displayName = "File majority",
                description = "The value most files would choose on their own. For the import layout, the candidate " +
                              "layout the most files already follow.")
        @Nullable
        String fileMajority;

        @Column(displayName = "File majority share",
                description = "The percentage of files with evidence whose own majority is the file majority value.")
        double fileMajorityShare;

        @Column(displayName = "Top file",
                description = "The file contributing the most occurrences for this setting.")
        @Nullable
        String topFile;

        @Column(displayName = "Top file share",
                description = "The percentage of all occurrences for this setting that come from the top file.")
        double topFileShare;

        @Column(displayName = "Distribution",
                description = "Each observed value with its occurrences and the number of files that would choose it, " +
                              "most occurrences first.")
        String distribution;
    }
}
