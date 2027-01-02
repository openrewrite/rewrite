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
using OpenRewrite.Core;
using OpenRewrite.CSharp;
using OpenRewrite.Java;
using OpenRewrite.Test;

namespace OpenRewrite.Tests.CSharp;

/// <summary>
/// A use of an operator, a conversion, an indexer, a query clause or a loop calls a method its source does not name.
/// The tree of the use carries that method in a <see cref="CalledMethod"/> marker.
/// </summary>
public class CalledMethodAttributionTests
{
    private const string Types = """
        using System;
        using System.Collections.Generic;
        using System.Linq;
        using System.Runtime.CompilerServices;
        readonly record struct Money(decimal Amount)
        {
            public static Money operator +(Money a, Money b) => new(a.Amount + b.Amount);
            public static Money operator -(Money m) => new(-m.Amount);
            public static Money operator ++(Money m) => new(m.Amount + 1);
            public static implicit operator decimal(Money m) => m.Amount;
            public static explicit operator Money(int cents) => new(cents / 100m);
        }
        class Grid
        {
            [IndexerName("Cell")]
            public int this[int i] { get => i; set { } }
        }
        class Tags
        {
            public int this[string key] => key.Length;
        }
        class MarkerAttribute : Attribute
        {
            public MarkerAttribute(string name = "") { }
            public int Order { get; set; }
        }

        """;

    [Fact]
    public async Task OperatorsAndConversionsCarryTheirMethods()
    {
        var cu = await ParseAsync(Types + """
            class Use
            {
                void M(Money a, Money b, int i)
                {
                    var sum = a + b;
                    var neg = -a;
                    a += b;
                    a++;
                    var cents = (Money)5;
                    decimal total = a;
                    var plain = i + 1;
                    decimal both = a + b;
                    var cast = (decimal)a;
                    decimal enclosed = (b);
                }
            }
            """);
        var operators = Declared(cu);

        Assert.Same(operators["op_Addition"], Called(Find<Binary>(cu, "a + b")).Single());
        Assert.Same(operators["op_UnaryNegation"], Called(Find<Unary>(cu, "-a")).Single());
        Assert.Same(operators["op_Addition"], Called(Find<OpenRewrite.CSharp.AssignmentOperation>(cu, "a += b")).Single());
        Assert.Same(operators["op_Increment"], Called(Find<Unary>(cu, "a++")).Single());
        Assert.Same(operators["op_Explicit"], Called(Find<TypeCast>(cu, "(Money)5")).Single());
        Assert.Same(operators["op_Implicit"], Called(Find<Identifier>(cu, "a", t => t is Identifier
        {
            Markers.MarkerList.Count: > 0
        })).Single());
        Assert.Empty(Called(Find<Binary>(cu, "i + 1")));
        // The sum calls op_Addition, and its value is converted to decimal by op_Implicit.
        Assert.Equal(["op_Addition", "op_Implicit"],
            Called(Find<Binary>(cu, "a + b", b => Called(b).Count == 2)).Select(m => m.Name));
        // A cast names the conversion it calls itself, so its operand is not converted again.
        var cast = Find<TypeCast>(cu, "(decimal)a");
        Assert.Same(operators["op_Implicit"], Called(cast).Single());
        Assert.Empty(Called(cast.Expression));
        // Parentheses carry the conversion of what they enclose, which carries none of its own.
        var enclosed = Find<Parentheses<Expression>>(cu, "(b)");
        Assert.Same(operators["op_Implicit"], Called(enclosed).Single());
        Assert.Empty(Called(enclosed.Tree.Element));
    }

    [Fact]
    public async Task IndexerAccessesCarryTheAccessorsTheyCall()
    {
        var cu = await ParseAsync(Types + """
            class Use
            {
                void M(Grid grid, Grid? maybe, Tags tags, int[] numbers)
                {
                    var read = grid[0];
                    grid[1] = 2;
                    grid[2] += 1;
                    var safe = maybe?[3];
                    var length = tags["k"];
                    var element = numbers[0];
                    var map = new Dictionary<string, int> { ["one"] = 1 };
                }
            }
            """);

        Assert.Equal(["get_Cell"], Called(Find<ArrayAccess>(cu, "grid[0]")).Select(m => m.Name));
        Assert.Equal(["set_Cell"], Called(Find<ArrayAccess>(cu, "grid[1]")).Select(m => m.Name));
        Assert.Equal(["get_Cell", "set_Cell"], Called(Find<ArrayAccess>(cu, "grid[2]")).Select(m => m.Name));
        Assert.Equal(["get_Cell"], Called(Find<ArrayAccess>(cu, "maybe?[3]")).Select(m => m.Name));
        var getChars = Called(Find<ArrayAccess>(cu, "tags[\"k\"]")).Single();
        Assert.Equal("get_Item", getChars.Name);
        Assert.Equal(["System.String"], getChars.ParameterTypes!.Select(t => TypeUtils.GetFullyQualifiedName(t)));
        Assert.Empty(Called(Find<ArrayAccess>(cu, "numbers[0]")));
        var add = Called(Find<ImplicitElementAccess>(cu, "[\"one\"]")).Single();
        Assert.Equal("set_Item", add.Name);
        Assert.Equal("System.Collections.Generic.Dictionary`2", TypeUtils.GetFullyQualifiedName(add.DeclaringType));
    }

