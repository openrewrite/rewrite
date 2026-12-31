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
using Microsoft.CodeAnalysis.CSharp;
using OpenRewrite.Core;
using OpenRewrite.CSharp;
using OpenRewrite.CSharp.Format;
using OpenRewrite.CSharp.Template;
using OpenRewrite.Java;
using OpenRewrite.Test;
using ExecutionContext = OpenRewrite.Core.ExecutionContext;

namespace OpenRewrite.Tests.Format;

public class AutoFormatTests : RewriteTest
{
    private readonly CSharpParser _parser = new();
    private readonly CSharpPrinter<int> _printer = new();

    [Fact]
    public void FormatsBasicClass()
    {
        const string before = """
            class Foo{
            void Bar(){
            int x=1;
            }
            }
            """;

        var cu = _parser.Parse(before);
        var formatted = RoslynFormatter.Format(cu);

        var result = _printer.Print(formatted);
        // Roslyn should add proper indentation
        Assert.Contains("    void Bar()", result);
        Assert.Contains("    {", result);
    }

    /// <summary>
    /// The branch the build compiles comes first in an attributed tree, whichever it is. The formatted source is
    /// parsed without the build's symbols, but has to match the tree branch by branch.
    /// </summary>
    [Theory]
    [InlineData]
    [InlineData("A")]
    [InlineData("B")]
    [InlineData("A", "B")]
    public void FormatsAFileWhicheverConditionalBranchTheBuildCompiles(params string[] buildSymbols)
    {
        const string before = """
            class C
            {
                void M()
                {
                int x=1;
                }
            #if A
                int _a;
            #elif B
                int _b1;
                int _b2;
            #endif
            }
            """;
        var syntax = CSharpSyntaxTree.ParseText(before,
            CSharpParseOptions.Default.WithPreprocessorSymbols(buildSymbols));
        var model = CSharpCompilation.Create("Branches", [syntax]).GetSemanticModel(syntax);

        var formatted = _printer.Print(RoslynFormatter.Format(_parser.Parse(before, semanticModel: model)));

        Assert.Equal(before.Replace("    int x=1;", "        int x = 1;"), formatted);
    }

    /// <summary>
    /// Roslyn always indents the members of a namespace with braces, but this file leaves them flush.
    /// </summary>
    [Fact]
    public void FormatKeepsTheMembersOfANamespaceFlushWhereTheFileDoes()
    {
        var cu = _parser.Parse(
            "namespace N\n{\nclass C\n{\n    int x;\n    void M()\n    {\n    Foo();\n    }\n}\n}\n");

        var formatted = _printer.Print(RoslynFormatter.Format(cu));

        Assert.Equal("namespace N\n{\nclass C\n{\n    int x;\n    void M()\n    {\n        Foo();\n    }\n}\n}\n",
            formatted);
    }

    /// <summary>
    /// The first member of such a namespace moves to its column too, on the line the file gives it.
    /// </summary>
    [Fact]
    public void FormatMovesTheFirstMemberOfANamespaceFlushWhereTheFileDoes()
    {
        var cu = _parser.Parse("namespace N\n{\n    class B\n    {\n    int y;\n    }\nclass A\n{\n    int x;\n}\n}\n");

        var formatted = _printer.Print(RoslynFormatter.Format(cu, FindFirst<ClassDeclaration>(cu), stopAfter: null));

        Assert.Equal("namespace N\n{\nclass B\n{\n    int y;\n}\nclass A\n{\n    int x;\n}\n}\n", formatted);
    }

    [Fact]
    public void FormatsUsingStatements()
    {
        const string before = """
            using System;
            using System.Collections.Generic;

            namespace Test
            {
                class Foo
                {
                }
            }
            """;

        var cu = _parser.Parse(before);
        var formatted = RoslynFormatter.Format(cu);

        // Already well-formatted — should be unchanged
        Assert.Equal(before, _printer.Print(formatted));
    }

    [Fact]
    public void PreservesIdAfterFormat()
    {
        const string source = """
            class Foo
            {
                void Bar() { }
            }
            """;

        var cu = _parser.Parse(source);
        var formatted = RoslynFormatter.Format(cu);

        Assert.Equal(cu.Id, formatted.Id);
    }

    [Fact]
    public void FormatsSpacingAroundOperators()
    {
        const string before = """
            class Foo
            {
                void Bar()
                {
                    int x=1+2;
                }
            }
            """;

        var cu = _parser.Parse(before);
        var formatted = RoslynFormatter.Format(cu);
        var result = _printer.Print(formatted);

        Assert.Contains("int x = 1 + 2;", result);
    }

    [Fact]
    public void HandlesAlreadyFormattedCode()
    {
        const string source = """
            using System;

            namespace Test
            {
                public class Foo
                {
                    public void Bar()
                    {
                        var x = 1;
                    }
                }
            }
            """;

        var cu = _parser.Parse(source);
        var formatted = RoslynFormatter.Format(cu);

        // Should be unchanged
        Assert.Equal(source, _printer.Print(formatted));
    }

    [Fact]
    public void WellFormattedCodeReturnsReferentiallyIdenticalTree()
    {
        const string source = """
            using System;

            namespace Test
            {
                public class Foo
                {
                    private int _x;

                    public int Add(int a, int b)
                    {
                        var result = a + b;
                        _x = result;
                        return result;
                    }

                    public void DoNothing()
                    {
                    }
                }
            }
            """;

        var cu = _parser.Parse(source);
        var formatted = RoslynFormatter.Format(cu);

        // When source is already well-formatted, the formatter should short-circuit
        // and return the exact same object — no parse, no reconcile, no allocation
        Assert.True(ReferenceEquals(cu, formatted),
            "Expected the same object reference when formatting already well-formatted code");
    }

    [Fact]
    public void RoslynFormatterExpandsSingleLineBlocks()
    {
        const string before = "class Foo{void Bar(){int x=1;}}";
        var formatted = RoslynFormatter.FormatWithRoslyn(before, CSharpFormatStyle.Default);

        // With WrappingPreserveSingleLine=false, Roslyn expands single-line blocks
        Assert.Contains("class Foo", formatted);
        Assert.NotEqual(before, formatted);
    }

    [Fact]
    public void RoslynFormatterRespectsKnrBraceStyle()
    {
        const string source = "class Foo\n{\n    void Bar()\n    {\n    }\n}\n";

        // Default (Allman) keeps braces on new lines
        var allman = RoslynFormatter.FormatWithRoslyn(source, CSharpFormatStyle.Default);
        Assert.Contains("class Foo\n{", allman);
        Assert.Contains("void Bar()\n    {", allman);

        // K&R style: braces on same line as declaration
        var knrStyle = new CSharpFormatStyle(Guid.NewGuid(),
            newLinesForBracesInTypes: false,
            newLinesForBracesInMethods: false,
            newLinesForBracesInControlBlocks: false);

        var knr = RoslynFormatter.FormatWithRoslyn(source, knrStyle);
        Assert.Contains("class Foo {", knr);
        Assert.Contains("void Bar() {", knr);
    }

