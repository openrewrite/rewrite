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
package org.openrewrite.scala.marker;

import com.fasterxml.jackson.annotation.JsonCreator;
import lombok.EqualsAndHashCode;
import lombok.Value;
import lombok.With;
import org.jspecify.annotations.Nullable;
import org.openrewrite.marker.Marker;

import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Value
@With
public class ScalaVersion implements Marker {
    private static final Pattern VERSION_PATTERN = Pattern.compile("^(\\d+)(?:\\.(\\d+))?(?:[.\\-+].*)?$");

    @EqualsAndHashCode.Exclude
    UUID id;

    String version;
    @Nullable String sourceDialect;

    @JsonCreator
    public ScalaVersion(UUID id, String version, @Nullable String sourceDialect) {
        this.id = id;
        this.version = version;
        this.sourceDialect = sourceDialect;
    }

    public ScalaVersion(UUID id, String version) {
        this(id, version, null);
    }

    public int getMajorVersion() {
        return versionNumber(1);
    }

    public int getMinorVersion() {
        return versionNumber(2);
    }

    private int versionNumber(int group) {
        Matcher matcher = VERSION_PATTERN.matcher(version);
        if (!matcher.matches() || matcher.group(group) == null) {
            return -1;
        }
        try {
            return Integer.parseInt(matcher.group(group));
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