    [Fact]
    public async Task QueryClausesCarryTheMethodsTheyCall()
    {
        var cu = await ParseAsync(Types + """
            class Use
            {
                object M(int[] numbers, string[] words) =>
                    from n in numbers
                    from w in words
                    where n > 1
                    orderby n descending
                    select n * 2;
            }
            """);

        var from = FindAll<FromClause>(cu);
        Assert.Empty(Called(from[0]));
        Assert.Equal(["SelectMany"], Called(from[1]).Select(m => m.Name));
        var where = Called(Find<WhereClause>(cu, "where n > 1")).Single();
        Assert.Equal("Where", where.Name);
        Assert.Equal("System.Linq.Enumerable", TypeUtils.GetFullyQualifiedName(where.DeclaringType));
        // The query calls the extension method as numbers.Where(...) does: with the receiver as its first parameter.
        Assert.Equal(2, where.ParameterTypes!.Count);
        Assert.Equal(["OrderByDescending"], Called(Find<Ordering>(cu, "n descending")).Select(m => m.Name));
        Assert.Equal(["Select"], Called(Find<SelectClause>(cu, "select n * 2")).Select(m => m.Name));
    }

    [Fact]
    public async Task AwaitsLoopsDeconstructionsAndInitializersCarryTheMethodsTheyCall()
    {
        var cu = await ParseAsync("""
            using System.Collections.Generic;
            using System.Runtime.CompilerServices;
            using System.Threading.Tasks;
            class Point { public void Deconstruct(out int x, out Inner y) { x = 1; y = new(); } }
            class Inner { }
            static class Extensions
            {
                public static TaskAwaiter GetAwaiter(this int i) => Task.Delay(i).GetAwaiter();
                public static IEnumerator<Point> GetEnumerator(this Point p) { yield return p; }
                public static void Deconstruct(this Inner p, out int x, out int y) => x = y = 0;
                public static void Add(this List<int> l, string s) { }
            }
            class Use
            {
                async Task M(Point p, IAsyncEnumerable<int> stream, Task t, (int, Point) tuple, object o)
                {
                    await 1;
                    await t;
                    foreach (var x in p) { }
                    foreach (var (x, y) in p) { }
                    await foreach (var x in stream) { }
                    var (i, (j, (k, l))) = tuple;
                    (i, j) = (j, i);
                    List<int> list = new() { 1, 2, "a" };
                    var nested = new { List = new Dictionary<int, int> { { 1, 2 }, { 3, 4 } } };
                    var property = new Use { Numbers = { 1 } };
                    if (o is Point(1, _) { } q) { }
                    if (tuple is (1, _)) { }
                }
                List<int> Numbers { get; } = new();
            }
            """);

        Assert.Equal(
            [
                "await 1: Extensions.GetAwaiter",
                "await t: Task.GetAwaiter",
                "foreach (var x in p) { }: Extensions.GetEnumerator",
                "foreach (var (x, y) in p) { }: Extensions.GetEnumerator, Point.Deconstruct",
                "foreach (var x in stream) { }: IAsyncEnumerable.GetAsyncEnumerator",
                "var (i, (j, (k, l))) = tuple: Point.Deconstruct, Extensions.Deconstruct",
                "{ 1, 2, \"a\" }: List.Add, Extensions.Add",
                "{ { 1, 2 }, { 3, 4 } }: Dictionary.Add",
                "{ 1 }: List.Add",
                "Point(1, _): Point.Deconstruct"
            ],
            FindAll<J>(cu).Where(j => j is not ExpressionStatement && Called(j).Count > 0).Select(j =>
                $"{new CSharpPrinter<object>().Print(j).Trim()}: {string.Join(", ", Called(j).Select(m => $"{TypeUtils.WithoutArity(TypeUtils.GetFullyQualifiedName(m.DeclaringType)!.Split('.')[^1])}.{m.Name}"))}"));
    }

