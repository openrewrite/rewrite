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
using System.Text.RegularExpressions;
using Microsoft.CodeAnalysis;
using Microsoft.CodeAnalysis.CSharp.Syntax;
using OpenRewrite.Core;
using OpenRewrite.CSharp.Format;
using OpenRewrite.Java;

namespace OpenRewrite.CSharp.Template;

/// <summary>
/// Marker placed on a <see cref="Block"/> that is a synthetic container for multiple statements
/// produced by a multi-statement template, rather than a real block in the source code.
/// Used by <see cref="RoslynFormatter.DeferredFormatVisitor{P}"/> to identify blocks to flatten.
/// </summary>
public sealed class SyntheticBlockContainer : Marker
{
    public static readonly SyntheticBlockContainer Instance = new();
    public Guid Id { get; } = Tree.RandomId();
}

/// <summary>
/// Controls how template code is wrapped in a scaffold and how the target node is extracted.
/// </summary>
internal enum ScaffoldKind
{
    /// <summary>Wraps as <c>class __T__ { object __v__ = &lt;code&gt;; }</c> and extracts the initializer expression.</summary>
    Expression,

    /// <summary>Wraps as <c>class __T__ { void __M__() { &lt;code&gt;; } }</c> and extracts the statement.</summary>
    Statement,

    /// <summary>Wraps as <c>class __T__ { &lt;code&gt; }</c> and extracts the class body member.</summary>
    ClassMember,

    /// <summary>Wraps as <c>class __T__ { [&lt;code&gt;] void __M__() {} }</c> and extracts the Annotation.</summary>
    Attribute,
}

/// <summary>
/// Core template parsing and caching engine.
/// Wraps template code in a parseable C# scaffold, parses with <see cref="CSharpParser"/>,
/// extracts the target AST node, and caches results.
/// </summary>
internal static class TemplateEngine
{
    private static readonly LruCache GlobalCache = new(MaxCacheEntries);

    private const int MaxCacheEntries = 512;

    private const string CanonicalPrefix = "__k";

    /// <summary>The class every scaffold wraps the template code in.</summary>
    internal const string ScaffoldClassName = "__T__";

    internal static IEnumerable<string> CacheKeys => GlobalCache.Keys;

    /// <summary>
    /// Parse a template code string into an AST node using the default scaffold
    /// (auto-detects expression vs statement).
    /// </summary>
    internal static J Parse(string code, IReadOnlyDictionary<string, object> captures,
        IReadOnlyList<string> usings, IReadOnlyList<string> context,
        IReadOnlyDictionary<string, string> dependencies)
    {
        return Parse(code, captures, usings, context, dependencies, scaffoldKind: null);
    }

    /// <summary>
    /// Parse a template code string into an AST node.
    /// The code is wrapped in a scaffold controlled by <paramref name="scaffoldKind"/>,
    /// parsed with <see cref="CSharpParser"/>, and the target node extracted.
    /// </summary>
    /// <param name="scaffoldKind">Controls how the code is wrapped and extracted.
    /// When null, uses the legacy Statement scaffold with auto-unwrap of ExpressionStatements.</param>
    /// <param name="dependencies">NuGet package dependencies (package name → version) for type attribution.</param>
    internal static J Parse(string code, IReadOnlyDictionary<string, object> captures,
        IReadOnlyList<string> usings, IReadOnlyList<string> context,
        IReadOnlyDictionary<string, string> dependencies, ScaffoldKind? scaffoldKind)
    {
        var canonical = CanonicalCaptureNames(code, captures);
        if (canonical == null)
        {
            return ParseCached(code, captures, usings, context, dependencies, scaffoldKind);
        }

        var canonicalCaptures = new Dictionary<string, object>(captures.Count, StringComparer.Ordinal);
        foreach (var kvp in captures)
        {
            canonicalCaptures[canonical[kvp.Key]] = kvp.Value;
        }

        var tree = ParseCached(RenamePlaceholders(code, canonical), canonicalCaptures,
            usings.Select(u => RenamePlaceholders(u, canonical)).ToList(), context, dependencies, scaffoldKind);

        var spelled = new Dictionary<string, string>(canonical.Count, StringComparer.Ordinal);
        foreach (var kvp in canonical)
        {
            spelled[kvp.Value] = kvp.Key;
        }

        return (J)new PlaceholderRenamer(spelled).Visit(tree, 0)!;
    }

    private static J ParseCached(string code, IReadOnlyDictionary<string, object> captures,
        IReadOnlyList<string> usings, IReadOnlyList<string> context,
        IReadOnlyDictionary<string, string> dependencies, ScaffoldKind? scaffoldKind)
    {
        // Compute preamble first — it affects the scaffold shape and must be part of the cache key
        var preamble = BuildScaffoldPreamble(captures);
        var cacheKey = BuildCacheKey(code, preamble, usings, context, dependencies, scaffoldKind);
        if (GlobalCache.TryGet(cacheKey, out var cached))
            return cached;

        var result = ParseInternal(code, preamble, usings, context, dependencies, scaffoldKind);
        GlobalCache.Put(cacheKey, result);
        return result;
    }

    private sealed class LruCache(int maxEntries)
    {
        private readonly Dictionary<string, LinkedListNode<KeyValuePair<string, J>>> _entries =
            new(StringComparer.Ordinal);

        private readonly LinkedList<KeyValuePair<string, J>> _order = new();

        private readonly object _gate = new();

        internal IEnumerable<string> Keys
        {
            get
            {
                lock (_gate)
                {
                    return _entries.Keys.ToList();
                }
            }
        }

        internal bool TryGet(string key, out J value)
        {
            lock (_gate)
            {
                if (!_entries.TryGetValue(key, out var node))
                {
                    value = null!;
                    return false;
                }
                _order.Remove(node);
                _order.AddLast(node);
                value = node.Value.Value;
                return true;
            }
        }

        internal void Put(string key, J value)
        {
            lock (_gate)
            {
                if (_entries.TryGetValue(key, out var existing))
                {
                    _order.Remove(existing);
                    _entries.Remove(key);
                }

                _entries[key] = _order.AddLast(new KeyValuePair<string, J>(key, value));

                while (_entries.Count > maxEntries)
                {
                    var evicted = _order.First!;
                    _order.RemoveFirst();
                    _entries.Remove(evicted.Value.Key);
                }
            }
        }
    }

    private static Dictionary<string, string>? CanonicalCaptureNames(
        string code, IReadOnlyDictionary<string, object> captures)
    {
        if (captures.Count == 0)
        {
            return null;
        }

        var ordered = new List<string>(captures.Count);
        foreach (var name in captures.Keys)
        {
            if (name.StartsWith(CanonicalPrefix, StringComparison.Ordinal))
            {
                return null;
            }
            ordered.Add(name);
        }

        ordered.Sort((left, right) =>
        {
            var byPosition = Appearance(left).CompareTo(Appearance(right));
            return byPosition != 0 ? byPosition : string.CompareOrdinal(left, right);
        });

        var canonical = new Dictionary<string, string>(captures.Count, StringComparer.Ordinal);
        for (var i = 0; i < ordered.Count; i++)
        {
            canonical[ordered[i]] = CanonicalPrefix + i;
        }
        return canonical;

        int Appearance(string name)
        {
            var at = code.IndexOf(Placeholder.ToPlaceholder(name), StringComparison.Ordinal);
            return at < 0 ? int.MaxValue : at;
        }
    }

    private static string RenamePlaceholders(string code, Dictionary<string, string> canonical)
    {
        foreach (var name in canonical.Keys.OrderByDescending(n => n.Length).ThenBy(n => n, StringComparer.Ordinal))
        {
            code = code.Replace(Placeholder.ToPlaceholder(name),
                Placeholder.ToPlaceholder(canonical[name]), StringComparison.Ordinal);
        }
        return code;
    }

    private sealed class PlaceholderRenamer(IReadOnlyDictionary<string, string> spelled) : CSharpVisitor<int>
    {
        public override J VisitIdentifier(Identifier identifier, int p)
        {
            if (Placeholder.FromPlaceholder(identifier.SimpleName) is { } canonical &&
                spelled.TryGetValue(canonical, out var name))
            {
                identifier = identifier.WithSimpleName(Placeholder.ToPlaceholder(name));
            }
            return base.VisitIdentifier(identifier, p);
        }
    }

