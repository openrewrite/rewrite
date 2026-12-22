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
package org.openrewrite.xml.internal;

import org.openrewrite.internal.ListUtils;
import org.openrewrite.xml.tree.Content;
import org.openrewrite.xml.tree.Xml;

import java.util.List;

public final class PlainTextValue {

    private PlainTextValue() {
    }

    /**
     * Unlike {@link Xml.Tag#withValue(String)}, which writes the value as is, this escapes it where needed. The new
     * content is parsed, as the parser gives each entity reference its own {@link Xml.CharData}.
     *
     * @param tag  A tag which holds only character data.
     * @param text The unescaped text, such as {@link Xml.Tag#getValue()} returns.
     * @return The tag with its value replaced, and the whitespace around it preserved.
     */
    @SuppressWarnings("unchecked")
    public static Xml.Tag set(Xml.Tag tag, String text) {
        List<Content> before = (List<Content>) tag.getContent();
        if (before == null || before.isEmpty() || text.isEmpty()) {
            return tag.withValue(text);
        }
        Xml.CharData first = (Xml.CharData) before.get(0);
        Xml.CharData last = (Xml.CharData) before.get(before.size() - 1);
        if (before.size() == 1 && first.isCdata()) {
            return tag.withValue(text);
        }
        String escaped = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        List<Content> after = (List<Content>) Xml.Tag.build("<v>" + escaped + "</v>").getContent();
        after = ListUtils.mapFirst(after, c -> (Content) c.withPrefix(first.getPrefix()));
        return tag.withContent(ListUtils.mapLast(after, c -> ((Xml.CharData) c).withAfterText(last.getAfterText())));
    }
}
