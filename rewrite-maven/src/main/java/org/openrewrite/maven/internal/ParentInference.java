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
package org.openrewrite.maven.internal;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.openrewrite.SourceFile;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.ResolvedGroupArtifactVersion;
import org.openrewrite.xml.XmlParser;
import org.openrewrite.xml.tree.Content;
import org.openrewrite.xml.tree.Xml;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static java.util.Collections.emptyList;

/**
 * Maven 4 lets a {@code <parent>} leave out its groupId, artifactId or version, and reads them from the pom at its
 * relative path. Maven 3's model builder, which resolves poms here, needs them all.
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class ParentInference {

    /**
     * Whether the pom has a parent that leaves out some of its coordinates.
     */
    public static boolean isNeeded(Xml.Document pom) {
        Xml.Tag parent = pom.getRoot().getChild("parent").orElse(null);
        return parent != null && (value(parent, "groupId") == null || value(parent, "artifactId") == null ||
                                  value(parent, "version") == null);
    }

    /**
     * The pom in the project that the parent's coordinates come from, or null when there is none.
     */
    public static @Nullable Pom findParent(Xml.Document pom, Path pomPath, Map<Path, Pom> projectPoms) {
        Xml.Tag parent = pom.getRoot().getChild("parent").orElse(null);
        Pom found = parent == null ? null : MavenPomDownloader.findPom(projectPoms, pomPath, relativePath(parent));
        return found != null && agrees(parent, "groupId", found.getGroupId()) &&
               agrees(parent, "artifactId", found.getArtifactId()) &&
               agrees(parent, "version", found.getVersion()) ? found : null;
    }

    /**
     * The pom with all the coordinates of its parent written out.
     */
    public static Xml.Document writeOut(Xml.Document pom, Path pomPath, Map<Path, Pom> projectPoms) {
        Pom found = findParent(pom, pomPath, projectPoms);
        if (found == null) {
            throw new MavenParsingException("Unable to infer the parent of " + pomPath +
                                            ", since no pom in the project at its relative path matches it");
        }
        return withParent(pom, found);
    }

    /**
     * Reads a pom whose parent was {@link #writeOut written out}.
     */
    public static Pom toPom(byte[] writtenOut, @Nullable Path pomPath, @Nullable MavenRepository repository) {
        Pom pom = RawPom.parse(new ByteArrayInputStream(writtenOut), null).toPom(pomPath, repository);
        return pom.getParent() == null ? pom : pom.withParent(pom.getParent().withInferred(true));
    }

    /**
     * The module with the coordinates that its parent has now, when it infers them.
     */
    public static Pom follow(Pom module, Pom parent) {
        if (module.getParent() == null || !module.getParent().isInferred()) {
            return module;
        }
        GroupArtifactVersion before = module.getParent().getGav();
        GroupArtifactVersion after = new GroupArtifactVersion(parent.getGroupId(), parent.getArtifactId(), parent.getVersion());
        if (before.equals(after)) {
            return module;
        }
        ResolvedGroupArtifactVersion gav = module.getGav();
        // A module with the same groupId or version as its parent almost always inherits it
        if (gav.getGroupId().equals(before.getGroupId())) {
            gav = gav.withGroupId(parent.getGroupId());
        }
        if (gav.getVersion().equals(before.getVersion())) {
            gav = gav.withVersion(parent.getVersion());
        }
        return module.withParent(module.getParent().withGav(after)).withGav(gav);
    }

    /**
     * The XML of a pom whose parent was {@link #writeOut written out}, with the coordinates that parent has now.
     */
    public static byte[] follow(byte[] writtenOut, Pom parent) {
        SourceFile pom = new XmlParser().parse(new String(writtenOut, StandardCharsets.UTF_8))
                .findFirst().orElse(null);
        return pom instanceof Xml.Document ?
                withParent((Xml.Document) pom, parent).printAll().getBytes(StandardCharsets.UTF_8) : writtenOut;
    }

    private static Xml.Document withParent(Xml.Document pom, Pom parent) {
        List<Content> contents = pom.getRoot().getContent() == null ? emptyList() : new ArrayList<>(pom.getRoot().getContent());
        return pom.withRoot(pom.getRoot().withContent(ListUtils.map(contents, content -> {
            if (!(content instanceof Xml.Tag) || !"parent".equals(((Xml.Tag) content).getName())) {
                return content;
            }
            String relativePath = relativePath((Xml.Tag) content);
            return Xml.Tag.build("<parent>" +
                                 "<groupId>" + parent.getGroupId() + "</groupId>" +
                                 "<artifactId>" + parent.getArtifactId() + "</artifactId>" +
                                 "<version>" + parent.getVersion() + "</version>" +
                                 (relativePath == null ? "" : "<relativePath>" + relativePath + "</relativePath>") +
                                 "</parent>").withPrefix(content.getPrefix());
        })));
    }

    private static boolean agrees(Xml.Tag parent, String name, @Nullable String inferred) {
        String declared = value(parent, name);
        return declared == null || declared.contains("${") || declared.equals(inferred);
    }

    private static @Nullable String relativePath(Xml.Tag parent) {
        return parent.getChild("relativePath").map(path -> path.getValue().orElse("")).orElse(null);
    }

    private static @Nullable String value(Xml.Tag parent, String name) {
        String value = parent.getChildValue(name).orElse(null);
        return StringUtils.isBlank(value) ? null : value;
    }
}
