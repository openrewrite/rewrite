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
package org.openrewrite.python.internal.metadata;

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.python.internal.pep508.Pep508Requirement;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The subset of Python core metadata (METADATA / PKG-INFO) needed for dependency resolution.
 * Requirement strings are kept raw (unparsed PEP 508).
 */
@Value
public class CoreMetadata {
    String metadataVersion;
    String name;
    String version;

    /** The {@code Summary} header (one-line description), or {@code null} when absent. */
    @Nullable
    String summary;

    List<String> requiresDist;

    @Nullable
    String requiresPython;

    List<String> providesExtra;

    /**
     * Lower-cased field names declared {@code Dynamic:} (PEP 643).
     */
    List<String> dynamic;

    /**
     * PEP 643 trust gate for sdist PKG-INFO: {@code Requires-Dist} is reliable only when
     * {@code Metadata-Version >= 2.2} and not declared dynamic. Wheel METADATA is always
     * trusted regardless; callers know which path they came through.
     */
    public boolean hasStaticRequiresDist() {
        String[] parts = metadataVersion.trim().split("\\.");
        if (parts.length < 2) {
            return false;
        }
        int major;
        int minor;
        try {
            major = Integer.parseInt(parts[0]);
            minor = Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            return false;
        }
        if (major < 2 || (major == 2 && minor < 2)) {
            return false;
        }
        return !dynamic.contains("requires-dist");
    }

    /**
     * Whether everything required is behind an extra, so that installing the package alone installs nothing else.
     */
    public boolean requiresOnlyInExtras() {
        for (String requirement : requiresDist) {
            Pep508Requirement parsed = Pep508Requirement.parse(requirement);
            if (parsed == null || parsed.getMarker() == null || parsed.getMarker().getRequiredExtra() == null) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether both declare the same dependencies and extras, however each is written.
     */
    public boolean sameRequirements(CoreMetadata other) {
        return requirements().equals(other.requirements()) && canonicalExtras().equals(other.canonicalExtras());
    }

    private List<List<Object>> requirements() {
        List<List<Object>> requirements = new ArrayList<>(requiresDist.size());
        for (String requirement : requiresDist) {
            Pep508Requirement parsed = Pep508Requirement.parse(requirement);
            requirements.add(parsed == null ? Collections.<Object>singletonList(requirement) :
                    Arrays.<Object>asList(parsed.getCanonicalName(), parsed.getExtras(), parsed.getUrl(),
                            parsed.getSpecifiers(), parsed.getMarker() == null ? null : parsed.getMarker().toString()));
        }
        return requirements;
    }

    private List<String> canonicalExtras() {
        List<String> extras = new ArrayList<>(providesExtra.size());
        for (String extra : providesExtra) {
            extras.add(Pep508Requirement.canonicalize(extra));
        }
        return extras;
    }
}
