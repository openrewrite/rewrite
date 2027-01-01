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
using Xunit.Sdk;

namespace OpenRewrite.Tests.Core;

/// <summary>Parsing a test's sources reports each type that differs from the compiler's.</summary>
public class TypeAttributionTests : RewriteTest
{
    /// <summary>Has each kind of node that holds a type.</summary>
    private const string Source =
        """"
        using System;
        using System.Collections.Generic;
        using System.IO;
        using System.Linq;
        using System.Runtime.CompilerServices;
        using System.Threading.Tasks;
        using Alias = System.Collections.Generic.Dictionary<string, int>;
        using Pair = (int X, int Y);

        namespace Sample;

        public enum Color : byte { Red = 1, Green = Red << 1 }
        public record Person(string Name, int Age) { public string Upper => Name.ToUpper(); }
        public struct Pos { public double X; public int Twice(int n) => n * 2; }
        public class Base(int n) { public int N { get; init; } = n; public virtual event EventHandler? Changed; public void Fire() => Changed?.Invoke(this, EventArgs.Empty); }
        public class Derived(int seed) : Base(seed) { public List<int>? Look; public int S => s + seed; static readonly bool parses = int.TryParse("1", out var number) && number > 0; int s = seed; public const int Limit = 3; public bool IsLimit(int n) => n is Limit; public int this[int i, string k] { get => i; set { } } }
        public interface IAdd<T> where T : IAdd<T> { static abstract T operator +(T a, T b); }
        public delegate int Reader(in int a, params int[] rest);
        public static class Exts
        {
            extension(string s) { public int Twice => s.Length * 2; public string Rep(int n) => s + n; }
            public static T Id<T>(this T t) => t;
        }

        [AttributeUsage(AttributeTargets.Class, AllowMultiple = true)]
        public class MarkAttribute(string text) : Attribute { public string Text => text; }

        [Mark(text: "x")]
        public class Sample<T> : IEnumerable<T> where T : class, new()
        {
            int[,] grid = new int[2, 3];
            int[][] jagged = [[1], [2, 3]];
            int[] list = { 1, 2 };
            (int a, string b) tuple = (a: 1, b: "x");
            Alias alias = new() { ["a"] = 1 };
            string? text;

            public T? Value { get; set; }
            public string Trimmed { get => field; set => field = value.Trim(); } = "";

            IEnumerator<T> IEnumerable<T>.GetEnumerator() => throw new NotImplementedException();
            System.Collections.IEnumerator System.Collections.IEnumerable.GetEnumerator() => throw new NotImplementedException();

            public async Task<int> Statements(IAsyncEnumerable<int> xs, object o)
            {
                await foreach (var x in xs) { list[0] += x; }
                await using var stream = new MemoryStream();
                using (var r = new StreamReader(stream)) { var line = await r.ReadLineAsync(); }
                foreach (var (k, v) in alias) Console.WriteLine($"{k,-5}:{v:N2} {(k is null ? "n" : k)}");
                for (int i = 0, j = 1; i < j; i++, j--) { }
                try { } catch (IOException e) when (e.HResult == 1) { throw; } finally { }
                switch (o)
                {
                    case int i when i > 3: goto case "x";
                    case int _: break;
                    case "x": break;
                    case Person { Age: 3, Name.Length: 2 } p: break;
                    default: goto end;
                }
                end: return list[^1] + list[1..^1].Length;
            }

            public void Expressions(object o, int n, dynamic d)
            {
                var (p, q) = tuple; (int m, var s) = (1, "s"); (p, q) = (2, "z"); _ = p;
                var anonymous = new { p, Q = q, Inner = new { Z = 1 } };
                int? maybe = null; var c = maybe ?? 5; maybe ??= 3; int? target = n > 1 ? 1 : null;
                var length = text?.Length; var first = text?[0].ToString()?.Trim();
                List<int> numbers = n > 1 ? [1] : [.. list, 4]; ReadOnlySpan<int> implied = stackalloc[] { 1, 2 }; Span<int> sized = stackalloc int[3];
                Func<int, int> square = static a => a * a; var add = (int a, int b = 2) => a + b; Delegate old = delegate (int a) { return a; };
                Action<string> write = Console.WriteLine; Func<int, int> generic = Exts.Id<int>; Func<int, int> local = Local<int>; write("a"); write = new Action<string>(Console.WriteLine); local = new(square); ((Action)(() => { }))(); decimal price = 1.5m; ulong large = 1ul;
                var matched = o switch { string { Length: 0 } => 0, Person(var name, 3) person => person.Age, Color.Red => 2, null => 1, _ => throw new InvalidOperationException() };
                var isColor = o is Color.Red; var isAny = o is var _; switch (n) { case var _: break; } var isList = list is [1, .. var rest, 3]; var isRange = n is > 3 and < 10 or not 5;
                var query = from a in list join b in alias on a equals b.Value into g from h in g.DefaultIfEmpty() let w = a * 2 where w > 1 orderby w descending, a group new { a, w } by a % 2 into r select new { r.Key, C = r.Count() };
                var unused = from a in list from object b in list let unread = 1 select 2; var older = new Person("a", 1) with { Age = 2 }; var twice = "a".Twice; var rep = "a".Rep(n: 2);
                var names = nameof(Sample<object>.Value) + nameof(List<>.Count); Type type = typeof(Dictionary<,>); var size = sizeof(int);
                var sum = checked(n + 1u); var utf8 = "abc"u8; var date = DateTime.Now - TimeSpan.FromDays(1); decimal money = n; var cast = (int)money; money++;
                var byType = default(T); T? bare = default; T made = new(); var arrays = new List<string>[3]; var typed = new[] { 1.0, 2 };
                Derived derived = new(1) { N = 3 }; derived.Changed += (sender, e) => { }; derived[1, "k"]++; derived[2, "k"] = 1;
                var isDerived = o is Derived; var asDerived = o as Derived; var count = asDerived?.Look?.Count; var member = d.Foo(1).Bar;
                int.TryParse("1", out _); int.TryParse("1", out int parsed); T Local<T>(T t) => t; Pair pair = (1, 2); long cell = grid[0, 1] + jagged[0][1]; var negated = !(-n > ~n);
            }

            ~Sample() { }
            public static implicit operator string(Sample<T> sample) => "";

            unsafe void Pointers(int* p, delegate*<int, void> f, Pos* pos)
            {
                int a = 1; int* q = &a; *q = p[0]; f(1); fixed (int* pinned = list) { var d = *pinned; } pos->X = 1; var twice = pos->Twice(2); Func<int, int> later = pos->Twice;
            }
        }
        """";

