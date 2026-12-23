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
using Microsoft.CodeAnalysis;
using Microsoft.CodeAnalysis.CSharp;
using Microsoft.CodeAnalysis.CSharp.Syntax;
using Microsoft.CodeAnalysis.Text;
using OpenRewrite.Core;
using OpenRewrite.Java;

namespace OpenRewrite.CSharp;

/// <summary>
/// Gives the <c>cref</c> attributes of documentation comments the type or member each names, as a reference tree
/// with its types: an <see cref="Identifier"/> or a <see cref="FieldAccess"/> for a type, field, property or event,
/// a <see cref="MethodInvocation"/> for a method named with its parameters, and an <see cref="Identifier"/> or a
/// <see cref="MemberReference"/> for a method named without them, as Javadoc's references are. The reference is not
/// printed: the attribute's value is.
/// </summary>
internal sealed class CrefReferences(SemanticModel model, CSharpTypeMapping mapping)
{
    /// <summary>
    /// <paramref name="space"/>, which spans <paramref name="start"/> to <paramref name="end"/> of the source, with
    /// each <c>cref</c> of its documentation comments given its reference. Roslyn's parse of the comments carries
    /// the crefs to bind, in the order <see cref="CsDocCommentParser"/> mapped them.
    /// </summary>
    public Space Resolve(Space space, int start, int end)
    {
        var docComments = space.Comments.OfType<CsDocComment.DocComment>().Count();
        if (docComments == 0)
            return space;

        var structured = model.SyntaxTree.GetRoot()
            .DescendantTrivia(TextSpan.FromBounds(start, end))
            .Where(t => t.IsKind(SyntaxKind.SingleLineDocumentationCommentTrivia))
            .Select(t => t.GetStructure())
            .OfType<DocumentationCommentTriviaSyntax>()
            .ToList();
        // A source parsed without documentation comments has nothing to bind them with
        if (structured.Count != docComments)
            return space;

        var next = 0;
        var changed = false;
        var comments = new List<Comment>(space.Comments.Count);
        foreach (var comment in space.Comments)
        {
            if (comment is CsDocComment.DocComment doc)
            {
                var resolved = WithReferences(doc, structured[next++]);
                changed |= !ReferenceEquals(resolved, doc);
                comments.Add(resolved);
            }
            else
            {
                comments.Add(comment);
            }
        }
        return changed ? space.WithComments(comments) : space;
    }

    private CsDocComment.DocComment WithReferences(CsDocComment.DocComment doc, DocumentationCommentTriviaSyntax syntax)
    {
        var crefs = syntax.DescendantNodes().OfType<XmlCrefAttributeSyntax>().ToList();
        if (crefs.Count == 0 || CountCrefs(doc.Body) != crefs.Count)
            return doc;
        var next = 0;
        return doc.WithBody(WithReferences(doc.Body, crefs, ref next));
    }

    private static int CountCrefs(IList<CsDocComment> nodes) => nodes.Sum(node => node switch
    {
        CsDocComment.XmlCrefAttribute => 1,
        CsDocComment.XmlElement element => CountCrefs(element.Attributes) + CountCrefs(element.Content),
        CsDocComment.XmlEmptyElement element => CountCrefs(element.Attributes),
        _ => 0
    });

    private IList<CsDocComment> WithReferences(IList<CsDocComment> nodes, List<XmlCrefAttributeSyntax> crefs, ref int next)
    {
        var mapped = new List<CsDocComment>(nodes.Count);
        foreach (var node in nodes)
        {
            switch (node)
            {
                case CsDocComment.XmlCrefAttribute cref:
                    mapped.Add(cref.WithReference(Reference(crefs[next++].Cref)));
                    break;
                case CsDocComment.XmlElement element:
                    var attributes = WithReferences(element.Attributes, crefs, ref next);
                    var content = WithReferences(element.Content, crefs, ref next);
                    mapped.Add(element.WithAttributes(attributes).WithContent(content));
                    break;
                case CsDocComment.XmlEmptyElement empty:
                    mapped.Add(empty.WithAttributes(WithReferences(empty.Attributes, crefs, ref next)));
                    break;
                default:
                    mapped.Add(node);
                    break;
            }
        }
        return mapped;
    }

