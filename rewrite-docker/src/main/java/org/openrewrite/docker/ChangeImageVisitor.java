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
package org.openrewrite.docker;

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.docker.internal.ImageReferences;
import org.openrewrite.docker.trait.DockerFrom;
import org.openrewrite.docker.tree.Docker;
import org.openrewrite.docker.tree.Space;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.marker.Markers;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.util.Collections.singletonList;
import static org.openrewrite.Tree.randomId;

/**
 * Changes the images that the stages of a Dockerfile build from. A part of an image that a build argument gives is
 * changed in the default of its {@code ARG}, provided every {@code FROM} that reads the argument needs the same new
 * default. Otherwise the new value replaces the variable in the {@code FROM}.
 */
public abstract class ChangeImageVisitor<P> extends DockerIsoVisitor<P> {
    private static final Pattern VARIABLE = Pattern.compile("\\$\\{(\\w+)[^}]*}|\\$(\\w+)");
    private static final Pattern ONE_VARIABLE = Pattern.compile("([^$]*)(\\$\\{\\w+(?::-[^}$]*)?}|\\$\\w+)([^$]*)");

    private final Map<UUID, Change> changes = new HashMap<>();

    /**
     * Returns the {@code FROM} with the image it should build from, or unchanged to keep the image.
     *
     * @param image The image, with the defaults of its build arguments if each has one. See {@link DockerFrom#resolveArgs()}.
     */
    protected abstract Docker.From changeImage(DockerFrom image, P p);

    @Override
    public Docker.File visitFile(Docker.File file, P p) {
        changes.clear();
        Docker.File f = super.visitFile(file, p);
        if (changes.isEmpty()) {
            return f;
        }
        Map<String, String> defaults = newDefaults(f);
        return f
                .withGlobalArgs(ListUtils.map(f.getGlobalArgs(), arg ->
                        defaults.containsKey(name(arg)) && arg == lastDeclaration(f, name(arg)) ?
                                withDefault(arg, defaults.get(name(arg))) : arg))
                .withStages(ListUtils.map(f.getStages(), stage -> {
                    Change change = changes.get(stage.getFrom().getId());
                    return change == null ? stage : stage.withFrom(change.apply(stage.getFrom(), defaults));
                }));
    }

    @Override
    public Docker.From visitFrom(Docker.From from, P p) {
        Docker.From f = super.visitFrom(from, p);
        DockerFrom written = new DockerFrom(new Cursor(getCursor().getParent(), f));
        DockerFrom image = written.resolveArgs().orElse(written);
        Docker.From changed = changeImage(image, p);
        if (changed == image.getTree() || image.getTree() == f) {
            return changed == image.getTree() ? f : changed;
        }
        changes.put(f.getId(), new Change(image.getTree(), changed));
        return f;
    }

    /** The new default of each argument that can change, by its name. */
    private Map<String, String> newDefaults(Docker.File file) {
        Map<String, String> defaults = new HashMap<>();
        Set<String> kept = new HashSet<>();
        for (Docker.Arg arg : file.getGlobalArgs()) {
            kept.addAll(variables(text(arg.getValue())));
        }
        for (Docker.Stage stage : file.getStages()) {
            Docker.From from = stage.getFrom();
            Change change = changes.get(from.getId());
            String[] written = parts(from, from);
            String[] before = change == null ? written : parts(change.before, from);
            String[] after = change == null ? written : parts(change.after, from);
            for (int i = 0; i < written.length; i++) {
                String variable = null;
                if (!before[i].equals(after[i])) {
                    variable = onlyVariable(written[i]);
                    String value = variable == null ? null : newDefault(written[i], after[i]);
                    Docker.Arg arg = variable == null ? null : lastDeclaration(file, variable);
                    if (value != null && arg != null && arg.getValue() != null && text(arg.getValue()).indexOf('$') < 0) {
                        String other = defaults.putIfAbsent(variable, value);
                        if (other != null && !other.equals(value)) {
                            kept.add(variable);
                        }
                        continue;
                    }
                    if (keepingVariable(written[i], before[i], after[i]) == null) {
                        continue;
                    }
                }
                kept.addAll(variables(written[i]));
            }
        }
        defaults.keySet().removeAll(kept);
        return defaults;
    }

    /**
     * The image as {name, tag, digest}, each empty when absent. A tag or digest that {@code written} does not have
     * itself belongs to the part before it, whose variable then holds both.
     */
    private static String[] parts(Docker.From image, Docker.From written) {
        String name = text(image.getImageName());
        String tag = text(image.getTag());
        String digest = text(image.getDigest());
        if (written.getDigest() == null && !digest.isEmpty()) {
            if (tag.isEmpty()) {
                name += "@" + digest;
            } else {
                tag += "@" + digest;
            }
            digest = "";
        }
        if (written.getTag() == null && !tag.isEmpty()) {
            name += ":" + tag;
            tag = "";
        }
        return new String[]{name, tag, digest};
    }

    private static @Nullable String onlyVariable(String written) {
        Matcher m = ONE_VARIABLE.matcher(written);
        return m.matches() ? variables(m.group(2)).iterator().next() : null;
    }

    /** What the only variable of the text has to be for the text to read as {@code after}, or null if nothing does. */
    private static @Nullable String newDefault(String written, String after) {
        Matcher m = ONE_VARIABLE.matcher(written);
        if (!m.matches()) {
            return null;
        }
        int end = after.length() - m.group(3).length();
        return after.startsWith(m.group(1)) && after.endsWith(m.group(3)) && end > m.group(1).length() ?
                after.substring(m.group(1).length(), end) : null;
    }

