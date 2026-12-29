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

/// Marks an [org.openrewrite.xml.tree.Xml.Tag] in HTML whose end tag was left off, such as the `<li>` in
/// `<ul><li>one<li>two</ul>`, which the next `<li>` or the enclosing `</ul>` ends. The tag has content and no closing
/// tag, and is printed that way instead of as self-closing.
///
/// HTML allows that of some elements. Of any other, the end tag is missing or somewhere the element does not reach,
/// such as in another conditional block of a JSP or in the footer that completes a page header.
///
/// Whether HTML lets the end tag be left off depends on what follows the element, so an edit there can make the
/// printed page mean something else. Renaming the `<div>` in `<div><p>text<div>x</div></div>` to `<span>`, for
/// example, prints a page where the `<span>` reparses inside the `<p>`, since a `<span>` does not end it. The same
/// goes for adding a child that would end the element, such as a `<div>` in a `<p>`: no HTML holds that tree.
@Value
@With
public class HtmlImpliedClose implements Marker {
    UUID id;
}
