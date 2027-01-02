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
using OpenRewrite.CSharp;
using OpenRewrite.Java;
using OpenRewrite.Test;

namespace OpenRewrite.Tests.Tree;

/// <summary>
/// The code of every branch of an <c>#if</c> is kept: of a branch that no set of symbols selects, and of one
/// that the symbols its own condition names do not reach.
/// </summary>
public class ConditionalDirectiveTests : RewriteTest
{
    [Fact]
    public void ElseOfAConditionTheEnclosingBranchMakesTrue()
    {
        RewriteRun(
            CSharp(
                """
                static class StreamExtensions
                {
                #if NET
                    internal static int TryReadAll(this Stream stream, Span<byte> buffer)
                #if NET
                        => stream.ReadAtLeast(buffer, buffer.Length, throwOnEndOfStream: false);
                #else
                    {
                        return stream.Read(buffer);
                    }
                #endif
                #endif
                }
                """
            )
        );
    }

    [Fact]
    public void IfOfAConditionTheEnclosingBranchMakesFalse()
    {
        RewriteRun(
            CSharp(
                """
                class CryptoThrowHelper
                {
                #if !NET
                    sealed class WindowsCryptographicException : Exception
                    {
                #if NET
                        [Obsolete("legacy")]
                #endif
                        public override void GetObjectData(SerializationInfo info, StreamingContext context) { }
                    }
                #endif
                }
                """
            )
        );
    }

    /// <summary>
    /// With more symbols than every set of them can be tried for, each branch is reached with the symbols the
    /// conditions on the way to it name.
    /// </summary>
    [Fact]
    public void BranchNestedInAnElif()
    {
        RewriteRun(
            CSharp(
                """
                static class AsmOffsets
                {
                #if DEBUG
                #if TARGET_AMD64
                    public const int SIZEOF__REGDISPLAY = 0x1b90;
                #elif TARGET_ARM64
                #if TARGET_UNIX
                    public const int SIZEOF__REGDISPLAY = 0x9e0;
                #else
                    public const int SIZEOF__REGDISPLAY = 0x940;
                #endif
                #elif TARGET_ARM
                    public const int SIZEOF__REGDISPLAY = 0x410;
                #elif TARGET_X86
                    public const int SIZEOF__REGDISPLAY = 0x5fc;
                #elif TARGET_RISCV64
                    public const int SIZEOF__REGDISPLAY = 0x6C0;
                #endif
                #endif
                }
                """
            )
        );
    }

    [Fact]
    public void ElseOfAConditionThatHoldsWithoutItsSymbols()
    {
        RewriteRun(
            CSharp(
                """
                #if INTERNAL_NULLABLE_ATTRIBUTES || NETSTANDARD2_1_OR_GREATER || NET5_0_OR_GREATER
                using System.Diagnostics.CodeAnalysis;
                #endif

                static class ArgumentThrowHelper
                {
                    public static void ThrowIfNullOrEmpty(string? argument, string? paramName = null)
                    {
                #if !NET7_0_OR_GREATER || NETSTANDARD || NETFRAMEWORK
                        if (string.IsNullOrEmpty(argument))
                        {
                            throw new ArgumentException(paramName);
                        }
                #else
                        ArgumentException.ThrowIfNullOrEmpty(argument, paramName);
                #endif
                    }

                #if !NET8_0_OR_GREATER || NETSTANDARD || NETFRAMEWORK
                    static void Throw(string? paramName) => throw new ArgumentException(paramName);
                #endif
                }
                """
            )
        );
    }

    [Theory]
    [InlineData("/*\n#if X\n#endif\n*/\nclass A;\n")]
    [InlineData("/**\n#if X\n*/\nclass A;\n")]
    [InlineData("class A { string s = @\"\n#if X\n#endif\n\"; }\n")]
    [InlineData("class A { string s = $@\"{1}\n#if X\n\"; }\n")]
    public void AnIfInACommentOrStringIsNoDirective(string source)
    {
        var unit = new CSharpParser().Parse(source);

        Assert.IsNotType<ConditionalDirective>(unit.Members[0].Element);
        Assert.Equal(source, new CSharpPrinter<int>().Print(unit));
    }

    [Fact]
    public void AnIfInAStringBetweenDirectivesStaysInTheString()
    {
        const string source = "#if X\nclass A;\n#endif\nclass B { string s = @\"\n#if Y\n\"; }\n#if X\nclass C;\n#else\nclass D;\n#endif\n";

        var unit = new CSharpParser().Parse(source);

        var directive = Assert.IsType<ConditionalDirective>(Assert.Single(unit.Members).Element);
        Assert.Equal(5, directive.DirectiveLines.Count);
        Assert.Equal(2, directive.Branches.Count);
        Assert.All(directive.Branches, branch =>
            Assert.Contains("@\"\n#if Y\n\"", new CSharpPrinter<int>().Print(branch.Element)));
        Assert.Equal(source, new CSharpPrinter<int>().Print(unit));
    }
}
