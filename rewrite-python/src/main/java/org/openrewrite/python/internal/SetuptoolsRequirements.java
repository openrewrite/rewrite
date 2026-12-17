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
package org.openrewrite.python.internal;

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.Tree;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.python.PythonIsoVisitor;
import org.openrewrite.python.internal.pep508.Pep508Requirement;
import org.openrewrite.python.marker.PythonResolutionResult;
import org.openrewrite.python.trait.PythonDependencyFile;
import org.openrewrite.python.tree.Py;
import org.openrewrite.text.PlainText;

import java.util.*;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;

/**
 * Rewrites the PEP 508 requirement strings that setuptools metadata declares: the
 * {@code install_requires}, {@code setup_requires} and {@code tests_require} values of
 * setup.cfg's {@code [options]} and every group of its {@code [options.extras_require]},
 * and the same keyword arguments when setup.py passes them to {@code setup()} as literals,
 * directly or through a variable the file assigns.
 * <p>
 * Scopes follow pyproject.toml's names: {@code project.dependencies} is {@code install_requires},
 * {@code build-system.requires} is {@code setup_requires}, and {@code project.optional-dependencies}
 * with a group name is that group of {@code extras_require}. {@code tests_require} has no
 * pyproject.toml counterpart and is edited only when no scope is given.
 */
public final class SetuptoolsRequirements {

    private static final String INSTALL_REQUIRES = "install_requires";
    private static final String SETUP_REQUIRES = "setup_requires";
    private static final String TESTS_REQUIRES = "tests_require";
    private static final String EXTRAS_REQUIRE = "extras_require";
    private static final Set<String> KEYS = new HashSet<>(Arrays.asList(
            INSTALL_REQUIRES, SETUP_REQUIRES, TESTS_REQUIRES, EXTRAS_REQUIRE));

    private static final Pattern SECTION = Pattern.compile("^\\[\\s*([^\\]]+?)\\s*]\\s*$");
    private static final Pattern OPTION = Pattern.compile("^([^\\s=:#;\\[][^=:]*?)\\s*[=:](.*)$");

    private SetuptoolsRequirements() {
    }

    public static boolean isSetupCfg(SourceFile sourceFile) {
        return sourceFile instanceof PlainText && "setup.cfg".equals(fileName(sourceFile));
    }

    public static boolean isSetupPy(SourceFile sourceFile) {
        return sourceFile instanceof Py.CompilationUnit && "setup.py".equals(fileName(sourceFile));
    }

    private static String fileName(SourceFile sourceFile) {
        java.nio.file.Path name = sourceFile.getSourcePath().getFileName();
        return name == null ? "" : name.toString();
    }

    /**
     * Raise the version constraints of the named packages in a setup.cfg or setup.py.
     *
     * @param upgrades package name → new version constraint
     * @return the edited file, or the same instance when nothing changed or the file is neither
     */
    public static SourceFile withUpgradedVersions(SourceFile sourceFile, Map<String, String> upgrades,
                                                  @Nullable String scope, @Nullable String groupName,
                                                  Cursor parent, ExecutionContext ctx) {
        Function<String, String> rewrite = spec -> upgradeSpec(spec, upgrades);
        SourceFile edited = sourceFile;
        if (isSetupCfg(sourceFile)) {
            PlainText text = (PlainText) sourceFile;
            String newText = editSetupCfg(text.getText(), scope, groupName, rewrite);
            if (!newText.equals(text.getText())) {
                edited = text.withText(newText);
            }
        } else if (isSetupPy(sourceFile)) {
            edited = (SourceFile) new SetupPyEditor(scope, groupName, rewrite)
                    .visitNonNull(sourceFile, ctx, parent);
        }
        if (edited == sourceFile) {
            return sourceFile;
        }
        PythonResolutionResult marker = edited.getMarkers().findFirst(PythonResolutionResult.class).orElse(null);
        if (marker != null) {
            // the marker looks versions up by normalized package name
            Map<String, String> normalized = new HashMap<>();
            for (Map.Entry<String, String> upgrade : upgrades.entrySet()) {
                normalized.put(PythonResolutionResult.normalizeName(upgrade.getKey()), upgrade.getValue());
            }
            edited = edited.withMarkers(edited.getMarkers().setByType(
                    PythonDependencyFile.updateResolvedVersions(marker, normalized)));
        }
        return edited;
    }

