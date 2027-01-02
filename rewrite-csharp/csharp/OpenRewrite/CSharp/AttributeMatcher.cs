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
using OpenRewrite.Core;
using OpenRewrite.Java;

namespace OpenRewrite.CSharp;

/// <summary>
/// Matches C# attributes by name, analogous to Java's <c>AnnotationMatcher</c>.
/// Handles the C# convention where <c>[Obsolete]</c> and <c>[ObsoleteAttribute]</c> are equivalent.
/// <para>
/// When type attribution is available, matches against the fully qualified type name.
/// Otherwise, falls back to simple name matching from the syntax tree.
/// </para>
/// </summary>
public class AttributeMatcher
{
    private readonly string _simpleName;
    private readonly string? _fullyQualifiedName;

    /// <summary>
    /// Create an <see cref="AttributeMatcher"/> from an attribute name pattern.
    /// The name can be simple (e.g. <c>"Obsolete"</c>) or fully qualified
    /// (e.g. <c>"System.ObsoleteAttribute"</c>). A generic attribute is named with its arity
    /// (e.g. <c>"N.Gen`1"</c>).
    /// </summary>
    public AttributeMatcher(string pattern)
    {
        // If the pattern contains a dot, treat it as fully qualified
        var lastDot = pattern.LastIndexOf('.');
        if (lastDot >= 0)
        {
            _fullyQualifiedName = NormalizeAttributeName(pattern);
            _simpleName = NormalizeAttributeName(pattern[(lastDot + 1)..]);
        }
        else
        {
            _fullyQualifiedName = null;
            _simpleName = NormalizeAttributeName(pattern);
        }
    }

    /// <summary>
    /// Check if an <see cref="Annotation"/> matches this pattern.
    /// Prefers type attribution when available, falls back to syntactic name matching.
    /// </summary>
    public bool Matches(Annotation annotation)
    {
        // Try type-attributed matching first
        var type = TypeUtils.AsClass(annotation.Type);
        if (type != null)
        {
            var fqn = NormalizeAttributeName(type.FullyQualifiedName);
            if (_fullyQualifiedName != null)
                return string.Equals(fqn, _fullyQualifiedName, StringComparison.Ordinal);

            // Pattern is simple name only — extract simple name from FQN
            var lastDot = fqn.LastIndexOf('.');
            var typeSimpleName = lastDot >= 0 ? fqn[(lastDot + 1)..] : fqn;
            return string.Equals(typeSimpleName, _simpleName, StringComparison.Ordinal);
        }

        // Fall back to syntactic matching
        var name = Cs.GetSimpleName(annotation.AnnotationType);
        if (name == null)
            return false;

        // When matching by simple name only, ignore any FQN constraint since
        // we don't have type attribution to verify it
        return string.Equals(NormalizeAttributeName(name), _simpleName, StringComparison.Ordinal);
    }

    /// <summary>
    /// Check if an <see cref="AnnotatedStatement"/> has any attribute matching this pattern.
    /// </summary>
    public bool Matches(AnnotatedStatement annotated) => Matches(annotated.AttributeLists);

    private bool Matches(IList<AttributeList> attributeLists)
    {
        foreach (var attrList in attributeLists)
        {
            foreach (var attr in attrList.Attributes)
            {
                if (Matches(attr.Element))
                    return true;
            }
        }

        return false;
    }

    /// <summary>
    /// Check if the declaration at the cursor, or else the nearest one around it, has a matching attribute.
    /// The attributes of a type are not those of its members.
    /// </summary>
    public bool Matches(Cursor cursor)
    {
        for (var c = cursor; c != null; c = c.Parent)
        {
            if (c.Value is AnnotatedStatement annotated)
                return Matches(annotated);
            if (OwnAttributes(c.Value) is { } own && Matches(own))
                return true;
            if (IsDeclaration(c) && c.ParentTree.Value is not AnnotatedStatement)
                return false;
        }
        return false;
    }

    /// <summary>The attributes of a declaration that holds them itself, not in an <see cref="AnnotatedStatement"/>.</summary>
    private static IList<AttributeList>? OwnAttributes(object? value) => value switch
    {
        DelegateDeclaration type => type.Attributes,
        EnumDeclaration type => type.AttributeLists,
        EnumMemberDeclaration member => member.AttributeLists,
        PropertyDeclaration property => property.AttributeLists,
        AccessorDeclaration accessor => accessor.AttributeLists,
        EventDeclaration @event => @event.AttributeLists,
        OperatorDeclaration @operator => @operator.AttributeLists,
        _ => null
    };

    /// <summary>Whether the cursor is at a declaration that can have attributes, which a local variable can't.</summary>
    private static bool IsDeclaration(Cursor cursor) => cursor.Value switch
    {
        ClassDeclaration or EnumDeclaration or EnumMemberDeclaration or DelegateDeclaration or MethodDeclaration
            or PropertyDeclaration or IndexerDeclaration or EventDeclaration or OperatorDeclaration or ConversionOperatorDeclaration => true,
        VariableDeclarations => cursor.ParentTree is var parent &&
                                (parent.Value is MethodDeclaration or DelegateDeclaration or StatementExpression ||
                                 parent.Value is Block && parent.ParentTree.Value is ClassDeclaration),
        _ => false
    };

    /// <summary>
    /// Strip the conventional <c>Attribute</c> suffix from a C# attribute name, keeping the arity
    /// that follows it in a generic attribute's name (<c>N.GenAttribute`1</c> becomes <c>N.Gen`1</c>).
    /// </summary>
    internal static string NormalizeAttributeName(string name)
    {
        const string suffix = "Attribute";
        var tick = name.LastIndexOf('`');
        var end = tick > name.LastIndexOfAny(['.', '$']) ? tick : name.Length;
        if (!name.AsSpan(0, end).EndsWith(suffix, StringComparison.Ordinal))
            return name;

        // For FQNs, only strip the suffix from the last segment
        var lastDot = name.LastIndexOf('.', end - 1);
        var segmentLength = end - (lastDot + 1);

        // Don't strip if the segment IS "Attribute" (nothing would remain)
        return segmentLength > suffix.Length
            ? name[..(end - suffix.Length)] + name[end..]
            : name;
    }
}
