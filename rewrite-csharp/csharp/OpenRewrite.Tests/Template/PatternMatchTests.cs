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
using OpenRewrite.CSharp;
using OpenRewrite.CSharp.Template;
using OpenRewrite.Java;
using OpenRewrite.Test;
using ExecutionContext = OpenRewrite.Core.ExecutionContext;

namespace OpenRewrite.Tests.Template;

public class PatternMatchTests : RewriteTest
{
    // ===============================================================
    // Method invocations
    // ===============================================================

    [Fact]
    public void MatchesExactMethodInvocation()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation("Console.WriteLine(\"hello\")")),
            CSharp(
                "class C { void M() { Console.WriteLine(\"hello\"); } }",
                "class C { void M() { /*~~>*/Console.WriteLine(\"hello\"); } }"
            ),
            SharedSources.UsingSystem
        );
    }

    [Fact]
    public void MatchesByNameWhereTheCompilerCannotResolveTheCode()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation("Console.WriteLine(\"hello\")"))
                .ExpectInputCompiles(expectedErrors: ["CS0103"]),
            CSharp(
                "class C { void M() { Console.WriteLine(\"hello\"); } }",
                "class C { void M() { /*~~>*/Console.WriteLine(\"hello\"); } }"
            )
        );
    }

    [Fact]
    public void MatchesVerbatimIdentifierAgainstPlainName()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation("Console.WriteLine(value)")),
            CSharp(
                "class C { void M(string value) { Console.WriteLine(@value); } }",
                "class C { void M(string value) { /*~~>*/Console.WriteLine(@value); } }"
            ),
            SharedSources.UsingSystem
        );
    }

    [Fact]
    public void DoesNotMatchDifferentMethodName()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation("Console.Write(\"hello\")")),
            CSharp(
                "class C { void M() { Console.WriteLine(\"hello\"); } }"
            ),
            SharedSources.UsingSystem
        );
    }

    [Fact]
    public void CapturesExpressionInMethodArgument()
    {
        var expr = Capture.Of<Expression>("expr");
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation($"Console.WriteLine({expr})")),
            CSharp(
                "class C { void M() { Console.WriteLine(42); } }",
                "class C { void M() { /*~~>*/Console.WriteLine(42); } }"
            ),
            SharedSources.UsingSystem
        );
    }

    [Fact]
    public void CapturesMultipleArgs()
    {
        var a = Capture.Of<Expression>("a");
        var b = Capture.Of<Expression>("b");
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation($"Math.Max({a}, {b})")),
            CSharp(
                "class C { void M() { Math.Max(1, 2); } }",
                "class C { void M() { /*~~>*/Math.Max(1, 2); } }"
            ),
            SharedSources.UsingSystem
        );
    }

    [Fact]
    public void DoesNotMatchDifferentArgCount()
    {
        var a = Capture.Of<Expression>("a");
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation($"Math.Max({a})")),
            CSharp(
                "class C { void M() { Math.Max(1, 2); } }"
            ),
            SharedSources.UsingSystem
        );
    }

    [Fact]
    public void MatchesChainedMethodCall()
    {
        var expr = Capture.Of<Expression>("expr");
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation($"{expr}.ToString()")),
            CSharp(
                "class C { void M(object obj) { var x = obj.ToString(); } }",
                "class C { void M(object obj) { var x = /*~~>*/obj.ToString(); } }"
            )
        );
    }

    [Fact]
    public void MatchesNestedMethodInvocation()
    {
        var inner = Capture.Of<Expression>("inner");
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation($"Console.WriteLine({inner}.ToString())")),
            CSharp(
                "class C { void M(object x) { Console.WriteLine(x.ToString()); } }",
                "class C { void M(object x) { /*~~>*/Console.WriteLine(x.ToString()); } }"
            ),
            SharedSources.UsingSystem
        );
    }

    // ===============================================================
    // Field access
    // ===============================================================

    [Fact]
    public void MatchesFieldAccess()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindFieldAccess("Console.Out")),
            CSharp(
                "class C { void M() { var x = Console.Out; } }",
                "class C { void M() { var x = /*~~>*/Console.Out; } }"
            ),
            SharedSources.UsingSystem
        );
    }

    [Fact]
    public void DoesNotMatchDifferentFieldName()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindFieldAccess("Console.Error")),
            CSharp(
                "class C { void M() { var x = Console.Out; } }"
            ),
            SharedSources.UsingSystem
        );
    }

    // ===============================================================
    // Literals (int, string, bool, null)
    // ===============================================================

    [Fact]
    public void MatchesBooleanLiteral()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindLiteral("true")),
            CSharp(
                "class C { void M() { var x = true; } }",
                "class C { void M() { var x = /*~~>*/true; } }"
            )
        );
    }

    [Fact]
    public void MatchesNullLiteral()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindLiteral("null")),
            CSharp(
                "class C { void M() { object x = null; } }",
                "class C { void M() { object x = /*~~>*/null; } }"
            )
        );
    }

    [Fact]
    public void MatchesLiteralWithEmptyUnicodeEscapes()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation("Task.FromResult(0)")),
            CSharp(
                "using System.Threading.Tasks; class C { Task M() => Task.FromResult(0); }",
                "using System.Threading.Tasks; class C { Task M() => /*~~>*/Task.FromResult(0); }"
            ).BeforeRecipe(cu => (CompilationUnit)new EmptyUnicodeEscapes().Visit(cu, new ExecutionContext())!)
        );
    }

    private sealed class EmptyUnicodeEscapes : CSharpVisitor<ExecutionContext>
    {
        public override J VisitLiteral(Literal literal, ExecutionContext ctx) =>
            literal.WithUnicodeEscapes([]);
    }

    [Fact]
    public void DoesNotMatchDifferentStringLiteral()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation("Console.WriteLine(\"hello\")")),
            CSharp(
                "class C { void M() { Console.WriteLine(\"world\"); } }"
            ),
            SharedSources.UsingSystem
        );
    }

    // ===============================================================
    // Binary operators (+, -, &&, >=, etc.)
    // ===============================================================

    [Fact]
    public void MatchesBinaryExpression()
    {
        var lhs = Capture.Of<Expression>("lhs");
        var rhs = Capture.Of<Expression>("rhs");
        RewriteRun(
            spec => spec.SetRecipe(FindBinary($"{lhs} + {rhs}")),
            CSharp(
                "class C { void M() { var x = 1 + 2; } }",
                "class C { void M() { var x = /*~~>*/1 + 2; } }"
            )
        );
    }

    [Fact]
    public void DoesNotMatchDifferentOperator()
    {
        var lhs = Capture.Of<Expression>("lhs");
        var rhs = Capture.Of<Expression>("rhs");
        RewriteRun(
            spec => spec.SetRecipe(FindBinary($"{lhs} + {rhs}")),
            CSharp(
                "class C { void M() { var x = 1 - 2; } }"
            )
        );
    }

    [Fact]
    public void MatchesBooleanAndOperator()
    {
        var lhs = Capture.Of<Expression>("lhs");
        var rhs = Capture.Of<Expression>("rhs");
        RewriteRun(
            spec => spec.SetRecipe(FindBinary($"{lhs} && {rhs}")),
            CSharp(
                "class C { void M() { var x = true && false; } }",
                "class C { void M() { var x = /*~~>*/true && false; } }"
            )
        );
    }

    [Fact]
    public void MatchesComparisonOperator()
    {
        var lhs = Capture.Of<Expression>("lhs");
        var rhs = Capture.Of<Expression>("rhs");
        RewriteRun(
            spec => spec.SetRecipe(FindBinary($"{lhs} >= {rhs}")),
            CSharp(
                "class C { void M() { var x = 5 >= 3; } }",
                "class C { void M() { var x = /*~~>*/5 >= 3; } }"
            )
        );
    }

    // ===============================================================
    // Unary operators (-, !)
    // ===============================================================

    [Fact]
    public void MatchesUnaryExpression()
    {
        var expr = Capture.Of<Expression>("expr");
        RewriteRun(
            spec => spec.SetRecipe(FindUnary($"-{expr}")),
            CSharp(
                "class C { void M() { var x = -42; } }",
                "class C { void M() { var x = /*~~>*/-42; } }"
            )
        );
    }

    [Fact]
    public void MatchesLogicalNotUnary()
    {
        var expr = Capture.Of<Expression>("expr");
        RewriteRun(
            spec => spec.SetRecipe(FindUnary($"!{expr}")),
            CSharp(
                "class C { void M() { var x = !true; } }",
                "class C { void M() { var x = /*~~>*/!true; } }"
            )
        );
    }

    // ===============================================================
    // Ternary conditional
    // ===============================================================

    [Fact]
    public void MatchesTernaryWithConcreteCondition()
    {
        var then = Capture.Of<Expression>("tthen");
        var els = Capture.Of<Expression>("tels");
        RewriteRun(
            spec => spec.SetRecipe(FindTernary($"true ? {then} : {els}")),
            CSharp(
                "class C { void M() { var x = true ? 1 : 2; } }",
                "class C { void M() { var x = /*~~>*/true ? 1 : 2; } }"
            )
        );
    }

    // ===============================================================
    // Assignment and compound assignment (=, +=, *=)
    // ===============================================================

    [Fact]
    public void MatchesAssignment()
    {
        var rhs = Capture.Of<Expression>("rhs");
        RewriteRun(
            spec => spec.SetRecipe(FindAssignment($"x = {rhs}")),
            CSharp(
                "class C { int x; void M() { x = 42; } }",
                "class C { int x; void M() { /*~~>*/x = 42; } }"
            )
        );
    }

    [Fact]
    public void DoesNotMatchDifferentAssignmentTarget()
    {
        var rhs = Capture.Of<Expression>("rhs");
        RewriteRun(
            spec => spec.SetRecipe(FindAssignment($"x = {rhs}")),
            CSharp(
                "class C { int y; void M() { y = 42; } }"
            )
        );
    }

    [Fact]
    public void MatchesCompoundAssignment()
    {
        var rhs = Capture.Of<Expression>("rhs");
        RewriteRun(
            spec => spec.SetRecipe(FindAssignmentOperation($"x += {rhs}")),
            CSharp(
                "class C { int x; void M() { x += 1; } }",
                "class C { int x; void M() { /*~~>*/x += 1; } }"
            )
        );
    }

    [Fact]
    public void DoesNotMatchDifferentCompoundOperator()
    {
        var rhs = Capture.Of<Expression>("rhs");
        RewriteRun(
            spec => spec.SetRecipe(FindAssignmentOperation($"x += {rhs}")),
            CSharp(
                "class C { int x; void M() { x *= 2; } }"
            )
        );
    }

    // ===============================================================
    // NewClass and NewArray
    // ===============================================================

    [Fact]
    public void MatchesNewClassExpression()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindNewClass("new object()")),
            CSharp(
                "class C { void M() { var x = new object(); } }",
                "class C { void M() { var x = /*~~>*/new object(); } }"
            )
        );
    }

    [Fact]
    public void MatchesNewClassWithCapturedArg()
    {
        var arg = Capture.Of<Expression>("arg");
        RewriteRun(
            spec => spec.SetRecipe(FindNewClass($"new Exception({arg})")),
            CSharp(
                "class C { void M() { var x = new Exception(\"oops\"); } }",
                "class C { void M() { var x = /*~~>*/new Exception(\"oops\"); } }"
            ),
            SharedSources.UsingSystem
        );
    }

    [Fact]
    public void MatchesNewArray()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindNewArray("new int[] { 1, 2 }")),
            CSharp(
                "class C { void M() { var x = new int[] { 1, 2 }; } }",
                "class C { void M() { var x = /*~~>*/new int[] { 1, 2 }; } }"
            )
        );
    }

    [Fact]
    public void DoesNotMatchNewArrayWithDifferentElements()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindNewArray("new int[] { 3, 4 }")),
            CSharp(
                "class C { void M() { var x = new int[] { 1, 2 }; } }"
            )
        );
    }

    // ===============================================================
    // TypeCast — exercises ControlParentheses<TypeTree>
    // ===============================================================

    [Fact]
    public void MatchesTypeCast()
    {
        var expr = Capture.Of<Expression>("expr");
        RewriteRun(
            spec => spec.SetRecipe(FindTypeCast($"(int){expr}")),
            CSharp(
                "class C { void M() { var x = (int)3.14; } }",
                "class C { void M() { var x = /*~~>*/(int)3.14; } }"
            )
        );
    }

    [Fact]
    public void DoesNotMatchDifferentCastType()
    {
        var expr = Capture.Of<Expression>("expr");
        RewriteRun(
            spec => spec.SetRecipe(FindTypeCast($"(long){expr}")),
            CSharp(
                "class C { void M() { var x = (int)3.14; } }"
            )
        );
    }

    // ===============================================================
    // ArrayAccess — exercises ArrayDimension
    // ===============================================================

    [Fact]
    public void MatchesArrayAccess()
    {
        var idx = Capture.Of<Expression>("idx");
        RewriteRun(
            spec => spec.SetRecipe(FindArrayAccess($"arr[{idx}]")),
            CSharp(
                "class C { int[] arr; void M() { var x = arr[0]; } }",
                "class C { int[] arr; void M() { var x = /*~~>*/arr[0]; } }"
            )
        );
    }

    // ===============================================================
    // Return statement
    // ===============================================================

    [Fact]
    public void MatchesReturnStatement()
    {
        var expr = Capture.Of<Expression>("expr");
        RewriteRun(
            spec => spec.SetRecipe(FindReturn($"return {expr}")),
            CSharp(
                "class C { int M() { return 42; } }",
                "class C { int M() { /*~~>*/return 42; } }"
            )
        );
    }

    // ===============================================================
    // Throw statement
    // ===============================================================

    [Fact]
    public void MatchesThrowStatement()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindThrow("throw new Exception()")),
            CSharp(
                "class C { void M() { throw new Exception(); } }",
                "class C { void M() { /*~~>*/throw new Exception(); } }"
            ),
            SharedSources.UsingSystem
        );
    }

    [Fact]
    public void MatchesThrowWithCapturedArg()
    {
        var msg = Capture.Of<Expression>("msg");
        RewriteRun(
            spec => spec.SetRecipe(FindThrow($"throw new Exception({msg})")),
            CSharp(
                "class C { void M() { throw new Exception(\"oops\"); } }",
                "class C { void M() { /*~~>*/throw new Exception(\"oops\"); } }"
            ),
            SharedSources.UsingSystem
        );
    }

    // ===============================================================
    // If statement — exercises ControlParentheses<Expression>
    // ===============================================================

    [Fact]
    public void MatchesIfStatement()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindIf("if (true) { }")),
            CSharp(
                "class C { void M() { if (true) { } } }",
                "class C { void M() { /*~~>*/if (true) { } } }"
            )
        );
    }

    [Fact]
    public void DoesNotMatchIfWithDifferentCondition()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindIf("if (false) { }")),
            CSharp(
                "class C { void M() { if (true) { } } }"
            )
        );
    }

    // ===============================================================
    // WhileLoop
    // ===============================================================

    [Fact]
    public void MatchesWhileLoop()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindWhileLoop("while (true) { }")),
            CSharp(
                "class C { void M() { while (true) { } } }",
                "class C { void M() { /*~~>*/while (true) { } } }"
            )
        );
    }

    // ===============================================================
    // DoWhileLoop
    // ===============================================================

    [Fact]
    public void MatchesDoWhileLoop()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindDoWhileLoop("do { } while (true)")),
            CSharp(
                "class C { void M() { do { } while (true); } }",
                "class C { void M() { /*~~>*/do { } while (true); } }"
            )
        );
    }

    // ===============================================================
    // ForEachLoop
    // ===============================================================

    [Fact]
    public void MatchesForEachLoop()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindForEachLoop("foreach (var x in items) { }")),
            CSharp(
                "class C { void M(int[] items) { foreach (var x in items) { } } }",
                "class C { void M(int[] items) { /*~~>*/foreach (var x in items) { } } }"
            )
        );
    }

    // ===============================================================
    // Switch statement
    // ===============================================================

    [Fact]
    public void MatchesSwitchStatement()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindSwitch("switch (1) { case 1: break; }")),
            CSharp(
                "class C { void M() { switch (1) { case 1: break; } } }",
                "class C { void M() { /*~~>*/switch (1) { case 1: break; } } }"
            )
        );
    }

    [Fact]
    public void DoesNotMatchSwitchWithDifferentSelector()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindSwitch("switch (2) { case 1: break; }")),
            CSharp(
                "class C { void M() { switch (1) { case 1: break; } } }"
            )
        );
    }

    // ===============================================================
    // Try-Catch
    // ===============================================================

    [Fact]
    public void MatchesTryCatch()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindTry("try { } catch (Exception e) { }")),
            CSharp(
                "class C { void M() { try { } catch (Exception e) { } } }",
                "class C { void M() { /*~~>*/try { } catch (Exception e) { } } }"
            ),
            SharedSources.UsingSystem
        );
    }

    // ===============================================================
    // Lambda
    // ===============================================================

    [Fact]
    public void MatchesLambdaExpression()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindLambda("() => 42")),
            CSharp(
                "class C { void M() { var f = () => 42; } }",
                "class C { void M() { var f = /*~~>*/() => 42; } }"
            )
        );
    }

    [Fact]
    public void DoesNotMatchLambdaWithDifferentBody()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindLambda("() => 99")),
            CSharp(
                "class C { void M() { var f = () => 42; } }"
            )
        );
    }

    // ===============================================================
    // InstanceOf — C# `is` keyword (without pattern variable)
    // ===============================================================

    [Fact]
    public void MatchesIsExpression()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindInstanceOf("1 is int")),
            CSharp(
                "class C { void M() { var x = 1 is int; } }",
                "class C { void M() { var x = /*~~>*/1 is int; } }"
            )
        );
    }

    // ===============================================================
    // C#-specific: DefaultExpression
    // ===============================================================

    [Fact]
    public void MatchesDefaultExpression()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindDefaultExpression("default(int)")),
            CSharp(
                "class C { void M() { var x = default(int); } }",
                "class C { void M() { var x = /*~~>*/default(int); } }"
            )
        );
    }

    [Fact]
    public void DoesNotMatchDefaultWithDifferentType()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindDefaultExpression("default(string)")),
            CSharp(
                "class C { void M() { var x = default(int); } }"
            )
        );
    }

    // ===============================================================
    // C#-specific: SizeOf
    // ===============================================================

    [Fact]
    public void MatchesSizeOf()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindSizeOf("sizeof(int)")),
            CSharp(
                "class C { void M() { var x = sizeof(int); } }",
                "class C { void M() { var x = /*~~>*/sizeof(int); } }"
            )
        );
    }

    // ===============================================================
    // C#-specific: SwitchExpression
    // ===============================================================

    [Fact]
    public void MatchesSwitchExpression()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindSwitchExpression("1 switch { 1 => \"one\", _ => \"other\" }")),
            CSharp(
                "class C { void M() { var x = 1 switch { 1 => \"one\", _ => \"other\" }; } }",
                "class C { void M() { var x = /*~~>*/1 switch { 1 => \"one\", _ => \"other\" }; } }"
            )
        );
    }

    [Fact]
    public void DoesNotMatchSwitchExpressionWithDifferentArm()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindSwitchExpression("1 switch { 1 => \"ONE\", _ => \"other\" }")),
            CSharp(
                "class C { void M() { var x = 1 switch { 1 => \"one\", _ => \"other\" }; } }"
            )
        );
    }

    // ===============================================================
    // C#-specific: TupleExpression
    // ===============================================================

    [Fact]
    public void MatchesTupleExpression()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindTupleExpression("(1, 2)")),
            CSharp(
                "class C { void M() { var x = (1, 2); } }",
                "class C { void M() { var x = /*~~>*/(1, 2); } }"
            )
        );
    }

    [Fact]
    public void DoesNotMatchTupleWithDifferentElements()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindTupleExpression("(1, 3)")),
            CSharp(
                "class C { void M() { var x = (1, 2); } }"
            )
        );
    }

    // ===============================================================
    // C#-specific: NullSafeExpression (null-forgiving !)
    // ===============================================================

    [Fact]
    public void MatchesNullForgivingExpression()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindNullSafeExpression("s!")),
            CSharp(
                "class C { void M() { string? s = null; var x = s!; } }",
                "class C { void M() { string? s = null; var x = /*~~>*/s!; } }"
            )
        );
    }

    // ===============================================================
    // Null-conditional member access (?.)
    // ===============================================================

    [Fact]
    public void MatchesNullConditionalMethodCall()
    {
        var obj = Capture.Of<Expression>("obj");
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation($"{obj}?.ToString()")),
            CSharp(
                "class C { void M() { string s = null; var x = s?.ToString(); } }",
                "class C { void M() { string s = null; var x = /*~~>*/s?.ToString(); } }"
            )
        );
    }

    [Fact]
    public void NullConditionalPatternDoesNotMatchRegularDotAccess()
    {
        var obj = Capture.Of<Expression>("obj");
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation($"{obj}?.ToString()")),
            CSharp(
                // Regular dot access should NOT match a ?. pattern
                "class C { void M() { var x = \"hello\".ToString(); } }"
            )
        );
    }

    [Fact]
    public void RegularDotPatternMatchesNullConditionalAccess()
    {
        var obj = Capture.Of<Expression>("obj");
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation($"{obj}.ToString()")),
            CSharp(
                // A pattern without ?. matches both . and ?. access (asymmetric)
                "class C { void M() { string s = null; var x = s?.ToString(); } }",
                "class C { void M() { string s = null; var x = /*~~>*/s?.ToString(); } }"
            )
        );
    }

    [Fact]
    public void MatchesNullConditionalFieldAccess()
    {
        var obj = Capture.Of<Expression>("obj");
        RewriteRun(
            spec => spec.SetRecipe(FindFieldAccess($"{obj}?.Length")),
            CSharp(
                "class C { void M() { string s = null; var x = s?.Length; } }",
                "class C { void M() { string s = null; var x = /*~~>*/s?.Length; } }"
            )
        );
    }

    [Fact]
    public void MatchesExactNullConditionalMethodCall()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation("s?.ToString()")),
            CSharp(
                "class C { void M() { string s = null; var x = s?.ToString(); } }",
                "class C { void M() { string s = null; var x = /*~~>*/s?.ToString(); } }"
            )
        );
    }

    // ===============================================================
    // C#-specific: IsPattern (is with pattern variable)
    // ===============================================================

    [Fact]
    public void MatchesIsPatternExpression()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindIsPattern("o is int n")),
            CSharp(
                "class C { void M() { object o = 1; if (o is int n) {} } }",
                "class C { void M() { object o = 1; if (/*~~>*/o is int n) {} } }"
            )
        );
    }

    // ===============================================================
    // C#-specific: CsBinary (as cast)
    // ===============================================================

    [Fact]
    public void MatchesAsCast()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindCsBinary("o as string")),
            CSharp(
                "class C { void M() { object o = 1; var x = o as string; } }",
                "class C { void M() { object o = 1; var x = /*~~>*/o as string; } }"
            )
        );
    }

    [Fact]
    public void MatchesAsCastWithCaptures()
    {
        var expr = Capture.Of<Expression>("expr");
        var type = Capture.Of<Expression>("type");
        RewriteRun(
            spec => spec.SetRecipe(FindCsBinary($"{expr} as {type}")),
            CSharp(
                "class C { void M() { object o = 1; var x = o as string; } }",
                "class C { void M() { object o = 1; var x = /*~~>*/o as string; } }"
            )
        );
    }

    [Fact]
    public void MatchesAsCastWithLeftCapture()
    {
        var expr = Capture.Of<Expression>("expr");
        RewriteRun(
            spec => spec.SetRecipe(FindCsBinary($"{expr} as string")),
            CSharp(
                "class C { void M() { object o = 1; var x = o as string; } }",
                "class C { void M() { object o = 1; var x = /*~~>*/o as string; } }"
            )
        );
    }

    [Fact]
    public void MatchesAsCastWithRightCapture()
    {
        var type = Capture.Of<Expression>("type");
        RewriteRun(
            spec => spec.SetRecipe(FindCsBinary($"o as {type}")),
            CSharp(
                "class C { void M() { object o = 1; var x = o as string; } }",
                "class C { void M() { object o = 1; var x = /*~~>*/o as string; } }"
            )
        );
    }

    [Fact]
    public void AsCastDoesNotMatchDifferentOperator()
    {
        var expr = Capture.Of<Expression>("expr");
        var type = Capture.Of<Expression>("type");
        RewriteRun(
            spec => spec.SetRecipe(FindCsBinary($"{expr} as {type}")),
            CSharp(
                "class C { void M() { object o = 1; var x = o is string; } }"
            )
        );
    }

    // ===============================================================
    // Capture binding behavior
    // ===============================================================

    [Fact]
    public void VariadicCaptureMatchesZeroArguments()
    {
        var args = Capture.Expression("args", variadic: new());
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation($"Foo({args})")),
            CSharp(
                "class C { void M() { Foo(); } }",
                "class C { void M() { /*~~>*/Foo(); } }"
            ),
            SharedSources.FooAndBar
        );
    }

    [Fact]
    public void VariadicCaptureInNonTrailingPosition()
    {
        var args = Capture.Expression("args", variadic: new());
        var last = Capture.Of<Expression>("last");
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation($"Foo({args}, {last})")),
            CSharp(
                "class C { void M() { Foo(1, 2, 3); } }",
                "class C { void M() { /*~~>*/Foo(1, 2, 3); } }"
            ),
            SharedSources.FooAndBar
        );
    }

    [Fact]
    public void VariadicCaptureWithMinBoundRejectsFewerArgs()
    {
        var args = Capture.Expression("args", variadic: new(Min: 2));
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation($"Foo({args})")),
            CSharp(
                // Only 1 arg — min is 2, should NOT match
                "class C { void M() { Foo(1); } }"
            ),
            SharedSources.FooAndBar
        );
    }

    [Fact]
    public void VariadicCaptureWithMaxBoundRejectsMoreArgs()
    {
        var args = Capture.Expression("args", variadic: new(Max: 1));
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation($"Foo({args})")),
            CSharp(
                // 3 args — max is 1, should NOT match
                "class C { void M() { Foo(1, 2, 3); } }"
            ),
            SharedSources.FooAndBar
        );
    }

    // ===============================================================
    // Variadic captures in attribute arguments
    // ===============================================================

    [Fact]
    public void VariadicAttributeCaptureMatchesNoParens()
    {
        var args = Capture.Expression("args", variadic: new());
        RewriteRun(
            spec => spec.SetRecipe(FindAnnotation($"Fact({args})")),
            CSharp(
                """
                class C { [Fact] void M() {} }
                """,
                """
                class C { [/*~~>*/Fact] void M() {} }
                """
            ),
            SharedSources.FactAttribute
        );
    }

    [Fact]
    public void VariadicAttributeCaptureMatchesWithArguments()
    {
        var args = Capture.Expression("args", variadic: new());
        RewriteRun(
            spec => spec.SetRecipe(FindAnnotation($"Fact({args})")),
            CSharp(
                """
                class C { [Fact(DisplayName = "test")] void M() {} }
                """,
                """
                class C { [/*~~>*/Fact(DisplayName = "test")] void M() {} }
                """
            ),
            SharedSources.FactAttribute
        );
    }

    [Fact]
    public void ConsistentCaptureBindingMatchesWhenSame()
    {
        var expr = Capture.Of<Expression>("expr");
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation($"Math.Max({expr}, {expr})")),
            CSharp(
                "class C { void M() { Math.Max(1, 1); } }",
                "class C { void M() { /*~~>*/Math.Max(1, 1); } }"
            ),
            SharedSources.UsingSystem
        );
    }

    [Fact]
    public void ConsistentCaptureBindingFailsWhenDifferent()
    {
        var expr = Capture.Of<Expression>("expr");
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation($"Math.Max({expr}, {expr})")),
            CSharp(
                "class C { void M() { Math.Max(1, 2); } }"
            ),
            SharedSources.UsingSystem
        );
    }

    [Fact]
    public void CaptureBindsEntireSubtree()
    {
        var expr = Capture.Of<Expression>("expr");
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation($"Console.WriteLine({expr})")),
            CSharp(
                "class C { void M() { Console.WriteLine(1 + 2); } }",
                "class C { void M() { /*~~>*/Console.WriteLine(1 + 2); } }"
            ),
            SharedSources.UsingSystem
        );
    }

    [Fact]
    public void DoesNotMatchWrongNodeType()
    {
        // Pattern is a method invocation — binary expression should not be marked
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation("Console.WriteLine(42)")),
            CSharp(
                "class C { void M() { var x = 1 + 2; } }"
            )
        );
    }

    // ===============================================================
    // Commutative == and != with literals
    // ===============================================================

    [Fact]
    public void CommutedEqualWithNullLiteral()
    {
        var s = Capture.Of<Expression>("s");
        RewriteRun(
            spec => spec.SetRecipe(FindBinary($"{s} == null")),
            CSharp(
                "class C { void M(object s) { var x = null == s; } }",
                "class C { void M(object s) { var x = /*~~>*/null == s; } }"
            )
        );
    }

    [Fact]
    public void MatchesNumericAndCharLiteralsCarryingRpcWireTypes()
    {
        var s = Capture.Of<Expression>("s");
        RewriteRun(
            spec => spec.SetRecipe(new RpcWireLiteralSearchRecipe(
                CSharpPattern.Expression($"string.Concat({s}, 0, 1.5, 'a')"))),
            CSharp(
                "class C { void M(string s) { var x = string.Concat(s, 0, 1.5, 'a'); } }",
                "class C { void M(string s) { var x = /*~~>*/string.Concat(s, 0, 1.5, 'a'); } }"
            )
        );
    }

    [Fact]
    public void DoesNotMatchDifferentNumericLiteralCarryingRpcWireType()
    {
        var s = Capture.Of<Expression>("s");
        RewriteRun(
            spec => spec.SetRecipe(new RpcWireLiteralSearchRecipe(
                CSharpPattern.Expression($"string.Concat({s}, 0)"))),
            CSharp(
                "class C { void M(string s) { var x = string.Concat(s, 1); } }"
            )
        );
    }

    [Fact]
    public void CommutedEqualWithIntLiteral()
    {
        var s = Capture.Of<Expression>("s");
        RewriteRun(
            spec => spec.SetRecipe(FindBinary($"{s} == 0")),
            CSharp(
                "class C { void M(int s) { var x = 0 == s; } }",
                "class C { void M(int s) { var x = /*~~>*/0 == s; } }"
            )
        );
    }

    [Fact]
    public void CommutedNotEqualWithNullLiteral()
    {
        var s = Capture.Of<Expression>("s");
        RewriteRun(
            spec => spec.SetRecipe(FindBinary($"{s} != null")),
            CSharp(
                "class C { void M(object s) { var x = null != s; } }",
                "class C { void M(object s) { var x = /*~~>*/null != s; } }"
            )
        );
    }

    [Fact]
    public void NonCommutedEqualStillMatches()
    {
        var s = Capture.Of<Expression>("s");
        RewriteRun(
            spec => spec.SetRecipe(FindBinary($"{s} == null")),
            CSharp(
                "class C { void M(object s) { var x = s == null; } }",
                "class C { void M(object s) { var x = /*~~>*/s == null; } }"
            )
        );
    }

    [Fact]
    public void CommutedDoesNotApplyToNonEqualityOperators()
    {
        var s = Capture.Of<Expression>("s");
        RewriteRun(
            spec => spec.SetRecipe(FindBinary($"{s} + 1")),
            CSharp(
                // 1 + s should NOT match {s} + 1 since + is not == or !=
                "class C { void M(int s) { var x = 1 + s; } }"
            )
        );
    }

    [Fact]
    public void CommutedDoesNotApplyWithoutLiteral()
    {
        var a = Capture.Of<Expression>("a");
        var b = Capture.Of<Expression>("b");
        RewriteRun(
            spec => spec.SetRecipe(FindBinary($"{a} == {b}")),
            CSharp(
                // Both sides are captures, not literals — commuted match should NOT fire
                // because both orderings would match anyway via normal matching
                "class C { void M(int x, int y) { var z = x == y; } }",
                "class C { void M(int x, int y) { var z = /*~~>*/x == y; } }"
            )
        );
    }

    // ===============================================================
    // == null ↔ is null equivalence
    // ===============================================================

    [Fact]
    public void BinaryEqNullMatchesIsNull()
    {
        var s = Capture.Of<Expression>("s");
        RewriteRun(
            spec => spec.SetRecipe(FindNullCheck($"{s} == null")),
            CSharp(
                "class C { void M(object s) { var x = s is null; } }",
                "class C { void M(object s) { var x = /*~~>*/s is null; } }"
            )
        );
    }

    [Fact]
    public void IsNullMatchesBinaryEqNull()
    {
        var s = Capture.Of<Expression>("s");
        RewriteRun(
            spec => spec.SetRecipe(FindNullCheck($"{s} is null")),
            CSharp(
                "class C { void M(object s) { var x = s == null; } }",
                "class C { void M(object s) { var x = /*~~>*/s == null; } }"
            )
        );
    }

    [Fact]
    public void IsNullDoesNotMatchEqNullThatCallsAUserDefinedOperator()
    {
        var s = Capture.Of<Expression>("s");
        RewriteRun(
            spec => spec.SetRecipe(FindNullCheck($"{s} is null")),
            CSharp(
                """
                class Base
                {
                    public static bool operator ==(Base a, Base b) => true;
                    public static bool operator !=(Base a, Base b) => false;
                }
                class Custom : Base { }
                class C { void M(Custom s) { var x = s == null; } }
                """
            )
        );
    }

    [Fact]
    public void IsNullMatchesEqNullThatCallsARecordOrSystemOperator()
    {
        var s = Capture.Of<Expression>("s");
        RewriteRun(
            spec => spec.SetRecipe(FindNullCheck($"{s} is null")),
            CSharp(
                """
                record R;
                class C { void M(R r, System.Version v) { var x = r == null; var y = v == null; } }
                """,
                """
                record R;
                class C { void M(R r, System.Version v) { var x = /*~~>*/r == null; var y = /*~~>*/v == null; } }
                """
            )
        );
    }

    [Fact]
    public void CommutedBinaryEqNullMatchesIsNull()
    {
        var s = Capture.Of<Expression>("s");
        RewriteRun(
            spec => spec.SetRecipe(FindNullCheck($"{s} == null")),
            CSharp(
                // null == s written as is null
                "class C { void M(object s) { var x = s is null; } }",
                "class C { void M(object s) { var x = /*~~>*/s is null; } }"
            )
        );
    }

    [Fact]
    public void BinaryNotEqualNullDoesNotMatchIsNull()
    {
        var s = Capture.Of<Expression>("s");
        RewriteRun(
            spec => spec.SetRecipe(FindNullCheck($"{s} != null")),
            CSharp(
                // != null should NOT match is null (different semantics)
                "class C { void M(object s) { var x = s is null; } }"
            )
        );
    }

    [Fact]
    public void IsNullDoesNotMatchNonNullBinaryEq()
    {
        var s = Capture.Of<Expression>("s");
        RewriteRun(
            spec => spec.SetRecipe(FindNullCheck($"{s} is null")),
            CSharp(
                // s == 0 should NOT match is null
                "class C { void M(int s) { var x = s == 0; } }"
            )
        );
    }

    [Fact]
    public void ExactIsNullStillMatches()
    {
        RewriteRun(
            spec => spec.SetRecipe(FindIsPattern("s is null")),
            CSharp(
                "class C { void M(object s) { var x = s is null; } }",
                "class C { void M(object s) { var x = /*~~>*/s is null; } }"
            )
        );
    }

    // ===============================================================
    // Semantic matching — static methods with using static
    // ===============================================================

    [Fact]
    public void StaticMethodPatternWithReceiverMatchesCandidateWithUsingStatic()
    {
        RewriteRun(
            spec => spec
                .SetRecipe(FindMethodInvocation("Math.Abs(-1)", ["System"]))
                .SetReferenceAssemblies(Assemblies.Net90),
            CSharp(
                """
                using static System.Math;
                class C { void M() { var x = Abs(-1); } }
                """,
                """
                using static System.Math;
                class C { void M() { var x = /*~~>*/Abs(-1); } }
                """
            )
        );
    }

    [Fact]
    public void StaticMethodPatternWithoutReceiverMatchesCandidateWithReceiver()
    {
        RewriteRun(
            spec => spec
                .SetRecipe(FindMethodInvocation("Abs(-1)", ["static System.Math"]))
                .SetReferenceAssemblies(Assemblies.Net90),
            CSharp(
                """
                using System;
                class C { void M() { var x = Math.Abs(-1); } }
                """,
                """
                using System;
                class C { void M() { var x = /*~~>*/Math.Abs(-1); } }
                """
            )
        );
    }

    [Fact]
    public void InstanceMethodWithReceiverDoesNotMatchWithoutReceiver()
    {
        // Pattern: list.Contains(1) with explicit receiver (typed capture gives scaffold type info)
        // Candidate: Contains(1) without receiver (implicit this, inside a List<int> subclass)
        // Both resolve to List<int>.Contains — same declaring type and method name —
        // but the method is NOT static, so the semantic shortcut must not fire.
        // Without the IsStatic guard, this would incorrectly match.
        var list = Capture.Expression("list", type: "List<int>");
        RewriteRun(
            spec => spec
                .SetRecipe(FindMethodInvocation($"{list}.Contains(1)",
                    ["System.Collections.Generic"]))
                .SetReferenceAssemblies(Assemblies.Net90),
            CSharp(
                """
                using System.Collections.Generic;
                class C : List<int> { void M() { Contains(1); } }
                """
            )
        );
    }

    [Fact]
    public void ExtensionMethodPatternComparesItsReceiver()
    {
        // An extension method is static, as Math.Abs is, but "x".Any() calls it on "x":
        // the receiver is part of the call, so it must match too.
        RewriteRun(
            spec => spec
                .SetRecipe(FindMethodInvocation("\"x\".Any()", ["System.Linq"]))
                .SetReferenceAssemblies(Assemblies.Net90),
            CSharp(
                """
                using System.Linq;
                class C { void M() { var a = "x".Any(); var b = "y".Any(); } }
                """,
                """
                using System.Linq;
                class C { void M() { var a = /*~~>*/"x".Any(); var b = "y".Any(); } }
                """
            )
        );
    }

    // ===============================================================
    // Semantic matching — Identifier ↔ FieldAccess for static members
    // ===============================================================

    [Fact]
    public void StaticFieldPatternWithReceiverMatchesIdentifierWithUsingStatic()
    {
        RewriteRun(
            spec => spec
                .SetRecipe(FindStaticMember("Math.PI", ["System"]))
                .SetReferenceAssemblies(Assemblies.Net90),
            CSharp(
                """
                using static System.Math;
                class C { void M() { var x = PI; } }
                """,
                """
                using static System.Math;
                class C { void M() { var x = /*~~>*/PI; } }
                """
            )
        );
    }

    [Fact]
    public void StaticFieldIdentifierWithUsingStaticMatchesPatternWithReceiver()
    {
        RewriteRun(
            spec => spec
                .SetRecipe(FindStaticMember("PI", ["static System.Math"]))
                .SetReferenceAssemblies(Assemblies.Net90),
            CSharp(
                """
                using System;
                class C { void M() { var x = Math.PI; } }
                """,
                """
                using System;
                class C { void M() { var x = /*~~>*/Math.PI; } }
                """
            )
        );
    }

    // ===============================================================
    // Semantic matching — type references (short name ↔ fully qualified)
    // ===============================================================

    [Fact]
    public void TypeReferenceMatchesAcrossQualificationLevels()
    {
        RewriteRun(
            spec => spec
                .SetRecipe(FindMethodInvocation("Console.WriteLine(\"hi\")", ["System"]))
                .SetReferenceAssemblies(Assemblies.Net90),
            CSharp(
                """
                class C { void M() { System.Console.WriteLine("hi"); } }
                """,
                """
                class C { void M() { /*~~>*/System.Console.WriteLine("hi"); } }
                """
            )
        );
    }

    // ===============================================================
    // Semantic matching — implicit this (foo ↔ this.foo)
    // ===============================================================

    [Fact]
    public void ImplicitThisIdentifierMatchesExplicitThisFieldAccess()
    {
        // Pattern: Foo() (Identifier select) should match this.Foo() (FieldAccess select with this target)
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation("Foo()")),
            CSharp(
                """
                class C { void Foo() {} void M() { this.Foo(); } }
                """,
                """
                class C { void Foo() {} void M() { /*~~>*/this.Foo(); } }
                """
            )
        );
    }

    [Fact]
    public void ExplicitThisFieldAccessMatchesImplicitThisIdentifier()
    {
        // Pattern: this.Foo() (FieldAccess select) should match Foo() (no select)
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation("this.Foo()")),
            CSharp(
                """
                class C { void Foo() {} void M() { Foo(); } }
                """,
                """
                class C { void Foo() {} void M() { /*~~>*/Foo(); } }
                """
            )
        );
    }

    // ===============================================================
    // Semantic matching — using aliases
    // ===============================================================

    [Fact]
    public void UsingAliasMatchesOriginalType()
    {
        // Pattern uses short name, candidate uses alias — both resolve
        // to the same declaring type via MethodType
        RewriteRun(
            spec => spec
                .SetRecipe(FindMethodInvocation("Console.WriteLine(\"hi\")", ["System"]))
                .SetReferenceAssemblies(Assemblies.Net90),
            CSharp(
                """
                using Con = System.Console;
                class C { void M() { Con.WriteLine("hi"); } }
                """,
                """
                using Con = System.Console;
                class C { void M() { /*~~>*/Con.WriteLine("hi"); } }
                """
            )
        );
    }

    [Fact]
    public void UsingAliasInPatternMatchesOriginalInCandidate()
    {
        // Reverse: pattern uses alias, candidate uses original
        RewriteRun(
            spec => spec
                .SetRecipe(FindMethodInvocation("Con.WriteLine(\"hi\")",
                    ["Con = System.Console"]))
                .SetReferenceAssemblies(Assemblies.Net90),
            CSharp(
                """
                using System;
                class C { void M() { Console.WriteLine("hi"); } }
                """,
                """
                using System;
                class C { void M() { /*~~>*/Console.WriteLine("hi"); } }
                """
            )
        );
    }

    // ===============================================================
    // Capture constraints
    // ===============================================================

    [Fact]
    public void ConstraintThatReturnsTrueAllowsMatch()
    {
        var expr = Capture.Expression("expr", constraint: (_, _) => true);
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation($"Console.WriteLine({expr})")),
            CSharp(
                "class C { void M() { Console.WriteLine(42); } }",
                "class C { void M() { /*~~>*/Console.WriteLine(42); } }"
            ),
            SharedSources.UsingSystem
        );
    }

    [Fact]
    public void ConstraintThatReturnsFalseBlocksMatch()
    {
        var expr = Capture.Expression("expr", constraint: (_, _) => false);
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation($"Console.WriteLine({expr})")),
            CSharp(
                "class C { void M() { Console.WriteLine(42); } }"
            ),
            SharedSources.UsingSystem
        );
    }

    [Fact]
    public void ConstraintReceivesCapturedNode()
    {
        // Constraint that only accepts Literal nodes with value "42"
        var expr = Capture.Expression("expr",
            constraint: (node, _) => node is Literal { ValueSource: "42" });
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation($"Console.WriteLine({expr})")),
            CSharp(
                "class C { void M() { Console.WriteLine(42); } }",
                "class C { void M() { /*~~>*/Console.WriteLine(42); } }"
            ),
            SharedSources.UsingSystem
        );
    }

    [Fact]
    public void ConstraintRejectsMismatchedNode()
    {
        // Constraint that only accepts Literal nodes with value "99"
        var expr = Capture.Expression("expr",
            constraint: (node, _) => node is Literal { ValueSource: "99" });
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation($"Console.WriteLine({expr})")),
            CSharp(
                "class C { void M() { Console.WriteLine(42); } }"
            ),
            SharedSources.UsingSystem
        );
    }

    [Fact]
    public void ConstraintReceivesCursorPositionedAtNode()
    {
        CaptureConstraintContext? capturedCtx = null;
        var expr = Capture.Expression("expr", constraint: (_, ctx) =>
        {
            capturedCtx = ctx;
            return true;
        });
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation($"Console.WriteLine({expr})")),
            CSharp(
                "class C { void M() { Console.WriteLine(42); } }",
                "class C { void M() { /*~~>*/Console.WriteLine(42); } }"
            ),
            SharedSources.UsingSystem
        );
        // The context passed to the constraint should contain the cursor from the visitor
        Assert.NotNull(capturedCtx);
        Assert.NotNull(capturedCtx!.Cursor);
    }

    [Fact]
    public void ConstraintReceivesPreviouslyBoundCaptures()
    {
        // First capture binds with no constraint, second uses dependent constraint
        var a = Capture.Of<Expression>("a");
        var b = Capture.Expression("b", constraint: (node, ctx) =>
        {
            // The constraint on 'b' can read the already-bound value of 'a'
            return ctx.Captures.ContainsKey("a")
                && ctx.Captures["a"] is Literal { ValueSource: "1" };
        });
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation($"Math.Max({a}, {b})")),
            CSharp(
                "class C { void M() { Math.Max(1, 2); } }",
                "class C { void M() { /*~~>*/Math.Max(1, 2); } }"
            ),
            SharedSources.UsingSystem
        );
    }

    [Fact]
    public void DependentConstraintRejectsWhenPreviousCaptureDoesNotMatch()
    {
        var a = Capture.Of<Expression>("a");
        var b = Capture.Expression("b", constraint: (node, ctx) =>
        {
            // Require 'a' to have been bound to a literal "99" — which it won't be
            return ctx.Captures.ContainsKey("a")
                && ctx.Captures["a"] is Literal { ValueSource: "99" };
        });
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation($"Math.Max({a}, {b})")),
            CSharp(
                "class C { void M() { Math.Max(1, 2); } }"
            ),
            SharedSources.UsingSystem
        );
    }

    [Fact]
    public void VariadicConstraintReceivesCapturedList()
    {
        var args = Capture.Expression("args",
            variadic: new(Constraint: (items, _) => items.Count == 2));
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation($"Foo({args})")),
            CSharp(
                "class C { void M() { Foo(1, 2); } }",
                "class C { void M() { /*~~>*/Foo(1, 2); } }"
            ),
            SharedSources.FooAndBar
        );
    }

    [Fact]
    public void VariadicConstraintThatReturnsFalseBlocksMatch()
    {
        var args = Capture.Expression("args",
            variadic: new(Constraint: (items, _) => items.Count == 3));
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation($"Foo({args})")),
            CSharp(
                // 2 args — constraint requires 3
                "class C { void M() { Foo(1, 2); } }"
            ),
            SharedSources.FooAndBar
        );
    }

    [Fact]
    public void VariadicConstraintCanInspectElements()
    {
        // Only match when all captured args are Literal nodes
        var args = Capture.Expression("args",
            variadic: new(Constraint: (items, _) => items.All(item => item is Literal)));
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation($"Foo({args})")),
            CSharp(
                "class C { void M() { Foo(1, 2, 3); } }",
                "class C { void M() { /*~~>*/Foo(1, 2, 3); } }"
            ),
            SharedSources.FooAndBar
        );
    }

    [Fact]
    public void VariadicConstraintRejectsNonMatchingElements()
    {
        // Only match when all captured args are Literal nodes
        var args = Capture.Expression("args",
            variadic: new(Constraint: (items, _) => items.All(item => item is Literal)));
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation($"Foo({args})")),
            CSharp(
                // x is an Identifier, not a Literal — should fail
                "class C { void M(int x) { Foo(1, x, 3); } }"
            ),
            SharedSources.FooAndBar
        );
    }

    // ===============================================================
    // Parentheses unwrapping
    // ===============================================================

    [Fact]
    public void MatchesConcreteArgThroughParentheses()
    {
        // Pattern `Console.WriteLine("hello")` should match `Console.WriteLine(("hello"))`
        // The argument "hello" is wrapped in parens — comparator should unwrap
        RewriteRun(
            spec => spec.SetRecipe(FindMethodInvocation("Console.WriteLine(\"hello\")")),
            CSharp(
                "class C { void M() { Console.WriteLine((\"hello\")); } }",
                "class C { void M() { /*~~>*/Console.WriteLine((\"hello\")); } }"
            ),
            SharedSources.UsingSystem
        );
    }

    [Fact]
    public void ParenthesizedPatternMatchesUnparenthesized()
    {
        // Pattern `(x + 1)` should match candidate `x + 1` (unwrap pattern parens)
        var x = Capture.Of<Expression>("x");
        RewriteRun(
            spec => spec.SetRecipe(FindExpression($"({x} + 1)")),
            CSharp(
                "class C { int M(int x) => x + 1; }",
                "class C { int M(int x) => /*~~>*/x + 1; }"
            )
        );
    }

    // ===============================================================
    // Recipe factories
    // ===============================================================

