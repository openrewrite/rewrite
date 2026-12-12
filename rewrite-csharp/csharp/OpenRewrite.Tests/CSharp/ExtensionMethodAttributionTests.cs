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

public class ExtensionMethodAttributionTests
{
    [Fact]
    public async Task ReceiverFormCallsTakeTheReceiverAsTheDeclarationDoes()
    {
        const string source = """
            using System.Collections.Generic;
            static class Ext
            {
                public static int Doubled(this string s, int times) => s.Length * times;
                public static T Largest<T>(this IEnumerable<T> items) where T : class => default!;
            }
            class Use
            {
                void M(string s, List<string> list)
                {
                    var a = s.Doubled(2);
                    var b = Ext.Doubled(s, 2);
                    var c = list.Largest();
                }
            }
            """;
        var cu = await ParseAsync(source);
        var declared = Declarations(cu)["Doubled"];
        var calls = Invocations(cu);

        Assert.Equal(["System.String", "int"], declared.ParameterTypes!.Select(Describe));
        Assert.Same(declared, calls["s.Doubled(2)"].MethodType);
        Assert.Same(declared, calls["s.Doubled(2)"].Name.Type);
        Assert.Same(declared, calls["Ext.Doubled(s, 2)"].MethodType);

        // A generic extension method is constructed with the call's type arguments, as other calls are.
        var largest = calls["list.Largest()"].MethodType!;
        Assert.Equal("Largest", largest.Name);
        Assert.Equal("Ext", Describe(largest.DeclaringType));
        Assert.Equal(["System.Collections.Generic.IEnumerable`1<System.String>"],
            largest.ParameterTypes!.Select(Describe));
        Assert.Equal("System.String", Describe(largest.ReturnType));
    }

    [Fact]
    public async Task MethodGroupInReceiverFormNamesTheExtensionMethod()
    {
        const string source = """
            static class Ext
            {
                public static int Doubled(this string s, int times) => s.Length * times;
            }
            class Use
            {
                System.Func<int, int> M(string s) => s.Doubled;
            }
            """;
        var refs = await Assemblies.Net90.ResolveAsync(LanguageNames.CSharp, CancellationToken.None);
        var syntax = CSharpSyntaxTree.ParseText(source);
        var compilation = CSharpCompilation.Create("Groups", [syntax], refs,
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary));
        Assert.Empty(compilation.GetDiagnostics().Where(d => d.Severity == DiagnosticSeverity.Error));
        var model = compilation.GetSemanticModel(syntax);
        var mapping = new CSharpTypeMapping(model);
        var group = syntax.GetRoot().DescendantNodes()
            .OfType<Microsoft.CodeAnalysis.CSharp.Syntax.MemberAccessExpressionSyntax>()
            .Single(m => m.Name.Identifier.Text == "Doubled");
        var declaration = syntax.GetRoot().DescendantNodes()
            .OfType<Microsoft.CodeAnalysis.CSharp.Syntax.MethodDeclarationSyntax>().First();

        Assert.Same(mapping.MethodType(declaration), mapping.MethodType(group));
    }

    private static async Task<CompilationUnit> ParseAsync(string source)
    {
        var refs = await Assemblies.Net90.ResolveAsync(LanguageNames.CSharp, CancellationToken.None);
        var syntax = CSharpSyntaxTree.ParseText(source);
        var compilation = CSharpCompilation.Create("Extensions", [syntax], refs,
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary));
        Assert.Empty(compilation.GetDiagnostics().Where(d => d.Severity == DiagnosticSeverity.Error));
        var cu = new CSharpParser().Parse(source, semanticModel: compilation.GetSemanticModel(syntax));
        Assert.Equal(source, new CSharpPrinter<object>().Print(cu));
        return cu;
    }

    private static Dictionary<string, JavaType.Method> Declarations(CompilationUnit cu)
    {
        var found = new Dictionary<string, JavaType.Method>();
        new Collector(j =>
        {
            if (j is MethodDeclaration { MethodType: { } type } md)
                found[md.Name.SimpleName] = type;
        }).Visit(cu, 0);
        return found;
    }

    private static Dictionary<string, MethodInvocation> Invocations(CompilationUnit cu)
    {
        var found = new Dictionary<string, MethodInvocation>();
        new Collector(j =>
        {
            if (j is MethodInvocation mi)
                found[new CSharpPrinter<object>().Print(mi).Trim()] = mi;
        }).Visit(cu, 0);
        return found;
    }

    private static string Describe(JavaType? type) => type switch
    {
        JavaType.Primitive p => p.Keyword,
        JavaType.Parameterized p =>
            $"{TypeUtils.GetFullyQualifiedName(p.Type)}<{string.Join(", ", p.TypeParameters!.Select(Describe))}>",
        JavaType.FullyQualified fq => TypeUtils.GetFullyQualifiedName(fq)!,
        _ => type?.ToString() ?? "null"
    };

    private sealed class Collector(Action<J> collect) : CSharpVisitor<int>
    {
        public override J? PreVisit(J tree, int p)
        {
            collect(tree);
            return tree;
        }
    }
}
