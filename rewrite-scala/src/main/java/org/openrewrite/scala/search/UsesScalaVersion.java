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
package org.openrewrite.scala.search;

import org.jspecify.annotations.Nullable;
import org.openrewrite.Tree;
import org.openrewrite.java.tree.J;
import org.openrewrite.marker.SearchResult;
import org.openrewrite.scala.ScalaIsoVisitor;
import org.openrewrite.scala.marker.ScalaVersion;
import org.openrewrite.scala.tree.S;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Matches compilation units whose {@link ScalaVersion} marker falls within inclusive {@code major[.minor]} bounds.
 * A bound without a minor version covers every minor version of that major version, so {@code ("2", "2")}
 * matches all of Scala 2, while {@code ("2.12", "2.13")} matches only those two. Sources without a readable
 * version never match.
 */
public class UsesScalaVersion<P> extends ScalaIsoVisitor<P> {
    private static final Pattern BOUND_PATTERN = Pattern.compile("(\\d+)(?:\\.(\\d+))?");

    private final int minMajor;
    private final int minMinor;
    private final int maxMajor;
    private final int maxMinor;

    public UsesScalaVersion(String minVersion) {
        this(minVersion, null);
    }

    public UsesScalaVersion(String minVersion, @Nullable String maxVersion) {
        int[] min = parseBound(minVersion);
        this.minMajor = min[0];
        this.minMinor = min[1];
        if (maxVersion == null) {
            this.maxMajor = Integer.MAX_VALUE;
            this.maxMinor = -1;
        } else {
            int[] max = parseBound(maxVersion);
            this.maxMajor = max[0];
            this.maxMinor = max[1];
        }
    }

    private static int[] parseBound(String bound) {
        Matcher matcher = BOUND_PATTERN.matcher(bound.trim());
        if (!matcher.matches()) {
            throw new IllegalArgumentException("Expected a Scala version bound of the form major[.minor] but got '" + bound + "'");
        }
        try {
            return new int[]{
                    Integer.parseInt(matcher.group(1)),
                    matcher.group(2) == null ? -1 : Integer.parseInt(matcher.group(2))
            };
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Scala version bound '" + bound + "' is out of range", e);
        }
    }

    @Override
    public @Nullable J visit(@Nullable Tree tree, P p) {
        if (tree instanceof S.CompilationUnit) {
            S.CompilationUnit cu = (S.CompilationUnit) tree;
            Optional<ScalaVersion> version = cu.getMarkers().findFirst(ScalaVersion.class);
            if (version.isPresent() && matches(version.get())) {
                return SearchResult.found(cu);
            }
        }
        return (J) tree;
    }

    private boolean matches(ScalaVersion version) {
        int major = version.getMajorVersion();
        int minor = version.getMinorVersion();
        if (major < 0) {
            return false;
        }
        return atLeast(major, minor) && atMost(major, minor);
    }

    private boolean atLeast(int major, int minor) {
        if (major != minMajor) {
            return major > minMajor;
        }
        return minMinor < 0 || minor >= minMinor;
    }

    private boolean atMost(int major, int minor) {
        if (major != maxMajor) {
            return major < maxMajor;
        }
        return maxMinor < 0 || (minor >= 0 && minor <= maxMinor);
    }
}