#pragma warning disable CS0618
    private static OpenRewrite.Core.Recipe Search<T>(TemplateStringHandler handler) where T : J =>
        new PatternSearchRecipe<T>(CSharpPattern.Create(handler));

    private static OpenRewrite.Core.Recipe Search<T>(string code) where T : J =>
        new PatternSearchRecipe<T>(CSharpPattern.Create(code));

    private static OpenRewrite.Core.Recipe Search<T>(TemplateStringHandler handler, IReadOnlyList<string> usings) where T : J =>
        new PatternSearchRecipe<T>(CSharpPattern.Create(handler, usings: usings));

    private static OpenRewrite.Core.Recipe Search<T>(string code, IReadOnlyList<string> usings) where T : J =>
        new PatternSearchRecipe<T>(CSharpPattern.Create(code, usings: usings));
#pragma warning restore CS0618

    private static OpenRewrite.Core.Recipe FindMethodInvocation(TemplateStringHandler h) => Search<MethodInvocation>(h);
    private static OpenRewrite.Core.Recipe FindMethodInvocation(string c) => Search<MethodInvocation>(c);
    private static OpenRewrite.Core.Recipe FindMethodInvocation(TemplateStringHandler h, IReadOnlyList<string> usings) => Search<MethodInvocation>(h, usings);
    private static OpenRewrite.Core.Recipe FindMethodInvocation(string c, IReadOnlyList<string> usings) => Search<MethodInvocation>(c, usings);
    private static OpenRewrite.Core.Recipe FindFieldAccess(TemplateStringHandler h) => Search<FieldAccess>(h);
    private static OpenRewrite.Core.Recipe FindFieldAccess(string c) => Search<FieldAccess>(c);
    private static OpenRewrite.Core.Recipe FindFieldAccess(string c, IReadOnlyList<string> usings) => Search<FieldAccess>(c, usings);
    private static OpenRewrite.Core.Recipe FindStaticMember(string c) =>
        new StaticMemberSearchRecipe(CSharpPattern.Expression(c));
    private static OpenRewrite.Core.Recipe FindStaticMember(string c, IReadOnlyList<string> usings) =>
        new StaticMemberSearchRecipe(CSharpPattern.Expression(c, usings: usings));
    private static OpenRewrite.Core.Recipe FindLiteral(string c) => Search<Literal>(c);
    private static OpenRewrite.Core.Recipe FindBinary(TemplateStringHandler h) => Search<Binary>(h);
    private static OpenRewrite.Core.Recipe FindUnary(TemplateStringHandler h) => Search<Unary>(h);
    private static OpenRewrite.Core.Recipe FindTernary(TemplateStringHandler h) => Search<Ternary>(h);
    private static OpenRewrite.Core.Recipe FindAssignment(TemplateStringHandler h) => Search<Assignment>(h);
    private static OpenRewrite.Core.Recipe FindAssignmentOperation(TemplateStringHandler h) => Search<OpenRewrite.CSharp.AssignmentOperation>(h);
    private static OpenRewrite.Core.Recipe FindNewClass(string c) => Search<NewClass>(c);
    private static OpenRewrite.Core.Recipe FindNewClass(TemplateStringHandler h) => Search<NewClass>(h);
    private static OpenRewrite.Core.Recipe FindNewArray(string c) => Search<NewArray>(c);
    private static OpenRewrite.Core.Recipe FindTypeCast(TemplateStringHandler h) => Search<TypeCast>(h);
    private static OpenRewrite.Core.Recipe FindArrayAccess(TemplateStringHandler h) => Search<ArrayAccess>(h);
    private static OpenRewrite.Core.Recipe FindReturn(TemplateStringHandler h) => Search<Return>(h);
    private static OpenRewrite.Core.Recipe FindThrow(string c) => Search<Throw>(c);
    private static OpenRewrite.Core.Recipe FindThrow(TemplateStringHandler h) => Search<Throw>(h);
    private static OpenRewrite.Core.Recipe FindIf(string c) => Search<If>(c);
    private static OpenRewrite.Core.Recipe FindWhileLoop(string c) => Search<WhileLoop>(c);
    private static OpenRewrite.Core.Recipe FindDoWhileLoop(string c) => Search<DoWhileLoop>(c);
    private static OpenRewrite.Core.Recipe FindForEachLoop(string c) => Search<ForEachLoop>(c);
    private static OpenRewrite.Core.Recipe FindSwitch(string c) => Search<Switch>(c);
    private static OpenRewrite.Core.Recipe FindTry(string c) => Search<Try>(c);
    private static OpenRewrite.Core.Recipe FindLambda(string c) => Search<Lambda>(c);
    private static OpenRewrite.Core.Recipe FindInstanceOf(string c) => Search<InstanceOf>(c);
    private static OpenRewrite.Core.Recipe FindDefaultExpression(string c) => Search<DefaultExpression>(c);
    private static OpenRewrite.Core.Recipe FindSizeOf(string c) => Search<SizeOf>(c);
    private static OpenRewrite.Core.Recipe FindSwitchExpression(string c) => Search<OpenRewrite.CSharp.SwitchExpression>(c);
    private static OpenRewrite.Core.Recipe FindTupleExpression(string c) => Search<TupleExpression>(c);
    private static OpenRewrite.Core.Recipe FindNullSafeExpression(string c) => Search<NullSafeExpression>(c);
    private static OpenRewrite.Core.Recipe FindIsPattern(string c) => Search<IsPattern>(c);
    private static OpenRewrite.Core.Recipe FindCsBinary(string c) => Search<CsBinary>(c);
    private static OpenRewrite.Core.Recipe FindCsBinary(TemplateStringHandler h) => Search<CsBinary>(h);

    private static OpenRewrite.Core.Recipe FindExpression(TemplateStringHandler h) => Search<Expression>(h);
    private static OpenRewrite.Core.Recipe FindAnnotation(TemplateStringHandler h) =>
        new PatternSearchRecipe<Annotation>(CSharpPattern.Attribute(h));

    /// <summary>
    /// Search for a Binary or IsPattern null-check, matching across both node types.
    /// </summary>
    private static OpenRewrite.Core.Recipe FindNullCheck(TemplateStringHandler h) =>
        new NullCheckSearchRecipe(CSharpPattern.Expression(h));

    private static OpenRewrite.Core.Recipe FindNullCheck(string c) =>
        new NullCheckSearchRecipe(CSharpPattern.Expression(c));
}