    private static readonly JavaType.Class Other = NewOther();

    [Fact]
    public async Task EveryRemovedTypeIsReported() =>
        AssertEachIsReported(await ParseSource(), (_, _) => null, m => new Markers(m.Id, [..m.MarkerList.Where(marker => marker is not CalledMethod)]));

    [Fact]
    public async Task EveryChangedTypeIsReported() =>
        AssertEachIsReported(await ParseSource(), Change, m => new Markers(m.Id,
            [..m.MarkerList.Select(marker => marker is CalledMethod called ? called.WithMethodType((JavaType.Method?)Change(called.MethodType, typeof(JavaType.Method))) : marker)]));

    [Fact]
    public async Task ADifferenceNamesTheNodeAndBothTypes()
    {
        var (cu, model) = await Parse("class C { void M() { M(); } }");

        var failure = Assert.Throws<FailException>(() => TypeAttribution.AssertParsed((CompilationUnit)new Untyped().Visit(cu, 0)!, model));

        Assert.Equal(
            "The parser gives nodes other types than the compiler does. This means there is a bug in the parser implementation itself.\n" +
            "  source.cs:\n" +
            "    Identifier `M` has nothing as Type where the compiler has void C.M()\n" +
            "    MethodInvocation `M()` has nothing as MethodType where the compiler has void C.M()\n",
            failure.Message);
    }

    [Fact]
    public void ANamedArgumentInABranchNamesTheParameterOfTheMethodItCalls() =>
        RewriteRun(CSharp(
            """
            static class Exts
            {
                public static void Send(this object o, string url, string body = "") { }
                public static void Send(this string url, string body = "") { }
            }
            class C
            {
                void M(object o)
                {
            #if DEBUG
                    o.Send("debug");
            #else
                    o.Send("url", body: "x");
            #endif
                }
            }
            """));

    [Fact]
    public void AMethodAndALambdaConvertToTypesThatDontNameTheirParameters() =>
        RewriteRun(CSharp(
            """
            using System;
            using System.Linq.Expressions;
            static class Handlers { public static string[] GetAll() => []; }
            class C
            {
                void Map(string route, Action<string> handler) { }
                void Map(string route, Delegate handler) { }
                void M()
                {
                    Map("/", Handlers.GetAll);
                    Delegate all = Handlers.GetAll; Delegate own = M; Map("/", M); object boxed = (Delegate)M;
                    LambdaExpression rule = (int x) => x == 1;
                }
            }
            """));

    [Fact]
    public void ReadsSyntaxWhoseNodesDontSpanAWholeExpression() =>
        RewriteRun(CSharp(
            """
            using System;
            class C
            {
                int _value;
                C? Next;
                bool[] Flags = [];
                public static implicit operator int(C c) => c._value;
                static int Take(int n) => n;
                void M(C? h)
                {
                    (var other, (this._value, _)) = (1, (2, 3));
                    var flag = h?.Next!.Flags[0]; var inner = (h?.Next!)!.Flags;
                    TypedReference t = __makeref(_value); var back = __refvalue(t, int); var type = __reftype(t);
                    Take(new C { _value = 1 });
                }
            }
            """));

