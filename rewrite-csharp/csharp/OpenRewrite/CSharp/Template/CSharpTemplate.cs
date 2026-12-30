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
using ExecutionContext = OpenRewrite.Core.ExecutionContext;

namespace OpenRewrite.CSharp.Template;

/// <summary>
/// A parsed and cacheable template for generating C# AST nodes.
/// Templates are created using C# string interpolation with <see cref="Capture{T}"/> placeholders,
/// providing the C# equivalent of JavaScript's tagged template literals.
/// </summary>
/// <example>
/// <code>
/// // Simple template (no captures)
/// var tmpl = CSharpTemplate.Expression($"Console.WriteLine(\"hello\")");
/// var result = tmpl.Apply(this);
///
/// // Template with captures from pattern match
/// var expr = Capture.Of&lt;Expression&gt;("expr");
/// var tmpl = CSharpTemplate.Expression($"Console.WriteLine({expr})");
/// var result = tmpl.Apply(this, values: match);
///
/// // Template with usings
/// var tmpl = CSharpTemplate.Expression(
///     $"JsonSerializer.Serialize({expr})",
///     usings: ["System.Text.Json"]);
///
/// // Template with NuGet dependencies for type attribution
/// var tmpl = CSharpTemplate.Expression(
///     $"JsonConvert.SerializeObject({expr})",
///     usings: ["Newtonsoft.Json"],
///     dependencies: new Dictionary&lt;string, string&gt; { ["Newtonsoft.Json"] = "13.*" });
/// </code>
/// </example>
public sealed class CSharpTemplate
{
    private readonly string _code;
    private readonly IReadOnlyDictionary<string, object> _captures;
    private readonly IReadOnlyList<string> _usings;
    private readonly IReadOnlyList<string> _context;
    private readonly IReadOnlyDictionary<string, string> _dependencies;
    private readonly ScaffoldKind _scaffoldKind;
    private J? _cachedTree;

    private CSharpTemplate(string code, Dictionary<string, object> captures,
        IReadOnlyList<string>? usings, IReadOnlyList<string>? context,
        IReadOnlyDictionary<string, string>? dependencies,
        ScaffoldKind scaffoldKind)
    {
        _code = code;
        _captures = captures;
        _usings = usings ?? [];
        _context = context ?? [];
        _dependencies = dependencies ?? new Dictionary<string, string>();
        _scaffoldKind = scaffoldKind;
    }

    /// <summary>
    /// Create a template that produces an expression.
    /// Scaffolds as <c>class __T__ { object __v__ = &lt;code&gt;; }</c> and extracts the initializer.
    /// </summary>
    public static CSharpTemplate Expression(TemplateStringHandler handler,
        IReadOnlyList<string>? usings = null, IReadOnlyList<string>? context = null,
        IReadOnlyDictionary<string, string>? dependencies = null)
    {
        return new CSharpTemplate(handler.GetCode(), handler.GetCaptures(), usings, context, dependencies, ScaffoldKind.Expression);
    }

    /// <inheritdoc cref="Expression(TemplateStringHandler, IReadOnlyList{string}?, IReadOnlyList{string}?, IReadOnlyDictionary{string, string}?)"/>
    public static CSharpTemplate Expression(string code,
        IReadOnlyList<string>? usings = null, IReadOnlyList<string>? context = null,
        IReadOnlyDictionary<string, string>? dependencies = null)
    {
        return new CSharpTemplate(code, new Dictionary<string, object>(), usings, context, dependencies, ScaffoldKind.Expression);
    }

    /// <summary>
    /// Create a template that produces a statement.
    /// Scaffolds as <c>class __T__ { void __M__() { &lt;code&gt;; } }</c> and extracts the statement.
    /// This does not auto-unwrap ExpressionStatements.
    /// </summary>
    public static CSharpTemplate Statement(TemplateStringHandler handler,
        IReadOnlyList<string>? usings = null, IReadOnlyList<string>? context = null,
        IReadOnlyDictionary<string, string>? dependencies = null)
    {
        return new CSharpTemplate(handler.GetCode(), handler.GetCaptures(), usings, context, dependencies, ScaffoldKind.Statement);
    }