    private J? Reference(CrefSyntax cref)
    {
        var info = model.GetSymbolInfo(cref);
        var symbol = info.Symbol ?? info.CandidateSymbols.FirstOrDefault();
        return cref switch
        {
            TypeCrefSyntax type => TypeName(type.Type),
            QualifiedCrefSyntax qualified => Member(TypeName(qualified.Container), qualified.Member, symbol),
            MemberCrefSyntax member => Member(null, member, symbol),
            _ => null
        };
    }

    /// <summary>
    /// A member named on its own, or in <paramref name="container"/>: <c>Grow</c>, <c>Grow(double)</c>,
    /// <c>Square.Side</c>, <c>operator +(Money, Money)</c> or <c>this[int]</c>.
    /// </summary>
    private Expression Member(Expression? container, MemberCrefSyntax member, ISymbol? symbol)
    {
        var name = member switch
        {
            NameMemberCrefSyntax named => named.Name is SimpleNameSyntax simple ? simple.Identifier.Text : named.Name.ToString(),
            IndexerMemberCrefSyntax => "this",
            _ => symbol?.Name ?? member.ToString()
        };
        BaseCrefParameterListSyntax? parameters = member switch
        {
            NameMemberCrefSyntax named => named.Parameters,
            IndexerMemberCrefSyntax indexer => indexer.Parameters,
            OperatorMemberCrefSyntax op => op.Parameters,
            ConversionOperatorMemberCrefSyntax conversion => conversion.Parameters,
            _ => null
        };

        switch (symbol)
        {
            case ITypeSymbol or INamespaceSymbol:
                return Named(container, name, symbol is ITypeSymbol type ? mapping.MapType(type) : null, null);
            case IMethodSymbol method when parameters != null:
            {
                var methodType = mapping.Method(method);
                var arguments = parameters.Parameters
                    .Select(p => new JRightPadded<Expression>(TypeName(p.Type), Space.Empty, Markers.Empty))
                    .ToList();
                return new MethodInvocation(Tree.RandomId(), Space.Empty, Markers.Empty,
                    container == null ? null : new JRightPadded<Expression>(container, Space.Empty, Markers.Empty),
                    Name(name, methodType, null), null,
                    new JContainer<Expression>(Space.Empty, arguments, Markers.Empty), methodType);
            }
            case IMethodSymbol method:
            {
                var methodType = mapping.Method(method);
                return container == null
                    ? Name(name, methodType, null)
                    : new MemberReference(Tree.RandomId(), Space.Empty, Markers.Empty,
                        new JRightPadded<Expression>(container, Space.Empty, Markers.Empty), null,
                        new JLeftPadded<Identifier>(Space.Empty, Name(name, methodType, null)),
                        methodType.ReturnType, methodType, null);
            }
            default:
                var variable = mapping.Variable(symbol);
                return Named(container, name, variable?.Type, variable);
        }
    }

    /// <summary>A type named as a cref names it: <c>Square</c>, <c>System.String</c>, <c>int</c> or <c>List{T}</c>.</summary>
    private Expression TypeName(TypeSyntax type)
    {
        var symbol = model.GetSymbolInfo(type).Symbol;
        var javaType = symbol is ITypeSymbol typeSymbol ? mapping.MapType(typeSymbol) : null;
        return type switch
        {
            QualifiedNameSyntax qualified => Named(TypeName(qualified.Left), qualified.Right.Identifier.Text, javaType, null),
            AliasQualifiedNameSyntax alias => Name(alias.Name.Identifier.Text, javaType, null),
            SimpleNameSyntax simple => Name(simple.Identifier.Text, javaType, null),
            _ => Name(type.ToString(), javaType, null)
        };
    }

    private static Expression Named(Expression? container, string name, JavaType? type, JavaType.Variable? variable) =>
        container == null
            ? Name(name, type, variable)
            : new FieldAccess(Tree.RandomId(), Space.Empty, Markers.Empty, container,
                new JLeftPadded<Identifier>(Space.Empty, Name(name, type, variable)), type);

    private static Identifier Name(string name, JavaType? type, JavaType.Variable? variable) =>
        new(Tree.RandomId(), Space.Empty, Markers.Empty, [], name, type, variable);
}