    private static void AssertEachIsReported((CompilationUnit Unit, SemanticModel Model) source,
        Func<JavaType?, Type, JavaType?> change, Func<Markers, Markers> changeMarkers)
    {
        Assert.Empty(TypeAttribution.Find(source.Unit, source.Model));

        var visitor = new ChangeTypes(change, changeMarkers);
        var changed = (CompilationUnit)visitor.Visit(source.Unit, 0)!;

        var reported = TypeAttribution.Find(changed, source.Model).Select(d => (d.Node.Id, d.Property)).ToHashSet();
        Assert.NotEmpty(visitor.Changed);
        Assert.Equal("", string.Join("\n", visitor.Changed.Where(c => !reported.Contains((c.Node.Id, c.Property)))
            .Select(c => $"{c.Node.GetType().Name}.{c.Property} of {new CSharpPrinter<int>().Print(c.Node).Trim()}")));
    }

    private static Task<(CompilationUnit, SemanticModel)> ParseSource() => Parse(Source);

    private static async Task<(CompilationUnit, SemanticModel)> Parse(string source)
    {
        var refs = await Assemblies.Net100.ResolveAsync(LanguageNames.CSharp, CancellationToken.None);
        var syntax = CSharpSyntaxTree.ParseText(source, new CSharpParseOptions(LanguageVersion.Preview));
        var compilation = CSharpCompilation.Create("Types", [syntax], refs,
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary, allowUnsafe: true, nullableContextOptions: NullableContextOptions.Enable));
        Assert.Empty(compilation.GetDiagnostics().Where(d => d.Severity == DiagnosticSeverity.Error));
        var model = compilation.GetSemanticModel(syntax);
        return (new CSharpParser().Parse(source, "source.cs", model), model);
    }

    /// <summary>Another type of the same kind, that differs only in the last part it has.</summary>
    private static JavaType? Change(JavaType? type, Type kind)
    {
        switch (type)
        {
            case JavaType.Parameterized { TypeParameters: { Count: > 0 } arguments } generic:
                var parameterized = new JavaType.Parameterized();
                parameterized.UnsafeSet(generic.Type!, [..arguments.SkipLast(1), Other]);
                return parameterized;
            case JavaType.Array:
                var array = new JavaType.Array();
                array.UnsafeSet(Other, null);
                return array;
            case JavaType.Variable variable:
                return variable.Owner != null
                    ? new JavaType.Variable(variable.Name, Other, variable.Type, null)
                    : new JavaType.Variable(variable.Name, null, Other, null);
            case JavaType.Method method:
                return method.ParameterTypes is { Count: > 0 } parameters
                    ? new JavaType.Method { Name = method.Name, DeclaringType = method.DeclaringType, ReturnType = method.ReturnType, ParameterTypes = [..parameters.SkipLast(1), Other] }
                    : new JavaType.Method { Name = method.Name, DeclaringType = method.DeclaringType, ReturnType = Other };
            default:
                return kind.IsInstanceOfType(Other) ? Other
                    : kind == typeof(JavaType.Variable) ? new JavaType.Variable("other", null, Other, null)
                    : new JavaType.Method();
        }
    }

    private static JavaType.Class NewOther()
    {
        var other = new JavaType.Class();
        other.UnsafeSet(1, JavaType.FullyQualified.FullyQualifiedKind.Class, "Other", null, null, null, null, null, null, null);
        return other;
    }

    private sealed class Untyped : CSharpVisitor<int>
    {
        public override J VisitMethodInvocation(MethodInvocation method, int p) => method.WithMethodType(null);
    }

    /// <summary>Changes every type that every node holds.</summary>
    private sealed class ChangeTypes(Func<JavaType?, Type, JavaType?> change, Func<Markers, Markers> changeMarkers) : CSharpVisitor<int>
    {
        public List<(J Node, string Property)> Changed { get; } = [];

        public override J? PostVisit(J tree, int p)
        {
            var node = tree;
            foreach (var (property, type) in TypedProperties.Of(tree))
            {
                if (!TypedProperties.IsStored(tree, property))
                {
                    continue;
                }
                var with = tree.GetType().GetMethod("With" + property)!;
                var changed = change(type, with.GetParameters()[0].ParameterType);
                if (!ReferenceEquals(changed, type))
                {
                    node = (J)with.Invoke(node, [changed])!;
                    Changed.Add((tree, property));
                }
            }
            if (tree is not ExpressionStatement && tree.Markers.FindFirst<CalledMethod>() != null)
            {
                node = J.SetMarkers(node, changeMarkers(node.Markers));
                Changed.Add((tree, nameof(CalledMethod)));
            }
            return node;
        }
    }
}
