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

/**
 * The elements whose end tag HTML lets an author leave off, each with the start tags that imply it. The end tag of
 * an enclosing element and the end of the file imply it too.
 */
export const HTML_OPTIONAL_END_TAGS = new Map<string, Set<string>>(Object.entries({
    html: [],
    head: ["body"],
    body: [],
    p: ["address", "article", "aside", "blockquote", "details", "div", "dl", "fieldset", "figcaption", "figure",
        "footer", "form", "h1", "h2", "h3", "h4", "h5", "h6", "header", "hgroup", "hr", "main", "menu", "nav", "ol",
        "p", "pre", "section", "table", "ul"],
    li: ["li"],
    dt: ["dt", "dd"],
    dd: ["dt", "dd"],
    tr: ["tr", "tbody", "thead", "tfoot"],
    td: ["td", "th", "tr", "tbody", "thead", "tfoot"],
    th: ["td", "th", "tr", "tbody", "thead", "tfoot"],
    thead: ["tbody", "tfoot"],
    tbody: ["tbody", "tfoot"],
    tfoot: ["tbody"],
    option: ["option", "optgroup"],
    optgroup: ["optgroup"],
    colgroup: ["caption", "colgroup", "thead", "tbody", "tfoot", "tr", "td", "th"],
    caption: ["caption", "colgroup", "col", "thead", "tbody", "tfoot", "tr", "td", "th"]
}).map(([name, impliedBy]) => [name, new Set(impliedBy)]));