    private static J ParseInternal(string code, ScaffoldPreamble preamble,
        IReadOnlyList<string> usings, IReadOnlyList<string> context,
        IReadOnlyDictionary<string, string> dependencies, ScaffoldKind? scaffoldKind)
    {
        var scaffold = BuildScaffold(code, preamble, usings, context, scaffoldKind);
        var parser = new CSharpParser();

        // Always create a semantic model so the scaffold gets type attribution.
        // DependencyWorkspace includes .NET 6+ implicit usings (System,
        // System.Collections.Generic, etc.) via a synthetic global-using source file,
        // so common types resolve even without explicit usings in the pattern.
        // Reference resolution is cached, so repeated calls are cheap.
        var semanticModel = DependencyWorkspace.CreateSemanticModel(scaffold, dependencies);
        var cu = parser.Parse(scaffold, "__template__.cs", semanticModel);

        var result = ExtractTemplateNode(cu, code, scaffoldKind);

        // A statement or member ending with `}` (an array initializer, a switch expression)
        // only gets its `;` here, as BuildScaffold can't tell it apart from a block.
        if (result is Erroneous && scaffoldKind is not (ScaffoldKind.Expression or ScaffoldKind.Attribute) &&
            code.TrimEnd().EndsWith('}'))
        {
            return ParseInternal(code.TrimEnd() + ";", preamble, usings, context, dependencies, scaffoldKind);
        }

        // When the legacy scaffold (scaffoldKind == null) produces a VariableDeclarations,
        // C#'s parser likely misparsed an expression like `a * b` as a pointer declaration.
        // Re-parse using the Expression scaffold where the code appears in an initializer
        // context (`object __v__ = a * b;`) and the expression is unambiguous.
        if (scaffoldKind == null && result is VariableDeclarations)
        {
            return ParseInternal(code, preamble, usings, context, dependencies, ScaffoldKind.Expression);
        }

        return result;
    }

    /// <summary>
    /// Collects field declarations, type parameters, and where clauses from captures
    /// for scaffold generation.
    /// </summary>
    private sealed record ScaffoldPreamble(
        IReadOnlyList<string> Fields,
        IReadOnlyList<string> TypeParameterNames,
        IReadOnlyList<string> WhereClauses);

    /// <summary>
    /// Build the scaffold preamble from captures: field declarations for expression captures,
    /// type parameter names and where clauses from captures with <see cref="ICapture.TypeParameters"/>.
    /// </summary>
    private static ScaffoldPreamble BuildScaffoldPreamble(IReadOnlyDictionary<string, object> captures)
    {
        const System.Reflection.BindingFlags bindingFlags =
            System.Reflection.BindingFlags.Instance |
            System.Reflection.BindingFlags.Public |
            System.Reflection.BindingFlags.NonPublic;

        var fields = new List<string>();
        var typeParamNames = new List<string>();
        var whereClauses = new List<string>();
        // Track bounds per type parameter name for conflict detection
        var typeParamBounds = new Dictionary<string, string?>();

        foreach (var kvp in captures)
        {
            var kind = kvp.Value.GetType().GetProperty("Kind", bindingFlags)?.GetValue(kvp.Value);
            var placeholder = Placeholder.ToPlaceholder(kvp.Key);

            // Collect type parameters from captures that declare them
            if (kvp.Value is ICapture { TypeParameters: { } typeParams })
            {
                foreach (var tp in typeParams)
                {
                    // Each entry is either "TName" (unbounded) or "TName : Bound1, Bound2"
                    var colonIdx = tp.IndexOf(':');
                    string name;
                    string? bounds;
                    if (colonIdx >= 0)
                    {
                        name = tp[..colonIdx].Trim();
                        bounds = tp[(colonIdx + 1)..].Trim();
                    }
                    else
                    {
                        name = tp.Trim();
                        bounds = null;
                    }

                    if (typeParamBounds.TryGetValue(name, out var existingBounds))
                    {
                        // Same name already declared — check for conflicts
                        if (!string.Equals(existingBounds, bounds, StringComparison.Ordinal))
                            throw new InvalidOperationException(
                                $"Conflicting bounds for type parameter '{name}': " +
                                $"'{existingBounds ?? "(none)"}' vs '{bounds ?? "(none)"}'");
                    }
                    else
                    {
                        typeParamBounds[name] = bounds;
                        typeParamNames.Add(name);
                        if (bounds != null)
                            whereClauses.Add($"where {name} : {bounds}");
                    }
                }
            }

            if (kind is CaptureKind captureKind)
            {
                switch (captureKind)
                {
                    case CaptureKind.Expression:
                        var captureType = kvp.Value.GetType().GetProperty("Type")?.GetValue(kvp.Value) as string;
                        // Always emit a field declaration for expression captures so Roslyn
                        // knows the placeholder is a variable, not a type. Without this,
                        // `__plh_x__ * __plh_y__` is misparsed as a pointer declaration.
                        // It is static since the initializer of an Expression scaffold can't use an instance
                        // field, and Roslyn gives an operator on one no type.
                        fields.Add($"static {(string.IsNullOrEmpty(captureType) ? "object" : captureType)} {placeholder};");
                        break;
                    case CaptureKind.Type:
                        // TODO: emit scaffold that places placeholder in a type position
                        break;
                    case CaptureKind.Name:
                        // No preamble needed — pure identifier substitution
                        break;
                }
            }
            else
            {
                // Fallback for captures without Kind (shouldn't happen, but defensive)
                var captureType = kvp.Value.GetType().GetProperty("Type")?.GetValue(kvp.Value) as string;
                if (!string.IsNullOrEmpty(captureType))
                {
                    fields.Add($"static {captureType} {placeholder};");
                }
            }
        }
        return new ScaffoldPreamble(fields, typeParamNames, whereClauses);
    }

    /// <summary>
    /// Build a parseable C# source from the template code.
    /// The scaffold shape is controlled by <paramref name="scaffoldKind"/>.
    /// </summary>
    private static string BuildScaffold(string code, ScaffoldPreamble preamble,
        IReadOnlyList<string> usings, IReadOnlyList<string> context, ScaffoldKind? scaffoldKind)
    {
        var sb = new System.Text.StringBuilder();

        foreach (var u in usings)
        {
            if (u.TrimStart().StartsWith("using "))
                sb.AppendLine(u);
            else
                sb.AppendLine($"using {u};");
        }

        foreach (var c in context)
        {
            sb.AppendLine(c);
        }

        // Emit class declaration with type parameters if any captures declare them
        sb.Append("class ").Append(ScaffoldClassName);
        if (preamble.TypeParameterNames.Count > 0)
        {
            sb.Append('<');
            sb.Append(string.Join(", ", preamble.TypeParameterNames));
            sb.Append('>');
        }
        if (preamble.WhereClauses.Count > 0)
        {
            sb.Append(' ');
            sb.Append(string.Join(" ", preamble.WhereClauses));
        }
        sb.AppendLine(" {");

        // Typed capture declarations as class fields — in scope for all scaffold kinds
        foreach (var decl in preamble.Fields)
        {
            sb.Append("    ");
            sb.AppendLine(decl);
        }

        switch (scaffoldKind)
        {
            case ScaffoldKind.Expression:
                sb.Append("    object __v__ = ");
                sb.Append(code);
                sb.AppendLine(";");
                break;

            case ScaffoldKind.ClassMember:
                sb.Append("    ");
                sb.Append(code);
                var trimmedMember = code.TrimEnd();
                if (trimmedMember.Length > 0 && trimmedMember[^1] != ';' && trimmedMember[^1] != '}')
                    sb.Append(';');
                sb.AppendLine();
                break;

            case ScaffoldKind.Attribute:
                sb.Append("    [");
                sb.Append(code);
                sb.AppendLine("]");
                sb.AppendLine("    void __M__() {}");
                break;

            default: // null or Statement — legacy behavior
                sb.AppendLine("    void __M__() {");
                sb.Append("        ");
                sb.Append(code);
                var trimmed = code.TrimEnd();
                if (trimmed.Length > 0 && trimmed[^1] != ';' && trimmed[^1] != '}')
                    sb.Append(';');
                sb.AppendLine();
                sb.AppendLine("    }");
                break;
        }

        sb.AppendLine("}");

        return sb.ToString();
    }

    /// <summary>
    /// Extract the template AST node from the scaffold's compilation unit.
    /// Navigation strategy depends on <paramref name="scaffoldKind"/>.
    /// </summary>
    private static J ExtractTemplateNode(CompilationUnit cu, string originalCode, ScaffoldKind? scaffoldKind)
    {
        var classDecl = cu.Members.Select(m => m.Element).OfType<ClassDeclaration>().FirstOrDefault(c => c.Name.SimpleName == ScaffoldClassName);
        if (classDecl == null)
            throw new InvalidOperationException("Template scaffold did not produce a class declaration");

        switch (scaffoldKind)
        {
            case ScaffoldKind.Expression:
                return ExtractExpression(classDecl);

            case ScaffoldKind.Statement:
                return ExtractStatementStrict(classDecl);

            case ScaffoldKind.ClassMember:
                return ExtractClassMember(classDecl);

            case ScaffoldKind.Attribute:
                return ExtractAttribute(classDecl);

            default: // null — legacy behavior (auto-unwraps ExpressionStatement)
                return ExtractStatement(classDecl);
        }
    }

