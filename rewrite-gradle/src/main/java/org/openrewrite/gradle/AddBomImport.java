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
package org.openrewrite.gradle;

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.gradle.internal.AddDependencyVisitor;
import org.openrewrite.gradle.internal.AddDependencyVisitor.CommentSplit;
import org.openrewrite.gradle.internal.Lockfiles;
import org.openrewrite.gradle.internal.SpringBomProperty;
import org.openrewrite.gradle.internal.SpringManagedVersions;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.marker.SpringDependencyManagementPlugin;
import org.openrewrite.gradle.trait.SpringDependencyManagementPluginEntry;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.marker.JavaSourceSet;
import org.openrewrite.java.tree.*;
import org.openrewrite.kotlin.tree.K;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.VersionSelector;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.table.MavenMetadataFailures;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.semver.Semver;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;

import static java.util.Collections.singletonList;
import static java.util.Objects.requireNonNull;

@Value
@EqualsAndHashCode(callSuper = false)
public class AddBomImport extends ScanningRecipe<Object> {

    @EqualsAndHashCode.Exclude
    transient MavenMetadataFailures metadataFailures = new MavenMetadataFailures(this);

    @Option(displayName = "Group",
            description = "The group of the BOM to import.",
            example = "org.springframework.cloud")
    String groupId;

    @Option(displayName = "Artifact",
            description = "The artifact of the BOM to import.",
            example = "spring-cloud-dependencies")
    String artifactId;

    @Option(displayName = "Version",
            description = "An exact version number or node-style semver selector used to select the version number. " +
                    "You can also use `latest.release` for the latest available version. For more details, you can look at the " +
                    "documentation page of [version selectors](https://docs.openrewrite.org/reference/dependency-version-selectors).",
            example = "2023.0.x")
    String version;

    @Option(displayName = "Version pattern",
            description = "Allows version selection to be extended beyond the original Node Semver semantics. So for example, " +
                    "Setting 'version' to \"25-29\" can be paired with a metadata pattern of \"-jre\" to select Guava 29.0-jre",
            example = "-jre",
            required = false)
    @Nullable
    String versionPattern;

    String displayName = "Add a BOM to Spring dependency management";

    @Override
    public String getInstanceNameSuffix() {
        return String.format("`%s:%s:%s`", groupId, artifactId, version);
    }

    String description = "Imports a BOM in the `dependencyManagement` block of Gradle projects that use the " +
            "`io.spring.dependency-management` plugin. It is imported after any other BOM, so its versions take precedence. " +
            "A BOM that the build script already imports is left as it is. So is a Kotlin script that applies the plugin " +
            "with `apply(plugin = ...)`, as it can't use a `dependencyManagement` block.";

    @Override
    public Validated<Object> validate() {
        Validated<Object> validated = super.validate();
        //noinspection ConstantValue
        return version == null ? validated : validated.and(Semver.validate(version, versionPattern));
    }

