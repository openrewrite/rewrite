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
package org.openrewrite.xml.marker;

import lombok.Value;
import lombok.With;
import org.openrewrite.marker.Marker;

import java.util.UUID;
import java.util.regex.Pattern;

/// Marks an [org.openrewrite.xml.tree.Xml.Attribute.Value] written the HTML way without quotes, such as the
/// `main` in `<div class=main>`. It is printed as is, between no delimiters, and
/// [org.openrewrite.xml.tree.Xml.Attribute.Value#withValue(String)] drops it for a value that [#canHold] rejects.
@Value
@With
public class HtmlUnquotedAttributeValue implements Marker {
    private static final Pattern UNQUOTED = Pattern.compile("[^\"'=< \t\n\r\f>][^ \t\n\r\f>]*");

    UUID id;

    /// Whether the value reads back the same when written without quotes.
    public static boolean canHold(String value) {
        return UNQUOTED.matcher(value).matches();
    }
}