    /// <inheritdoc cref="Statement(TemplateStringHandler, IReadOnlyList{string}?, IReadOnlyList{string}?, IReadOnlyDictionary{string, string}?)"/>
    public static CSharpTemplate Statement(string code,
        IReadOnlyList<string>? usings = null, IReadOnlyList<string>? context = null,
        IReadOnlyDictionary<string, string>? dependencies = null)
    {
        return new CSharpTemplate(code, new Dictionary<string, object>(), usings, context, dependencies, ScaffoldKind.Statement);
    }

    /// <summary>
    /// Create a template that produces a class member (method, field, property, etc.).
    /// Scaffolds as <c>class __T__ { &lt;code&gt; }</c> and extracts the first body member.
    /// </summary>
    public static CSharpTemplate ClassMember(TemplateStringHandler handler,
        IReadOnlyList<string>? usings = null, IReadOnlyList<string>? context = null,
        IReadOnlyDictionary<string, string>? dependencies = null)
    {
        return new CSharpTemplate(handler.GetCode(), handler.GetCaptures(), usings, context, dependencies, ScaffoldKind.ClassMember);
    }

    /// <inheritdoc cref="ClassMember(TemplateStringHandler, IReadOnlyList{string}?, IReadOnlyList{string}?, IReadOnlyDictionary{string, string}?)"/>
    public static CSharpTemplate ClassMember(string code,
        IReadOnlyList<string>? usings = null, IReadOnlyList<string>? context = null,
        IReadOnlyDictionary<string, string>? dependencies = null)
    {
        return new CSharpTemplate(code, new Dictionary<string, object>(), usings, context, dependencies, ScaffoldKind.ClassMember);
    }

    /// <summary>
    /// Create a template that produces an attribute (C# <c>[Foo]</c>).
    /// Scaffolds as <c>class __T__ { [&lt;code&gt;] void __M__() {} }</c> and extracts the
    /// <see cref="Annotation"/> node with full type attribution.
    /// </summary>
    public static CSharpTemplate Attribute(TemplateStringHandler handler,
        IReadOnlyList<string>? usings = null, IReadOnlyList<string>? context = null,
        IReadOnlyDictionary<string, string>? dependencies = null)
    {
        return new CSharpTemplate(handler.GetCode(), handler.GetCaptures(), usings, context, dependencies, ScaffoldKind.Attribute);
    }

    /// <inheritdoc cref="Attribute(TemplateStringHandler, IReadOnlyList{string}?, IReadOnlyList{string}?, IReadOnlyDictionary{string, string}?)"/>
    public static CSharpTemplate Attribute(string code,
        IReadOnlyList<string>? usings = null, IReadOnlyList<string>? context = null,
        IReadOnlyDictionary<string, string>? dependencies = null)
    {
        return new CSharpTemplate(code, new Dictionary<string, object>(), usings, context, dependencies, ScaffoldKind.Attribute);
    }

    /// <summary>
    /// Get the parsed template tree (cached after first parse).
    /// </summary>
    public J GetTree()
    {
        return _cachedTree ??= TemplateEngine.Parse(_code, _captures, _usings, _context, _dependencies, _scaffoldKind);
    }

    /// <summary>
    /// Apply this template, substituting captured values from a <see cref="MatchResult"/>
    /// and returning the generated AST node.
    /// </summary>
    /// <param name="cursor">The cursor pointing to the current location in the tree.</param>
    /// <inheritdoc cref="Apply{P}(CSharpVisitor{P}, MatchResult?, CSharpCoordinates?, Cursor?)" path="/param[@name='values' or @name='coordinates']|/returns"/>
    [Obsolete("Use Apply(this, ...), which also makes the names of the template's types resolve in the file. " +
              "Pass a cursor other than the visitor's as its cursor argument.")]
    public J? Apply(Cursor cursor, MatchResult? values = null,
        CSharpCoordinates? coordinates = null) =>
        Apply(cursor, values, coordinates, tree => tree);

