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
package org.openrewrite.javascript.internal.lock;

import org.jspecify.annotations.Nullable;
import org.openrewrite.yaml.marker.OmitColon;
import org.openrewrite.yaml.marker.TagBeforeAnchor;
import org.openrewrite.yaml.tree.Yaml;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * A YAML file's nodes with the styles and indents its edits are decided by, without comments and blank lines.
 */
public final class YamlFile implements ConfigFile {

    private static final String REJECTED = "{";

    private final List<Node> nodes;
    // the values alone of a file whose nodes do not print to them; null for one of nodes, or rejected
    private final @Nullable Object values;

    private YamlFile(List<Node> nodes, @Nullable Object values) {
        this.nodes = nodes;
        this.values = values;
    }

    /**
     * The file {@code text} holds, whose documents {@code parser} parses.
     */
    public static YamlFile parse(String text, Function<String, Yaml.@Nullable Documents> parser) {
        String lines = text.replace("\r\n", "\n");
        Object values;
        try {
            values = JsYaml.load(lines);
        } catch (RuntimeException e) {
            return new YamlFile(new ArrayList<>(), null);
        }
        Yaml.Documents documents = parser.apply(lines);
        if (documents != null) {
            Reader reader = new Reader();
            for (Yaml.Document document : documents.getDocuments()) {
                reader.document(document);
            }
            YamlFile file = new YamlFile(reader.nodes, null);
            if (file.holds(values)) {
                return file;
            }
        }
        YamlFile file = new YamlFile(new ArrayList<>(), values);
        return file.holds(values) ? file : new YamlFile(new ArrayList<>(), null);
    }

    private boolean holds(@Nullable Object values) {
        try {
            return Objects.equals(values, JsYaml.load(print()));
        } catch (RuntimeException e) {
            return false;
        }
    }

    @Override
    public String print() {
        if (nodes.isEmpty()) {
            return values == null ? REJECTED : EcmaScript.jsonStringify(values) + "\n";
        }
        StringBuilder out = new StringBuilder();
        for (Node node : nodes) {
            if (node.line && out.length() > 0) {
                out.append('\n');
            }
            for (int i = 0; i < node.indent; i++) {
                out.append(' ');
            }
            out.append(node.kind.before).append(node.value).append(node.kind.after);
        }
        return out.toString();
    }

    private enum Kind {
        PLAIN("", ""), DOUBLE_QUOTED("\"", "\""), SINGLE_QUOTED("'", "'"), LITERAL("|", ""), FOLDED(">", ""),
        ANCHOR("&", ""), ALIAS("*", ""), TAG("", ""), DIRECTIVE("%", ""), INDICATOR("", ""), END("", "");

        final String before;
        final String after;

        Kind(String before, String after) {
            this.before = before;
            this.after = after;
        }
    }

    // a scalar, or one of the indicators that nest them, with whether it starts a line and the spaces before it
    private static final class Node {
        final Kind kind;
        final String value;
        final boolean line;
        final int indent;

        Node(Kind kind, String value, boolean line, int indent) {
            this.kind = kind;
            this.value = value;
            this.line = line;
            this.indent = indent;
        }
    }

    private static final class Reader {
        final List<Node> nodes = new ArrayList<>();
        // the white space, comments and all, since the last node
        private String gap = "";

        void document(Yaml.Document document) {
            gap += document.getPrefix();
            for (Yaml.Directive directive : document.getDirectives()) {
                gap += directive.getPrefix();
                add(Kind.DIRECTIVE, directive.getValue());
                gap += directive.getSuffix();
            }
            if (document.isExplicit()) {
                add(Kind.INDICATOR, "---");
            }
            block(document.getBlock());
            gap += document.getEnd().getPrefix();
            if (document.getEnd().isExplicit()) {
                add(Kind.INDICATOR, "...");
            } else {
                add(Kind.END, "");
            }
        }

        private void block(Yaml.Block block) {
            if (block instanceof Yaml.Scalar) {
                Yaml.Scalar scalar = (Yaml.Scalar) block;
                gap += scalar.getPrefix();
                properties(scalar, scalar.getAnchor(), scalar.getTag());
                if (!scalar.getValue().isEmpty() || scalar.getStyle() != Yaml.Scalar.Style.PLAIN) {
                    add(Kind.valueOf(scalar.getStyle().name()), scalar.getValue());
                }
            } else if (block instanceof Yaml.Alias) {
                gap += block.getPrefix();
                add(Kind.ALIAS, ((Yaml.Alias) block).getAnchor().getKey());
            } else if (block instanceof Yaml.Mapping) {
                Yaml.Mapping mapping = (Yaml.Mapping) block;
                gap += mapping.getPrefix();
                properties(mapping, mapping.getAnchor(), mapping.getTag());
                indicator(mapping.getOpeningBracePrefix(), "{");
                for (Yaml.Mapping.Entry entry : mapping.getEntries()) {
                    gap += entry.getPrefix();
                    block((Yaml.Block) entry.getKey());
                    if (!entry.getMarkers().findFirst(OmitColon.class).isPresent()) {
                        indicator(entry.getBeforeMappingValueIndicator(), ":");
                    }
                    block(entry.getValue());
                }
                indicator(mapping.getClosingBracePrefix(), "}");
            } else {
                Yaml.Sequence sequence = (Yaml.Sequence) block;
                gap += sequence.getPrefix();
                properties(sequence, sequence.getAnchor(), sequence.getTag());
                indicator(sequence.getOpeningBracketPrefix(), "[");
                for (Yaml.Sequence.Entry entry : sequence.getEntries()) {
                    gap += entry.getPrefix();
                    if (entry.isDash()) {
                        add(Kind.INDICATOR, "-");
                    }
                    block(entry.getBlock());
                    indicator(entry.getTrailingCommaPrefix(), ",");
                }
                indicator(sequence.getClosingBracketPrefix(), "]");
            }
        }

        private void properties(Yaml block, Yaml.@Nullable Anchor anchor, Yaml.@Nullable Tag tag) {
            boolean tagFirst = block.getMarkers().findFirst(TagBeforeAnchor.class).isPresent();
            if (tagFirst) {
                tag(tag);
            }
            if (anchor != null) {
                gap += anchor.getPrefix();
                add(Kind.ANCHOR, anchor.getKey());
                gap += anchor.getPostfix();
            }
            if (!tagFirst) {
                tag(tag);
            }
        }

        private void tag(Yaml.@Nullable Tag tag) {
            if (tag != null) {
                gap += tag.getPrefix();
                add(Kind.TAG, tag.getKind().print(tag.getName()));
                gap += tag.getSuffix();
            }
        }

        private void indicator(@Nullable String prefix, String indicator) {
            if (prefix != null) {
                gap += prefix;
                add(Kind.INDICATOR, indicator);
            }
        }

        private void add(Kind kind, String value) {
            int newline = gap.lastIndexOf('\n');
            String indent = gap.substring(newline + 1);
            // a comment runs to the end of its line, so only one that ends the file is in the indent
            int comment = indent.indexOf('#');
            nodes.add(new Node(kind, value, newline >= 0, comment < 0 ? indent.length() : 0));
            gap = "";
        }
    }
}