    [Fact]
    public void RoslynFormatterRespectsSpaceAfterCast()
    {
        const string source = "class C { void M() { var x = (int)y; } }";

        // Default: no space after cast
        var noSpace = RoslynFormatter.FormatWithRoslyn(source, CSharpFormatStyle.Default);
        Assert.Contains("(int)y", noSpace);

        // With SpaceAfterCast=true
        var withSpaceStyle = new CSharpFormatStyle(Guid.NewGuid(), spaceAfterCast: true);

        var withSpace = RoslynFormatter.FormatWithRoslyn(source, withSpaceStyle);
        Assert.Contains("(int) y", withSpace);
    }
    [Fact]
    public void IntegrationAutoFormatVisitorOnIllFormattedSource()
    {
        // A deliberately ill-formatted C# file with multiple issues:
        // - missing spaces around operators and after keywords
        // - wrong indentation throughout
        // - inconsistent brace placement
        // - cramped parameter lists
        const string before =
            "using System;\n" +
            "using System.Collections.Generic;\n" +
            "namespace MyApp{\n" +
            "public class Calculator{\n" +
            "private readonly List<int> _history=new List<int>();\n" +
            "public int Add(int a,int b){\n" +
            "var result=a+b;\n" +
            "_history.Add(result);\n" +
            "return result;\n" +
            "}\n" +
            "public int Subtract(int a,int b){\n" +
            "var result=a-b;\n" +
            "_history.Add(result);\n" +
            "return result;\n" +
            "}\n" +
            "public List<int> GetHistory(){\n" +
            "return _history;\n" +
            "}\n" +
            "}\n" +
            "}\n";

        var cu = _parser.Parse(before);

        // Run through the AutoFormatVisitor, same as a recipe would
        var visitor = new AutoFormatVisitor<int>();
        var result = visitor.Visit(cu, 0);
        Assert.NotNull(result);

        var formatted = _printer.Print(result);

        // Verify the formatter actually changed something
        Assert.NotEqual(before, formatted);

        // Verify structural corrections Roslyn makes:

        // 1. Spaces around operators
        Assert.Contains("a + b", formatted);
        Assert.Contains("a - b", formatted);

        // 2. Spaces after commas in parameter lists
        Assert.Contains("int a, int b", formatted);

        // 3. Space in field initializer
        Assert.Contains("_history = new", formatted);

        // 4. Class members should be indented (Roslyn adds 4-space indent inside namespace + class)
        Assert.Contains("private readonly", formatted);
        Assert.Contains("public int Add", formatted);

        // 5. Verify it still round-trips (reparse + reprint = same)
        var reparsed = _parser.Parse(formatted);
        var reprinted = _printer.Print(reparsed);
        Assert.Equal(formatted, reprinted);

        // 6. Verify the original tree's ID is preserved
        Assert.Equal(cu.Id, ((CompilationUnit)result).Id);
    }

    [Fact]
    public void IntegrationAutoFormatVisitorPreservesWellFormattedCode()
    {
        // Well-formatted code should pass through unchanged
        const string source = """
            using System;

            namespace MyApp
            {
                public class Greeter
                {
                    private readonly string _name;

                    public Greeter(string name)
                    {
                        _name = name;
                    }

                    public string Greet()
                    {
                        return $"Hello, {_name}!";
                    }
                }
            }
            """;

        var cu = _parser.Parse(source);

        var visitor = new AutoFormatVisitor<int>();
        var result = visitor.Visit(cu, 0)!;

        Assert.Equal(source, _printer.Print(result));
    }

    [Fact]
    public void IntegrationAutoFormatVisitorHandlesProperties()
    {
        const string before = """
            class Person{
            public string Name{get;set;}
            public int Age{get;set;}
            public string FullName=>$"{Name} ({Age})";
            }
            """;

        var cu = _parser.Parse(before);

        var visitor = new AutoFormatVisitor<int>();
        var result = visitor.Visit(cu, 0)!;
        var formatted = _printer.Print(result);

        // Proper indentation of properties
        Assert.Contains("\n    public string Name", formatted);
        Assert.Contains("\n    public int Age", formatted);

        // Auto-property accessors are expanded to multi-line by whole-CU formatting
        // (WrappingPreserveSingleLine=false causes Roslyn to expand single-line blocks)
        Assert.Contains("get;", formatted);
        Assert.Contains("set;", formatted);

        // Expression-bodied member spacing
        Assert.Contains("FullName =>", formatted);
    }

    [Fact]
    public void SubtreeAutoFormatReturnsSubtreeNotCompilationUnit()
    {
        // Verify that AutoFormat on a subtree returns the subtree type, not CompilationUnit
        const string source =
            "class Foo{\n" +
            "void Bar(){\n" +
            "int x=1+2;\n" +
            "}\n" +
            "}\n";

        var cu = _parser.Parse(source);

        // Get the class declaration from the CU to use as the subtree target
        var classDecl = cu.Members[0].Element as ClassDeclaration;
        Assert.NotNull(classDecl);

        // Build a cursor chain: root → CU → classDecl
        var rootCursor = new Cursor(null, Cursor.ROOT_VALUE);
        var cuCursor = new Cursor(rootCursor, cu);
        var classCursor = new Cursor(cuCursor, classDecl);

        // AutoFormat the class declaration subtree
        var formatted = new AutoFormatVisitor<int>().Format(classDecl, classCursor);

        // The result should be a ClassDeclaration, not a CompilationUnit
        Assert.IsType<ClassDeclaration>(formatted);
        Assert.IsNotType<CompilationUnit>(formatted);

        // Should preserve the original node's ID
        Assert.Equal(classDecl.Id, formatted.Id);

        // Should have formatted whitespace applied
        var printed = _printer.Print(formatted);
        Assert.Contains("x = 1 + 2", printed);
    }

    [Fact]
    public void FormatSubtreeDirectCall()
    {
        const string source =
            "class Foo\n" +
            "{\n" +
            "    void Bar()\n" +
            "    {\n" +
            "        int x=1+2;\n" +
            "    }\n" +
            "}\n";

        var cu = _parser.Parse(source);

        // Find the method body block
        var classDecl = cu.Members[0].Element as ClassDeclaration;
        var method = classDecl!.Body.Statements[0].Element as MethodDeclaration;
        var body = method!.Body!;

        // Structurally modify the body: strip its prefix to create a new object with the same ID
        var modifiedBody = body.WithPrefix(Space.Empty);

        // FormatSubtree should splice modifiedBody into the CU, format, and extract it
        var formatted = RoslynFormatter.FormatSubtree(cu, body.Id, modifiedBody, stopAfter: null);

        var printed = _printer.Print(formatted);
        Assert.Contains("x = 1 + 2", printed);
    }