    [Fact]
    public async Task NamesThatAPatternArgumentOrMethodGroupBindAreAttributed()
    {
        var cu = await ParseAsync(Types + """
            class Use
            {
                [Marker(name: "use", Order = 2)]
                bool M(object o, string text)
                {
                    Func<int, int> twice = Twice;
                    Func<int, string> repeat = text.Repeat;
                    Report(count: 1);
                    return o is Money { Amount: > 0 };
                }
                static int Twice(int value) => value * 2;
                static void Report(int count) { }
            }
            static class TextExtensions
            {
                public static string Repeat(this string s, int times) => s;
            }
            """);
        var declared = Declared(cu);

        // Each name is typed as a plain use of the member or parameter it names is.
        var amountName = Find<NamedExpression>(cu, "Amount: > 0").Name.Element;
        var amount = Assert.IsType<JavaType.Variable>(amountName.FieldType);
        Assert.Equal("Money", TypeUtils.GetFullyQualifiedName(amount.Owner));
        Assert.Same(amount.Type, amountName.Type);
        var orderName = Assert.IsType<Identifier>(Find<Assignment>(cu, "Order = 2").Variable);
        var order = Assert.IsType<JavaType.Variable>(orderName.FieldType);
        Assert.Equal("MarkerAttribute", TypeUtils.GetFullyQualifiedName(order.Owner));
        Assert.Same(order.Type, orderName.Type);
        var nameName = Find<NamedExpression>(cu, "name: \"use\"").Name.Element;
        var name = Assert.IsType<JavaType.Variable>(nameName.FieldType);
        Assert.Equal(".ctor", Assert.IsType<JavaType.Method>(name.Owner).Name);
        Assert.Same(name.Type, nameName.Type);
        var countName = Find<NamedExpression>(cu, "count: 1").Name.Element;
        var count = Assert.IsType<JavaType.Variable>(countName.FieldType);
        Assert.Same(declared["Report"], count.Owner);
        Assert.Same(count.Type, countName.Type);
        Assert.Same(declared["Twice"], Find<Identifier>(cu, "Twice", t => t is Identifier { Type: JavaType.Method }).Type);
        Assert.Same(declared["Repeat"], Find<FieldAccess>(cu, "text.Repeat").Name.Element.Type);
    }

    [Fact]
    public async Task NullChecksTellWhetherTheirOperatorCanDisagreeWithANullPattern()
    {
        var cu = await ParseAsync(Types + """
            class Base
            {
                public static bool operator ==(Base a, Base b) => true;
                public static bool operator !=(Base a, Base b) => false;
            }
            class Custom : Base { }
            record Person(string Name);
            class Use
            {
                void M(Custom c, string s, Person p, Version v, Money? m)
                {
                    _ = c == null;
                    _ = null != c;
                    _ = (object)c == null;
                    _ = s == null;
                    _ = p == null;
                    _ = v == null;
                    _ = m == null;
                }
            }
            """);

        Assert.True(TypeUtils.OverridesNullCheck(Find<Binary>(cu, "c == null")));
        Assert.True(TypeUtils.OverridesNullCheck(Find<Binary>(cu, "null != c")));
        Assert.False(TypeUtils.OverridesNullCheck(Find<Binary>(cu, "(object)c == null")));
        Assert.False(TypeUtils.OverridesNullCheck(Find<Binary>(cu, "s == null")));
        Assert.False(TypeUtils.OverridesNullCheck(Find<Binary>(cu, "p == null")));
        Assert.False(TypeUtils.OverridesNullCheck(Find<Binary>(cu, "v == null")));
        Assert.False(TypeUtils.OverridesNullCheck(Find<Binary>(cu, "m == null")));
    }

    private static async Task<CompilationUnit> ParseAsync(string source)
    {
        var refs = await Assemblies.Net90.ResolveAsync(LanguageNames.CSharp, CancellationToken.None);
        var syntax = CSharpSyntaxTree.ParseText(source);
        var compilation = CSharpCompilation.Create("CalledMethods", [syntax], refs,
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary,
                nullableContextOptions: NullableContextOptions.Enable));
        Assert.Empty(compilation.GetDiagnostics().Where(d => d.Severity == DiagnosticSeverity.Error));
        var cu = new CSharpParser().Parse(source, semanticModel: compilation.GetSemanticModel(syntax));
        Assert.Equal(source, new CSharpPrinter<object>().Print(cu));
        return cu;
    }

    private static List<JavaType.Method> Called(J tree) =>
        tree.Markers.MarkerList.OfType<CalledMethod>().Select(m => m.MethodType!).ToList();

    /// <summary>The method each method, operator or conversion declaration declares, by name.</summary>
    private static Dictionary<string, JavaType.Method> Declared(CompilationUnit cu)
    {
        var declared = new Dictionary<string, JavaType.Method>();
        foreach (var tree in FindAll<J>(cu))
        {
            var method = tree switch
            {
                MethodDeclaration md => md.MethodType,
                OperatorDeclaration od => od.MethodType,
                ConversionOperatorDeclaration cd => cd.MethodType,
                _ => null
            };
            if (method != null)
                declared[method.Name] = method;
        }
        return declared;
    }

    private static T Find<T>(CompilationUnit cu, string printed, Func<J, bool>? also = null) where T : J =>
        FindAll<T>(cu).First(t => new CSharpPrinter<object>().Print(t).Trim() == printed && (also == null || also(t)));

    private static List<T> FindAll<T>(CompilationUnit cu) where T : J
    {
        var found = new List<T>();
        new Collector(j =>
        {
            if (j is T t)
                found.Add(t);
        }).Visit(cu, 0);
        return found;
    }

    private sealed class Collector(Action<J> collect) : CSharpVisitor<int>
    {
        public override J? PreVisit(J tree, int p)
        {
            collect(tree);
            return tree;
        }
    }
}