    /// <summary>
    /// Legacy extraction: navigate into method body, auto-unwrap ExpressionStatement.
    /// Falls back to Expression scaffold when the statement is a VariableDeclarations,
    /// which can happen when Roslyn misparsed an expression like <c>a * b</c> as a
    /// pointer declaration.
    /// </summary>
    private static J ExtractStatement(ClassDeclaration classDecl)
    {
        var methodDecl = FindFirst<MethodDeclaration>(classDecl.Body.Statements
            .Select(s => s.Element).ToList());
        if (methodDecl?.Body == null)
            throw new InvalidOperationException("Template scaffold did not produce a method declaration");

        var statements = methodDecl.Body.Statements;
        if (statements.Count == 0)
            throw new InvalidOperationException("Template code did not produce any statements");

        if (statements.Count == 1)
        {
            var stmt = statements[0].Element;
            // Unwrap ExpressionStatement to get the inner expression
            if (stmt is ExpressionStatement es)
                return StripPrefix(es.Expression);

            return StripPrefix(stmt);
        }

        // Multiple statements: return them as a Block
        return methodDecl.Body.WithMarkers(
            methodDecl.Body.Markers.Add(SyntheticBlockContainer.Instance));
    }

    /// <summary>
    /// Explicit statement extraction: does NOT unwrap ExpressionStatement.
    /// </summary>
    private static J ExtractStatementStrict(ClassDeclaration classDecl)
    {
        var methodDecl = FindFirst<MethodDeclaration>(classDecl.Body.Statements
            .Select(s => s.Element).ToList());
        if (methodDecl?.Body == null)
            throw new InvalidOperationException("Template scaffold did not produce a method declaration");

        var statements = methodDecl.Body.Statements;
        if (statements.Count == 0)
            throw new InvalidOperationException("Template code did not produce any statements");

        if (statements.Count == 1)
            return StripPrefix(statements[0].Element);

        return methodDecl.Body.WithMarkers(
            methodDecl.Body.Markers.Add(SyntheticBlockContainer.Instance));
    }

    /// <summary>
    /// Extract the initializer expression from <c>object __v__ = &lt;code&gt;;</c>.
    /// </summary>
    private static J ExtractExpression(ClassDeclaration classDecl)
    {
        // Find the scaffold field specifically: object __v__ = <code>;
        // Must skip preamble fields (typed capture declarations like "int __plh_x__;")
        foreach (var padded in classDecl.Body.Statements)
        {
            if (padded.Element is VariableDeclarations varDecl)
            {
                var namedVar = varDecl.Variables.FirstOrDefault()?.Element;
                if (namedVar?.Name.SimpleName == "__v__")
                {
                    var initializer = namedVar.Initializer;
                    if (initializer == null)
                        throw new InvalidOperationException("Template scaffold field __v__ has no initializer");
                    return StripPrefix(initializer.Element);
                }
            }
        }

        throw new InvalidOperationException("Template scaffold did not produce the __v__ field declaration");
    }

    /// <summary>
    /// Extract class body members from <c>class __T__ { &lt;code&gt; }</c>,
    /// filtering out preamble fields (typed capture declarations).
    /// Returns a single member if there is one, or the body block if there are multiple.
    /// </summary>
    private static J ExtractClassMember(ClassDeclaration classDecl)
    {
        var members = classDecl.Body.Statements
            .Where(s => !IsPreambleField(s.Element))
            .ToList();

        if (members.Count == 0)
            throw new InvalidOperationException("Template code did not produce any class members");

        if (members.Count == 1)
            return StripPrefix(members[0].Element);

        // Multiple members: return the class body with preamble fields removed
        return classDecl.Body.WithStatements(members);
    }

    /// <summary>
    /// Extract the Annotation from <c>class __T__ { [&lt;code&gt;] void __M__() {} }</c>.
    /// The parser wraps the annotated method in <see cref="AnnotatedStatement"/>.
    /// </summary>
    private static J ExtractAttribute(ClassDeclaration classDecl)
    {
        // Find the AnnotatedStatement wrapping __M__
        foreach (var padded in classDecl.Body.Statements)
        {
            if (padded.Element is AnnotatedStatement annotated)
            {
                if (annotated.AttributeLists.Count == 0)
                    throw new InvalidOperationException(
                        "Template scaffold produced an annotated method with no attribute lists");

                var attrList = annotated.AttributeLists[0];
                if (attrList.Attributes.Count == 0)
                    throw new InvalidOperationException(
                        "Template scaffold produced an attribute list with no attributes");

                return StripPrefix(attrList.Attributes[0].Element);
            }
        }

        throw new InvalidOperationException(
            "Template scaffold did not produce an annotated method. " +
            "Ensure the attribute syntax is valid C# (e.g., \"Test\" not \"[Test]\").");
    }

    /// <summary>
    /// Check if a statement is a preamble field (typed capture declaration with placeholder name).
    /// </summary>
    private static bool IsPreambleField(Statement stmt)
    {
        if (stmt is VariableDeclarations varDecl)
        {
            var name = varDecl.Variables.FirstOrDefault()?.Element.Name;
            if (name != null && Placeholder.FromPlaceholder(name.SimpleName) != null)
                return true;
        }
        return false;
    }

    private static T? FindFirst<T>(IList<Statement> statements) where T : Statement
    {
        foreach (var stmt in statements)
        {
            if (stmt is T t) return t;
        }
        return default;
    }

    private static T? FindFirst<T>(IList<JRightPadded<Statement>> statements) where T : Statement
    {
        foreach (var padded in statements)
        {
            if (padded.Element is T t) return t;
        }
        return default;
    }

    /// <summary>
    /// Strip the scaffold-induced prefix from the extracted node,
    /// replacing it with an empty prefix.
    /// </summary>
    private static J StripPrefix(J node)
    {
        // ExpressionStatement delegates prefix to its inner expression
        if (node is ExpressionStatement es)
            return es.WithExpression((Expression)StripPrefix(es.Expression));

        return J.SetPrefix(node, Space.Empty);
    }

    /// <summary>
    /// Apply placeholder substitutions, replacing placeholder identifiers
    /// with the corresponding captured AST nodes.
    /// </summary>
    internal static J ApplySubstitutions(J tree, MatchResult values)
    {
        return ApplySubstitutions(tree, values, new HashSet<string>());
    }

    private static J ApplySubstitutions(J tree, MatchResult values, IReadOnlySet<string> ownPrefix, IReadOnlySet<string>? typed = null)
    {
        var visitor = new SubstitutionVisitor(values, ownPrefix, typed);
        visitor.Cursor = new Cursor(null, Cursor.ROOT_VALUE);
        return visitor.VisitNonNull(tree, 0);
    }

    /// <summary>Parse the template without captured values, but with the types it was given.</summary>
    internal static J ParseWithTypes(string code, IReadOnlyDictionary<string, object> captures,
        IReadOnlyList<string> usings, IReadOnlyList<string> context,
        IReadOnlyDictionary<string, string> dependencies, ScaffoldKind? scaffoldKind) =>
        captures.Values.Any(c => c is Capture<NameTree> { JavaType: not null } or Capture<Expression> { JavaType: not null })
            ? ParseForValues(code, captures, usings, context, dependencies, scaffoldKind, new MatchResult([]), tree => tree)
            : Parse(code, captures, usings, context, dependencies, scaffoldKind);