    [Fact]
    public void SubtreeAutoFormatWorksAfterStructuralChange()
    {
        // Source has a for loop with no braces
        const string source =
            "class Foo\n" +
            "{\n" +
            "    void Bar()\n" +
            "    {\n" +
            "        for (int i = 0; i < 10; i++)\n" +
            "            DoWork();\n" +
            "    }\n" +
            "    void DoWork() { }\n" +
            "}\n";

        var cu = _parser.Parse(source);

        // Find the for loop
        ForLoop? forLoop = null;
        new ForLoopFinder(f => forLoop = f).Visit(cu, 0);
        Assert.NotNull(forLoop);

        // Structurally modify: wrap body in a Block with empty spaces
        var stmt = forLoop.Body.Element;
        var stmtPadded = new JRightPadded<Statement>(stmt, Space.Empty, Markers.Empty);
        var block = new Block(
            Guid.NewGuid(),
            Space.Empty,
            Markers.Empty,
            new JRightPadded<bool>(false, Space.Empty, Markers.Empty),
            new List<JRightPadded<Statement>> { stmtPadded },
            Space.Empty
        );
        var modifiedForLoop = forLoop.WithBody(forLoop.Body.WithElement(block));

        // Build cursor: root → CU → forLoop (points to OLD forLoop in old CU)
        var rootCursor = new Cursor(null, Cursor.ROOT_VALUE);
        var cuCursor = new Cursor(rootCursor, cu);
        var forCursor = new Cursor(cuCursor, forLoop);

        // AutoFormat the modified subtree
        var formatted = new AutoFormatVisitor<int>().Format(modifiedForLoop, forCursor);

        // The result should have properly indented braces
        var printed = _printer.Print(formatted);
        Assert.Contains("{\n", printed);
        Assert.Contains("DoWork();", printed);
        // The block should NOT be left with empty spaces (unformatted)
        Assert.DoesNotContain("{DoWork", printed);
    }

    [Fact]
    public void AutoFormatFromVisitorWithExplicitCursor()
    {
        // Verify AutoFormat works when called from inside a visitor using the
        // extension method with the visitor's cursor, matching JS/Python pattern
        const string source =
            "class Foo\n" +
            "{\n" +
            "    void Bar()\n" +
            "    {\n" +
            "        for (int i = 0; i < 10; i++)\n" +
            "            DoWork();\n" +
            "    }\n" +
            "    void DoWork() { }\n" +
            "}\n";

        var cu = _parser.Parse(source);

        // Run a visitor that wraps the for-loop body in a block and auto-formats
        var visitor = new WrapForBodyInBlock();
        var result = visitor.Visit(cu, 0)!;

        var printed = _printer.Print(result);
        // The block should be properly formatted, not left with empty spaces
        Assert.Contains("{\n", printed);
        Assert.DoesNotContain("{DoWork", printed);
    }

    /// <summary>
    /// Visitor that wraps a for-loop's body in a Block and calls AutoFormat
    /// using the extension method with an explicit cursor — the same pattern
    /// used in JS and Python.
    /// </summary>
    private class WrapForBodyInBlock : CSharpVisitor<int>
    {
        public override J VisitForLoop(ForLoop forLoop, int p)
        {
            var fl = (ForLoop)base.VisitForLoop(forLoop, p);

            // Only wrap if body is not already a block
            if (fl.Body.Element is Block)
                return fl;

            var stmt = fl.Body.Element;
            var stmtPadded = new JRightPadded<Statement>(stmt, Space.Empty, Markers.Empty);
            var block = new Block(
                Guid.NewGuid(),
                Space.Empty,
                Markers.Empty,
                new JRightPadded<bool>(false, Space.Empty, Markers.Empty),
                new List<JRightPadded<Statement>> { stmtPadded },
                Space.Empty
            );
            var modified = fl.WithBody(fl.Body.WithElement(block));

            return AutoFormat(modified, p, Cursor.ParentTree);
        }
    }

    [Fact]
    public void FormatSubtreeFallsBackWhenSpliceFails()
    {
        const string source =
            "class Foo\n" +
            "{\n" +
            "    void Bar()\n" +
            "    {\n" +
            "        int x = 1;\n" +
            "    }\n" +
            "}\n";

        var cu = _parser.Parse(source);

        // Create a simple block with a brand-new ID that doesn't exist in the CU
        var block = new Block(
            Guid.NewGuid(),
            Space.Empty,
            Markers.Empty,
            new JRightPadded<bool>(false, Space.Empty, Markers.Empty),
            new List<JRightPadded<Statement>>(),
            Space.Empty
        );

        // FormatSubtree with a nonexistent nodeToReplaceId — splice will fail
        var result = RoslynFormatter.FormatSubtree(cu, Guid.NewGuid(), block, stopAfter: null);

        // Should not throw — should return the replacement unchanged
        Assert.NotNull(result);
        Assert.Equal(block.Id, result.Id);
    }

    [Fact]
    public void FormatSubtreeDoesNotCorruptUnrelatedWhitespace()
    {
        // Reproducer for autoformat corrupting whitespace in base type lists
        // and async modifiers when a method body subtree is formatted.
        const string source =
            "using System;\n" +
            "using System.Threading.Tasks;\n" +
            "\n" +
            "public class TestObj : IComparable<TestObj?>, IEquatable<TestObj?>\n" +
            "{\n" +
            "    public int CompareTo(TestObj? other) => 0;\n" +
            "    public bool Equals(TestObj? other) => false;\n" +
            "\n" +
            "    public async Task<int> RunAsync()\n" +
            "    {\n" +
            "        return await Task.FromResult(0);\n" +
            "    }\n" +
            "}\n";

        var cu = _parser.Parse(source);
        var originalPrinted = _printer.Print(cu);
        Assert.Equal(source, originalPrinted);

        // Find the first method body (simulating a localized change via FormatSubtree)
        var classDecl = cu.Members[0].Element as ClassDeclaration;
        Assert.NotNull(classDecl);
        var method = classDecl.Body.Statements[0].Element as MethodDeclaration;
        Assert.NotNull(method);
        var body = method.Body!;

        // 1. Test FormatSubtree path (used by template application):
        //    Splice the unmodified body back and format — should be a no-op
        var subtreeResult = RoslynFormatter.FormatSubtree(cu, body.Id, body, stopAfter: null);
        Assert.Equal(body.Id, subtreeResult.Id);

        // 2. Test Format path with a target subtree
        var formattedCu = RoslynFormatter.Format(cu, targetSubtree: method, stopAfter: null);
        var result = _printer.Print(formattedCu);

        // Since the body is unmodified, the output should be character-identical to input
        Assert.Equal(source, result);
    }

