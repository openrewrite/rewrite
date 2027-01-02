/*
 * Copyright 2020 the original author or authors.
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
package org.openrewrite.xml;

import org.jspecify.annotations.Nullable;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.marker.Markers;
import org.openrewrite.xml.tree.Content;
import org.openrewrite.xml.tree.Xml;

import java.util.List;

import static java.util.Collections.singletonList;
import static org.openrewrite.Tree.randomId;

public class ChangeTagValueVisitor<P> extends XmlVisitor<P> {

    private final Xml.@Nullable Tag scope;
    private final @Nullable String value;
    private final boolean escape;

    public ChangeTagValueVisitor(Xml.@Nullable Tag scope, @Nullable String value) {
        this(scope, value, false);
    }

    private ChangeTagValueVisitor(Xml.@Nullable Tag scope, @Nullable String value, boolean escape) {
        this.scope = scope;
        this.value = value;
        this.escape = escape;
    }

    /**
     * The constructor writes the value as is. Use this for text which may need escaping, such as a changed
     * {@link Xml.Tag#getValue()}.
     */
    public static <P> ChangeTagValueVisitor<P> escaping(Xml.Tag scope, String text) {
        return new ChangeTagValueVisitor<>(scope, text, true);
    }

    @Override
    public Xml visitTag(Xml.Tag tag, P p) {
        Xml.Tag t = (Xml.Tag) super.visitTag(tag, p);
        if (scope != null && scope.isScope(t)) {
            if (value == null) {
                doAfterVisit(new RemoveContentVisitor<>(t, false, true));
                return tag;
            }
            if (escape) {
                return withEscapedValue(t, value);
            }
            String prefix = "";
            String afterText = "";
            if (t.getContent() != null && t.getContent().size() == 1 && t.getContent().get(0) instanceof Xml.CharData) {
                Xml.CharData existingValue = (Xml.CharData) t.getContent().get(0);

                if (existingValue.getText().equals(value)) {
                    return tag;
                }

                // if the previous content was also character data, preserve its prefix and afterText
                prefix = existingValue.getPrefix();
                afterText = existingValue.getAfterText();
            }
            t = t.withContent(singletonList(new Xml.CharData(randomId(),
                    prefix, Markers.EMPTY, false, value, afterText)));
        }

        return t;
    }

    @SuppressWarnings("unchecked")
    private static Xml.Tag withEscapedValue(Xml.Tag tag, String text) {
        List<Content> before = (List<Content>) tag.getContent();
        if (text.isEmpty() || before != null && before.size() == 1 &&
                before.get(0) instanceof Xml.CharData && ((Xml.CharData) before.get(0)).isCdata()) {
            return tag.withValue(text);
        }
        // Parsed, as the parser gives each entity reference its own character data
        String escaped = text.replace("&", "&amp;").replace("<", "&lt;").replace("]]>", "]]&gt;");
        List<Content> after = (List<Content>) Xml.Tag.build("<v>" + escaped + "</v>").getContent();
        if (before != null && !before.isEmpty() && before.stream().allMatch(Xml.CharData.class::isInstance)) {
            Xml.CharData last = (Xml.CharData) before.get(before.size() - 1);
            after = ListUtils.mapFirst(after, c -> (Content) c.withPrefix(before.get(0).getPrefix()));
            after = ListUtils.mapLast(after, c -> ((Xml.CharData) c).withAfterText(last.getAfterText()));
        }
        return tag.withContent(after);
    }
}