    /// <summary>
    /// Parse the template for the captured values and substitute them, so that Roslyn binds what the result calls and
    /// the types of its operators. The placeholder of an expression is declared with the type of its value, and that of a
    /// type is an alias of the captured type. A variadic capture has one placeholder per element. The name of a member
    /// stands in the code itself. What only binds as code, a lambda or a call that returns nothing, has a
    /// <see cref="StandInRemover">stand-in</see> for its placeholder.
    /// <paramref name="resolveNames"/> sees the tree before the substitution.
    /// </summary>
    internal static J ParseForValues(string code, IReadOnlyDictionary<string, object> captures,
        IReadOnlyList<string> usings, IReadOnlyList<string> context,
        IReadOnlyDictionary<string, string> dependencies, ScaffoldKind? scaffoldKind, MatchResult values,
        Func<J, J> resolveNames)
    {
        var typedCaptures = new Dictionary<string, object>(captures, StringComparer.Ordinal);
        var typedValues = new Dictionary<string, object>(values.AsDict(), StringComparer.Ordinal);
        var ownPrefix = new HashSet<string>(StringComparer.Ordinal);
        var aliases = new List<string>();
        // The placeholders that have the type of their value
        var typed = new HashSet<string>(StringComparer.Ordinal);
        var standIns = new HashSet<string>(StringComparer.Ordinal);
        var types = new ScaffoldTypes(dependencies);

        var written = new Dictionary<string, object>(StringComparer.Ordinal);

        foreach (var (name, untyped) in captures)
        {
            var capture = untyped;
            if (capture is Capture<NameTree> { Written: { } typeTree } raw)
            {
                written[name] = typeTree;
                if (types.NameOf(raw.JavaType) is { } rawName)
                    aliases.Add($"using {Placeholder.ToPlaceholder(name)} = {rawName};");
                continue;
            }
            if (capture is Capture<Expression> { JavaType: { } declaredType } withType)
            {
                capture = typedCaptures[name] = new Capture<Expression>(name, types.NameOf(declaredType),
                    constraint: withType.Constraint, variadic: withType.Variadic);
            }
            if (!values.Has(name))
                continue;

            if (capture is Capture<Expression> { IsVariadic: true, Kind: CaptureKind.Expression } variadic)
            {
                var elements = values.GetList<Expression>(name);
                // An attribute that names an argument, as in [Test(Name = "x")], has no placeholder to stand for it, so
                // the substitution splices its arguments.
                if (scaffoldKind == ScaffoldKind.Attribute && elements.Any(e => e is Assignment or NamedExpression))
                    continue;

                typedCaptures.Remove(name);
                typedValues.Remove(name);
                var placeholders = new List<string>(elements.Count);
                for (var i = 0; i < elements.Count; i++)
                {
                    var elementName = $"{name}__{i}";
                    typedCaptures[elementName] = TypedAs(elements[i], elementName, variadic);
                    typedValues[elementName] = elements[i];
                    if (i > 0)
                        ownPrefix.Add(elementName);
                    placeholders.Add(LambdaStandIn(elements[i], elementName) ?? Placeholder.ToPlaceholder(elementName));
                }

                var placeholder = Regex.Escape(Placeholder.ToPlaceholder(name));
                if (scaffoldKind == ScaffoldKind.Attribute && placeholders.Count == 0)
                    code = Regex.Replace(code, $@"\(\s*{placeholder}\s*\)", "");
                code = placeholders.Count == 0
                    ? Regex.Replace(code, $@"\s*,\s*{placeholder}|{placeholder}\s*,\s*|{placeholder}", "")
                    : code.Replace(Placeholder.ToPlaceholder(name), string.Join(", ", placeholders), StringComparison.Ordinal);
            }
            else if (capture is Capture<Expression> { IsVariadic: false, Kind: CaptureKind.Expression } single &&
                     values.Get<J>(name) is Expression value)
            {
                var placeholder = Placeholder.ToPlaceholder(name);
                typedCaptures[name] = TypedAs(value, name, single);
                if (LambdaStandIn(value, name) is { } lambda)
                {
                    code = code.Replace(placeholder, lambda, StringComparison.Ordinal);
                }
                else if (TypeUtils.GetType(value) is JavaType.Primitive { Kind: JavaType.PrimitiveKind.Void } &&
                         Regex.Replace(code, $@"(?<==>\s*){Regex.Escape(placeholder)}", placeholder + "()") is var called && called != code)
                {
                    code = called;
                    CallsItsPlaceholder(name, "global::System.Action");
                }
            }
            else if (capture is Capture<Identifier> { IsVariadic: false } && values.Get<J>(name) is Identifier member &&
                     !Cs.HasDirective(member.Prefix))
            {
                var spelled = new CSharpPrinter<int>().Print(member.WithPrefix(new Space("", member.Prefix.Comments)));
                code = Regex.Replace(code, $@"(?<=\.\s*){Regex.Escape(Placeholder.ToPlaceholder(name))}", spelled.Replace("$", "$$"));
            }
            else if (capture is Capture<NameTree> { Kind: CaptureKind.Type } && values.Get<J>(name) is NameTree type &&
                     types.NameOf(type.Type) is { } typeName)
            {
                aliases.Add($"using {Placeholder.ToPlaceholder(name)} = {typeName};");
            }
        }

        var tree = types.WithoutStandIns(
            Parse(code, typedCaptures, [..usings, ..aliases], [..context, ..types.Declarations], dependencies, scaffoldKind));
        if (standIns.Count > 0)
            tree = new StandInRemover(standIns).VisitNonNull(tree, 0);
        if (written.Count > 0)
            tree = ApplySubstitutions(tree, new MatchResult(written));
        return ApplySubstitutions(resolveNames(tree), values.WithCaptures(typedValues), ownPrefix, typed);

        // The type of the value decides over the declared one, since the overload is chosen by what is printed
        Capture<Expression> TypedAs(Expression value, string name, Capture<Expression> declared)
        {
            var valueType = TypeUtils.GetType(value);
            // A stand-in knows less than a declared type, which has members and may be what a migration turns the type
            // into. An unbounded type parameter has neither.
            var isDeclared = declared.Type != null && declared.TypeParameters?.Contains(declared.Type) != true;
            var type = isDeclared && types.NeedsStandIn(valueType) ? null : types.NameOf(valueType);
            if (type != null)
                typed.Add(name);
            return new(name, type ?? types.DeclaredNameOf(declared, valueType), declared.TypeParameters);
        }

        string? LambdaStandIn(Expression value, string name)
        {
            if (SourceLambda(value, Placeholder.ToPlaceholder(name), types) is not { } lambda)
                return null;
            CallsItsPlaceholder(name, lambda.Called);
            return lambda.Code;
        }

        void CallsItsPlaceholder(string name, string type)
        {
            typedCaptures[name] = new Capture<Expression>(name, type);
            typed.Add(name);
            standIns.Add(name);
        }
    }

    /// <summary>
    /// A lambda that binds as <paramref name="value"/> does, such as <c>((__p0) => __plh_x__())</c> for
    /// <c>i => i > 1</c>, and the type of the delegate it calls, which returns what the body of the value does. Null
    /// when <paramref name="value"/> isn't a lambda, or one whose parameters or result have no spelling in the scaffold.
    /// </summary>
    private static (string Code, string Called)? SourceLambda(Expression value, string placeholder, ScaffoldTypes scaffoldTypes)
    {
        var csLambda = value as CsLambda;
        if ((csLambda?.LambdaExpression ?? value as Lambda) is not { } lambda || csLambda?.ReturnType != null)
            return null;
        // An anonymous method without a parameter list converts to a delegate with any parameters
        if (!lambda.Params.Parenthesized && lambda.Markers.FindFirst<AnonymousMethod>() != null)
            return null;

        var parameters = new List<string>();
        foreach (var parameter in lambda.Params.Elements)
        {
            switch (parameter.Element is AnnotatedStatement annotated ? annotated.Statement : parameter.Element)
            {
                case Empty:
                    break;
                case Identifier:
                case VariableDeclarations { Modifiers.Count: 0, TypeExpression: null }:
                    parameters.Add($"__p{parameters.Count}");
                    break;
                case VariableDeclarations { Modifiers.Count: 0, Variables: [{ Element: { Initializer: null } variable }] }
                    when scaffoldTypes.NameOf(variable.Name.Type) is { } type:
                    parameters.Add($"{type} __p{parameters.Count}");
                    break;
                default:
                    return null;
            }
        }

        if (Called() is not { } called)
            return null;
        var throws = called.Throws ? "throw " : "";
        var async = csLambda?.Modifiers.Any(m => m.Type == Modifier.ModifierType.Async) == true ? "async " : "";
        return ($"({async}({string.Join(", ", parameters)}) => {throws}{placeholder}())", called.Type);

        (string Type, bool Throws)? Called()
        {
            const string action = "global::System.Action";
            const string throws = "global::System.Func<global::System.Exception>";
            if (lambda.Body is StatementExpression { Statement: Throw })
                return (throws, true);
            if (lambda.Body is Expression expression)
                return Returning(TypeUtils.GetType(expression)) is { } returning ? (returning, false) : null;
            if (lambda.Body is not Block block)
                return null;

            var returned = new List<Expression>();
            new ReturnedValues().Visit(block, returned);
            if (returned.Count == 0)
                return block.Statements is [.., { Element: Throw }] ? (throws, true) : (action, false);
            var types = returned.Select(e => Returning(TypeUtils.GetType(e))).Distinct().ToList();
            return types is [{ } only] ? (only, false) : null;
        }

        string? Returning(JavaType? type) =>
            type is JavaType.Primitive { Kind: JavaType.PrimitiveKind.Void } ? "global::System.Action"
            : scaffoldTypes.NameOf(type) is { } name ? $"global::System.Func<{name}>"
            : null;
    }