    /** The text with only what follows its only variable changed, or null if that does not give {@code after}. */
    private static @Nullable String keepingVariable(String written, String before, String after) {
        Matcher m = ONE_VARIABLE.matcher(written);
        if (!m.matches() || !before.endsWith(m.group(3))) {
            return null;
        }
        String start = before.substring(0, before.length() - m.group(3).length());
        if (!after.startsWith(start) || after.length() > start.length() && "-/:@".indexOf(after.charAt(start.length())) < 0) {
            return null;
        }
        return m.group(1) + m.group(2) + after.substring(start.length());
    }

    private static Set<String> variables(String text) {
        Set<String> names = new HashSet<>();
        Matcher m = VARIABLE.matcher(text);
        while (m.find()) {
            names.add(m.group(1) == null ? m.group(2) : m.group(1));
        }
        return names;
    }

    private static String text(Docker.@Nullable Argument argument) {
        StringBuilder text = new StringBuilder();
        if (argument != null) {
            for (Docker.ArgumentContent content : argument.getContents()) {
                if (content instanceof Docker.Literal) {
                    text.append(((Docker.Literal) content).getText());
                } else if (content instanceof Docker.EnvironmentVariable) {
                    Docker.EnvironmentVariable variable = (Docker.EnvironmentVariable) content;
                    text.append(variable.isBraced() ? "${" + variable.getName() + "}" : "$" + variable.getName());
                }
            }
        }
        return text.toString();
    }

    private static String name(Docker.Arg arg) {
        return arg.getName().getText();
    }

    private static Docker.@Nullable Arg lastDeclaration(Docker.File file, String name) {
        Docker.Arg last = null;
        for (Docker.Arg arg : file.getGlobalArgs()) {
            if (name.equals(name(arg))) {
                last = arg;
            }
        }
        return last;
    }

    private static Docker.Arg withDefault(Docker.Arg arg, String value) {
        Docker.Argument argument = arg.getValue();
        String old = text(argument);
        // The quotes are part of the text
        String quote = old.startsWith("\"") || old.startsWith("'") ? old.substring(0, 1) : "";
        return arg.withValue(argument.withContents(singletonList(literal(quote + value + quote, null))));
    }

    private static Docker.Literal literal(String text, Docker.Literal.@Nullable QuoteStyle quoteStyle) {
        return new Docker.Literal(randomId(), Space.EMPTY, Markers.EMPTY, text, quoteStyle);
    }

    @Value
    private static class Change {
        Docker.From before;
        Docker.From after;

        Docker.From apply(Docker.From from, Map<String, String> defaults) {
            String[] written = parts(from, from);
            String[] old = parts(before, from);
            String[] changed = parts(after, from);
            Docker.From result = after.withImageName(from.getImageName()).withTag(from.getTag()).withDigest(from.getDigest());
            String digest = write(written[2], old[2], changed[2], defaults);
            if (!digest.equals(written[2])) {
                result = result.withDigest(split("image@" + digest, from)[2]);
            }
            String tag = write(written[1], old[1], changed[1], defaults);
            if (!tag.equals(written[1])) {
                Docker.@Nullable Argument[] split = split("image:" + tag, from);
                result = result.withTag(split[1]);
                if (split[2] != null) {
                    result = result.withDigest(split[2]);
                }
            }
            String name = write(written[0], old[0], changed[0], defaults);
            if (!name.equals(written[0])) {
                Docker.Literal.QuoteStyle quoteStyle = new DockerFrom(new Cursor(null, from)).getQuoteStyle();
                if (quoteStyle != null) {
                    return result.withImageName(from.getImageName().withContents(singletonList(literal(name, quoteStyle))));
                }
                Docker.@Nullable Argument[] split = split(name, from);
                result = result.withImageName(split[0]);
                if (split[1] != null) {
                    result = result.withTag(split[1]);
                }
                if (split[2] != null) {
                    result = result.withDigest(split[2]);
                }
            }
            return result;
        }

        private static String write(String written, String before, String after, Map<String, String> defaults) {
            if (before.equals(after)) {
                return written;
            }
            String variable = onlyVariable(written);
            if (variable != null && defaults.containsKey(variable) && defaults.get(variable).equals(newDefault(written, after))) {
                return written;
            }
            String kept = keepingVariable(written, before, after);
            return kept == null ? after : kept;
        }

        private static Docker.@Nullable Argument[] split(String text, Docker.From from) {
            List<Docker.ArgumentContent> contents = new ArrayList<>();
            Matcher m = VARIABLE.matcher(text);
            int end = 0;
            while (m.find()) {
                if (m.start() > end) {
                    contents.add(literal(text.substring(end, m.start()), null));
                }
                boolean braced = text.charAt(m.start() + 1) == '{';
                contents.add(new Docker.EnvironmentVariable(randomId(), Space.EMPTY, Markers.EMPTY,
                        braced ? m.group().substring(2, m.group().length() - 1) : m.group().substring(1), braced));
                end = m.end();
            }
            if (end < text.length()) {
                contents.add(literal(text.substring(end), null));
            }
            return ImageReferences.split(contents, from.getImageName().getPrefix());
        }
    }
}