    /**
     * Whether a requirement list of {@code key} (in extras group {@code group}) is in the scope.
     */
    static boolean inScope(String key, @Nullable String group, @Nullable String scope, @Nullable String groupName) {
        if (scope == null) {
            return true;
        }
        switch (scope) {
            case "project.dependencies":
                return INSTALL_REQUIRES.equals(key);
            case "build-system.requires":
                return SETUP_REQUIRES.equals(key);
            case "project.optional-dependencies":
                return EXTRAS_REQUIRE.equals(key) && group != null && group.equals(groupName);
            default:
                return false;
        }
    }

    /**
     * Rewrite one requirement as a setuptools list holds it, keeping its surrounding whitespace and
     * a trailing {@code #} comment.
     */
    private static String upgradeSpec(String segment, Map<String, String> upgrades) {
        int commentStart = commentStart(segment);
        String body = commentStart < 0 ? segment : segment.substring(0, commentStart);
        String comment = commentStart < 0 ? "" : segment.substring(commentStart);
        String spec = body.trim();
        if (spec.isEmpty()) {
            return segment;
        }
        // Only a requirement setuptools would read as one, and never a direct reference, whose
        // "@ url" has no version constraint to raise
        Pep508Requirement requirement = Pep508Requirement.parse(spec);
        if (requirement == null || requirement.getUrl() != null) {
            return segment;
        }
        String packageName = requirement.getName();
        String newVersion = PythonDependencyFile.getByNormalizedName(upgrades, packageName);
        if (newVersion == null) {
            return segment;
        }
        String newSpec = PythonDependencyFile.rewritePep508Spec(spec, packageName, newVersion);
        if (newSpec.equals(spec)) {
            return segment;
        }
        int lead = body.indexOf(spec);
        return body.substring(0, lead) + newSpec + body.substring(lead + spec.length()) + comment;
    }

    /**
     * Where a {@code #} comment starts: at the start of the text or after whitespace, as pip and
     * setuptools read it.
     */
    private static int commentStart(String segment) {
        for (int i = 0; i < segment.length(); i++) {
            if (segment.charAt(i) == '#' && (i == 0 || Character.isWhitespace(segment.charAt(i - 1)))) {
                int start = i;
                while (start > 0 && Character.isWhitespace(segment.charAt(start - 1))) {
                    start--;
                }
                return start;
            }
        }
        return -1;
    }