/// <summary>
/// Generic search recipe that visits all nodes of type <typeparamref name="T"/>
/// and marks matches with a <see cref="SearchResult"/> marker.
/// </summary>
file class PatternSearchRecipe<T>(CSharpPattern pat) : OpenRewrite.Core.Recipe where T : J
{
    public override string DisplayName => $"Find {typeof(T).Name}";
    public override string Description => $"Searches for {typeof(T).Name} matching the pattern.";

    public override JavaVisitor<ExecutionContext> GetVisitor() => new SearchVisitor(pat);

    private class SearchVisitor(CSharpPattern pat) : CSharpVisitor<ExecutionContext>
    {
        public override J? PreVisit(J tree, ExecutionContext ctx)
        {
            if (tree is T t)
            {
                return pat.Find(t, Cursor);
            }
            return tree;
        }
    }
}

/// <summary>
/// Search recipe that visits both Binary and IsPattern nodes to support
/// cross-type null-check equivalence (== null ↔ is null).
/// </summary>
file class NullCheckSearchRecipe(CSharpPattern pat) : OpenRewrite.Core.Recipe
{
    public override string DisplayName => "Find null check";
    public override string Description => "Searches for null checks matching the pattern (== null or is null).";

    public override JavaVisitor<ExecutionContext> GetVisitor() => new SearchVisitor(pat);

    private class SearchVisitor(CSharpPattern pat) : CSharpVisitor<ExecutionContext>
    {
        public override J? PreVisit(J tree, ExecutionContext ctx)
        {
            if (tree is Binary or IsPattern)
            {
                return pat.Find(tree, Cursor);
            }
            return tree;
        }
    }
}