    /// <summary>
    /// Simulates what the MakeFieldReadOnly recipe does: adds a readonly modifier
    /// to a field and calls MaybeAutoFormat. Verifies the output has proper spacing
    /// between the modifier and the type name.
    /// </summary>
    [Fact]
    public void AutoFormatAfterAddingReadonlyModifierToGenericField()
    {
        const string source = """
            class Foo
            {
                List<int> _elements = new List<int>();
            }
            """;

        var cu = _parser.Parse(source);

        var visitor = new AddReadonlyModifierVisitor();
        visitor.Cursor = new Cursor(null, Cursor.ROOT_VALUE);
        var result = visitor.Visit(cu, 0)!;

        var printed = _printer.Print(result);

        // The readonly keyword must be separated from the type name
        Assert.DoesNotContain("readonlyList", printed);
        Assert.Contains("readonly List<int>", printed);
    }

    [Fact]
    public void AutoFormatAfterAddingReadonlyModifierToSimpleField()
    {
        const string source = """
            class Foo
            {
                int _x;
            }
            """;

        var cu = _parser.Parse(source);

        var visitor = new AddReadonlyModifierVisitor();
        visitor.Cursor = new Cursor(null, Cursor.ROOT_VALUE);
        var result = visitor.Visit(cu, 0)!;

        var printed = _printer.Print(result);

        Assert.DoesNotContain("readonlyint", printed);
        Assert.Contains("readonly int", printed);
    }

    /// <summary>
    /// Visitor that adds a readonly modifier to fields and calls AutoFormat,
    /// simulating MakeFieldReadOnly recipe behavior.
    /// </summary>
    private class AddReadonlyModifierVisitor : CSharpVisitor<int>
    {
        public override J VisitVariableDeclarations(VariableDeclarations varDecl, int p)
        {
            var v = (VariableDeclarations)base.VisitVariableDeclarations(varDecl, p);

            if (Cursor.FirstEnclosing<ClassDeclaration>() == null)
                return v;

            if (v.Modifiers.Any(m => m.Type == Modifier.ModifierType.Readonly))
                return v;

            var newModifiers = new List<Modifier>(v.Modifiers);
            newModifiers.Add(new Modifier(
                Guid.NewGuid(), Space.SingleSpace, Markers.Empty,
                Modifier.ModifierType.Readonly, new List<Annotation>()));
            var after = v.WithModifiers(newModifiers);

            return MaybeAutoFormat(v, after, p, Cursor);
        }
    }

    private class ForLoopFinder(Action<ForLoop> onFound) : CSharpVisitor<int>
    {
        public override J VisitForLoop(ForLoop forLoop, int p)
        {
            onFound(forLoop);
            return forLoop;
        }
    }

    [Fact]
    public void IntegrationAutoFormatVisitorHandlesControlFlow()
    {
        const string before = """
            class Foo
            {
            void Bar(int x)
            {
            if(x>0){
            Console.WriteLine("positive");
            }else if(x<0){
            Console.WriteLine("negative");
            }else{
            Console.WriteLine("zero");
            }
            for(int i=0;i<x;i++){
            Console.WriteLine(i);
            }
            }
            }
            """;

        var cu = _parser.Parse(before);

        var visitor = new AutoFormatVisitor<int>();
        var result = visitor.Visit(cu, 0)!;
        var formatted = _printer.Print(result);

        // Spaces after keywords
        Assert.Contains("if (x > 0)", formatted);
        Assert.Contains("else if (x < 0)", formatted);
        Assert.Contains("for (int i = 0; i < x; i++)", formatted);

        // Proper indentation of bodies
        Assert.Contains("\n            Console.WriteLine(", formatted);
    }

    /// <summary>
    /// Verifies that WhitespaceReconciler throws with property paths when
    /// a recipe produces a tree that doesn't match what the parser produces.
    /// </summary>
    [Fact]
    public void ReconcilerMismatchReportsPropertyPath()
    {
        var ex = Assert.Throws<WhitespaceReconciler.WhitespaceReconcileMismatchException>(() =>
        {
            RewriteRun(
                spec => spec.SetRecipe(new MismatchingTypeRecipe()),
                CSharp(
                    "class Foo\n{\n}\n",
                    "class Foo\n{\n    string x;\n}\n"
                )
            );
        });

        Assert.Contains("Identifier", ex.Message);
        Assert.Contains("Primitive", ex.Message);
        Assert.Contains("TypeExpression", ex.Message);
    }

    /// <summary>
    /// Reproduces the AvoidNestingTernary pattern: manually constructed if/else chain with
    /// Space.Empty, conditions extracted from the original ternary, MaybeAutoFormat at Block level.
    /// Surrounding formatting quirks must be preserved — only the spliced subtree is reformatted.
    /// </summary>
    [Fact]
    public void AutoFormatManualIfElseWithMaybeAutoFormatAtBlockLevel()
    {
        RewriteRun(
            spec => spec.SetRecipe(new ManualIfElseAtBlockLevelRecipe()),
            CSharp(
                // Formatting quirks outside the target method must survive
                """
                class Test
                {
                    public  string Name { get;set; }
                    string M(int x)
                    {
                        return x > 0 ? "positive" : x < 0 ? "negative" : "zero";
                    }

                    public   int Age {get; set; }
                }
                """,
                """
                class Test
                {
                    public  string Name { get;set; }
                    string M(int x)
                    {
                        if (x > 0)
                        {
                            return "positive";
                        }
                        else if (x < 0)
                        {
                            return "negative";
                        }
                        else
                        {
                            return "zero";
                        }
                    }

                    public   int Age {get; set; }
                }
                """
            )
        );
    }

    /// <summary>
    /// Multi-statement template: string declaration + compressed if/else + return.
    /// The template returns a SyntheticBlock that gets flattened into the parent block.
    /// Each spliced statement should be individually formatted.
    /// </summary>
    [Fact]
    public void AutoFormatSplicedMultiStatementTemplate()
    {
        RewriteRun(
            spec => spec.SetRecipe(new ReplaceWithMultiStatementTemplateRecipe())
                .SetValidations(new Validations { TypesAttributed = false }),
            CSharp(
                """
                class Test
                {
                    string M(int x)
                    {
                        return x > 0 ? "positive" : x < 0 ? "negative" : "zero";
                    }
                }
                """,
                """
                class Test
                {
                    string M(int x)
                    {
                        string s;
                        if (x > 0)
                        {
                            s = "positive";
                        }
                        else if (x < 0)
                        {
                            s = "negative";
                        }
                        else
                        {
                            s = "zero";
                        }
                        return s;
                    }
                }
                """
            )
        );
    }

