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
using OpenRewrite.Java;

namespace OpenRewrite.CSharp.Template;

/// <summary>
/// Raw code to be spliced into a template at construction time.
/// Unlike captures (resolved at apply time), Raw splices its content
/// directly into the template string before parsing.
/// </summary>
/// <example>
/// <code>
/// // Splice a method name from a recipe option
/// var tmpl = CSharpTemplate.Expression($"logger.{Raw.Code(Level)}({msg})");
/// </code>
/// </example>
public sealed class Raw
{
    public string Value { get; }

    internal JavaType? JavaType { get; }

    internal TypeTree? TypeTree { get; }

    private Raw(string value, JavaType? type = null, TypeTree? typeTree = null) =>
        (Value, JavaType, TypeTree) = (value, type, typeTree);

    /// <summary>
    /// Create a raw code splice from a string value.
    /// The value is inserted directly into the template code before parsing.
    /// </summary>
    public static Raw Code(string code) => new(code);

    /// <summary>
    /// A type to write into a template, such as <c>typeof({Raw.Type(type)})</c>. It is spelled with its short name, and
    /// gets a using or its full name where the file needs one. The code it is part of has the types that follow from it.
    /// An array of several dimensions is written as <c>T[]</c>, since its type doesn't have the number of them.
    /// </summary>
    /// <returns>Null for a type that can't be written, such as an anonymous type or a class nested in a generic
    /// one.</returns>
    public static Raw? Type(JavaType? type) => TypeSpelling.Of(type) is { } tree
        ? new Raw(new CSharpPrinter<int>().Print((J)tree), type, tree)
        : null;

    public override string ToString() => Value;
}
