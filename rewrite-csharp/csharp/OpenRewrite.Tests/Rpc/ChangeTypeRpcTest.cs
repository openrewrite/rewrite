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
using OpenRewrite.CSharp.Rpc;
using OpenRewrite.Java;
using OpenRewrite.Test;
using ExecutionContext = OpenRewrite.Core.ExecutionContext;

namespace OpenRewrite.Tests.Rpc;

public class ChangeTypeRpcTest(RpcFixture fixture) : RpcRewriteTest(fixture)
{
    [Theory]
    [InlineData("Microsoft")]
    [InlineData("Acme")]
    public async Task PreservesCapitalizedNamespaces(string root)
    {
        // given
        const string source = "class C { public System.Web.Mvc.ActionResult Make() => new System.Web.Mvc.HttpStatusCodeResult(400); }";
        var declarations = CSharpSyntaxTree.ParseText("""
            namespace System.Web.Mvc {
                public class ActionResult { }
                public class HttpStatusCodeResult : ActionResult { public HttpStatusCodeResult(int status) { } }
            }
            """);
        var refs = await Assemblies.Net90.ResolveAsync(LanguageNames.CSharp, CancellationToken.None);
        var syntax = CSharpSyntaxTree.ParseText(source);
        var compilation = CSharpCompilation.Create("Before", [syntax, declarations], refs,
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary));
        var cu = new CSharpParser().Parse(source, semanticModel: compilation.GetSemanticModel(syntax));
        var server = RewriteRpcServer.Current!;
        var ctxId = Guid.NewGuid().ToString();
        server.StoreLocalObject(ctxId, new ExecutionContext());

        // when
        foreach (var (oldName, newName) in new[] { ("ActionResult", "ActionResult"), ("HttpStatusCodeResult", "StatusCodeResult") })
        {
            var recipe = server.PrepareRecipeOnRemote("org.openrewrite.java.ChangeType", new Dictionary<string, object?>
            {
                ["oldFullyQualifiedTypeName"] = "System.Web.Mvc." + oldName,
                ["newFullyQualifiedTypeName"] = root + ".AspNetCore.Mvc." + newName,
                ["ignoreDefinition"] = true
            });
            server.StoreLocalObject(cu.Id.ToString(), cu);
            cu = (CompilationUnit)server.VisitOnRemote(recipe.EditVisitor, cu.Id.ToString(),
                "org.openrewrite.csharp.tree.Cs$CompilationUnit", ctxId, new Dictionary<string, object?>());
        }