    /// <summary>
    /// Workaround test for https://github.com/dotnet/roslyn/issues/82974:
    /// AutoFormat must expand empty constructor bodies with initializers to Allman style.
    /// </summary>
    [Fact]
    public void AutoFormatEmptyConstructorBodyWithInitializer()
    {
        RewriteRun(
            spec => spec.SetRecipe(new AutoFormatRecipe()),
            CSharp(
                "class Foo : Exception\n{\npublic Foo() : base(){}\npublic Foo(string m) : base(m){}\n}\n",
                "class Foo : Exception\n{\n    public Foo() : base()\n    {\n    }\n    public Foo(string m) : base(m)\n    {\n    }\n}\n"
            ),
            SharedSources.UsingSystem
        );
    }

    /// <summary>
    /// Trace the FormatSpans pipeline to verify the WhitespaceReconciler
    /// correctly applies Roslyn's formatting to synthesized nodes.
    /// </summary>
    [Fact]
    public void FormatSpansReconcilerAppliesFormattingToSynthesizedNodes()
    {
        var input = "class Foo : Exception\n{\n    public Foo(string m) : base(m) { }\n}\n";
        var cu = _parser.Parse(input, "source.cs");

        // Add a synthesized constructor with Space.Empty everywhere
        var classDecl = cu.Members[0].Element as ClassDeclaration;
        Assert.NotNull(classDecl);

        var body = new Block(
            Guid.NewGuid(), Space.Empty, Markers.Empty,
            new JRightPadded<bool>(false, Space.Empty, Markers.Empty),
            [], Space.Empty);
        // Use Space.Empty for prefix too — the recipe might not provide newlines
        var method = new MethodDeclaration(
            Guid.NewGuid(), Space.Empty, Markers.Empty, [],
            [new Modifier(Guid.NewGuid(), Space.Empty, Markers.Empty, Modifier.ModifierType.Public, [])],
            null, null,
            new Identifier(Guid.NewGuid(), Space.SingleSpace, Markers.Empty, [], "Foo", null, null),
            new JContainer<Statement>(Space.Empty, [], Markers.Empty),
            [], // dimensionsAfterName
            null, body,
            new JLeftPadded<Expression>(Space.SingleSpace,
                new MethodInvocation(Guid.NewGuid(), Space.SingleSpace, Markers.Empty, null,
                    new Identifier(Guid.NewGuid(), Space.Empty, Markers.Empty, [], "base", null, null),
                    null, new JContainer<Expression>(Space.Empty, [], Markers.Empty), null)),
            null);

        var newStatements = new List<JRightPadded<Statement>>(classDecl.Body!.Statements)
        {
            new(method, Space.Empty, Markers.Empty)
        };
        var modifiedClassDecl = classDecl.WithBody(classDecl.Body.WithStatements(newStatements));
        cu = cu.WithMembers([new JRightPadded<Statement>(modifiedClassDecl, cu.Members[0].After, cu.Members[0].Markers)]);

        // Call FormatSpans directly (same as DeferredFormatVisitor does)
        var nodeIds = new HashSet<Guid> { modifiedClassDecl.Id };
        var preservedPrefixes = new Dictionary<Guid, Space> { { modifiedClassDecl.Id, modifiedClassDecl.Prefix } };
        var result = RoslynFormatter.FormatSpans(cu, nodeIds, preservedPrefixes);

        var printed = _printer.Print(result);

        // The existing constructor should be preserved as-is
        Assert.Contains("public Foo(string m) : base(m) { }", printed);

        // The synthesized constructor should have proper indentation (at minimum)
        Assert.DoesNotContain("base(){}", printed);
        // Roslyn should have indented the constructor
        Assert.Contains("    public Foo() : base()", printed);
    }

    /// <summary>
    /// End-to-end test: recipe adds a constructor via MaybeAutoFormat at class level.
    /// This is the exact pattern from the bug report.
    /// </summary>
    [Fact]
    public void MaybeAutoFormatAtClassLevelWithSynthesizedConstructor()
    {
        RewriteRun(
            spec => spec.SetRecipe(new AddConstructorWithMaybeAutoFormatRecipe())
                .SetValidations(new Validations { TypesAttributed = false }),
            CSharp(
                "class Foo : Exception\n{\n    public Foo(string m) : base(m) { }\n}\n",
                "class Foo : Exception\n{\n    public Foo(string m) : base(m) { }\n\n    public Foo() : base()\n    {\n    }\n}\n"
            ),
            SharedSources.UsingSystem
        );
    }

    /// <summary>
    /// AutoFormat on the constructor alone formats its prefix too, as Java's autoFormat does,
    /// so the first line lands at the class's member indentation.
    /// </summary>
    [Fact]
    public void AutoFormatIndentsSynthesizedMember()
    {
        RewriteRun(
            spec => spec.SetRecipe(new AddConstructorWithAutoFormatRecipe())
                .SetValidations(new Validations { TypesAttributed = false }),
            CSharp(
                "class Foo : Exception\n{\n    public Foo(string m) : base(m) { }\n}\n",
                "class Foo : Exception\n{\n    public Foo(string m) : base(m) { }\n\n    public Foo() : base()\n    {\n    }\n}\n"
            ),
            SharedSources.UsingSystem
        );
    }

    /// <summary>
    /// Statements moved out of a nested block keep their old prefix until AutoFormat reindents them.
    /// </summary>
    [Fact]
    public void AutoFormatReindentsMovedStatements()
    {
        RewriteRun(
            spec => spec.SetRecipe(new InlineNestedBlockRecipe()),
            CSharp(
                """
                class C
                {
                    void M()
                    {
                        {
                            Foo();
                            Bar();
                        }
                    }
                }
                """,
                """
                class C
                {
                    void M()
                    {
                        Foo();
                        Bar();
                    }
                }
                """
            ),
            SharedSources.FooAndBar
        );
    }

    /// <summary>
    /// A template replacement keeps the prefix of the code it replaces, where Roslyn's default style would reindent it.
    /// </summary>
    [Theory]
    [InlineData("class C\n{\n\tvoid M()\n\t{\n\t\tConsole.Write(1);\n\t}\n}\n")]
    [InlineData("class C\n{\n  void M()\n  {\n    Console.Write(1);\n  }\n}\n")]
    [InlineData("class C\n{\n    void M() { Console.Write(1); }\n}\n")]
    [InlineData("class C\n{\n    void M()\n    {\n        Foo(); Console.Write(1);\n    }\n}\n")]
    public void TemplateReplacementKeepsItsPrefix(string before)
    {
        RewriteRun(
            spec => spec.SetRecipe(new WriteToWriteLineRecipe()),
            CSharp(before, before.Replace("Console.Write(", "Console.WriteLine(")),
            SharedSources.UsingSystem,
            SharedSources.FooAndBar
        );
    }