    @Override
    public Object getInitialValue(ExecutionContext ctx) {
        return new Object();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(Object acc) {
        return Lockfiles.scanner(TreeVisitor.noop(), () -> getVisitor(acc));
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Object acc) {
        return Lockfiles.editor(Preconditions.check(new IsBuildGradle<>(), new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (!(tree instanceof JavaSourceFile)) {
                    return tree;
                }
                JavaSourceFile script = (JavaSourceFile) tree;
                GradleProject project = script.getMarkers().findFirst(GradleProject.class).orElse(null);
                if (project == null || !SpringBomProperty.isPluginApplied(project) || importsBom(script)) {
                    return script;
                }

                String selected;
                try {
                    selected = VersionSelector.of(version, versionPattern, metadataFailures)
                            .select(new GroupArtifact(groupId, artifactId), null, new MavenPomDownloader(ctx),
                                    project.getMavenRepositories(), ctx);
                } catch (MavenDownloadingException e) {
                    return e.warn(script);
                }
                GroupArtifactVersion bom = new GroupArtifactVersion(groupId, artifactId, selected);
                SpringDependencyManagementPlugin plugin = project.getSpringDependencyManagementPlugin();
                if (selected == null || plugin != null && plugin.getImportedBoms().contains(bom)) {
                    return script;
                }

                JavaSourceFile updated = addImport(script, bom, ctx);
                if (updated == script) {
                    return script;
                }
                updated = updated.withMarkers(updated.getMarkers()
                        .setByType(SpringManagedVersions.update(project, script, updated, ctx)));
                JavaSourceSet.markDirty(ctx, updated);
                return updated;
            }
        }));
    }

    private boolean importsBom(JavaSourceFile script) {
        AtomicBoolean found = new AtomicBoolean();
        new SpringDependencyManagementPluginEntry.Matcher().groupId(groupId).artifactId(artifactId)
                .<Integer>asVisitor((entry, p) -> {
                    if ("mavenBom".equals(entry.getTree().getSimpleName())) {
                        found.set(true);
                    }
                    return entry.getTree();
                }).visit(script, 0);
        return found.get();
    }

    private static JavaSourceFile addImport(JavaSourceFile script, GroupArtifactVersion bom, ExecutionContext ctx) {
        List<Statement> statements = SpringBomProperty.topLevelStatements(script);
        int management = lastBlock(statements, "dependencyManagement");
        boolean kotlin = script instanceof K.CompilationUnit;
        if (management < 0 && kotlin && statements.stream().anyMatch(s ->
                isCall(s, "apply") && s.toString().contains(SpringBomProperty.PLUGIN_ID))) {
            // The script itself can't use the accessor of a plugin that its body applies
            return script;
        }

        String unit = indentUnit(statements);
        Statement block = parseBlock(script, bom, unit, ctx);
        if (management < 0) {
            int dependencies = firstBlock(statements, "dependencies");
            return SpringBomProperty.withTopLevelStatements(script, dependencies < 0 ?
                    ListUtils.concat(statements, block.<Statement>withPrefix(Space.format(statements.isEmpty() ? "" : "\n\n"))) :
                    insertBefore(statements, dependencies, block, dependencies == 0 ? "" : "\n\n", "\n\n"));
        }

        Statement imports = requireNonNull(body(block)).getStatements().get(0);
        Statement mavenBom = withoutReturn(requireNonNull(body(imports)).getStatements().get(0));
        return SpringBomProperty.withTopLevelStatements(script, ListUtils.map(statements, (i, s) -> i != management ? s : mapBody(s, body -> {
            int existing = lastBlock(body.getStatements(), "imports");
            if (existing < 0) {
                String prefix = "\n" + unit;
                return endingOnNewLine(body.getStatements().isEmpty() ?
                        body.withStatements(singletonList(withoutReturn(imports).withPrefix(Space.format(prefix)))) :
                        body.withStatements(insertBefore(body.getStatements(), 0, withoutReturn(imports), prefix, prefix)), "");
            }
            return body.withStatements(ListUtils.map(body.getStatements(), (j, nested) -> j != existing ? nested :
                    mapBody(nested, importsBody -> append(importsBody, mavenBom, unit))));
        })));
    }

    private static Statement parseBlock(JavaSourceFile script, GroupArtifactVersion bom, String unit, ExecutionContext ctx) {
        boolean kotlin = script instanceof K.CompilationUnit;
        String notation = "\"" + bom.getGroupId() + ":" + bom.getArtifactId() + ":" + bom.getVersion() + "\"";
        String source = "dependencyManagement {\n" +
                unit + "imports {\n" +
                unit + unit + "mavenBom" + (kotlin ? "(" + notation + ")" : " " + AddDependencyVisitor.withQuotesOf(script, notation)) + "\n" +
                unit + "}\n" +
                "}";
        Parser.Input input = new Parser.Input(Paths.get(kotlin ? "build.gradle.kts" : "build.gradle"),
                () -> new ByteArrayInputStream(source.getBytes(StandardCharsets.UTF_8)));
        JavaSourceFile parsed = GradleParser.builder().build().parseInputs(singletonList(input), null, ctx).findFirst()
                .filter(JavaSourceFile.class::isInstance)
                .map(JavaSourceFile.class::cast)
                .orElseThrow(() -> new IllegalStateException("Could not parse as Gradle"));
        return withoutReturn(SpringBomProperty.topLevelStatements(parsed).get(0));
    }

    /**
     * A comment on the line that the statement before ends on stays there.
     */
    private static List<Statement> insertBefore(List<Statement> statements, int index, Statement added, String prefix, String nextPrefix) {
        List<Statement> result = new ArrayList<>(statements);
        CommentSplit split = CommentSplit.of(statements.get(index).getPrefix());
        result.set(index, statements.get(index).withPrefix(split.getRest().withWhitespace(nextPrefix)));
        result.add(index, split.prependSameLineTo(added.withPrefix(Space.format(prefix))));
        return result;
    }

    private static J.Block append(J.Block block, Statement added, String unit) {
        List<Statement> statements = block.getStatements();
        String indent = statements.isEmpty() ? unit + unit : statements.get(statements.size() - 1).getPrefix().getIndent();
        CommentSplit split = CommentSplit.of(block.getEnd());
        return endingOnNewLine(block.withEnd(split.getRest())
                .withStatements(ListUtils.concat(ListUtils.mapLast(statements, AddBomImport::withoutReturn),
                        split.prependSameLineTo(added.<Statement>withPrefix(Space.format("\n" + indent))))), unit);
    }

    private static J.Block endingOnNewLine(J.Block block, String indent) {
        return block.getEnd().getWhitespace().contains("\n") || !block.getEnd().getComments().isEmpty() ? block :
                block.withEnd(Space.format("\n" + indent));
    }

    private static String indentUnit(List<Statement> statements) {
        for (Statement statement : statements) {
            J.Block body = body(statement);
            if (body != null && !body.getStatements().isEmpty() && !body.getStatements().get(0).getPrefix().getIndent().isEmpty() &&
                body.getStatements().get(0).getPrefix().getWhitespace().contains("\n")) {
                return body.getStatements().get(0).getPrefix().getIndent();
            }
        }
        return "    ";
    }

    private static int firstBlock(List<Statement> statements, String name) {
        for (int i = 0; i < statements.size(); i++) {
            if (isCall(statements.get(i), name) && body(statements.get(i)) != null) {
                return i;
            }
        }
        return -1;
    }

    private static int lastBlock(List<Statement> statements, String name) {
        for (int i = statements.size() - 1; i >= 0; i--) {
            if (isCall(statements.get(i), name) && body(statements.get(i)) != null) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isCall(Statement statement, String name) {
        Statement s = withoutReturn(statement);
        return s instanceof J.MethodInvocation && name.equals(((J.MethodInvocation) s).getSimpleName());
    }

    private static J.@Nullable Block body(Statement statement) {
        Statement s = withoutReturn(statement);
        if (!(s instanceof J.MethodInvocation)) {
            return null;
        }
        List<Expression> arguments = ((J.MethodInvocation) s).getArguments();
        Expression last = arguments.isEmpty() ? null : arguments.get(arguments.size() - 1);
        return last instanceof J.Lambda && ((J.Lambda) last).getBody() instanceof J.Block ? (J.Block) ((J.Lambda) last).getBody() : null;
    }

    private static Statement mapBody(Statement statement, UnaryOperator<J.Block> change) {
        if (statement instanceof J.Return) {
            J.Return r = (J.Return) statement;
            return r.withExpression((Expression) mapBody((Statement) requireNonNull(r.getExpression()), change));
        }
        J.MethodInvocation call = (J.MethodInvocation) statement;
        return call.withArguments(ListUtils.mapLast(call.getArguments(),
                a -> ((J.Lambda) a).withBody(change.apply((J.Block) ((J.Lambda) a).getBody()))));
    }

    /**
     * The last statement of a closure is parsed as its return value.
     */
    private static Statement withoutReturn(Statement statement) {
        if (statement instanceof J.Return && ((J.Return) statement).getExpression() instanceof J.MethodInvocation) {
            return ((J.MethodInvocation) ((J.Return) statement).getExpression()).withPrefix(statement.getPrefix());
        }
        return statement;
    }
}
