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
import org.openrewrite.maven.tree.*;
import org.openrewrite.semver.DependencyMatcher;
import org.openrewrite.trait.Trait;
import org.openrewrite.xml.XPathMatcher;
import org.openrewrite.xml.tree.Xml;

import static org.openrewrite.internal.StringUtils.matchesGlob;

/**
 * An entry in a pom's {@code <dependencyManagement>}, or a profile's. It either defines a managed version or, with
 * {@code <type>pom</type>} and {@code <scope>import</scope>}, imports a BOM.
 */
@Value
public class MavenManagedDependency implements Trait<Xml.Tag> {
    private static final XPathMatcher MANAGED_DEPENDENCY_MATCHER = new XPathMatcher("/project/dependencyManagement/dependencies/dependency");
    private static final XPathMatcher PROFILE_MANAGED_DEPENDENCY_MATCHER = new XPathMatcher("/project/profiles/profile/dependencyManagement/dependencies/dependency");

    Cursor cursor;

    /**
     * The model's managed version for the coordinates this entry declares. For an entry in a profile that is not
     * active, it comes from another entry or is null. Null for a BOM import.
     */
    @Nullable
    ResolvedManagedDependency resolvedManagedDependency;

    /**
     * The BOM this entry imports, as the model resolved it. Null when it is not an import, or when the model has no
     * version from that BOM.
     */
    @Nullable
    ResolvedGroupArtifactVersion bomGav;

    /**
     * True when this entry imports a BOM.
     */
    public boolean isImport() {
        Xml.Tag tag = getTree();
        return tag.getChildValue("type").map("pom"::equalsIgnoreCase).orElse(false) &&
               tag.getChildValue("scope").map("import"::equalsIgnoreCase).orElse(false);
    }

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
     * The property that holds the version, when the version is a single {@code ${name}} reference.
     */
    public @Nullable String getVersionProperty() {
        return DependencyTags.propertyName(getDeclaredVersion());
    }

    /**
     * Matches the declared coordinates, with properties resolved. For an import these are the BOM's.
     */
    public boolean matches(DependencyMatcher matcher) {
        ResolvedPom pom = MavenTraitMatcher.resolutionResult(cursor).getPom();
        return matcher.matches(pom.getValue(getDeclaredGroupId()), pom.getValue(getDeclaredArtifactId()));
    }

    public MavenManagedDependency withDeclaredGroupId(String groupId) {
        return withTag(DependencyTags.withChildValue(cursor, "groupId", groupId));
    }

    public MavenManagedDependency withDeclaredArtifactId(String artifactId) {
        return withTag(DependencyTags.withChildValue(cursor, "artifactId", artifactId));
    }

    /**
     * Writes the version on this tag. A version held in a property is replaced, not followed.
     *
     * @param version the new version, or null to remove the version
     */
    public MavenManagedDependency withDeclaredVersion(@Nullable String version) {
        return version == null ? removeVersion() : withTag(DependencyTags.withChildValue(cursor, "version", version));
    }

    public MavenManagedDependency removeVersion() {
        return withTag(DependencyTags.withoutChild(cursor, "version"));
    }

    private MavenManagedDependency withTag(Xml.Tag tag) {
        return tag == getTree() ? this :
                new MavenManagedDependency(new Cursor(cursor.getParent(), tag), resolvedManagedDependency, bomGav);
    }

    public static class Matcher extends MavenTraitMatcher<MavenManagedDependency> {
        @Nullable
        protected String groupId;

        @Nullable
        protected String artifactId;

        /**
         * A glob for the declared group ID, which for an import is the BOM's.
         */
        public Matcher groupId(@Nullable String groupId) {
            this.groupId = groupId;
            return this;
        }

        public Matcher artifactId(@Nullable String artifactId) {
            this.artifactId = artifactId;
            return this;
        }

        @Override
        protected @Nullable MavenManagedDependency test(Cursor cursor) {
            Object value = cursor.getValue();
            // `XPathMatcher` is still a bit expensive, so check the name first
            if (!(value instanceof Xml.Tag) || !"dependency".equals(((Xml.Tag) value).getName()) ||
                !MANAGED_DEPENDENCY_MATCHER.matches(cursor) && !PROFILE_MANAGED_DEPENDENCY_MATCHER.matches(cursor)) {
                return null;
            }
            MavenResolutionResult resolutionResult = getResolutionResult(cursor);
            if (resolutionResult == null) {
                return null;
            }
            Xml.Tag tag = (Xml.Tag) value;
            ResolvedPom pom = resolutionResult.getPom();
            String declaredGroupId = pom.getValue(tag.getChildValue("groupId").orElse(null));
            String declaredArtifactId = pom.getValue(tag.getChildValue("artifactId").orElse(null));
            if (declaredGroupId == null || declaredArtifactId == null ||
                !matchesGlob(declaredGroupId, groupId) || !matchesGlob(declaredArtifactId, artifactId)) {
                return null;
            }
            MavenManagedDependency managed = new MavenManagedDependency(cursor, null, null);
            if (managed.isImport()) {
                for (ResolvedManagedDependency dm : pom.getDependencyManagement()) {
                    ResolvedGroupArtifactVersion bom = dm.getBomGav();
                    if (bom != null && bom.getGroupId().equals(declaredGroupId) && bom.getArtifactId().equals(declaredArtifactId)) {
                        return new MavenManagedDependency(cursor, null, bom);
                    }
                }
                return managed;
            }
            String classifier = pom.getValue(tag.getChildValue("classifier").orElse(null));
            String type = pom.getValue(tag.getChildValue("type").orElse(null));
            for (ResolvedManagedDependency dm : pom.getDependencyManagement()) {
                if (declaredGroupId.equals(dm.getGroupId()) && declaredArtifactId.equals(dm.getArtifactId()) &&
                    (classifier == null || classifier.equals(dm.getClassifier())) &&
                    (type == null || type.equals(dm.getType()))) {
                    return new MavenManagedDependency(cursor, dm, null);
                }
            }
            return managed;
        }
    }
}