    /**
     * Edit setup.cfg line by line, as configparser reads it: a value starts after its key's
     * {@code =} or {@code :} and continues over the indented lines below it.
     */
    static String editSetupCfg(String text, @Nullable String scope, @Nullable String groupName,
                               Function<String, String> rewrite) {
        String[] lines = text.split("\n", -1);
        String section = null;
        String key = null;
        String group = null;
        boolean changed = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            // keep a \r of CRLF line endings out of the requirement
            boolean cr = line.endsWith("\r");
            String content = cr ? line.substring(0, line.length() - 1) : line;
            String trimmed = content.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            boolean indented = Character.isWhitespace(content.charAt(0));
            if (indented) {
                if (key != null && !trimmed.startsWith("#") && !trimmed.startsWith(";") &&
                        inScope(key, group, scope, groupName)) {
                    String rewritten = rewrite.apply(content);
                    if (!rewritten.equals(content)) {
                        lines[i] = cr ? rewritten + "\r" : rewritten;
                        changed = true;
                    }
                }
                continue;
            }
            key = null;
            group = null;
            if (trimmed.startsWith("#") || trimmed.startsWith(";")) {
                continue;
            }
            Matcher sectionHeader = SECTION.matcher(content);
            if (sectionHeader.matches()) {
                section = sectionHeader.group(1);
                continue;
            }
            Matcher option = OPTION.matcher(content);
            if (!option.matches() || section == null) {
                continue;
            }
            String name = option.group(1).trim();
            if ("options".equals(section) && KEYS.contains(name) && !EXTRAS_REQUIRE.equals(name)) {
                key = name;
            } else if ("options.extras_require".equals(section)) {
                key = EXTRAS_REQUIRE;
                group = name;
            } else {
                continue;
            }
            if (inScope(key, group, scope, groupName)) {
                int valueStart = option.start(2);
                String value = content.substring(valueStart);
                // setuptools splits a value that spans several lines into lines, where a ';' starts an
                // environment marker, and a value on one line on ';'
                String rewritten = continues(lines, i + 1) ? rewrite.apply(value) :
                        rewriteSemicolonList(value, rewrite);
                if (!rewritten.equals(value)) {
                    lines[i] = content.substring(0, valueStart) + rewritten + (cr ? "\r" : "");
                    changed = true;
                }
            }
        }
        return changed ? String.join("\n", lines) : text;
    }

    /**
     * Whether the value of the option on the line before {@code from} continues on an indented line
     * that is neither blank nor a comment.
     */
    private static boolean continues(String[] lines, int from) {
        for (int i = from; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.isEmpty() || (Character.isWhitespace(line.charAt(0)) &&
                    (trimmed.startsWith("#") || trimmed.startsWith(";")))) {
                continue;
            }
            return Character.isWhitespace(line.charAt(0));
        }
        return false;
    }

    /**
     * Rewrite each requirement of a one-line value that setuptools splits on {@code ;}, keeping the
     * separators, the whitespace around each requirement and a trailing {@code #} comment.
     */
    private static String rewriteSemicolonList(String value, Function<String, String> rewrite) {
        int commentStart = commentStart(value);
        String body = commentStart < 0 ? value : value.substring(0, commentStart);
        String comment = commentStart < 0 ? "" : value.substring(commentStart);
        String[] items = body.split(";", -1);
        StringBuilder rewritten = new StringBuilder();
        for (int i = 0; i < items.length; i++) {
            if (i > 0) {
                rewritten.append(';');
            }
            rewritten.append(rewrite.apply(items[i]));
        }
        return rewritten + comment;
    }

    /**
     * Where a requirement string sits: the setuptools keyword it is passed to, and its extras group.
     * A variable unpacked into {@code setup(**kwargs)} has the key {@link #SETUP_KWARGS}.
     */
    @Value
    static class Placement {
        String key;
        @Nullable String group;
    }

    private static final String SETUP_KWARGS = "**";

    /**
     * Rewrites the string literals that reach a requirement keyword of {@code setup()}: through lists,
     * tuples, sets, {@code +}, parentheses, the dicts and {@code dict()} calls of {@code extras_require}
     * or of keyword arguments unpacked into {@code setup(**kwargs)}, and the variables the file
     * assigns (also with {@code +=} or by subscript) and passes on to them.
     */
    private static class SetupPyEditor extends PythonIsoVisitor<ExecutionContext> {
        private final @Nullable String scope;
        private final @Nullable String groupName;
        private final Function<String, String> rewrite;
        private final Map<String, Set<Placement>> variables = new HashMap<>();

        SetupPyEditor(@Nullable String scope, @Nullable String groupName, Function<String, String> rewrite) {
            this.scope = scope;
            this.groupName = groupName;
            this.rewrite = rewrite;
        }

        @Override
        public Py.CompilationUnit visitCompilationUnit(Py.CompilationUnit cu, ExecutionContext ctx) {
            // First learn which variables reach setup(), following variables through other variables
            // until no more are found, then edit.
            PythonIsoVisitor<Map<String, Set<Placement>>> collector = new PythonIsoVisitor<Map<String, Set<Placement>>>() {
                @Override
                public J.Identifier visitIdentifier(J.Identifier identifier, Map<String, Set<Placement>> vars) {
                    List<Placement> placements = placements(getCursor(), vars);
                    if (!placements.isEmpty()) {
                        vars.computeIfAbsent(identifier.getSimpleName(), k -> new LinkedHashSet<>()).addAll(placements);
                    }
                    return identifier;
                }
            };
            int known;
            do {
                known = count(variables);
                collector.visit(cu, variables, getCursor().getParentOrThrow());
            } while (count(variables) > known);
            return super.visitCompilationUnit(cu, ctx);
        }

        private static int count(Map<String, Set<Placement>> vars) {
            int n = 0;
            for (Set<Placement> placements : vars.values()) {
                n += placements.size();
            }
            return n;
        }

        @Override
        public J.Literal visitLiteral(J.Literal literal, ExecutionContext ctx) {
            if (!(literal.getValue() instanceof String) || literal.getValueSource() == null ||
                    // an operand of + is part of a requirement built by string concatenation
                    getCursor().getParentTreeCursor().getValue() instanceof J.Binary) {
                return literal;
            }
            boolean inScope = false;
            for (Placement placement : placements(getCursor(), variables)) {
                if (!SETUP_KWARGS.equals(placement.getKey()) &&
                        inScope(placement.getKey(), placement.getGroup(), scope, groupName)) {
                    inScope = true;
                    break;
                }
            }
            if (!inScope) {
                return literal;
            }
            String value = (String) literal.getValue();
            String valueSource = literal.getValueSource();
            int start = valueSource.indexOf(value);
            if (value.isEmpty() || start < 0) {
                return literal;
            }
            String newValue = rewriteLines(value);
            if (newValue.equals(value)) {
                return literal;
            }
            return literal.withValue(newValue).withValueSource(
                    valueSource.substring(0, start) + newValue + valueSource.substring(start + value.length()));
        }

        /**
         * A string setuptools reads as one requirement per line, as a triple-quoted string spans them.
         */
        private String rewriteLines(String value) {
            if (!value.contains("\n")) {
                return rewrite.apply(value);
            }
            String[] lines = value.split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                lines[i] = rewrite.apply(lines[i]);
            }
            return String.join("\n", lines);
        }

        /**
         * The placements of the expression at {@code cursor}: empty when it does not reach
         * {@code setup()}.
         */
        static List<Placement> placements(Cursor cursor, Map<String, Set<Placement>> variables) {
            Object child = cursor.getValue();
            // The dict keys and dict() keywords passed through on the way up, the nearest last.
            List<String> names = new ArrayList<>();
            for (Cursor c = cursor.getParent(); c != null; c = c.getParent()) {
                Object value = c.getValue();
                if (!(value instanceof Tree)) {
                    continue;
                }
                if (value instanceof Py.CollectionLiteral || value instanceof J.Parentheses ||
                        value instanceof Py.DictLiteral) {
                    // pass through
                } else if (value instanceof J.Binary) {
                    if (((J.Binary) value).getOperator() != J.Binary.Type.Addition) {
                        return emptyList();
                    }
                } else if (value instanceof Py.KeyValue) {
                    Py.KeyValue kv = (Py.KeyValue) value;
                    String key = stringValue(kv.getKey());
                    if (kv.getValue() != child || key == null) {
                        return emptyList();
                    }
                    names.add(key);
                } else if (value instanceof Py.Star) {
                    // **EXTRAS in a dict, or **kwargs in setup()
                    J.MethodInvocation call = enclosingCall(c);
                    if (call != null && isSetup(call)) {
                        return singletonList(new Placement(SETUP_KWARGS, null));
                    }
                } else if (value instanceof Py.NamedArgument) {
                    Py.NamedArgument arg = (Py.NamedArgument) value;
                    if (arg.getValue() != child) {
                        return emptyList();
                    }
                    J.MethodInvocation call = enclosingCall(c);
                    if (call == null) {
                        return emptyList();
                    }
                    String name = arg.getName().getSimpleName();
                    if (isSetup(call)) {
                        Placement placement = placement(name, names);
                        return placement == null ? emptyList() : singletonList(placement);
                    }
                    if (!isDict(call)) {
                        return emptyList();
                    }
                    names.add(name);
                } else if (value instanceof J.MethodInvocation) {
                    J.MethodInvocation call = (J.MethodInvocation) value;
                    if (!call.getArguments().contains(child)) {
                        return emptyList();
                    }
                    if (isListAddition(call)) {
                        // reqs.append("pkg"), reqs.extend([...]) and reqs.insert(0, "pkg") add to reqs as += does
                        return placementsOf(call.getSelect(), names, variables);
                    }
                    if (!isDict(call)) {
                        return emptyList();
                    }
                } else if (value instanceof J.Assignment || value instanceof J.AssignmentOperation) {
                    Expression variable;
                    if (value instanceof J.Assignment) {
                        J.Assignment assignment = (J.Assignment) value;
                        variable = assignment.getVariable();
                        if (assignment.getAssignment() != child) {
                            return emptyList();
                        }
                    } else {
                        J.AssignmentOperation assignment = (J.AssignmentOperation) value;
                        variable = assignment.getVariable();
                        if (assignment.getAssignment() != child ||
                                assignment.getOperator() != J.AssignmentOperation.Type.Addition) {
                            return emptyList();
                        }
                    }
                    return placementsOf(variable, names, variables);
                } else {
                    return emptyList();
                }
                child = value;
            }
            return emptyList();
        }

        /**
         * The placements of what is added to {@code variable}, a variable or a string subscript of
         * one, with {@code names} the dict keys passed through on the way to it.
         */
        private static List<Placement> placementsOf(@Nullable Expression variable, List<String> names,
                                                    Map<String, Set<Placement>> variables) {
            if (variable instanceof J.ArrayAccess) {
                // extras_require["test"] = [...], or kwargs["install_requires"] = [...]
                J.ArrayAccess access = (J.ArrayAccess) variable;
                String index = stringValue(access.getDimension().getIndex());
                if (index == null) {
                    return emptyList();
                }
                names.add(index);
                variable = access.getIndexed();
            }
            if (!(variable instanceof J.Identifier)) {
                return emptyList();
            }
            Set<Placement> assigned = variables.get(((J.Identifier) variable).getSimpleName());
            if (assigned == null) {
                return emptyList();
            }
            List<Placement> placements = new ArrayList<>(assigned.size());
            for (Placement p : assigned) {
                Placement resolved = SETUP_KWARGS.equals(p.getKey()) ? placement(null, names) :
                        EXTRAS_REQUIRE.equals(p.getKey()) && p.getGroup() == null ?
                                new Placement(EXTRAS_REQUIRE, last(names)) : p;
                if (resolved != null) {
                    placements.add(resolved);
                }
            }
            return placements;
        }

        private static boolean isListAddition(J.MethodInvocation call) {
            String name = call.getSimpleName();
            return call.getSelect() != null &&
                    ("append".equals(name) || "extend".equals(name) || "insert".equals(name));
        }

        /**
         * The placement under setuptools keyword {@code key}, or, when it is null, the nearest of
         * {@code names}, which then is no longer a candidate group.
         */
        private static @Nullable Placement placement(@Nullable String key, List<String> names) {
            List<String> rest = names;
            if (key == null) {
                key = last(names);
                rest = names.isEmpty() ? names : names.subList(0, names.size() - 1);
            }
            if (key == null || !KEYS.contains(key)) {
                return null;
            }
            return new Placement(key, EXTRAS_REQUIRE.equals(key) ? last(rest) : null);
        }

        private static @Nullable String last(List<String> names) {
            return names.isEmpty() ? null : names.get(names.size() - 1);
        }

        private static J.@Nullable MethodInvocation enclosingCall(Cursor c) {
            Cursor parent = c.getParentTreeCursor();
            return parent.getValue() instanceof J.MethodInvocation ? parent.getValue() : null;
        }

        private static boolean isSetup(J.MethodInvocation call) {
            return "setup".equals(call.getSimpleName());
        }

        private static boolean isDict(J.MethodInvocation call) {
            return "dict".equals(call.getSimpleName()) && call.getSelect() == null;
        }

        private static @Nullable String stringValue(Expression e) {
            return e instanceof J.Literal && ((J.Literal) e).getValue() instanceof String ?
                    (String) ((J.Literal) e).getValue() : null;
        }
    }
}
