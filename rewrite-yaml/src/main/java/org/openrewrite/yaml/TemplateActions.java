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
package org.openrewrite.yaml;

import org.openrewrite.PrintOutputCapture;
import org.openrewrite.yaml.internal.YamlPrinter;
import org.openrewrite.yaml.tree.Yaml;

import java.util.concurrent.atomic.AtomicInteger;

/// Where a YAML file holds template actions, such as Helm's `{{ .Values.image }}` and `{{- if .Values.enabled }}`,
/// which the parser reads the way Go's `text/template` does. GitHub Actions expressions, `${{ github.ref }}`, are not
/// template actions here, as nothing renders the file before it is read.
///
/// The parser keeps an action that stands on a line of its own in the prefix of the element after it, as it does a
/// comment: the prefix of an entry holds the lines between the end of the entry before it and its key. The actions on
/// the lines after the last entry of a collection are in the prefix of what follows the collection, or at the end of
/// the document.
public final class TemplateActions {

    private TemplateActions() {
    }

    /// Whether `tree`, such as a whole file or a document, holds a template action anywhere, its prefix included.
    public static boolean contains(Yaml tree) {
        return count(print(tree)) > 0;
    }

    /// Whether the prefix of `tree` holds a template action, such as an `{{- if }}` or `{{- end }}` on a line above it.
    public static boolean inPrefix(Yaml tree) {
        return count(tree.getPrefix()) > 0;
    }

    /// Whether `tree` holds a template action apart from its prefix: in the text of a scalar, or anywhere in the key and
    /// value of an entry or in the entries of a collection.
    public static boolean inValue(Yaml tree) {
        return count(withoutPrefix(tree)) > 0;
    }

    /// Whether every template action in `tree` is part of a scalar that is not a mapping key, so that a recipe that
    /// changes the structure around those scalars but carries them across unchanged keeps the template working. That is
    /// also the case when `tree` holds no template action.
    ///
    /// For a document, or a file of them, the actions that wrap a whole document without writing any of it don't count:
    /// control flow, template comments and variable declarations on the lines above its first entry and after its last,
    /// as in
    ///
    /// ```yaml
    /// {{- if .Values.ingress.enabled }}
    /// {{- $fullName := include "chart.fullname" . }}
    /// apiVersion: networking.k8s.io/v1
    /// kind: Ingress
    /// metadata:
    ///   name: {{ $fullName }}
    /// {{- end }}
    /// ```
    ///
    /// For any other node, the actions in its prefix don't count, which [#inPrefix] tells.
    public static boolean onlyInScalarValues(Yaml tree) {
        AtomicInteger allowed = new AtomicInteger();
        new YamlIsoVisitor<AtomicInteger>() {
            @Override
            public Yaml.Document visitDocument(Yaml.Document document, AtomicInteger p) {
                p.addAndGet(countWrapping(document.getPrefix()) + countWrapping(document.getBlock().getPrefix()) +
                            countWrapping(firstEntryPrefix(document.getBlock())) +
                            countWrapping(document.getEnd().getPrefix()));
                return super.visitDocument(document, p);
            }

            @Override
            public Yaml.Scalar visitScalar(Yaml.Scalar scalar, AtomicInteger p) {
                Object parent = getCursor().getParentOrThrow().getValue();
                if (!(parent instanceof Yaml.Mapping.Entry && ((Yaml.Mapping.Entry) parent).getKey() == scalar)) {
                    p.addAndGet(count(scalar.getValue()));
                }
                return scalar;
            }
        }.visit(tree, allowed);
        String printed = tree instanceof Yaml.Documents || tree instanceof Yaml.Document ? print(tree) : withoutPrefix(tree);
        return count(printed) == allowed.get();
    }

    private static String firstEntryPrefix(Yaml.Block block) {
        if (block instanceof Yaml.Mapping && !((Yaml.Mapping) block).getEntries().isEmpty()) {
            return ((Yaml.Mapping) block).getEntries().get(0).getPrefix();
        }
        if (block instanceof Yaml.Sequence && !((Yaml.Sequence) block).getEntries().isEmpty()) {
            return ((Yaml.Sequence) block).getEntries().get(0).getPrefix();
        }
        return "";
    }

    private static String withoutPrefix(Yaml tree) {
        String printed = print(tree);
        return printed.startsWith(tree.getPrefix()) ? printed.substring(tree.getPrefix().length()) : printed;
    }

    private static String print(Yaml tree) {
        PrintOutputCapture<Integer> out = new PrintOutputCapture<>(0, PrintOutputCapture.MarkerPrinter.SANITIZED);
        new YamlPrinter<Integer>().visit(tree, out);
        return out.getOut();
    }

    private static int count(String text) {
        int count = 0;
        for (HelmTemplateScanner.Span span : HelmTemplateScanner.scan(text)) {
            if (!isGitHubActionsExpression(text, span)) {
                count++;
            }
        }
        return count;
    }

    private static int countWrapping(String prefix) {
        int count = 0;
        for (HelmTemplateScanner.Span span : HelmTemplateScanner.scan(prefix)) {
            String action = prefix.substring(span.getStart(), span.getEnd());
            if (!isGitHubActionsExpression(prefix, span) &&
                (TemplateDirectives.kindOf(action) != TemplateDirectives.Kind.OTHER || isVariableDeclaration(action))) {
                count++;
            }
        }
        return count;
    }

    private static boolean isGitHubActionsExpression(String text, HelmTemplateScanner.Span span) {
        return span.getStart() > 0 && text.charAt(span.getStart() - 1) == '$';
    }

    private static boolean isVariableDeclaration(String action) {
        int i = 2;
        if (i + 1 < action.length() && action.charAt(i) == '-' && Character.isWhitespace(action.charAt(i + 1))) {
            i += 2;
        }
        while (i < action.length() && Character.isWhitespace(action.charAt(i))) {
            i++;
        }
        if (i == action.length() || action.charAt(i) != '$') {
            return false;
        }
        i++;
        while (i < action.length() && (Character.isLetterOrDigit(action.charAt(i)) || action.charAt(i) == '_')) {
            i++;
        }
        while (i < action.length() && Character.isWhitespace(action.charAt(i))) {
            i++;
        }
        return action.startsWith(":=", i) || action.startsWith("=", i) && !action.startsWith("==", i);
    }
}