    /// <summary>
    /// Collects the values a lambda's body returns, without those of the functions in it.
    /// </summary>
    private sealed class ReturnedValues : CSharpVisitor<List<Expression>>
    {
        public override J VisitReturn(Return ret, List<Expression> returned)
        {
            if (ret.Expression != null)
                returned.Add(ret.Expression);
            return ret;
        }

        public override J VisitLambda(Lambda lambda, List<Expression> returned) => lambda;

        public override J VisitMethodDeclaration(MethodDeclaration method, List<Expression> returned) => method;
    }

    /// <summary>
    /// Puts the placeholder back where the parsed code has a stand-in for it: a parenthesized lambda whose body calls
    /// the placeholder, or that call alone. The placeholder has the type the lambda converts to.
    /// </summary>
    private sealed class StandInRemover(IReadOnlySet<string> names) : CSharpVisitor<int>
    {
        public override J VisitParentheses(Parentheses<Expression> parens, int p)
        {
            var lambda = parens.Tree.Element as Lambda ?? (parens.Tree.Element as CsLambda)?.LambdaExpression;
            var body = lambda?.Body is StatementExpression { Statement: Throw thrown } ? thrown.Exception : lambda?.Body;
            return Called(body) is { } name
                ? name.WithType(lambda!.Type).WithPrefix(parens.Prefix).WithMarkers(parens.Markers)
                : base.VisitParentheses(parens, p);
        }

        public override J VisitMethodInvocation(MethodInvocation call, int p) =>
            Called(call) is { } name ? name.WithPrefix(call.Prefix) : base.VisitMethodInvocation(call, p);

        private Identifier? Called(J? body) =>
            body is MethodInvocation { Select: null } call &&
            Placeholder.FromPlaceholder(call.Name.SimpleName) is { } name && names.Contains(name)
                ? call.Name
                : null;
    }

    /// <summary>
    /// Give the members a template declares, and its uses of <c>this</c>, the class the template is applied in, where
    /// the parser has the class of the scaffold.
    /// </summary>
    internal static J DeclareIn(J tree, JavaType.FullyQualified? enclosing) =>
        enclosing == null ? tree : new ScaffoldClassReplacer(enclosing).VisitNonNull(tree, 0);

    private sealed class ScaffoldClassReplacer(JavaType.FullyQualified enclosing) : CSharpVisitor<int>
    {
        // Nodes that share a type share its replacement
        private readonly Dictionary<JavaType, JavaType> _replaced = new(ReferenceEqualityComparer.Instance);

        public override JavaType? VisitType(JavaType? type, int p)
        {
            if (type == null)
                return null;
            if (_replaced.TryGetValue(type, out var replaced))
                return replaced;
            return _replaced[type] = type switch
            {
                JavaType.FullyQualified declaring when IsScaffoldClass(declaring) => enclosing,
                JavaType.Method { DeclaringType: { } declaring } method when IsScaffoldClass(declaring) =>
                    method.WithDeclaringType(enclosing).WithReturnType(VisitType(method.ReturnType, p)),
                JavaType.Variable { Owner: { } owner } variable when VisitType(owner, p) is { } newOwner && newOwner != owner =>
                    variable.WithOwner(newOwner).WithType(VisitType(variable.Type, p)),
                _ => type
            };
        }

        /// <summary>
        /// Whether a type is the scaffold's class, or the class in it that stands for the enclosing one: a template
        /// declares <c>class C(int value) { }</c> to make a primary constructor for <c>C</c>, and a class can't have a
        /// member of its own name.
        /// </summary>
        private bool IsScaffoldClass(JavaType.FullyQualified type)
        {
            var name = TypeUtils.GetFullyQualifiedName(type)?.Split('`')[0];
            return name == ScaffoldClassName ||
                   name == ScaffoldClassName + "$" + TypeUtils.GetFullyQualifiedName(enclosing)?.Split('`')[0].Split('.', '$')[^1];
        }
    }

    /// <summary>
    /// Spells the types of captured values for a scaffold, with a stand-in for each type its references don't define:
    /// a class of the file, a generic one with its type arguments, such as <c>Box&lt;int></c>, and a type parameter.
    /// </summary>
    private sealed class ScaffoldTypes(IReadOnlyDictionary<string, string> dependencies)
    {
        private const string StandInPrefix = "__Own";
        // The supertypes of a generic type can go on without end, as in Node<T> : IEnumerable<Node<Node<T>>>
        private const int MaxStandIns = 32;
        private const int MaxSupertypes = 256;

        private readonly List<JavaType> _standIns = [];
        private readonly List<string> _declarations = [];

        /// <summary>
        /// The declarations of the stand-ins. They are numbered rather than named after the types they stand for, so that
        /// types of one shape, such as all enums, share a parsed template.
        /// </summary>
        internal IReadOnlyList<string> Declarations => _declarations;

        /// <summary>
        /// The C# spelling of <paramref name="type"/>, or null when it has none in the scaffold, as for an anonymous
        /// type or the <c>null</c> literal.
        /// </summary>
        internal string? NameOf(JavaType? type) => type switch
        {
            JavaType.Primitive primitive => primitive.Kind switch
            {
                JavaType.PrimitiveKind.Boolean => "bool",
                JavaType.PrimitiveKind.Byte => "byte",
                JavaType.PrimitiveKind.Char => "char",
                JavaType.PrimitiveKind.Double => "double",
                JavaType.PrimitiveKind.Float => "float",
                JavaType.PrimitiveKind.Int => "int",
                JavaType.PrimitiveKind.Long => "long",
                JavaType.PrimitiveKind.Short => "short",
                JavaType.PrimitiveKind.String => "string",
                _ => null
            },
            // T? of a struct T
            JavaType.Parameterized { Type: JavaType.Class { FullyQualifiedName: "System.Nullable`1" }, TypeParameters: [JavaType.GenericTypeVariable variable] } =>
                $"global::System.Nullable<{NameOfStandIn(variable, "struct", null, variable.Bounds)}>",
            // A class nested in a generic one has no arguments of its own
            JavaType.Parameterized { Type: JavaType.Class generic, TypeParameters: { } arguments } parameterized =>
                IsDefined(generic) ? NameOfGeneric(generic.FullyQualifiedName, arguments) : NameOfStandIn(parameterized, generic),
            JavaType.Class cls when !cls.FullyQualifiedName.Contains('`') =>
                NameOfDefined(cls.FullyQualifiedName) ?? NameOfStandIn(cls, cls),
            JavaType.Class cls when !IsDefined(cls) => NameOfStandIn(cls, cls),
            JavaType.GenericTypeVariable variable => NameOfStandIn(variable, "class", null, variable.Bounds),
            JavaType.Array { ElemType: var element } => NameOf(element) is { } name ? name + "[]" : null,
            _ => null
        };

        internal bool NeedsStandIn(JavaType? type) => type switch
        {
            JavaType.GenericTypeVariable => true,
            JavaType.Parameterized { Type: JavaType.Class generic } => !IsDefined(generic),
            JavaType.Class cls => !IsDefined(cls),
            _ => false
        };

        private bool IsDefined(JavaType.Class cls) =>
            DependencyWorkspace.DefinesType(cls.FullyQualifiedName.Replace('$', '+'), dependencies);

        /// <summary>
        /// Give <paramref name="tree"/>, which was parsed with the stand-ins, the types they stand for.
        /// </summary>
        internal J WithoutStandIns(J tree) =>
            _standIns.Count == 0 ? tree : new StandInTypeReplacer(name =>
                name.StartsWith(StandInPrefix, StringComparison.Ordinal) && int.TryParse(name.AsSpan(StandInPrefix.Length), out var i)
                    ? _standIns[i]
                    : null).VisitNonNull(tree, 0);

        private string? NameOfGeneric(string fullyQualifiedName, IList<JavaType> arguments)
        {
            var tick = fullyQualifiedName.LastIndexOf('`');
            if (tick < 0 || fullyQualifiedName.IndexOf('`') != tick ||
                !int.TryParse(fullyQualifiedName[(tick + 1)..], out var arity) || arity != arguments.Count ||
                NameOfDefined(fullyQualifiedName) is not { } generic)
            {
                return null;
            }

            var spelled = new List<string>(arguments.Count);
            foreach (var argument in arguments)
            {
                if (NameOf(argument) is not { } name)
                    return null;
                spelled.Add(name);
            }

            return $"{generic}<{string.Join(", ", spelled)}>";
        }

