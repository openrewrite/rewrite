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
using Microsoft.CodeAnalysis.CSharp;
using OpenRewrite.Core;
using OpenRewrite.Java;
using static OpenRewrite.Java.J;

namespace OpenRewrite.CSharp.Template;

/// <summary>
/// Spells a type as code, with short names that <see cref="TemplateUsings"/> makes resolve.
/// </summary>
internal static class TypeSpelling
{
    /// <summary>Null for a type that has no name, such as an anonymous type, or whose full name the type model doesn't
    /// have, such as a class nested in a generic one.</summary>
    internal static TypeTree? Of(JavaType? type) => type switch
    {
        JavaType.Primitive { Kind: not (JavaType.PrimitiveKind.None or JavaType.PrimitiveKind.Null) } primitive =>
            new Primitive(Tree.RandomId(), Space.Empty, Markers.Empty, primitive.Kind),
        JavaType.Class { FullyQualifiedName: "System.String" } => Of(JavaType.Primitive.Of(JavaType.PrimitiveKind.String)),
        JavaType.GenericTypeVariable variable => Name(variable.Name, variable),
        JavaType.Array { ElemType: var element } => Of(element) is { } spelled
            ? new ArrayType(Tree.RandomId(), Space.Empty, Markers.Empty, spelled, null, new JLeftPadded<Space>(Space.Empty, Space.Empty), type)
            : null,
        JavaType.Parameterized { Type: JavaType.Class { FullyQualifiedName: "System.Nullable`1" }, TypeParameters: [var value] } => Of(value) is { } spelled
            ? new NullableType(Tree.RandomId(), Space.Empty, Markers.Empty, [], new JRightPadded<TypeTree>(spelled, Space.Empty, Markers.Empty), type)
            : null,
        JavaType.Parameterized { Type: JavaType.Class { FullyQualifiedName: var name }, TypeParameters: { Count: > 1 and < 8 } elements }
            when name.StartsWith("System.ValueTuple`", StringComparison.Ordinal) => Listed(elements) is { } spelled
                ? new TupleType(Tree.RandomId(), Space.Empty, Markers.Empty, Container(spelled, element =>
                    new TupleElement(Tree.RandomId(), Space.Empty, Markers.Empty, element, null)), type)
                : null,
        JavaType.Parameterized { Type: JavaType.Class definition, TypeParameters: { } arguments } => OfClass(definition, arguments, type),
        JavaType.Class cls => Keyword(cls.FullyQualifiedName) is { } keyword
            ? new Identifier(Tree.RandomId(), Space.Empty, Markers.Empty, [], keyword, type, null)
            : OfClass(cls, cls.TypeParameters ?? [], type),
        _ => null
    };

    private static TypeTree? OfClass(JavaType.Class cls, IList<JavaType> arguments, JavaType type)
    {
        var name = cls.FullyQualifiedName;
        var tick = name.IndexOf('`');
        var last = name.LastIndexOfAny(['.', '$']);
        // A type argument of an enclosing class isn't in the type
        if (tick >= 0 && tick < last || TypeUtils.WithoutArity(name).Length == name.Length != (arguments.Count == 0))
            return null;
        if (Name(TypeUtils.WithoutArity(name[(last + 1)..]), arguments.Count > 0 ? cls : type) is not { } simple)
            return null;

        NameTree spelled = simple;
        if (last >= 0 && name[last] == '$')
        {
            if (Of(cls.OwningClass) is not Expression owner)
                return null;
            spelled = new FieldAccess(Tree.RandomId(), Space.Empty, Markers.Empty, owner, new JLeftPadded<Identifier>(Space.Empty, simple), simple.Type);
        }
        if (arguments.Count == 0)
            return (TypeTree)spelled;
        return Listed(arguments) is { } trees
            ? new ParameterizedType(Tree.RandomId(), Space.Empty, Markers.Empty, spelled, Container(trees, tree => (Expression)tree), type)
            : null;
    }

    private static List<TypeTree>? Listed(IList<JavaType> types) =>
        types.Select(Of).ToList() is var spelled && spelled.Contains(null) ? null : spelled!;

    private static JContainer<T> Container<T>(List<TypeTree> trees, Func<TypeTree, T> element) where T : J =>
        new(Space.Empty, trees.Select((tree, i) => new JRightPadded<T>(
            J.SetPrefix(element(tree), i == 0 ? Space.Empty : Space.SingleSpace), Space.Empty, Markers.Empty)).ToList(), Markers.Empty);

    private static Identifier? Name(string name, JavaType type) =>
        SyntaxFacts.IsValidIdentifier(name) && SyntaxFacts.GetKeywordKind(name) == SyntaxKind.None
            ? new Identifier(Tree.RandomId(), Space.Empty, Markers.Empty, [], name, type, null)
            : null;

    // The keywords without a kind of their own in the type model
    private static string? Keyword(string name) => name switch
    {
        "System.Object" => "object",
        "System.Decimal" => "decimal",
        "System.SByte" => "sbyte",
        "System.UInt16" => "ushort",
        "System.UInt32" => "uint",
        "System.UInt64" => "ulong",
        _ => null
    };
}
