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
using OpenRewrite.CSharp;
using OpenRewrite.Java;
using OpenRewrite.Test;

namespace OpenRewrite.Tests.CSharp;

public class ConstructorAttributionTests
{
    [Fact]
    public async Task DeclarationsShareActualSymbolTypesAndParameterOwners()
    {
        const string source = """
            partial class Outer<T> {
                public class Inner {
                    static Inner() { }
                    public Inner(ref T value, int count = 0) { }
                    private Inner(T value) : this(ref value, 1) { }
                    public void Ordinary(T value) { }
                }
            }
            partial class Outer<T> { }
            record R(int X) { public R() : this(0) { } }
            """;
        var refs = await Assemblies.Net90.ResolveAsync(LanguageNames.CSharp, CancellationToken.None);
        var syntax = CSharpSyntaxTree.ParseText(source);
        var compilation = CSharpCompilation.Create("Constructors", [syntax], refs,
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary));
        Assert.Empty(compilation.GetDiagnostics().Where(d => d.Severity == DiagnosticSeverity.Error));
        var model = compilation.GetSemanticModel(syntax);
        var mapping = new CSharpTypeMapping(model);
        foreach (var declaration in syntax.GetRoot().DescendantNodes().OfType<BaseMethodDeclarationSyntax>()
                     .Where(n => n is ConstructorDeclarationSyntax or MethodDeclarationSyntax))
        {
            var symbol = Assert.IsAssignableFrom<IMethodSymbol>(model.GetDeclaredSymbol(declaration));
            var method = Assert.IsType<JavaType.Method>(mapping.MethodType(declaration));
            Assert.Equal(symbol.Name, method.Name);
            Assert.Same(mapping.MapType(symbol.ContainingType), method.DeclaringType);
            Assert.Same(mapping.MapType(symbol.MethodKind == MethodKind.Constructor
                ? symbol.ContainingType : symbol.ReturnType), method.ReturnType);
            foreach (var parameter in declaration.ParameterList.Parameters)
            {
                var variable = Assert.IsType<JavaType.Variable>(mapping.VariableType(parameter));
                Assert.Same(method, variable.Owner);
                Assert.Same(mapping.MapType(model.GetDeclaredSymbol(parameter)!.Type), variable.Type);
            }
        }
        var cu = new CSharpParser().Parse(source, semanticModel: model);
        Assert.Equal(source, new CSharpPrinter<object>().Print(cu));
        var visitor = new ConstructorVisitor();
        visitor.Visit(cu, 0);
        Assert.Equal(4, visitor.Constructors);
    }

    [Theory]
    [InlineData("class C() { }")]
    [InlineData("record C();")]
    [InlineData("class C(int x) { }")]
    [InlineData("struct C(int x) { }")]
    [InlineData("record C(int X);")]
    [InlineData("record struct C(int X);")]
    public async Task PrimaryConstructorUsesItsDeclaringSyntax(string source)
    {
        var refs = await Assemblies.Net90.ResolveAsync(LanguageNames.CSharp, CancellationToken.None);
        var syntax = CSharpSyntaxTree.ParseText(source);
        var compilation = CSharpCompilation.Create("Primary", [syntax], refs,
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary));
        Assert.Empty(compilation.GetDiagnostics().Where(d => d.Severity == DiagnosticSeverity.Error));
        var model = compilation.GetSemanticModel(syntax);
        var declaration = syntax.GetRoot().DescendantNodes().OfType<TypeDeclarationSyntax>().Single();
        var parameter = declaration.ParameterList!.Parameters.FirstOrDefault();
        var mapping = new CSharpTypeMapping(model);
        var method = Assert.IsType<JavaType.Method>(mapping.MethodType(declaration.ParameterList));
        if (parameter != null) Assert.Same(method, mapping.VariableType(parameter)!.Owner);
        Assert.Equal(".ctor", method.Name);
        var cu = new CSharpParser().Parse(source, semanticModel: model);
        var type = Assert.IsType<ClassDeclaration>(cu.Members[0].Element);
        var ctor = Assert.IsType<MethodDeclaration>(type.Body.Statements[0].Element);
        Assert.NotNull(ctor.MethodType);
        Assert.Same(ctor.MethodType, ctor.Name.Type);
        Assert.Equal(source, new CSharpPrinter<object>().Print(cu));
    }

    [Fact]
    public async Task PrimaryConstructorBaseCallCarriesTheBaseConstructor()
    {
        const string source = """
            class Base { protected Base(int x) { } }
            class Derived(int x) : Base(x) { }
            record BaseRec(int A);
            record DerivedRec(int A, int B) : BaseRec(A);
            """;
        var refs = await Assemblies.Net90.ResolveAsync(LanguageNames.CSharp, CancellationToken.None);
        var syntax = CSharpSyntaxTree.ParseText(source);
        var compilation = CSharpCompilation.Create("BaseCalls", [syntax], refs,
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary));
        Assert.Empty(compilation.GetDiagnostics().Where(d => d.Severity == DiagnosticSeverity.Error));
        var cu = new CSharpParser().Parse(source, semanticModel: compilation.GetSemanticModel(syntax));
        Assert.Equal(source, new CSharpPrinter<object>().Print(cu));
        var types = cu.Members.Select(m => Assert.IsType<ClassDeclaration>(m.Element)).ToList();

        var baseConstructor = Assert.IsType<MethodDeclaration>(types[0].Body.Statements[0].Element).MethodType;
        var baseCall = Assert.IsType<TypeWithArguments>(types[1].Extends!.Element);
        Assert.NotNull(baseConstructor);
        Assert.Same(baseConstructor, Assert.Single(baseCall.Markers.MarkerList.OfType<CalledMethod>()).MethodType);

        var recordConstructor = Assert.IsType<MethodDeclaration>(types[2].Body.Statements[0].Element).MethodType;
        var recordCall = Assert.IsType<TypeWithArguments>(types[3].Extends!.Element);
        Assert.Equal(".ctor", recordConstructor!.Name);
        Assert.Same(recordConstructor, Assert.Single(recordCall.Markers.MarkerList.OfType<CalledMethod>()).MethodType);
    }

    [Fact]
    public void WithoutSemanticModelDoesNotInventBindings()
    {
        const string source = "class C { C(ref Missing value) { } }";
        var cu = new CSharpParser().Parse(source);
        var type = Assert.IsType<ClassDeclaration>(cu.Members[0].Element);
        var ctor = Assert.IsType<MethodDeclaration>(type.Body.Statements[0].Element);
        Assert.Null(ctor.MethodType);
        Assert.Null(ctor.Name.Type);
        Assert.Equal(source, new CSharpPrinter<object>().Print(cu));
    }

    [Fact]
    public async Task PartialConstructorDeclarationsUseActualSymbols()
    {
        const string source = "partial class C { public partial C(int x); public partial C(int x) { } }";
        var refs = await Assemblies.Net90.ResolveAsync(LanguageNames.CSharp, CancellationToken.None);
        var syntax = CSharpSyntaxTree.ParseText(source, new CSharpParseOptions(LanguageVersion.Preview));
        var compilation = CSharpCompilation.Create("Partial", [syntax], refs,
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary));
        Assert.Empty(compilation.GetDiagnostics().Where(d => d.Severity == DiagnosticSeverity.Error));
        var model = compilation.GetSemanticModel(syntax);
        var mapping = new CSharpTypeMapping(model);
        foreach (var declaration in syntax.GetRoot().DescendantNodes().OfType<ConstructorDeclarationSyntax>())
        {
            var method = Assert.IsType<JavaType.Method>(mapping.MethodType(declaration));
            Assert.Equal(model.GetDeclaredSymbol(declaration)!.Name, method.Name);
            Assert.Same(method, mapping.VariableType(declaration.ParameterList.Parameters.Single())!.Owner);
        }
    }

    [Fact]
    public async Task UnresolvedParameterRemainsUnknown()
    {
        const string source = "class C { C(Missing value) { } }";
        var refs = await Assemblies.Net90.ResolveAsync(LanguageNames.CSharp, CancellationToken.None);
        var syntax = CSharpSyntaxTree.ParseText(source);
        var compilation = CSharpCompilation.Create("Unresolved", [syntax], refs);
        Assert.Contains(compilation.GetDiagnostics(), d => d.Id == "CS0246");
        var model = compilation.GetSemanticModel(syntax);
        var mapping = new CSharpTypeMapping(model);
        var declaration = syntax.GetRoot().DescendantNodes().OfType<ConstructorDeclarationSyntax>().Single();
        var method = Assert.IsType<JavaType.Method>(mapping.MethodType(declaration));
        Assert.IsType<JavaType.Unknown>(method.ParameterTypes!.Single());
        Assert.Same(method, mapping.VariableType(declaration.ParameterList.Parameters.Single())!.Owner);
    }

    [Fact]
    public async Task AnAttributeCarriesTheConstructorItsArgumentsChoose()
    {
        const string source = """
            using System;
            [AttributeUsage(AttributeTargets.All, AllowMultiple = true)]
            class TagAttribute : Attribute
            {
                public TagAttribute() { }
                public TagAttribute(string name) { }
                public int Order { get; set; }
            }
            [Tag]
            [Tag("x", Order = 1)]
            [System.Obsolete("old")]
            class C { }
            """;
        var refs = await Assemblies.Net90.ResolveAsync(LanguageNames.CSharp, CancellationToken.None);
        var syntax = CSharpSyntaxTree.ParseText(source);
        var compilation = CSharpCompilation.Create("Attributes", [syntax], refs,
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary));
        Assert.Empty(compilation.GetDiagnostics().Where(d => d.Severity == DiagnosticSeverity.Error));
        var cu = new CSharpParser().Parse(source, semanticModel: compilation.GetSemanticModel(syntax));
        Assert.Equal(source, new CSharpPrinter<object>().Print(cu));
        var tag = cu.Members.Select(m => m.Element is AnnotatedStatement annotated ? annotated.Statement : m.Element)
            .OfType<ClassDeclaration>().First();
        var constructors = tag.Body.Statements.Select(s => s.Element).OfType<MethodDeclaration>()
            .Select(m => m.MethodType).ToList();

        var visitor = new AttributeVisitor();
        visitor.Visit(cu, 0);

        var called = visitor.Attributes
            .Select(a => Assert.Single(a.Markers.MarkerList.OfType<CalledMethod>()).MethodType)
            .ToList();
        Assert.Equal(4, called.Count);
        var usage = Assert.IsType<JavaType.Method>(called[0]);
        Assert.Equal("System.AttributeUsageAttribute", Assert.IsType<JavaType.Class>(usage.DeclaringType).FullyQualifiedName);
        Assert.Equal(["System.AttributeTargets"],
            usage.ParameterTypes.Select(t => Assert.IsType<JavaType.Class>(t).FullyQualifiedName));
        // The arguments choose among the attribute's own constructors. A named property plays no part.
        Assert.Same(constructors[0], called[1]);
        Assert.Same(constructors[1], called[2]);
        var obsolete = Assert.IsType<JavaType.Method>(called[3]);
        Assert.Equal(".ctor", obsolete.Name);
        Assert.Equal("System.ObsoleteAttribute", Assert.IsType<JavaType.Class>(obsolete.DeclaringType).FullyQualifiedName);
    }

    [Fact]
    public void AnAttributeWithoutASemanticModelCarriesNoConstructor()
    {
        const string source = "[Tag(\"x\")] class C { }";
        var cu = new CSharpParser().Parse(source);
        Assert.Equal(source, new CSharpPrinter<object>().Print(cu));

        var visitor = new AttributeVisitor();
        visitor.Visit(cu, 0);

        Assert.Empty(Assert.Single(visitor.Attributes).Markers.MarkerList.OfType<CalledMethod>());
    }

    private class AttributeVisitor : CSharpVisitor<int>
    {
        public List<Annotation> Attributes { get; } = [];

        public override J VisitAnnotation(Annotation annotation, int p)
        {
            Attributes.Add(annotation);
            return base.VisitAnnotation(annotation, p);
        }
    }

    private class ConstructorVisitor : CSharpVisitor<int>
    {
        public int Constructors;
        public override J VisitMethodDeclaration(MethodDeclaration method, int p)
        {
            if (method.ReturnTypeExpression == null && method.Name.SimpleName != "<constructor>")
            {
                Constructors++;
                var type = Assert.IsType<JavaType.Method>(method.MethodType);
                Assert.Same(type, method.Name.Type);
                if (method.DefaultValue?.Element is MethodInvocation initializer)
                {
                    Assert.NotNull(initializer.MethodType);
                    Assert.Equal(".ctor", initializer.MethodType.Name);
                    Assert.Same(initializer.MethodType, initializer.Name.Type);
                }
                foreach (var parameter in method.Parameters.Elements.Select(x => x.Element).OfType<VariableDeclarations>())
                    foreach (var variable in parameter.Variables)
                        Assert.Same(type, ((JavaType.Variable)variable.Element.Name.FieldType!).Owner);
            }
            return base.VisitMethodDeclaration(method, p);
        }
    }
}
