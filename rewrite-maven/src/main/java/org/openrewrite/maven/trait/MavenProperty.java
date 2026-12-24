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
import org.openrewrite.trait.Trait;
import org.openrewrite.xml.ChangeTagValueVisitor;
import org.openrewrite.xml.XPathMatcher;
import org.openrewrite.xml.tree.Xml;

/**
 * A property declared in a pom's {@code <properties>}, or a profile's.
 */
@Value
public class MavenProperty implements Trait<Xml.Tag> {
    private static final XPathMatcher PROPERTY_MATCHER = new XPathMatcher("/project/properties/*");
    private static final XPathMatcher PROFILE_PROPERTY_MATCHER = new XPathMatcher("/project/profiles/profile/properties/*");

    Cursor cursor;

    public String getName() {
        return getTree().getName();
    }

    /**
     * The value as written, which may itself refer to other properties. Null when the tag is empty.
     */
    public @Nullable String getValue() {
        return getTree().getValue().orElse(null);
    }

    /**
     * The value with the properties it refers to resolved. A reference the pom can't resolve is left as written.
     */
    public @Nullable String getResolvedValue() {
        return MavenTraitMatcher.resolutionResult(cursor).getPom().getValue(getValue());
    }

    public MavenProperty withValue(String value) {
        if (value.equals(getValue())) {
            return this;
        }
        Xml.Tag tag = (Xml.Tag) new ChangeTagValueVisitor<Integer>(getTree(), value).visitNonNull(getTree(), 0);
        return new MavenProperty(new Cursor(cursor.getParent(), tag));
    }

    /**
     * The property name inside a {@code ${name}} value. Null when the value is anything but a single reference.
     */
    public static @Nullable String propertyName(@Nullable String value) {
        if (value == null || !value.startsWith("${") || !value.endsWith("}") || value.indexOf("${", 2) >= 0) {
            return null;
        }
        return value.substring(2, value.length() - 1);
    }

    public static class Matcher extends MavenTraitMatcher<MavenProperty> {
        @Nullable
        protected String propertyName;

        protected boolean matchProfiles = true;

        /**
         * Match only properties with this exact name.
         */
        public Matcher propertyName(@Nullable String propertyName) {
            this.propertyName = propertyName;
            return this;
        }

        /**
         * Whether to match the properties of profiles. Default is true.
         */
        public Matcher matchProfiles(boolean matchProfiles) {
            this.matchProfiles = matchProfiles;
            return this;
        }

        @Override
        protected @Nullable MavenProperty test(Cursor cursor) {
            Object value = cursor.getValue();
            // `XPathMatcher` is still a bit expensive, so check the name first
            if (!(value instanceof Xml.Tag) || propertyName != null && !propertyName.equals(((Xml.Tag) value).getName()) ||
                !PROPERTY_MATCHER.matches(cursor) && !(matchProfiles && PROFILE_PROPERTY_MATCHER.matches(cursor)) ||
                getResolutionResult(cursor) == null) {
                return null;
            }
            return new MavenProperty(cursor);
        }
    }
}