        /// <summary>
        /// The <c>global::</c> spelling of a class named as <see cref="CSharpTypeMapping"/> names it, nested types after
        /// <c>$</c> and a generic's arity after a backtick, which the spelling leaves out. Null when the references
        /// don't define it.
        /// </summary>
        private string? NameOfDefined(string fullyQualifiedName)
        {
            var tick = fullyQualifiedName.IndexOf('`');
            var segments = (tick < 0 ? fullyQualifiedName : fullyQualifiedName[..tick]).Split('.', '$');
            return segments.All(Microsoft.CodeAnalysis.CSharp.SyntaxFacts.IsValidIdentifier) &&
                   DependencyWorkspace.DefinesType(fullyQualifiedName.Replace('$', '+'), dependencies)
                ? "global::" + string.Join('.', segments)
                : null;
        }

        /// <summary>
        /// A stand-in has the kind of the class, what it derives from and its equality operators. A use of any other
        /// member of it has no type.
        /// </summary>
        private string? NameOfStandIn(JavaType.FullyQualified type, JavaType.Class cls)
        {
            // An anonymous type has no name, and a shallow class doesn't say what it derives from
            if (cls is JavaType.ShallowClass || !cls.FullyQualifiedName.Split('.', '$').All(segment =>
                    Microsoft.CodeAnalysis.CSharp.SyntaxFacts.IsValidIdentifier(segment.Split('`')[0])))
                return null;

            var keyword = cls.ClassKind switch
            {
                JavaType.FullyQualified.FullyQualifiedKind.Enum => "enum",
                JavaType.FullyQualified.FullyQualifiedKind.Interface => "interface",
                JavaType.FullyQualified.FullyQualifiedKind.Value => "struct",
                JavaType.FullyQualified.FullyQualifiedKind.Record => "record",
                _ => "class"
            };
            return NameOfStandIn(type, keyword, cls, keyword == "enum" ? [] : Supertypes(type, withClass: keyword is "class" or "record"));
        }

        private static IEnumerable<JavaType?> Supertypes(JavaType? type, bool withClass = true)
        {
            if (type is JavaType.GenericTypeVariable variable)
                return variable.Bounds ?? [];
            if ((type is JavaType.Parameterized parameterized ? parameterized.Type : type) is not JavaType.Class cls)
                return [];
            var supertypes = new JavaType?[] { withClass ? cls.Supertype : null }.Concat(cls.Interfaces ?? []);
            return type is JavaType.Parameterized { TypeParameters: { } arguments }
                ? supertypes.Select(t => WithArguments(t, cls.TypeParameters ?? [], arguments))
                : supertypes;
        }

        /// <summary>
        /// The declared type of a capture with the type arguments that <paramref name="type"/>, the type of its value,
        /// has for its type parameters: <c>Box&lt;int></c> for a <c>Box&lt;E></c> that captures a <c>Box&lt;int></c>.
        /// </summary>
        internal string? DeclaredNameOf(Capture<Expression> declared, JavaType? type)
        {
            if (declared.Type == null || declared.TypeParameters is not { Count: > 0 } parameters)
                return declared.Type;
            var names = parameters.Select(p => p.Split(':')[0].Trim()).ToHashSet();
            var bound = new Dictionary<string, string>();
            var syntax = Microsoft.CodeAnalysis.CSharp.SyntaxFactory.ParseTypeName(declared.Type);
            Bind(syntax, type);
            return syntax.ReplaceNodes(
                syntax.DescendantNodesAndSelf().OfType<IdentifierNameSyntax>().Where(n => bound.ContainsKey(n.Identifier.Text)),
                (name, _) => Microsoft.CodeAnalysis.CSharp.SyntaxFactory.ParseTypeName(bound[name.Identifier.Text])).ToString();

            void Bind(TypeSyntax part, JavaType? actual)
            {
                switch (part)
                {
                    case IdentifierNameSyntax { Identifier.Text: var name } when names.Contains(name) && NameOf(actual) is { } spelled:
                        bound.TryAdd(name, spelled);
                        break;
                    case ArrayTypeSyntax { RankSpecifiers.Count: 1 } array when actual is JavaType.Array { ElemType: var element }:
                        Bind(array.ElementType, element);
                        break;
                    case QualifiedNameSyntax qualified:
                        Bind(qualified.Right, actual);
                        break;
                    case GenericNameSyntax generic when ArgumentsOf(actual, generic) is { } arguments:
                        foreach (var (argument, actualArgument) in generic.TypeArgumentList.Arguments.Zip(arguments))
                            Bind(argument, actualArgument);
                        break;
                }
            }
        }

        /// <summary>The type arguments <paramref name="type"/> or the nearest of its supertypes has for a generic type.</summary>
        private static IList<JavaType>? ArgumentsOf(JavaType? type, GenericNameSyntax generic)
        {
            var simpleName = generic.Identifier.Text + "`" + generic.Arity;
            var queue = new Queue<JavaType?>([type]);
            for (var visited = 0; visited < MaxSupertypes && queue.TryDequeue(out var next); visited++)
            {
                if (next is JavaType.Parameterized { Type: { } definition, TypeParameters: { } arguments } &&
                    arguments.Count == generic.Arity && TypeUtils.GetFullyQualifiedName(definition)?.Split('.', '$')[^1] == simpleName)
                    return arguments;
                foreach (var supertype in Supertypes(next))
                    queue.Enqueue(supertype);
            }
            return null;
        }

        private string NameOfStandIn(JavaType type, string keyword, JavaType.Class? cls, IEnumerable<JavaType?>? supertypes)
        {
            var index = _standIns.FindIndex(known => IsSame(known, type));
            if (index >= 0)
            {
                // A T? says what T alone doesn't
                if (keyword == "struct" && _declarations[index].StartsWith("class ", StringComparison.Ordinal))
                    _declarations[index] = keyword + _declarations[index]["class".Length..];
                return $"global::{StandInPrefix}{index}";
            }

            // Known by its name before its supertypes are spelled, which may name it, as in Money : IEquatable<Money>
            index = _standIns.Count;
            _standIns.Add(type);
            _declarations.Add("");
            var name = StandInPrefix + index;
            var spelled = index > MaxStandIns ? [] : (supertypes ?? []).Select(NameOf).OfType<string>().Where(n => n != "global::System.Object").ToList();
            var equality = keyword is "class" or "struct" && cls?.Methods?.Any(m => m.Name == "op_Equality") == true
                ? $"public static bool operator ==({name} a, {name} b) => true; public static bool operator !=({name} a, {name} b) => true; "
                : "";
            _declarations[index] = $"{keyword} {name}{(spelled.Count > 0 ? " : " + string.Join(", ", spelled) : "")} {{ {equality}}}";
            return $"global::{name}";
        }

        /// <summary>
        /// A type in the declaration of a generic class as a use of the class with <paramref name="arguments"/> has it.
        /// The class names itself without arguments there.
        /// </summary>
        private static JavaType? WithArguments(JavaType? type, IList<JavaType> parameters, IList<JavaType> arguments)
        {
            return type switch
            {
                JavaType.GenericTypeVariable variable when parameters.ToList().FindIndex(p => IsSame(p, variable)) is >= 0 and var i && i < arguments.Count => arguments[i],
                JavaType.Parameterized { TypeParameters: { } inner } p => new JavaType.Parameterized(p.Type, All(inner)),
                JavaType.Class { TypeParameters: { Count: > 0 } own } cls => new JavaType.Parameterized(cls, All(own)),
                JavaType.Array array => new JavaType.Array(WithArguments(array.ElemType, parameters, arguments), array.Annotations),
                _ => type
            };

            List<JavaType> All(IList<JavaType> types) => types.Select(t => WithArguments(t, parameters, arguments)!).ToList();
        }

        private static bool IsSame(JavaType? a, JavaType? b) => (a, b) switch
        {
            _ when ReferenceEquals(a, b) => true,
            (JavaType.Class x, JavaType.Class y) => x.FullyQualifiedName == y.FullyQualifiedName,
            (JavaType.Parameterized x, JavaType.Parameterized y) => IsSame(x.Type, y.Type) &&
                x.TypeParameters is { } xs && y.TypeParameters is { } ys && xs.Count == ys.Count && xs.Zip(ys).All(t => IsSame(t.First, t.Second)),
            (JavaType.Array x, JavaType.Array y) => IsSame(x.ElemType, y.ElemType),
            (JavaType.GenericTypeVariable x, JavaType.GenericTypeVariable y) => x.Name == y.Name,
            (JavaType.Primitive x, JavaType.Primitive y) => x.Kind == y.Kind,
            _ => false
        };
    }

    private sealed class StandInTypeReplacer(Func<string, JavaType?> replacement) : CSharpVisitor<int>
    {
        // Nodes that share a type share its replacement
        private readonly Dictionary<JavaType, JavaType> _replaced = new(ReferenceEqualityComparer.Instance);