    /// <summary>
    /// Each replacement made from one template keeps its own prefix, at whatever depth it sits.
    /// </summary>
    [Fact]
    public void TemplateReplacementsAtTwoDepthsKeepTheirPrefixes()
    {
        const string before =
            "class C\n{\n\tvoid M(bool b)\n\t{\n\t\tConsole.Write(1);\n\t\tif (b)\n\t\t{\n\t\t\tConsole.Write(2);\n\t\t}\n\t}\n}\n";
        RewriteRun(
            spec => spec.SetRecipe(new WriteToWriteLineRecipe()),
            CSharp(before, before.Replace("Console.Write(", "Console.WriteLine(")),
            SharedSources.UsingSystem
        );
    }

    /// <summary>
    /// A visitor that visits a second source file formats it as if it had visited that one alone, even when a node
    /// it inserts carries the same id in both.
    /// </summary>
    [Fact]
    public void DeferredFormatStartsOverForEachSourceFile()
    {
        var tabIndented = _parser.Parse("class C\n{\n\tvoid M()\n\t{\n\t\tConsole.Write(1);\n\t}\n}\n");
        var flush = _parser.Parse("class D\n{\nvoid M()\n{\nConsole.Write(1);\n}\n}\n");
        var shared = FindFirst<MethodInvocation>(_parser.Parse("class E { void M() { Console.WriteLine(1); } }"))!;
        var ctx = new ExecutionContext();

        var alone = new ReplaceWithSharedNodeVisitor(shared).Visit(flush, ctx)!;
        var visitor = new ReplaceWithSharedNodeVisitor(shared);
        visitor.Visit(tabIndented, ctx);
        var afterAnother = visitor.Visit(flush, ctx)!;

        Assert.Equal(_printer.Print(alone), _printer.Print(afterAnother));
    }

    /// <summary>
    /// Replaces every <c>Console.Write(1)</c> with the same <c>Console.WriteLine(1)</c> node and formats it.
    /// </summary>
    private class ReplaceWithSharedNodeVisitor(MethodInvocation shared) : CSharpVisitor<ExecutionContext>
    {
        public override J VisitMethodInvocation(MethodInvocation mi, ExecutionContext ctx)
        {
            return mi.Name.SimpleName == "Write" ? AutoFormat(shared.WithPrefix(mi.Prefix), ctx, Cursor) : mi;
        }
    }

    /// <summary>
    /// A synthesized member is indented even when its prefix is also the class's, since that prefix ends a line.
    /// </summary>
    [Fact]
    public void AutoFormatIndentsSynthesizedMemberOfClassAfterBlankLine()
    {
        RewriteRun(
            spec => spec.SetRecipe(new AddConstructorWithAutoFormatRecipe())
                .SetValidations(new Validations { TypesAttributed = false }),
            CSharp(
                "using System;\n\nclass Foo : Exception\n{\n    public Foo(string m) : base(m) { }\n}\n",
                "using System;\n\nclass Foo : Exception\n{\n    public Foo(string m) : base(m) { }\n\n    public Foo() : base()\n    {\n    }\n}\n"
            )
        );
    }

    /// <summary>
    /// Without a style, the synthesized member is indented as the file already is, with tabs or two spaces.
    /// </summary>
    [Theory]
    [InlineData("\t")]
    [InlineData("  ")]
    public void AutoFormatIndentsSynthesizedMemberAsTheFileDoes(string indent)
    {
        RewriteRun(
            spec => spec.SetRecipe(new AddConstructorWithAutoFormatRecipe())
                .SetValidations(new Validations { TypesAttributed = false }),
            CSharp(
                $"class Foo : Exception\n{{\n{indent}public Foo(string m) : base(m) {{ }}\n}}\n",
                $"class Foo : Exception\n{{\n{indent}public Foo(string m) : base(m) {{ }}\n\n" +
                $"{indent}public Foo() : base()\n{indent}{{\n{indent}}}\n}}\n"
            ),
            SharedSources.UsingSystem
        );
    }

    /// <summary>
    /// The statements being reindented don't count toward the indentation of the file, which they don't have yet.
    /// </summary>
    [Fact]
    public void AutoFormatReindentsMovedStatementsAsTheFileIndents()
    {
        RewriteRun(
            spec => spec.SetRecipe(new InlineNestedBlockRecipe()),
            CSharp(
                "class C\n{\n\tvoid M()\n\t{\n\t\t{\n\t\t\tFoo();\n\t\t\tBar();\n\t\t}\n\t}\n}\n",
                "class C\n{\n\tvoid M()\n\t{\n\t\tFoo();\n\t\tBar();\n\t}\n}\n"
            ),
            SharedSources.FooAndBar
        );
    }

    /// <summary>
    /// The indentation an .editorconfig among the sources leaves unset is the file's own.
    /// </summary>
    [Fact]
    public void AutoFormatIndentsSynthesizedMemberAsTheFileDoesWhereEditorConfigDoesNotSay()
    {
        RewriteRun(
            spec => spec.SetRecipe(new AddConstructorWithAutoFormatRecipe())
                .SetValidations(new Validations { TypesAttributed = false }),
            EditorConfig("root = true\n\n[*.cs]\ncsharp_new_line_before_open_brace = all\n"),
            CSharp(
                "class Foo : Exception\n{\n\tpublic Foo(string m) : base(m) { }\n}\n",
                "class Foo : Exception\n{\n\tpublic Foo(string m) : base(m) { }\n\n\tpublic Foo() : base()\n\t{\n\t}\n}\n"
            ),
            SharedSources.UsingSystem
        );
    }

    /// <summary>
    /// An .editorconfig among the sources styles them as it styles those of a repository, here indenting with a tab.
    /// </summary>
    [Fact]
    public void AutoFormatIndentsSynthesizedMemberAsEditorConfigSays()
    {
        RewriteRun(
            spec => spec.SetRecipe(new AddConstructorWithAutoFormatRecipe())
                .SetValidations(new Validations { TypesAttributed = false }),
            EditorConfig("root = true\n\n[*.cs]\nindent_style = tab\n"),
            CSharp(
                "class Foo : Exception\n{\n    public Foo(string m) : base(m) { }\n}\n",
                "class Foo : Exception\n{\n    public Foo(string m) : base(m) { }\n\n\tpublic Foo() : base()\n\t{\n\t}\n}\n"
            ),
            SharedSources.UsingSystem
        );
    }

}

/// <summary>
/// Replaces <c>Console.Write(x)</c> with <c>Console.WriteLine(x)</c> through a template.
/// </summary>
file class WriteToWriteLineRecipe : OpenRewrite.Core.Recipe
{
    public override string DisplayName => "Write to WriteLine";
    public override string Description => "Test recipe.";

    public override JavaVisitor<ExecutionContext> GetVisitor()
    {
        var x = Capture.Expression("x");
        return CSharpTemplate.Rewrite(
            CSharpPattern.Expression($"Console.Write({x})"),
            CSharpTemplate.Expression($"Console.WriteLine({x})"));
    }
}

