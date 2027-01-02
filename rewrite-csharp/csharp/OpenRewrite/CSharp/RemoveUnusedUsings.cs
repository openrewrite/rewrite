/*
 * Copyright 2027 the original author or authors.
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
using static OpenRewrite.CSharp.Recipes.Categories;
using ExecutionContext = OpenRewrite.Core.ExecutionContext;

namespace OpenRewrite.CSharp;

/// <summary>Removes every using that a file doesn't need, the C# counterpart of Java's <c>RemoveUnusedImports</c>.</summary>
[Category, CSharp]
public class RemoveUnusedUsings : Recipe
{
    public override string DisplayName => "Remove unused usings";

    public override string Description =>
        "Remove `using` directives that the code of a file doesn't need. Global usings stay, as other files can need " +
        "them. As a precaution against incorrect changes, no usings are removed from a file with names that could " +
        "not be resolved.";

    public override IReadOnlySet<string> Tags => new HashSet<string> { "IDE0005" };

    public override bool VisitsGeneratedCode => false;

    public override JavaVisitor<ExecutionContext> GetVisitor() => new Visitor();

    private sealed class Visitor : CSharpVisitor<ExecutionContext>
    {
        public override J VisitCompilationUnit(CompilationUnit cu, ExecutionContext ctx)
        {
            if (RemoveUsing.AllUsings(cu).All(u => u.IsGlobal))
            {
                return cu;
            }
            var needs = UsingNeeds.Of(cu);
            return needs.HasUnresolved ? cu : RemoveUsing.RemoveUnneeded(cu, needs, u => !u.IsGlobal);
        }
    }
}