    /// <summary>
    /// Apply this template where <paramref name="visitor"/> or the given cursor is, and make the names of the types it
    /// writes resolve in that file. A type whose namespace the file doesn't import gets a using, once the visitor is
    /// done with the file. A type whose short name means something else in the file is written as
    /// <c>global::Namespace.Type</c>. Captured code stays as it is.
    /// </summary>
    /// <param name="visitor">The visitor that applies the template, usually <c>this</c>.</param>
    /// <param name="values">Optional match result providing values for captures.</param>
    /// <param name="coordinates">Optional coordinates specifying where to apply (defaults to Replace).</param>
    /// <param name="cursor">Where the result goes, such as <c>new Cursor(Cursor, child)</c> for a child of the visited
    /// node. Defaults to the visitor's cursor.</param>
    /// <returns>The generated AST node with substitutions and prefix applied, but not formatted.
    /// The caller is responsible for formatting, e.g. via
    /// <see cref="CSharpVisitor{P}.AutoFormat{T}"/> (deferred batch) or
    /// <see cref="Format.AutoFormatVisitor{P}.Format"/> (immediate).</returns>
    public J? Apply<P>(CSharpVisitor<P> visitor, MatchResult? values = null, CSharpCoordinates? coordinates = null,
        Cursor? cursor = null) =>
        Apply(visitor, values, coordinates, cursor ?? visitor.Cursor, visitor.MaybeAddUsing);

    private J Apply<P>(CSharpVisitor<P> visitor, MatchResult? values, CSharpCoordinates? coordinates, Cursor cursor,
        Action<string, bool> addUsing) =>
        Apply(cursor, values, coordinates,
            tree => TemplateUsings.Resolve(tree, cursor, _dependencies,
                visitor.GetAfterVisit().OfType<AddUsing<P>>().Select(add => add.FullyQualifiedTypeName).ToList(),
                addUsing));

    private J Apply(Cursor cursor, MatchResult? values, CSharpCoordinates? coordinates, Func<J, J> resolveNames)
    {
        // Unwrap JRightPadded/JLeftPadded to get the J element if the cursor
        // points to a padding wrapper (common when replacing padded children)
        var cursorJ = UnwrapCursorValue(cursor.Value);
        J tree;

        // Phase 1: placeholder substitution. An attribute's arguments don't decide its type, and an empty list
        // drops its parentheses, so its variadic captures are spliced into the shared tree.
        if (values == null)
        {
            tree = resolveNames(GetTree());
        }
        else
        {
            tree = (_scaffoldKind == ScaffoldKind.Attribute
                       ? null
                       : TemplateEngine.ParseWithVariadicsExpanded(_code, _captures, _usings, _context,
                           _dependencies, _scaffoldKind, values, resolveNames))
                   ?? TemplateEngine.ApplySubstitutions(resolveNames(GetTree()), values);
        }

        // Before the parentheses: the parenthesizer finds a node's slot by its id, and a capture spliced into two
        // slots would otherwise have one id in both
        tree = TemplateEngine.RetainIds(tree, Replaced(cursorJ, coordinates));

        // Phase 1.5: parenthesize the captures for their slots in the template, then the result's root for the
        // cursor's position
        if (values != null)
        {
            tree = CSharpParenthesizeVisitor.ParenthesizeDeep(tree);
        }
        if (tree is Expression expr && cursorJ != null)
        {
            tree = CSharpParenthesizeVisitor.MaybeParenthesize(expr, cursor);
        }

        // Phase 2: coordinate application (prefix preservation)
        if (coordinates != null)
        {
            tree = TemplateEngine.ApplyCoordinates(tree, cursor, coordinates);
        }
        else if (cursorJ != null)
        {
            tree = TemplateEngine.ApplyCoordinates(tree, cursor,
                CSharpCoordinates.Replace(cursorJ));
        }

        return tree;
    }

    /// <summary>
    /// The subtree the result takes the place of: the one the coordinates replace, or the one at the cursor when no
    /// coordinates are given. Inserting before or after a tree replaces nothing.
    /// </summary>
    private static J? Replaced(J? cursorJ, CSharpCoordinates? coordinates) =>
        coordinates == null ? cursorJ : coordinates.Mode == CoordinateMode.Replace ? coordinates.Tree : null;

    /// <summary>
    /// Extract the J element from a cursor value, unwrapping JRightPadded/JLeftPadded
    /// wrappers if present. Returns null if the value is not a J or padding wrapper.
    /// </summary>
    private static J? UnwrapCursorValue(object? value)
    {
        if (value is J j) return j;

        // JRightPadded<T> and JLeftPadded<T> are generic, so use reflection
        // to extract the Element property
        var type = value?.GetType();
        if (type is { IsGenericType: true })
        {
            var genericDef = type.GetGenericTypeDefinition();
            if (genericDef == typeof(JRightPadded<>) || genericDef == typeof(JLeftPadded<>))
            {
                return type.GetProperty("Element")?.GetValue(value) as J;
            }
        }

        return null;
    }

