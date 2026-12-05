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

/// Marks an [org.openrewrite.xml.tree.Xml.Attribute] written the HTML way without a value, such as the
/// `disabled` in `<input disabled>`. The attribute's `Value` is an empty placeholder that is
/// not printed, and neither is the `=` that would precede it.
/// [org.openrewrite.xml.tree.Xml.Attribute#withValue] drops the marker for a value that is not empty.
@Value
@With
public class HtmlBooleanAttribute implements Marker {
    UUID id;
}