/// <summary>
/// Adds a constructor whose prefix carries no indentation and calls AutoFormat on that constructor alone.
/// </summary>
file class AddConstructorWithAutoFormatRecipe : OpenRewrite.Core.Recipe
{
    public override string DisplayName => "Add constructor with AutoFormat";
    public override string Description => "Test recipe.";

    public override JavaVisitor<ExecutionContext> GetVisitor() => new Visitor();

    private class Visitor : CSharpVisitor<ExecutionContext>
    {
        public override J VisitClassDeclaration(ClassDeclaration classDecl, ExecutionContext ctx)
        {
            classDecl = (ClassDeclaration)base.VisitClassDeclaration(classDecl, ctx);
            if (classDecl.Body == null) return classDecl;

            foreach (var stmt in classDecl.Body.Statements)
                if (stmt.Element is MethodDeclaration md && md.Parameters.Elements.Count == 0 &&
                    md.Name.SimpleName == classDecl.Name.SimpleName)
                    return classDecl;

            var body = new Block(
                Guid.NewGuid(), Space.Empty, Markers.Empty,
                new JRightPadded<bool>(false, Space.Empty, Markers.Empty),
                [], Space.Empty);
            var method = new MethodDeclaration(
                Guid.NewGuid(), Space.Format("\n\n"), Markers.Empty, [],
                [new Modifier(Guid.NewGuid(), Space.Empty, Markers.Empty, Modifier.ModifierType.Public, [])],
                null, null,
                new Identifier(Guid.NewGuid(), Space.SingleSpace, Markers.Empty, [], classDecl.Name.SimpleName, null, null),
                new JContainer<Statement>(Space.Empty, [], Markers.Empty),
                [],
                null, body,
                new JLeftPadded<Expression>(Space.SingleSpace,
                    new MethodInvocation(Guid.NewGuid(), Space.SingleSpace, Markers.Empty, null,
                        new Identifier(Guid.NewGuid(), Space.Empty, Markers.Empty, [], "base", null, null),
                        null, new JContainer<Expression>(Space.Empty, [], Markers.Empty), null)),
                null);

            var newStatements = new List<JRightPadded<Statement>>(classDecl.Body.Statements)
            {
                new(AutoFormat(method, ctx, Cursor), Space.Empty, Markers.Empty)
            };
            return classDecl.WithBody(classDecl.Body.WithStatements(newStatements));
        }
    }
}

/// <summary>
/// Moves the statements of a nested block into the block around it and calls AutoFormat on each moved statement.
/// </summary>
file class InlineNestedBlockRecipe : OpenRewrite.Core.Recipe
{
    public override string DisplayName => "Inline nested block";
    public override string Description => "Test recipe.";

    public override JavaVisitor<ExecutionContext> GetVisitor() => new Visitor();

    private class Visitor : CSharpVisitor<ExecutionContext>
    {
        public override J VisitBlock(Block block, ExecutionContext ctx)
        {
            block = (Block)base.VisitBlock(block, ctx);
            if (!block.Statements.Any(s => s.Element is Block))
                return block;

            var statements = new List<JRightPadded<Statement>>();
            foreach (var padded in block.Statements)
            {
                if (padded.Element is Block nested)
                    statements.AddRange(nested.Statements.Select(s =>
                        s.WithElement(AutoFormat(s.Element, ctx, Cursor))));
                else
                    statements.Add(padded);
            }
            return block.WithStatements(statements);
        }
    }
}

/// <summary>
/// Recipe that adds a constructor with Space.Empty on synthesized nodes and
/// calls MaybeAutoFormat at ClassDeclaration level — the exact pattern from the bug report.
/// </summary>
file class AddConstructorWithMaybeAutoFormatRecipe : OpenRewrite.Core.Recipe
{
    public override string DisplayName => "Add constructor with MaybeAutoFormat";
    public override string Description => "Test recipe.";

    public override JavaVisitor<ExecutionContext> GetVisitor() => new Visitor();

    private class Visitor : CSharpVisitor<ExecutionContext>
    {
        public override J VisitClassDeclaration(ClassDeclaration classDecl, ExecutionContext ctx)
        {
            var before = classDecl;
            classDecl = (ClassDeclaration)base.VisitClassDeclaration(classDecl, ctx);
            if (classDecl.Body == null) return classDecl;

            // Check if parameterless constructor already exists
            foreach (var stmt in classDecl.Body.Statements)
                if (stmt.Element is MethodDeclaration md && md.Parameters.Elements.Count == 0 &&
                    md.Name.SimpleName == classDecl.Name.SimpleName)
                    return classDecl;

            var className = classDecl.Name.SimpleName;

            var body = new Block(
                Guid.NewGuid(), Space.Empty, Markers.Empty,
                new JRightPadded<bool>(false, Space.Empty, Markers.Empty),
                [], Space.Empty);

            var method = new MethodDeclaration(
                Guid.NewGuid(), Space.Format("\n\n"), Markers.Empty, [],
                [new Modifier(Guid.NewGuid(), Space.Empty, Markers.Empty, Modifier.ModifierType.Public, [])],
                null, null,
                new Identifier(Guid.NewGuid(), Space.SingleSpace, Markers.Empty, [], className, null, null),
                new JContainer<Statement>(Space.Empty, [], Markers.Empty),
                [], // dimensionsAfterName
                null, body,
                new JLeftPadded<Expression>(Space.SingleSpace,
                    new MethodInvocation(Guid.NewGuid(), Space.SingleSpace, Markers.Empty, null,
                        new Identifier(Guid.NewGuid(), Space.Empty, Markers.Empty, [], "base", null, null),
                        null, new JContainer<Expression>(Space.Empty, [], Markers.Empty), null)),
                null);

            var newStatements = new List<JRightPadded<Statement>>(classDecl.Body.Statements)
            {
                new(method, Space.Empty, Markers.Empty)
            };
            classDecl = classDecl.WithBody(classDecl.Body.WithStatements(newStatements));
            return MaybeAutoFormat(before, classDecl, ctx, Cursor);
        }
    }
}

/// <summary>
/// Recipe that auto-formats the entire compilation unit.
/// </summary>
file class AutoFormatRecipe : OpenRewrite.Core.Recipe
{
    public override string DisplayName => "Auto-format";
    public override string Description => "Formats the entire source file.";

    public override JavaVisitor<ExecutionContext> GetVisitor() => new AutoFormatVisitor<ExecutionContext>();
}

