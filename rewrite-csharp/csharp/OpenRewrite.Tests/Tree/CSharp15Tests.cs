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
using OpenRewrite.Java;
using OpenRewrite.Test;

namespace OpenRewrite.Tests.Tree;

/// <summary>
/// The syntax C# 15 adds.
/// </summary>
public class CSharp15Tests : RewriteTest
{
    [Fact]
    public void UnionOfTypes()
    {
        RewriteRun(
            CSharp(
                """
                public record Cat(string Name);
                public record Dog(string Name);
                public union Pet(Cat, Dog);
                """
            )
        );
    }

    [Fact]
    public void UnionWithEverything()
    {
        RewriteRun(
            CSharp(
                """
                using System;
                using System.Collections.Generic;

                [Serializable]
                public partial  union  Result < T > ( T ,  List<T?>, int[] ,(int, string) )  : IDisposable , ICloneable  where T : class
                {
                    public static int Made;
                    public void Dispose() { }
                    public object Clone() => this;
                }
                """
            )
        );
    }

    [Fact]
    public void UnionsCaseTypesAreWhatItPermits()
    {
        var cu = new CSharpParser().Parse(
            """
            class Cat { }
            class Dog { }
            union Pet(Cat, Dog)
            {
                int age;
            }
            """
        );

        var pet = cu.Members.Select(m => m.Element).OfType<ClassDeclaration>().Single(c => c.Name.SimpleName == "Pet");
        Assert.NotNull(pet.Markers.FindFirst<Union>());
        Assert.Equal(["Cat", "Dog"],
            pet.Permits!.Elements.Select(e => Assert.IsType<Identifier>(e.Element).SimpleName));
        // Not parameters of a constructor, which a union has one of for each of its cases.
        Assert.IsType<VariableDeclarations>(Assert.Single(pet.Body.Statements).Element);
    }

    [Fact]
    public void UnionIsAnIdentifierElsewhere()
    {
        RewriteRun(
            CSharp(
                """
                class Sets
                {
                    int union = 1;
                    int closed;
                    int Sum() => union + closed;
                }
                """
            )
        );
    }

    [Fact]
    public void ClosedClass()
    {
        RewriteRun(
            CSharp(
                """
                public closed class Shape
                {
                }

                internal  closed  partial record Event;
                """
            )
        );
    }

    [Fact]
    public void CollectionArguments()
    {
        RewriteRun(
            CSharp(
                """
                using System;
                using System.Collections.Generic;

                class Collections
                {
                    List<int> numbers = [with(capacity: 4), 1, 2];
                    HashSet<string> names = [ with ( StringComparer.OrdinalIgnoreCase ) , "a" ];
                    List<int> none = [with()];
                }
                """
            )
        );
    }
}