    // ===============================================================
    // Rewrite — declarative pattern→template visitor factory
    // ===============================================================

    /// <summary>
    /// Create a <see cref="CSharpVisitor{ExecutionContext}"/> that matches a single pattern
    /// and applies a template via <see cref="TreeVisitor{T,P}.PostVisit"/>. The pattern's
    /// fast-reject ensures only nodes whose type matches the pattern root are fully compared.
    /// A comment outside every capture is lost. Code with an <c>#if</c> inside is left as it is, since the
    /// result would lose the code of a branch. The types the template writes resolve in the file, as with
    /// <see cref="Apply{P}(CSharpVisitor{P}, MatchResult?, CSharpCoordinates?)"/>.
    /// </summary>
    /// <example>
    /// <code>
    /// var expr = Capture.Expression();
    /// return CSharpTemplate.Rewrite(
    ///     CSharpPattern.Expression($"Console.Write({expr})"),
    ///     CSharpTemplate.Expression($"Console.WriteLine({expr})"));
    /// </code>
    /// </example>
    public static CSharpVisitor<ExecutionContext> Rewrite(CSharpPattern before, CSharpTemplate after) =>
        new RewriteVisitor([(before, after)]);

    /// <summary>
    /// Create a visitor that tries multiple patterns against a shared template. First match wins.
    /// </summary>
    /// <example>
    /// <code>
    /// var s = Capture.Expression("s", type: "string");
    /// return CSharpTemplate.Rewrite(
    ///     [
    ///         CSharpPattern.Expression($"{s} == null || {s} == \"\""),
    ///         CSharpPattern.Expression($"{s} == null || {s}.Length == 0"),
    ///     ],
    ///     CSharpTemplate.Expression($"string.IsNullOrEmpty({s})"));
    /// </code>
    /// </example>
    public static CSharpVisitor<ExecutionContext> Rewrite(CSharpPattern[] befores, CSharpTemplate after) =>
        new RewriteVisitor(Array.ConvertAll(befores, b => (b, after)));

    /// <summary>
    /// Create a visitor that tries multiple (pattern, template) pairs in order. First match wins.
    /// Use this when different patterns map to different templates.
    /// </summary>
    public static CSharpVisitor<ExecutionContext> Rewrite(
        params (CSharpPattern before, CSharpTemplate after)[] rules) =>
        new RewriteVisitor(rules);

    // ===============================================================
    // Implementation
    // ===============================================================

    private sealed class RewriteVisitor((CSharpPattern before, CSharpTemplate after)[] rules)
        : CSharpVisitor<ExecutionContext>
    {
        public override J? PostVisit(J tree, ExecutionContext ctx)
        {
            foreach (var (before, after) in rules)
            {
                var match = before.Match(tree, Cursor);
                if (match != null)
                {
                    if (Cs.HasConditionalDirective(tree))
                    {
                        return tree;
                    }
                    var usings = new List<(string Type, bool OnlyIfReferenced)>();
                    var result = after.Apply(this, match, null, Cursor, (type, onlyIfReferenced) => usings.Add((type, onlyIfReferenced)));
                    if (result == null)
                    {
                        return null;
                    }
                    if (SameTokens(tree, result))
                    {
                        return tree;
                    }
                    foreach (var (type, onlyIfReferenced) in usings)
                    {
                        MaybeAddUsing(type, onlyIfReferenced);
                    }
                    return AutoFormat(result, ctx, Cursor);
                }
            }
            return tree;
        }

        /// <summary>
        /// A pattern also matches code it treats as equivalent, like <c>x is null</c> for <c>x == null</c>,
        /// so a template can write back the code it matched, which differs from it at most in formatting.
        /// </summary>
        private static bool SameTokens(J before, J after)
        {
            try
            {
                var printer = new CSharpPrinter<object>();
                return Tokens(printer.Print(before)).SequenceEqual(Tokens(printer.Print(after)));
            }
            catch (Exception)
            {
                return false;
            }
        }

        private static IEnumerable<(int Kind, string Text)> Tokens(string code) =>
            Microsoft.CodeAnalysis.CSharp.SyntaxFactory.ParseTokens(code).Select(token => (token.RawKind, token.Text));
    }

}