/// <summary>
/// Recipe that replaces a return statement with a multi-statement template:
/// string s; if/else chain; return s; — using deferred formatting (AutoFormat at statement level).
/// The template produces a SyntheticBlock that gets flattened.
/// </summary>
file class ReplaceWithMultiStatementTemplateRecipe : OpenRewrite.Core.Recipe
{
    public override string DisplayName => "Replace with multi-statement template";
    public override string Description => "Test recipe.";

    public override JavaVisitor<ExecutionContext> GetVisitor() => new Visitor();

    private class Visitor : CSharpVisitor<ExecutionContext>
    {
        public override J VisitReturn(Return ret, ExecutionContext ctx)
        {
            ret = (Return)base.VisitReturn(ret, ctx);
            if (ret.Expression is not Ternary)
                return ret;

            // Multi-statement compressed template — produces a SyntheticBlock
            var tmpl = CSharpTemplate.Statement(
                "string s;if(x>0){s=\"positive\";}else if(x<0){s=\"negative\";}else{s=\"zero\";}return s;");
            return AutoFormat((J)tmpl.Apply(Cursor)!, ctx, Cursor);
        }
    }
}

/// <summary>
/// Recipe that manually constructs an if/else chain with Space.Empty (like AvoidNestingTernary),
/// extracting conditions and values from the original ternary, and calls MaybeAutoFormat at Block level.
/// </summary>
file class ManualIfElseAtBlockLevelRecipe : OpenRewrite.Core.Recipe
{
    public override string DisplayName => "Manual if/else at block level";
    public override string Description => "Test recipe.";

    public override JavaVisitor<ExecutionContext> GetVisitor() => new Visitor();

    private class Visitor : CSharpVisitor<ExecutionContext>
    {
        public override J VisitBlock(Block block, ExecutionContext ctx)
        {
            var before = block;
            block = (Block)base.VisitBlock(block, ctx);

            bool changed = false;
            var newStmts = new List<JRightPadded<Statement>>();

            foreach (var padded in block.Statements)
            {
                if (padded.Element is Return ret && ret.Expression is Ternary ternary &&
                    ternary.FalsePart.Element is Ternary)
                {
                    // Flatten the ternary chain (like AvoidNestingTernary does)
                    var branches = new List<(Expression condition, Expression value)>();
                    Expression elseValue;
                    FlattenTernary(ternary, branches, out elseValue);

                    var ifStmt = BuildIfElseReturn(branches, elseValue, ret.Prefix);
                    newStmts.Add(new JRightPadded<Statement>(ifStmt, Space.Empty, Markers.Empty));
                    changed = true;
                }
                else
                {
                    newStmts.Add(padded);
                }
            }

            return changed
                ? MaybeAutoFormat(before, block.WithStatements(newStmts), ctx, Cursor)
                : block;
        }

        private static void FlattenTernary(Ternary ternary,
            List<(Expression condition, Expression value)> branches, out Expression elseValue)
        {
            branches.Add((ternary.Condition, ternary.TruePart.Element));
            if (ternary.FalsePart.Element is Ternary nested)
                FlattenTernary(nested, branches, out elseValue);
            else
                elseValue = ternary.FalsePart.Element;
        }

        private static If BuildIfElseReturn(
            List<(Expression condition, Expression value)> branches,
            Expression elseValue, Space declPrefix)
        {
            var elseBlock = MakeReturnBlock(elseValue);
            If.Else? currentElse = new(Guid.NewGuid(), Space.Empty, Markers.Empty,
                new JRightPadded<Statement>(elseBlock, Space.Empty, Markers.Empty));

            for (int i = branches.Count - 1; i >= 1; i--)
            {
                var (cond, val) = branches[i];
                var block = MakeReturnBlock(val);
                var elseIfStmt = new If(Guid.NewGuid(), Space.SingleSpace, Markers.Empty,
                    MakeCondition(cond),
                    new JRightPadded<Statement>(block, Space.Empty, Markers.Empty),
                    currentElse);
                currentElse = new If.Else(Guid.NewGuid(), Space.Empty, Markers.Empty,
                    new JRightPadded<Statement>(elseIfStmt, Space.Empty, Markers.Empty));
            }

            var (firstCond, firstVal) = branches[0];
            var firstBlock = MakeReturnBlock(firstVal);
            return new If(Guid.NewGuid(), declPrefix, Markers.Empty,
                MakeCondition(firstCond),
                new JRightPadded<Statement>(firstBlock, Space.Empty, Markers.Empty),
                currentElse);
        }

        private static ControlParentheses<Expression> MakeCondition(Expression condition)
        {
            return new ControlParentheses<Expression>(
                Guid.NewGuid(), Space.SingleSpace, Markers.Empty,
                new JRightPadded<Expression>(
                    J.SetPrefix(condition, Space.Empty),
                    Space.Empty, Markers.Empty));
        }

        private static Block MakeReturnBlock(Expression value)
        {
            var ret = new Return(Guid.NewGuid(), Space.Empty, Markers.Empty,
                J.SetPrefix(value, Space.SingleSpace));
            return new Block(Guid.NewGuid(), Space.Empty, Markers.Empty,
                new JRightPadded<bool>(false, Space.Empty, Markers.Empty),
                [new JRightPadded<Statement>(ret, Space.Empty, Markers.Empty)],
                Space.Empty);
        }
    }
}

/// <summary>
/// Recipe that intentionally creates a type mismatch: uses Identifier("string")
/// instead of Primitive(String). Used to test mismatch reporting.
/// </summary>
file class MismatchingTypeRecipe : OpenRewrite.Core.Recipe
{
    public override string DisplayName => "Mismatching type recipe";
    public override string Description => "Test recipe.";

    public override JavaVisitor<ExecutionContext> GetVisitor() => new Visitor();

    private class Visitor : CSharpVisitor<ExecutionContext>
    {
        public override J VisitClassDeclaration(ClassDeclaration classDecl, ExecutionContext ctx)
        {
            var before = classDecl;
            classDecl = (ClassDeclaration)base.VisitClassDeclaration(classDecl, ctx);
            if (classDecl.Body == null || classDecl.Body.Statements.Count > 0) return classDecl;

            // Deliberately use Identifier("string") — the parser produces Primitive(String)
            var typeExpr = new Identifier(
                Guid.NewGuid(), Space.Empty, Markers.Empty, [], "string", null, null);
            var variable = new NamedVariable(
                Guid.NewGuid(), Space.SingleSpace, Markers.Empty,
                new Identifier(Guid.NewGuid(), Space.Empty, Markers.Empty, [], "x", null, null),
                [], null, null);
            var field = new VariableDeclarations(
                Guid.NewGuid(), Space.Empty, Markers.Empty, [], [], typeExpr, null, [],
                [new JRightPadded<NamedVariable>(variable, Space.Empty, Markers.Empty)]);

            var newStatements = new List<JRightPadded<Statement>>(classDecl.Body.Statements)
            {
                new(field, Space.Empty, Markers.Empty)
            };
            classDecl = classDecl.WithBody(classDecl.Body.WithStatements(newStatements));
            return MaybeAutoFormat(before, classDecl, ctx, Cursor);
        }
    }
}

