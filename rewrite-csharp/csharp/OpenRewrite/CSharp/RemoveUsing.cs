/*
 * Copyright 2027 the original author or authors.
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
/// Removes the usings that a type needed once nothing else needs them, the C# counterpart of Java's
/// <c>RemoveImport</c>. Designed to run as an after-visitor via <see cref="CSharpVisitor{P}.MaybeRemoveUsing"/>.
/// <para>
/// These are the usings of the type's namespace, a <c>using static</c> of the type, and aliases of either. Each one
/// stays while its compilation unit or namespace declaration contains a name or an extension call that it may
/// resolve. A type that is only inferred, as for <c>var</c>, needs no using. Global usings stay, as other files can
/// need them.
/// </para>
/// <para>
/// In a file with <c>#if</c> blocks a using goes only when every branch has it and no branch may need it. Only the
/// branch that the build compiles has types, so a name that occurs in another branch alone keeps the usings.
/// </para>
/// </summary>
public class RemoveUsing<P> : CSharpVisitor<P>, IEquatable<RemoveUsing<P>>
{
    private readonly string _fullyQualifiedTypeName;
    private readonly string _writtenName;
    private readonly string? _namespace;
    private readonly string _simpleName;

    /// <param name="fullyQualifiedTypeName">The type that may no longer be used, e.g. <c>System.Text.StringBuilder</c>.
    /// <c>System.Linq.*</c> stands for the extension methods of a namespace.</param>
    public RemoveUsing(string fullyQualifiedTypeName)
    {
        _fullyQualifiedTypeName = fullyQualifiedTypeName;
        _namespace = UsingNeeds.NamespaceOf(UsingNeeds.WithoutVerbatim(fullyQualifiedTypeName));
        _writtenName = UsingNeeds.WithoutVerbatim(TypeUtils.WithoutArity(fullyQualifiedTypeName)).Replace('$', '.');
        _simpleName = UsingNeeds.SimpleNameOf(fullyQualifiedTypeName);
    }

    public override J? PreVisit(J tree, P p)
    {
        StopAfterPreVisit();
        return tree is CompilationUnit cu && RemoveUsing.AllUsings(cu).Any(IsOfTheType)
            ? RemoveUsing.RemoveUnneeded(cu, UsingNeeds.Of(cu), IsOfTheType, _simpleName)
            : tree;
    }

    private bool IsOfTheType(UsingDirective directive)
    {
        if (directive.IsGlobal)
        {
            return false;
        }
        var name = UsingNeeds.NameOf(directive);
        var isNamespace = name != null && name == _namespace;
        if (directive is { IsStatic: false, Alias: null })
        {
            return isNamespace;
        }
        return name == _writtenName || directive.Alias != null && isNamespace ||
               TypeUtils.GetFullyQualifiedName(directive.NamespaceOrType.Type) == _fullyQualifiedTypeName;
    }

    public bool Equals(RemoveUsing<P>? other) =>
        other is not null && _fullyQualifiedTypeName == other._fullyQualifiedTypeName;

    public override bool Equals(object? obj) => Equals(obj as RemoveUsing<P>);
    public override int GetHashCode() => _fullyQualifiedTypeName.GetHashCode();
}

/// <summary>
/// What <see cref="RemoveUsing{P}"/> and <see cref="RemoveUnusedUsings"/> share: taking usings out of a file.
/// </summary>
internal static class RemoveUsing
{
    /// <summary>Removes the candidates that the code doesn't need.</summary>
    /// <param name="unresolvedType">See <see cref="UsingNeeds.MayNeed"/>.</param>
    internal static CompilationUnit RemoveUnneeded(CompilationUnit cu, UsingNeeds needs,
        Func<UsingDirective, bool> isCandidate, string? unresolvedType = null)
    {
        if (cu.Members is not [{ Element: ConditionalDirective directive } member])
        {
            return Clean(cu, needs, isCandidate, unresolvedType);
        }

        var branches = directive.Branches
            .Select(branch => AllUsings(branch.Element).Select(Key).ToHashSet())
            .ToList();
        var cleaned = ListUtils.Map(directive.Branches, branch => branch.WithElement(
            Clean(branch.Element, needs, u => isCandidate(u) && branches.All(b => b.Contains(Key(u))), unresolvedType)));
        return ReferenceEquals(cleaned, directive.Branches)
            ? cu
            : cu.WithMembers([member.WithElement(directive.WithBranches(cleaned))]);
    }

    internal static IEnumerable<UsingDirective> AllUsings(CompilationUnit cu) =>
        cu.Members is [{ Element: ConditionalDirective directive }]
            ? directive.Branches.SelectMany(branch => AllUsings(branch.Element))
            : AddUsing.UsingLists(cu).SelectMany(list => list).Select(u => u.Element).OfType<UsingDirective>();

    private static (bool, string?, string?) Key(UsingDirective directive) =>
        (directive.IsStatic, directive.Alias?.Element.SimpleName, AddUsing.QualifiedNameOf(directive.NamespaceOrType));

    private static CompilationUnit Clean(CompilationUnit cu, UsingNeeds needs, Func<UsingDirective, bool> isCandidate,
        string? unresolvedType)
    {
        var (usings, pending) = Clean(cu.Usings, cu.Externs.Count == 0, Unneeded(needs));
        if (pending != null)
        {
            cu = AddUsing.WithDeclarationPrefix(cu, pending.Before);
        }
        var members = CleanNamespaces(cu.Members);
        if (!ReferenceEquals(usings, cu.Usings) && cu.AttributeLists.Count == 0)
        {
            (usings, members) = cu.Externs.Count == 0 && !usings.Any(u => u.Element is UsingDirective)
                ? WithLeadingDirectives(usings, members)
                : WithoutTrailingDirectives(usings, members);
        }
        return cu.WithUsings(usings).WithMembers(members);

        IList<JRightPadded<Statement>> CleanNamespaces(IList<JRightPadded<Statement>> members) =>
            ListUtils.Map(members, m => m.Element is NamespaceDeclaration ns ? m.WithElement(CleanNamespace(ns)) : m);

        NamespaceDeclaration CleanNamespace(NamespaceDeclaration ns)
        {
            var (kept, left) = Clean(ns.Usings, ns.Externs.Count == 0, Unneeded(needs.In(ns)));
            var members = CleanNamespaces(ns.Members);
            if (left != null && members.Count == 0)
            {
                ns = ns.WithEnd(left.Before(ns.End));
            }
            else if (left != null)
            {
                members = ListUtils.Map(members, (i, m) =>
                    i == 0 ? m.WithElement(J.SetPrefix(m.Element, left.Before(m.Element.Prefix))) : m);
            }
            if (!ReferenceEquals(kept, ns.Usings))
            {
                (kept, members) = WithoutTrailingDirectives(kept, members);
            }
            return ns.WithUsings(kept).WithMembers(members);
        }

        Func<UsingDirective, bool> Unneeded(UsingNeeds scope) => u =>
            isCandidate(u) && !scope.MayNeed(u, unresolvedType);
    }

    /// <summary>The parser puts the directives after the last using with the members.</summary>
    private static (IList<JRightPadded<Statement>> Usings, IList<JRightPadded<Statement>> Members) WithoutTrailingDirectives(
        IList<JRightPadded<Statement>> usings, IList<JRightPadded<Statement>> members)
    {
        var count = usings.Count;
        while (count > 0 && GeneratedCode.IsDirective(usings[count - 1].Element))
        {
            count--;
        }
        return count == usings.Count
            ? (usings, members)
            : ([.. usings.Take(count)], [.. usings.Skip(count), .. members]);
    }

    /// <summary>The parser puts the directives that start a file with the usings, even when there are none.</summary>
    private static (IList<JRightPadded<Statement>> Usings, IList<JRightPadded<Statement>> Members) WithLeadingDirectives(
        IList<JRightPadded<Statement>> usings, IList<JRightPadded<Statement>> members)
    {
        var count = members.TakeWhile(m => GeneratedCode.IsDirective(m.Element)).Count();
        return count == 0 ? (usings, members) : ([.. usings, .. members.Take(count)], [.. members.Skip(count)]);
    }

    /// <summary>The usings that stay, and what the removed ones leave for the element after the list.</summary>
    private static (IList<JRightPadded<Statement>> Usings, Removed? Pending) Clean(
        IList<JRightPadded<Statement>> usings, bool opensScope, Func<UsingDirective, bool> unneeded)
    {
        var kept = new List<JRightPadded<Statement>>();
        Removed? pending = null;
        foreach (var padded in usings)
        {
            if (padded.Element is UsingDirective directive && unneeded(directive))
            {
                pending = pending == null
                    ? new Removed(directive.Prefix, opensScope && kept.Count == 0)
                    : pending with { Space = pending.Before(directive.Prefix) };
                continue;
            }
            kept.Add(pending == null
                ? padded
                : padded.WithElement(J.SetPrefix(padded.Element, pending.Before(padded.Element.Prefix))));
            pending = null;
        }
        return (kept.Count == usings.Count ? usings : kept, pending);
    }

    /// <summary>The space that removed usings leave behind.</summary>
    private sealed record Removed(Space Space, bool OpensScope)
    {
        /// <summary>The space for what follows the removed usings. It keeps the comments of both, and the larger of
        /// the gaps between them, unless it now opens the scope.</summary>
        internal Space Before(Space next)
        {
            if (Space.Comments.Count == 0)
            {
                return next.WithWhitespace(OpensScope ? Space.Whitespace : Larger(Space.Whitespace, next.Whitespace));
            }
            var last = Space.Comments[^1];
            return new Space(Space.Whitespace,
                [.. Space.Comments.Take(Space.Comments.Count - 1), WithSuffix(last, Larger(last.Suffix, next.Whitespace)),
                    .. next.Comments]);
        }

        private static Comment WithSuffix(Comment comment, string suffix) => comment switch
        {
            CsDocComment.DocComment doc => doc.WithSuffix(suffix),
            TextComment text => new TextComment(text.Text, suffix, text.Multiline, text.Markers),
            _ => comment
        };

        private static string Larger(string left, string right) =>
            left.Count(c => c == '\n') > right.Count(c => c == '\n') ? left : right;
    }
}
