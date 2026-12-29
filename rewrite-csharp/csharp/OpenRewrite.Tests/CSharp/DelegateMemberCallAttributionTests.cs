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
using OpenRewrite.CSharp;
using OpenRewrite.Java;
using OpenRewrite.Test;

namespace OpenRewrite.Tests.CSharp;

/// <summary>
/// A call through a field, property, event, local or parameter that holds a delegate, as <c>handler.Callback(x)</c>,
/// invokes the delegate. Its name keeps the variable it reads as its field type, as a plain access's name does, so the
/// member it names is not lost behind the delegate's Invoke.
/// </summary>
public class DelegateMemberCallAttributionTests
{
    private const string Source = """
        using System;
        class Inventory
        {
            public Func<int, int> Rule { get; set; } = value => value;
            private Action<string> _log = _ => { };
            public event EventHandler? Changed;

            public int Count(int n) => n;

            void Use(Inventory other, Func<int, int> parameter)
            {
                var a = Rule(1);
                var b = other.Rule(2);
                _log("x");
                Changed?.Invoke(this, EventArgs.Empty);
                Changed(this, EventArgs.Empty);
                Func<int, int> local = n => n;
                var c = local(3) + parameter(4);
                var d = Count(5) + other.Count(6);
            }
        }
        """;

    [Fact]
    public async Task ACallThroughAVariableHoldingADelegateKeepsTheVariable()
    {
        var cu = await ParseAsync(Source);
        var invocations = new List<MethodInvocation>();
        new Collector(j =>
        {
            if (j is MethodInvocation mi)
                invocations.Add(mi);
        }).Visit(cu, 0);

        var inventory = Assert.IsType<ClassDeclaration>(cu.Members[0].Element).Type;
        foreach (var (name, owner) in new (string, JavaType?)[] { ("Rule", inventory), ("_log", inventory), ("Changed", inventory) })
        {
            foreach (var call in invocations.Where(mi => mi.Name.SimpleName == name))
            {
                var variable = Assert.IsType<JavaType.Variable>(call.Name.FieldType);
                Assert.Equal(name, variable.Name);
                Assert.Same(owner, variable.Owner);
                Assert.Equal("Invoke", call.MethodType!.Name);
            }
        }
        Assert.Equal(2, invocations.Count(mi => mi.Name.SimpleName == "Rule"));
        Assert.Equal(1, invocations.Count(mi => mi.Name.SimpleName == "Changed"));

        // A local and a parameter are variables too, owned by the method they are in.
        Assert.Equal("local", Assert.IsType<JavaType.Variable>(invocations.Single(mi => mi.Name.SimpleName == "local").Name.FieldType).Name);
        Assert.Equal("parameter", Assert.IsType<JavaType.Variable>(invocations.Single(mi => mi.Name.SimpleName == "parameter").Name.FieldType).Name);

        // The name of a method's call names no variable, nor does the explicit Invoke of ?.Invoke.
        Assert.All(invocations.Where(mi => mi.Name.SimpleName is "Count" or "Invoke"), mi => Assert.Null(mi.Name.FieldType));
    }

    private static async Task<CompilationUnit> ParseAsync(string source)
    {
        var refs = await Assemblies.Net90.ResolveAsync(LanguageNames.CSharp, CancellationToken.None);
        var syntax = CSharpSyntaxTree.ParseText(source);
        var compilation = CSharpCompilation.Create("DelegateMemberCall", [syntax], refs,
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary,
                nullableContextOptions: NullableContextOptions.Enable));
        Assert.Empty(compilation.GetDiagnostics().Where(d => d.Severity == DiagnosticSeverity.Error));
        var cu = new CSharpParser().Parse(source, semanticModel: compilation.GetSemanticModel(syntax));
        Assert.Equal(source, new CSharpPrinter<object>().Print(cu));
        return cu;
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
