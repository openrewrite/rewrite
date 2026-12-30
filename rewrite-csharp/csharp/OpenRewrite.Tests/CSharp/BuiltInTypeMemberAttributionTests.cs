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
/// A built-in type such as <c>int</c> maps to a primitive, but its members are declared by its System type.
/// </summary>
public class BuiltInTypeMemberAttributionTests
{
    [Fact]
    public async Task MembersOfABuiltInTypeAreDeclaredByItsSystemType()
    {
        const string source = """
            class Use
            {
                int M(int a, int b, bool flag)
                {
                    var compared = a.CompareTo(b);
                    var parsed = int.Parse("1");
                    var max = int.MaxValue;
                    var text = flag.ToString();
                    return compared + parsed + max + text.Length;
                }
            }
            """;
        var refs = await Assemblies.Net90.ResolveAsync(LanguageNames.CSharp, CancellationToken.None);
        var syntax = CSharpSyntaxTree.ParseText(source);
        var compilation = CSharpCompilation.Create("BuiltIns", [syntax], refs,
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary));
        Assert.Empty(compilation.GetDiagnostics().Where(d => d.Severity == DiagnosticSeverity.Error));
        var cu = new CSharpParser().Parse(source, semanticModel: compilation.GetSemanticModel(syntax));
        var calls = new Dictionary<string, MethodInvocation>();
        var accesses = new Dictionary<string, FieldAccess>();
        new Collector(j =>
        {
            var printed = new CSharpPrinter<object>().Print(j).Trim();
            if (j is MethodInvocation mi) calls[printed] = mi;
            if (j is FieldAccess fa) accesses[printed] = fa;
        }).Visit(cu, 0);

        var compareTo = calls["a.CompareTo(b)"].MethodType!;
        var int32 = Assert.IsType<JavaType.Class>(compareTo.DeclaringType);
        Assert.Equal("System.Int32", int32.FullyQualifiedName);
        Assert.Equal(JavaType.FullyQualified.FullyQualifiedKind.Value, int32.ClassKind);
        Assert.Contains(int32.Methods!, m => m.Name == "CompareTo");
        Assert.Equal([JavaType.Primitive.Of(JavaType.PrimitiveKind.Int)], compareTo.ParameterTypes!);
        Assert.Same(int32, calls["int.Parse(\"1\")"].MethodType!.DeclaringType);
        var maxValue = Assert.IsType<JavaType.Variable>(accesses["int.MaxValue"].Name.Element.FieldType);
        Assert.Same(int32, maxValue.Owner);
        Assert.Equal("System.Boolean", TypeUtils.GetFullyQualifiedName(calls["flag.ToString()"].MethodType!.DeclaringType));
        // A value of a built-in type is still a primitive.
        Assert.Equal(JavaType.Primitive.Of(JavaType.PrimitiveKind.Int), calls["a.CompareTo(b)"].MethodType!.ReturnType);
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