        public override JavaType? VisitType(JavaType? type, int p)
        {
            if (type == null)
                return null;
            if (_replaced.TryGetValue(type, out var replaced))
                return replaced;
            return _replaced[type] = type switch
            {
                JavaType.Class cls => replacement(cls.FullyQualifiedName) ?? type,
                JavaType.Parameterized { TypeParameters: { } arguments } parameterized when Replaced(arguments) is { } newArguments =>
                    new JavaType.Parameterized(parameterized.Type, newArguments),
                JavaType.Array array when VisitType(array.ElemType, p) is { } element && element != array.ElemType =>
                    new JavaType.Array(element, array.Annotations),
                JavaType.Method method => method
                    .WithDeclaringType((JavaType.FullyQualified?)VisitType(method.DeclaringType, p))
                    .WithReturnType(VisitType(method.ReturnType, p))
                    .WithParameterTypes(method.ParameterTypes is { } types ? Replaced(types) ?? types : null),
                JavaType.Variable variable => variable
                    .WithOwner(VisitType(variable.Owner, p))
                    .WithType(VisitType(variable.Type, p)),
                _ => type
            };

            List<JavaType>? Replaced(IList<JavaType> types)
            {
                var visited = types.Select(t => VisitType(t, p)!).ToList();
                return visited.SequenceEqual(types) ? null : visited;
            }
        }

        public override Marker VisitMarker(Marker marker, int p) =>
            marker is CalledMethod called ? called.WithMethodType((JavaType.Method?)VisitType(called.MethodType, p)) : base.VisitMarker(marker, p);
    }

    /// <summary>
    /// Copy of <paramref name="tree"/> in which an id survives only at the first node carrying it, and only if it
    /// names a node of <paramref name="replaced"/>, the subtree the result takes the place of. The parsed template
    /// is shared by every application, and a capture spliced into two slots would put one id in two places.
    /// </summary>
    internal static J RetainIds(J tree, J? replaced)
    {
        var retainable = new HashSet<Guid>();
        if (replaced != null)
            new IdCollector(retainable).Visit(replaced, 0);
        return new IdRetainer(retainable).VisitNonNull(tree, 0);
    }

    private sealed class IdCollector(HashSet<Guid> ids) : CSharpVisitor<int>
    {
        public override J? PostVisit(J tree, int p)
        {
            ids.Add(tree.Id);
            return tree;
        }
    }

    private sealed class IdRetainer(HashSet<Guid> retainable) : CSharpVisitor<int>
    {
        private readonly HashSet<Guid> _seen = [];

        public override J? PostVisit(J tree, int p) =>
            retainable.Contains(tree.Id) && _seen.Add(tree.Id) ? tree : J.SetId(tree, Tree.RandomId());
    }

    /// <summary>
    /// Apply coordinate-based insertion, preserving the original node's prefix.
    /// </summary>
    internal static J ApplyCoordinates(J tree, Cursor cursor, CSharpCoordinates coords)
    {
        return coords.Mode switch
        {
            CoordinateMode.Replace => PreservePrefix(tree, coords.Tree),
            // Before/After modes require more complex tree surgery
            // that depends on the parent context. For now, just return the tree.
            _ => tree
        };
    }

    /// <summary>
    /// Transfer the prefix from the original node to the replacement node.
    /// </summary>
    private static J PreservePrefix(J replacement, J original)
    {
        return J.SetPrefix(replacement, original.Prefix);
    }

    private static string BuildCacheKey(string code, ScaffoldPreamble preamble,
        IReadOnlyList<string> usings, IReadOnlyList<string> context,
        IReadOnlyDictionary<string, string> dependencies, ScaffoldKind? scaffoldKind = null)
    {
        var sb = new System.Text.StringBuilder();
        if (scaffoldKind != null)
        {
            sb.Append("scaffold:");
            sb.Append(scaffoldKind);
            sb.Append('|');
        }
        sb.Append("code:");
        sb.Append(code);

        if (preamble.Fields.Count > 0)
        {
            sb.Append("|preamble:");
            sb.Append(string.Join(",", preamble.Fields));
        }

        if (preamble.TypeParameterNames.Count > 0)
        {
            sb.Append("|typeParams:");
            sb.Append(string.Join(",", preamble.TypeParameterNames));
        }

        if (preamble.WhereClauses.Count > 0)
        {
            sb.Append("|where:");
            sb.Append(string.Join(",", preamble.WhereClauses));
        }

        if (usings.Count > 0)
        {
            sb.Append("|usings:");
            sb.Append(string.Join(",", usings));
        }
        if (context.Count > 0)
        {
            sb.Append("|context:");
            sb.Append(string.Join(",", context));
        }
        if (dependencies.Count > 0)
        {
            sb.Append("|deps:");
            sb.Append(string.Join(",", dependencies.OrderBy(d => d.Key)
                .Select(d => $"{d.Key}={d.Value}")));
        }
        return sb.ToString();
    }
}

/// <summary>
/// Visitor that replaces placeholder identifiers with captured AST nodes.
/// </summary>
internal class SubstitutionVisitor : CSharpVisitor<int>
{
    private readonly MatchResult _values;
    private readonly IReadOnlySet<string> _ownPrefix;
    private readonly IReadOnlySet<string>? _typed;

    /// <param name="ownPrefix">Captures that keep their own prefix rather than the placeholder's: the elements
    /// after the first of a variadic capture, so that they stay where they were in the matched list.</param>
    /// <param name="typed">Captures whose placeholder was parsed with the type of the captured value, so that it has
    /// the conversions of the value in the slot.</param>
    public SubstitutionVisitor(MatchResult values, IReadOnlySet<string> ownPrefix, IReadOnlySet<string>? typed = null)
    {
        _typed = typed;
        _values = values;
        _ownPrefix = ownPrefix;
    }

    public override J VisitIdentifier(Identifier identifier, int p)
    {
        var captureName = Placeholder.FromPlaceholder(identifier.SimpleName);
        if (captureName != null && _values.Has(captureName))
        {
            var captured = _values.Get<J>(captureName);
            if (captured != null)
            {
                if (_typed?.Contains(captureName) == true && captured is Expression value)
                    captured = InSlotOf(identifier, value);
                if (_ownPrefix.Contains(captureName))
                    return captured;
                return J.SetPrefix(captured, PrefixOf(captured, identifier));
            }
        }
        return base.VisitIdentifier(identifier, p);
    }

    /// <summary>
    /// A captured value as what the slot of its placeholder converts it to: a lambda has the delegate type of the
    /// slot, and another value the conversion operator the slot calls.
    /// </summary>
    private static Expression InSlotOf(Identifier placeholder, Expression captured)
    {
        if (placeholder.Type is not (null or JavaType.Unknown) && !HasTypeVariable(placeholder.Type))
        {
            if (captured is Lambda lambda)
                return lambda.WithType(placeholder.Type);
            if (captured is CsLambda csLambda)
                return csLambda.WithLambdaExpression(csLambda.LambdaExpression.WithType(placeholder.Type));
        }

        var markers = captured.Markers.MarkerList.Where(m => !IsConversion(m, captured))
            .Concat(placeholder.Markers.MarkerList.OfType<CalledMethod>()).ToList();
        return markers.SequenceEqual(captured.Markers.MarkerList)
            ? captured
            : J.SetMarkers(captured, new Markers(captured.Markers.Id, markers));
    }

    /// <summary>
    /// Whether a type depends on a type parameter of the scaffold, which has one where a capture declares it. The
    /// captured lambda knows the type it stands for.
    /// </summary>
    private static bool HasTypeVariable(JavaType type) => type switch
    {
        JavaType.GenericTypeVariable => true,
        JavaType.Parameterized { TypeParameters: { } arguments } => arguments.Any(HasTypeVariable),
        JavaType.Array { ElemType: { } element } => HasTypeVariable(element),
        _ => false
    };

    /// <summary>
    /// Whether <paramref name="marker"/> is the conversion of <paramref name="value"/> to the type its slot needs. A
    /// cast also has the operator it calls itself, which doesn't take the type of the cast.
    /// </summary>
    private static bool IsConversion(Marker marker, Expression value) =>
        marker is CalledMethod { MethodType: { Name: "op_Implicit" or "op_Explicit" } method } &&
        (value is not TypeCast || method.ParameterTypes is [{ } parameter] && TypeUtils.IsAssignableTo(TypeUtils.GetType(value), parameter));

