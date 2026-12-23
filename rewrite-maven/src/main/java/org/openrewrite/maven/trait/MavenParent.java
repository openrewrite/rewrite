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
package org.openrewrite.maven.trait;

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.maven.tree.Parent;
import org.openrewrite.semver.DependencyMatcher;
import org.openrewrite.trait.Trait;
import org.openrewrite.xml.XPathMatcher;
import org.openrewrite.xml.tree.Xml;

import static java.util.Objects.requireNonNull;
import static org.openrewrite.internal.StringUtils.matchesGlob;

/**
 * The {@code <parent>} of a pom. A {@code <parent/>} that leaves its coordinates to be inferred does not match.
 */
@Value
public class MavenParent implements Trait<Xml.Tag> {
    private static final XPathMatcher PARENT_MATCHER = new XPathMatcher("/project/parent");

    Cursor cursor;

    public @Nullable String getDeclaredGroupId() {
        return getTree().getChildValue("groupId").orElse(null);
    }

    public @Nullable String getDeclaredArtifactId() {
        return getTree().getChildValue("artifactId").orElse(null);
    }

    public @Nullable String getDeclaredVersion() {
        return getTree().getChildValue("version").orElse(null);
    }

    /**
     * The relative path as written. Empty for {@code <relativePath/>}, and null when the tag is missing.
     */
    public @Nullable String getDeclaredRelativePath() {
        return getTree().getChild("relativePath").map(path -> path.getValue().orElse("")).orElse(null);
    }

    public String getGroupId() {
        return requireNonNull(resolve(getDeclaredGroupId()));
    }

    public String getArtifactId() {
        return requireNonNull(resolve(getDeclaredArtifactId()));
    }

    public @Nullable String getVersion() {
        return resolve(getDeclaredVersion());
    }

    /**
     * Where Maven looks for the parent's pom: {@code ../pom.xml} when the tag is missing. Empty for
     * {@code <relativePath/>}, which tells Maven to look only in repositories.
     */
    public String getRelativePath() {
        String relativePath = resolve(getDeclaredRelativePath());
        return relativePath == null ? Parent.DEFAULT_RELATIVE_PATH : relativePath;
    }

    /**
     * The property that holds the version, when the version is a single {@code ${name}} reference.
     */
    public @Nullable String getVersionProperty() {
        return MavenProperty.propertyName(getDeclaredVersion());
    }

    /**
     * Matches the declared coordinates, with properties resolved.
     */
    public boolean matches(DependencyMatcher matcher) {
        return matcher.matches(getGroupId(), getArtifactId());
    }

    public MavenParent withDeclaredGroupId(String groupId) {
        return withTag(DependencyTags.withChildValue(cursor, "groupId", groupId));
    }

    public MavenParent withDeclaredArtifactId(String artifactId) {
        return withTag(DependencyTags.withChildValue(cursor, "artifactId", artifactId));
    }

    /**
     * Writes the version on this tag. A version held in a property is replaced, not followed.
     */
    public MavenParent withDeclaredVersion(String version) {
        return withTag(DependencyTags.withChildValue(cursor, "version", version));
    }

    /**
     * @param relativePath the new relative path, empty to write {@code <relativePath />}, or null to remove the tag
     */
    public MavenParent withDeclaredRelativePath(@Nullable String relativePath) {
        if (relativePath == null) {
            return withTag(DependencyTags.withoutChild(cursor, "relativePath"));
        } else if (relativePath.equals(getDeclaredRelativePath())) {
            return this;
        }
        return withTag(relativePath.isEmpty() ?
                DependencyTags.withChild(cursor, Xml.Tag.build("<relativePath />")) :
                DependencyTags.withChildValue(cursor, "relativePath", relativePath));
    }

    private @Nullable String resolve(@Nullable String value) {
        return MavenTraitMatcher.resolutionResult(cursor).getPom().getValue(value);
    }

    private MavenParent withTag(Xml.Tag tag) {
        return tag == getTree() ? this : new MavenParent(new Cursor(cursor.getParent(), tag));
    }

    public static class Matcher extends MavenTraitMatcher<MavenParent> {
        @Nullable
        protected String groupId;

        @Nullable
        protected String artifactId;

        @Nullable
        protected String relativePath;

        public Matcher groupId(@Nullable String groupId) {
            this.groupId = groupId;
            return this;
        }

        public Matcher artifactId(@Nullable String artifactId) {
            this.artifactId = artifactId;
            return this;
        }

        /**
         * A glob for {@link MavenParent#getRelativePath()}, so {@code ../pom.xml} also matches a missing tag and an
         * empty string matches only {@code <relativePath/>}.
         */
        public Matcher relativePath(@Nullable String relativePath) {
            this.relativePath = relativePath;
            return this;
        }

        @Override
        protected @Nullable MavenParent test(Cursor cursor) {
            Object value = cursor.getValue();
            // `XPathMatcher` is still a bit expensive, so check the name first
            if (!(value instanceof Xml.Tag) || !"parent".equals(((Xml.Tag) value).getName()) ||
                !PARENT_MATCHER.matches(cursor) || getResolutionResult(cursor) == null) {
                return null;
            }
            MavenParent parent = new MavenParent(cursor);
            String parentGroupId = parent.resolve(parent.getDeclaredGroupId());
            String parentArtifactId = parent.resolve(parent.getDeclaredArtifactId());
            return parentGroupId != null && parentArtifactId != null &&
                   matchesGlob(parentGroupId, groupId) && matchesGlob(parentArtifactId, artifactId) &&
                   matchesGlob(parent.getRelativePath(), relativePath) ? parent : null;
        }
    }
}