/// <summary>
/// Search recipe that visits both FieldAccess and Identifier nodes to support
/// cross-type semantic matching for static members (e.g. Math.PI ↔ PI with using static).
/// </summary>
file class StaticMemberSearchRecipe(CSharpPattern pat) : OpenRewrite.Core.Recipe
{
    public override string DisplayName => "Find static member";
    public override string Description => "Searches for static member references matching the pattern (FieldAccess or Identifier).";

    public override JavaVisitor<ExecutionContext> GetVisitor() => new SearchVisitor(pat);

    private class SearchVisitor(CSharpPattern pat) : CSharpVisitor<ExecutionContext>
    {
        public override J? PreVisit(J tree, ExecutionContext ctx)
        {
            if (tree is FieldAccess)
            {
                return pat.Find(tree, Cursor);
            }
            // Only match top-level identifiers — skip Identifiers that are the name part
            // of a FieldAccess, since the FieldAccess visit handles cross-type matching
            if (tree is Identifier && Cursor.ParentTree.Value is not FieldAccess)
            {
                return pat.Find(tree, Cursor);
            }
            return tree;
        }
    }
}

/// <summary>
/// Search recipe that matches <see cref="MethodInvocation"/>s against the pattern after giving
/// every literal the shape it has in an LST received from the Java side: its value as the JSON
/// wire type (<c>double</c>, one-character <c>string</c>) and an empty list of unicode escapes.
/// </summary>
file class RpcWireLiteralSearchRecipe(CSharpPattern pat) : OpenRewrite.Core.Recipe
{
    public override string DisplayName => "Find method invocation with RPC literal values";
    public override string Description => "Searches for method invocations after converting literal values to their RPC wire types.";

    public override JavaVisitor<ExecutionContext> GetVisitor() => new SearchVisitor(pat);

    private class SearchVisitor(CSharpPattern pat) : CSharpVisitor<ExecutionContext>
    {
        public override J VisitMethodInvocation(MethodInvocation mi, ExecutionContext ctx)
        {
            mi = (MethodInvocation)base.VisitMethodInvocation(mi, ctx);
            var received = (MethodInvocation)new ToWireValues().Visit(mi, ctx)!;
            return pat.Match(received, Cursor) != null ? SearchResult.Found(mi) : mi;
        }
    }

    private class ToWireValues : CSharpVisitor<ExecutionContext>
    {
        public override J VisitLiteral(Literal literal, ExecutionContext ctx) => (literal.Value switch
        {
            int i => literal.WithValue((double)i),
            float f => literal.WithValue((double)f),
            char c => literal.WithValue(c.ToString()),
            _ => literal
        }).WithUnicodeEscapes([]);
    }
}