    /// <summary>
    /// The prefix of a captured node in the slot of its placeholder: the whitespace of the slot and the comments of
    /// both. A directive has to start its line, so a prefix that holds one is kept as it is.
    /// </summary>
    private static Space PrefixOf(J captured, Identifier placeholder)
    {
        var prefix = captured.Prefix;
        if (Cs.HasDirective(prefix))
            return prefix;
        return prefix.Comments.Count == 0
            ? placeholder.Prefix
            : new Space(placeholder.Prefix.Whitespace, [.. placeholder.Prefix.Comments, .. prefix.Comments]);
    }

    public override J VisitInstanceOf(InstanceOf instanceOf, int p)
    {
        var clazzIsPlaceholder = instanceOf.Clazz is Identifier clazzId &&
                                 Placeholder.FromPlaceholder(clazzId.SimpleName) != null;
        var result = base.VisitInstanceOf(instanceOf, p);

        // The parser reads `x is <name>` as a type test and `x is "abc"` or `x is int.MaxValue` as a constant pattern
        if (clazzIsPlaceholder && result is InstanceOf { Pattern: null, Clazz: Expression value } io &&
            (value is not TypeTree || value is FieldAccess { Target: var target } && IsKeywordQualified(target)))
        {
            return new IsPattern(io.Id, io.Prefix, io.Markers, io.Expression.Element,
                new JLeftPadded<Expression>(io.Expression.After,
                    new ConstantPattern(Tree.RandomId(), value.Prefix, Markers.Empty,
                        J.SetPrefix(value, Space.Empty))));
        }
        return result;
    }

    /// <summary>
    /// Whether a member access on <paramref name="target"/> starts with a keyword type, as <c>int.MaxValue</c> does.
    /// </summary>
    private static bool IsKeywordQualified(Expression target) =>
        target is Primitive || target is FieldAccess fa && IsKeywordQualified(fa.Target);

    public override J VisitAnnotation(Annotation annotation, int p)
    {
        annotation = (Annotation)base.VisitAnnotation(annotation, p);
        annotation = ExpandVariadicAnnotationArgs(annotation);
        return annotation;
    }

    public override J VisitMethodInvocation(MethodInvocation mi, int p)
    {
        // Check if the select is a capture placeholder BEFORE substitution
        var selectCaptureName = mi.Select?.Element is Identifier selectId
            ? Placeholder.FromPlaceholder(selectId.SimpleName)
            : null;

        mi = (MethodInvocation)base.VisitMethodInvocation(mi, p);

        // Substitute placeholder in method name position
        var namePlaceholder = Placeholder.FromPlaceholder(mi.Name.SimpleName);
        if (namePlaceholder != null && _values.Has(namePlaceholder))
        {
            var captured = _values.Get<Identifier>(namePlaceholder);
            if (captured != null)
            {
                mi = mi.WithName(captured.WithPrefix(PrefixOf(captured, mi.Name)));
            }
        }

        // Transfer NullSafe from matched tree when the capture was a null-conditional select
        if (selectCaptureName != null && mi.Markers.FindFirst<NullSafe>() == null)
        {
            var nullSafe = _values.GetNullSafe(selectCaptureName);
            if (nullSafe != null)
                mi = mi.WithMarkers(mi.Markers.Add(nullSafe));
        }

        // Substitute variadic placeholder in arguments
        mi = ExpandVariadicArgs(mi);

        return mi;
    }

    public override J VisitFieldAccess(FieldAccess fieldAccess, int p)
    {
        // Check if the target is a capture placeholder BEFORE substitution
        var targetCaptureName = fieldAccess.Target is Identifier targetId
            ? Placeholder.FromPlaceholder(targetId.SimpleName)
            : null;

        fieldAccess = (FieldAccess)base.VisitFieldAccess(fieldAccess, p);

        // Substitute placeholder in field name position
        var nameIdent = fieldAccess.Name.Element;
        var namePlaceholder = Placeholder.FromPlaceholder(nameIdent.SimpleName);
        if (namePlaceholder != null && _values.Has(namePlaceholder))
        {
            var captured = _values.Get<Identifier>(namePlaceholder);
            if (captured != null)
            {
                fieldAccess = fieldAccess.WithName(
                    fieldAccess.Name.WithElement(captured.WithPrefix(PrefixOf(captured, nameIdent))));
            }
        }

        // Transfer NullSafe from matched tree when the capture was a null-conditional target
        if (targetCaptureName != null && fieldAccess.Markers.FindFirst<NullSafe>() == null)
        {
            var nullSafe = _values.GetNullSafe(targetCaptureName);
            if (nullSafe != null)
                fieldAccess = fieldAccess.WithMarkers(fieldAccess.Markers.Add(nullSafe));
        }

        return fieldAccess;
    }

    public override J VisitArrayAccess(ArrayAccess arrayAccess, int p)
    {
        // Check if the indexed expression is a capture placeholder BEFORE substitution
        var indexedCaptureName = arrayAccess.Indexed is Identifier indexedId
            ? Placeholder.FromPlaceholder(indexedId.SimpleName)
            : null;

        arrayAccess = (ArrayAccess)base.VisitArrayAccess(arrayAccess, p);

        // Transfer NullSafe from matched tree when the capture was a null-conditional indexed expr
        if (indexedCaptureName != null && arrayAccess.Markers.FindFirst<NullSafe>() == null)
        {
            var nullSafe = _values.GetNullSafe(indexedCaptureName);
            if (nullSafe != null)
                arrayAccess = arrayAccess.WithMarkers(arrayAccess.Markers.Add(nullSafe));
        }

        return arrayAccess;
    }

    /// <summary>
    /// If any argument is a placeholder identifier bound to a variadic capture (list),
    /// expand it into the argument list.
    /// </summary>
    private MethodInvocation ExpandVariadicArgs(MethodInvocation mi)
    {
        var elements = mi.Arguments.Elements;
        List<JRightPadded<Expression>>? expanded = null;

        for (int i = 0; i < elements.Count; i++)
        {
            var arg = elements[i].Element;
            if (arg is Identifier ident)
            {
                var captureName = Placeholder.FromPlaceholder(ident.SimpleName);
                if (captureName != null && _values.Has(captureName))
                {
                    var capturedList = _values.GetList<Expression>(captureName);
                    if (expanded == null)
                    {
                        expanded = new List<JRightPadded<Expression>>();
                        for (int k = 0; k < i; k++)
                            expanded.Add(elements[k]);
                    }
                    // Expand captured args (may be empty, removing the placeholder)
                    for (int j = 0; j < capturedList.Count; j++)
                    {
                        var capturedArg = capturedList[j];
                        // First element inherits the placeholder's prefix
                        if (j == 0)
                            capturedArg = J.SetPrefix(capturedArg, PrefixOf(capturedArg, ident));
                        expanded.Add(new JRightPadded<Expression>(
                            capturedArg, Space.Empty, Markers.Empty));
                    }
                    continue;
                }
            }
            expanded?.Add(elements[i]);
        }

        if (expanded != null)
        {
            mi = mi.WithArguments(mi.Arguments.WithElements(expanded));
        }

        return mi;
    }

    /// <summary>
    /// If any argument in an Annotation is a placeholder identifier bound to a variadic capture,
    /// expand it into the argument list. When all arguments expand to empty, remove the
    /// Arguments container entirely (producing an attribute with no parentheses).
    /// </summary>
    private Annotation ExpandVariadicAnnotationArgs(Annotation annotation)
    {
        if (annotation.Arguments == null)
            return annotation;

        var elements = annotation.Arguments.Elements;
        List<JRightPadded<Expression>>? expanded = null;

        for (int i = 0; i < elements.Count; i++)
        {
            var arg = elements[i].Element;
            if (arg is Identifier ident)
            {
                var captureName = Placeholder.FromPlaceholder(ident.SimpleName);
                if (captureName != null && _values.Has(captureName))
                {
                    var capturedList = _values.GetList<Expression>(captureName);
                    if (expanded == null)
                    {
                        expanded = new List<JRightPadded<Expression>>();
                        for (int k = 0; k < i; k++)
                            expanded.Add(elements[k]);
                    }
                    for (int j = 0; j < capturedList.Count; j++)
                    {
                        var capturedArg = capturedList[j];
                        if (j == 0)
                            capturedArg = J.SetPrefix(capturedArg, PrefixOf(capturedArg, ident));
                        expanded.Add(new JRightPadded<Expression>(
                            capturedArg, Space.Empty, Markers.Empty));
                    }
                    continue;
                }
            }
            expanded?.Add(elements[i]);
        }

        if (expanded != null)
        {
            if (expanded.Count == 0)
            {
                // All variadic captures were empty — remove parentheses entirely
                annotation = annotation.WithArguments(null);
            }
            else
            {
                annotation = annotation.WithArguments(annotation.Arguments.WithElements(expanded));
            }
        }

        return annotation;
    }
}