        // then
        var output = new CSharpPrinter<object>().Print(cu);
        Assert.Contains(root + ".AspNetCore.Mvc", output);
        Assert.DoesNotContain("System.Web", output);
        var targetDeclarations = CSharpSyntaxTree.ParseText($$"""
            namespace {{root}}.AspNetCore.Mvc {
                public class ActionResult { }
                public class StatusCodeResult : ActionResult { public StatusCodeResult(int status) { } }
            }
            """);
        var after = CSharpCompilation.Create("After", [CSharpSyntaxTree.ParseText(output), targetDeclarations], refs,
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary));
        Assert.DoesNotContain(after.GetDiagnostics(), d => d.Severity == DiagnosticSeverity.Error);
        var declaration = (ClassDeclaration)cu.Members.Single().Element;
        var method = (MethodDeclaration)declaration.Body.Statements.Single().Element;
        var returnType = Assert.IsAssignableFrom<JavaType.Class>(method.MethodType!.ReturnType);
        Assert.Equal(root + ".AspNetCore.Mvc.ActionResult", returnType.FullyQualifiedName);
        Assert.Null(returnType.OwningClass);
        var constructors = new List<NewClass>();
        new ConstructorFinder(constructors.Add).Visit(cu, 0);
        var constructor = Assert.Single(constructors);
        var constructedType = Assert.IsAssignableFrom<JavaType.Class>(constructor.Type);
        Assert.Equal(root + ".AspNetCore.Mvc.StatusCodeResult", constructedType.FullyQualifiedName);
        Assert.Null(constructedType.OwningClass);
        Assert.Equal(constructedType.FullyQualifiedName,
            Assert.IsAssignableFrom<JavaType.Class>(constructor.ConstructorType!.DeclaringType).FullyQualifiedName);
    }

    [Theory]
    [InlineData("Old.Box<int> f;", "New.Crate<int> f;")]
    [InlineData("global::Old.Box<int> f;", "New.Crate<int> f;")]
    [InlineData("Old.Box<Old.Box<int>> f;", "New.Crate<New.Crate<int>> f;")]
    [InlineData("Old.Box<int>.Lid f;", "New.Crate<int>.Lid f;")]
    [InlineData("Old.Box<int>.Cap<string> f;", "New.Crate<int>.Cap<string> f;")]
    [InlineData("object f = new Old.Box<int>();", "object f = new New.Crate<int>();")]
    [InlineData("int f = Old.Box<int>.Count;", "int f = New.Crate<int>.Count;")]
    [InlineData("int f = Old.Box<int>.Make();", "int f = New.Crate<int>.Make();")]
    [InlineData("int f = Old.Box<int>.Cap<string>.Size;", "int f = New.Crate<int>.Cap<string>.Size;")]
    [InlineData("string f = nameof(Old.Box<int>);", "string f = nameof(New.Crate<int>);")]
    public async Task KeepsTypeArgumentsOfQualifiedGenericNames(string before, string after)
    {
        var source = $"class C {{ {before} }}";
        const string members = """
            <T> {
                public static int Count;
                public static int Make() => 1;
                public class Lid { }
                public class Cap<U> { public static int Size; }
            }
            """;
        var declarations = CSharpSyntaxTree.ParseText(
            $"namespace Old {{ public class Box{members} }} namespace New {{ public class Crate{members} }}");
        var refs = await Assemblies.Net90.ResolveAsync(LanguageNames.CSharp, CancellationToken.None);
        var syntax = CSharpSyntaxTree.ParseText(source);
        var compilation = CSharpCompilation.Create("Before", [syntax, declarations], refs,
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary));
        Assert.DoesNotContain(compilation.GetDiagnostics(), d => d.Severity == DiagnosticSeverity.Error);
        var cu = new CSharpParser().Parse(source, semanticModel: compilation.GetSemanticModel(syntax));
        var server = RewriteRpcServer.Current!;
        var ctxId = Guid.NewGuid().ToString();
        server.StoreLocalObject(ctxId, new ExecutionContext());
        var recipe = server.PrepareRecipeOnRemote("org.openrewrite.java.ChangeType", new Dictionary<string, object?>
        {
            ["oldFullyQualifiedTypeName"] = "Old.Box`1",
            ["newFullyQualifiedTypeName"] = "New.Crate`1",
            ["ignoreDefinition"] = true
        });

        server.StoreLocalObject(cu.Id.ToString(), cu);
        cu = (CompilationUnit)server.VisitOnRemote(recipe.EditVisitor, cu.Id.ToString(),
            "org.openrewrite.csharp.tree.Cs$CompilationUnit", ctxId, new Dictionary<string, object?>());

        Assert.Equal($"class C {{ {after} }}", new CSharpPrinter<object>().Print(cu));
    }

    [Theory]
    [InlineData("Plain", "New.Crate", "class C { global::Plain a; }", "class C { global::New.Crate a; }")]
    [InlineData("Plain", "Crate", "class C { global::Plain a; }", "class C { global::Crate a; }")]
    [InlineData("Plain", "New.Outer$Crate", "class C { global::Plain a; }", "class C { global::New.Outer.Crate a; }")]
    [InlineData("Plain", "New.Crate", "class C { global :: /*x*/ Plain a; }", "class C { global :: /*x*/ New.Crate a; }")]
    [InlineData("Plain", "New.Crate", "class C { global::Plain.Inner a; }", "class C { global::New.Crate.Inner a; }")]
    [InlineData("Plain", "New.Crate", "class C { global :: Plain . Inner a; }", "class C { global :: New.Crate . Inner a; }")]
    [InlineData("Plain", "New.Crate", "class C { object a = new global::Plain(); }", "class C { object a = new global::New.Crate(); }")]
    [InlineData("Plain", "New.Crate", "class C { int a = global::Plain.Make(); }", "class C { int a = global::New.Crate.Make(); }")]
    [InlineData("Plain", "New.Crate", "class C { int a = global::Plain.Count; }", "class C { int a = global::New.Crate.Count; }")]
    [InlineData("Plain", "New.Crate", "class C { global::Top<global::Plain> a; }", "class C { global::Top<global::New.Crate> a; }")]
    [InlineData("Plain", "New.Crate", "using static global::Plain; class C { int a = Make(); }", "using static global::New.Crate; class C { int a = Make(); }")]
    [InlineData("Top`1", "New.Crate`1", "class C { global::Top<int> a; }", "class C { global::New.Crate<int> a; }")]
    [InlineData("Top`1", "New.Crate`1", "class C { global::Top<int>.Inner a; }", "class C { global::New.Crate<int>.Inner a; }")]
    [InlineData("Old.Item", "New.Crate", "class C { global::Old.Item a; }", "class C { New.Crate a; }")]
    [InlineData("Old.Item", "Old.Crate", "using X = Old; class C { X::Item a; }", "using X = Old; class C { X::Crate a; }")]
    [InlineData("Old.Item", "Old.Outer$Crate", "using X = Old; class C { X::Item a; }", "using X = Old; class C { X::Outer.Crate a; }")]
    [InlineData("Old.Item", "New.Crate", "using X = Old; class C { X::Item a; }", "using X = Old; class C { New.Crate a; }")]
    [InlineData("Old.Item", "New.Crate", "using X = Old; class C { X :: Item a; }", "using X = Old; class C { New.Crate a; }")]
    [InlineData("Old.Item", "New.Outer$Crate", "using X = Old; class C { X::Item a; }", "using X = Old; class C { New.Outer.Crate a; }")]
    [InlineData("Old.Item", "New.Crate", "using X = Old; class C { object a = new X::Item(); }", "using X = Old; class C { object a = new New.Crate(); }")]
    [InlineData("Old.Item", "New.Crate", "using X = Old; class C { global::Top<X::Item> a; }", "using X = Old; class C { global::Top<New.Crate> a; }")]
    [InlineData("Old.Box`1", "New.Crate`1", "using X = Old; class C { X::Box<int> a; }", "using X = Old; class C { New.Crate<int> a; }")]
    [InlineData("Old.Item", "Crate", "using X = Old; class C { X::Item a; }", "using X = Old; class C { global::Crate a; }")]
    [InlineData("Old.Box`1", "Top`1", "using X = Old; class C { X::Box<int> a; }", "using X = Old; class C { global::Top<int> a; }")]
    public Task RenamesAliasQualifiedNames(string oldName, string newName, string source, string expected) =>
        AssertRenames(oldName, newName, source, expected, """
            public class Plain { public class Inner { } public static int Count; public static int Make() => 1; }
            public class Top<T> { public class Inner { } }
            public class Crate { }
            namespace Old { public class Item { } public class Crate { } public class Box<T> { } public class Outer { public class Crate { } } }
            namespace New
            {
                public class Crate { public class Inner { } public static int Count; public static int Make() => 1; }
                public class Crate<T> { public class Inner { } }
                public class Outer { public class Crate { } }
            }
            """);

    [Theory]
    [InlineData("N.OldAttribute", "N.NewAttribute", "using N; [Old] class C { }", "using N; [New] class C { }")]
    [InlineData("N.OldAttribute", "N.NewAttribute", "using N; [Old(1)] class C { }", "using N; [New(1)] class C { }")]
    [InlineData("N.OldAttribute", "N.NewAttribute", "using X = N; [X::Old] class C { }", "using X = N; [X::New] class C { }")]
    [InlineData("N.BoxAttribute`1", "N.CrateAttribute`1", "using N; [Box<int>] class C { }", "using N; [Crate<int>] class C { }")]
    [InlineData("N.OldAttribute", "N.NewAttribute", "using N; [OldAttribute] class C { }", "using N; [NewAttribute] class C { }")]
    // the new name has no suffix to leave out
    [InlineData("N.OldAttribute", "N.Marker", "using N; [Old] class C { }", "using N; [Marker] class C { }")]
    [InlineData("N.Marker", "N.NewAttribute", "using N; [Marker] class C { }", "using N; [NewAttribute] class C { }")]
    // the short name is an alias
    [InlineData("N.OldAttribute", "N.NewAttribute", "using Old = N.OldAttribute; [Old] class C { }", "using Old = N.NewAttribute; [Old] class C { }")]
    [InlineData("N.OldAttribute", "N.NewAttribute", "namespace M { using Old = N.OldAttribute; [Old] class C { } }", "namespace M { using Old = N.NewAttribute; [Old] class C { } }")]
    [InlineData("N.OldAttribute", "N.NewAttribute", "using OldAttribute = N.OldAttribute; [Old] class C { }", "using OldAttribute = N.NewAttribute; [Old] class C { }")]
    // the short new name is taken
    [InlineData("N.OldAttribute", "N.NewAttribute", "using N; using New = N.Marker; [Old] class C { }", "using N; using New = N.Marker; [NewAttribute] class C { }")]
    [InlineData("N.OldAttribute", "N.NewAttribute", "using N; [Old] class C { class New : System.Attribute { } }", "using N; [NewAttribute] class C { class New : System.Attribute { } }")]
    public Task RenamesAttributesWrittenWithoutTheirSuffix(string oldName, string newName, string source, string expected) =>
        AssertRenames(oldName, newName, source, expected, """
            namespace N
            {
                public class OldAttribute : System.Attribute { public OldAttribute() { } public OldAttribute(int i) { } }
                public class NewAttribute : System.Attribute { public NewAttribute() { } public NewAttribute(int i) { } }
                public class Marker : System.Attribute { }
                public class BoxAttribute<T> : System.Attribute { }
                public class CrateAttribute<T> : System.Attribute { }
            }
            """, attributes: true);

    private static async Task AssertRenames(string oldName, string newName, string source, string expected, string declared,
        bool attributes = false)
    {
        // given
        var declarations = CSharpSyntaxTree.ParseText(declared);
        var refs = await Assemblies.Net90.ResolveAsync(LanguageNames.CSharp, CancellationToken.None);
        var syntax = CSharpSyntaxTree.ParseText(source);
        var compilation = CSharpCompilation.Create("Before", [syntax, declarations], refs,
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary));
        Assert.DoesNotContain(compilation.GetDiagnostics(), d => d.Severity == DiagnosticSeverity.Error);
        var before = new CSharpParser().Parse(source, semanticModel: compilation.GetSemanticModel(syntax));
        var server = RewriteRpcServer.Current!;
        var ctxId = Guid.NewGuid().ToString();
        server.StoreLocalObject(ctxId, new ExecutionContext());

        // when
        var recipe = server.PrepareRecipeOnRemote("org.openrewrite.java.ChangeType", new Dictionary<string, object?>
        {
            ["oldFullyQualifiedTypeName"] = oldName,
            ["newFullyQualifiedTypeName"] = newName,
            ["ignoreDefinition"] = true
        });
        server.StoreLocalObject(before.Id.ToString(), before);
        var after = (CompilationUnit)server.VisitOnRemote(recipe.EditVisitor, before.Id.ToString(),
            "org.openrewrite.csharp.tree.Cs$CompilationUnit", ctxId, new Dictionary<string, object?>());

        // then
        Assert.Equal(expected, new CSharpPrinter<object>().Print(after));
        var expectedSyntax = CSharpSyntaxTree.ParseText(expected);
        compilation = CSharpCompilation.Create("After", [expectedSyntax, declarations], refs,
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary));
        Assert.DoesNotContain(compilation.GetDiagnostics(), d => d.Severity == DiagnosticSeverity.Error);
        var model = compilation.GetSemanticModel(expectedSyntax);
        var parsed = new CSharpParser().Parse(expected, semanticModel: model);
        var fresh = new Dictionary<SourceFile, RewriteTest.FreshParse> { [after] = new(expectedSyntax, parsed, model) };
        TreeShapes.AssertParserShaped(new ChangeType(), [new Result(before, after)], fresh);
        if (attributes)
        {
            // ChangeType leaves the constructor an attribute calls as it is, so only the other types are checked
            Assert.DoesNotContain(TypeAttribution.Find(after, model, owners: false),
                d => d.Property != nameof(CalledMethod) && d.Actual.Contains(oldName));
            return;
        }
        TypeAttribution.AssertRecipeOutput(new ChangeType(), [new Result(before, after)], fresh);
    }

    private sealed class ChangeType : OpenRewrite.Core.Recipe
    {
        public override string DisplayName => "Change type";
        public override string Description => "Names the Java recipe in failures.";
    }

    private sealed class ConstructorFinder(Action<NewClass> callback) : CSharpVisitor<int>
    {
        public override J VisitNewClass(NewClass nc, int p)
        {
            callback(nc);
            return base.VisitNewClass(nc, p);
        }
    }
}
