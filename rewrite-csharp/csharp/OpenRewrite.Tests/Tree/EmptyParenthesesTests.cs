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
using OpenRewrite.Test;

namespace OpenRewrite.Tests.Tree;

/// <summary>What is between parentheses that hold nothing, which belongs to no parameter or argument.</summary>
public class EmptyParenthesesTests : RewriteTest
{
    [Theory]
    [InlineData("class A { public A( ) { } }")]
    [InlineData("class A { public A( /* none */ ) { } }")]
    [InlineData("class A { public A(\n    ) { } }")]
    [InlineData("class A { static A( ) { } }")]
    [InlineData("class A { public A(int x) : this( ) { } public A() { } }")]
    [InlineData("class A { public A( ) : base( ) { } }")]
    [InlineData("class A { ~A( ) { } }")]
    [InlineData("class A { ~A( /* none */ ) { } }")]
    [InlineData("class A( ) { }")]
    [InlineData("class B { } class A( ) : B( ) { }")]
    [InlineData("record A( );")]
    [InlineData("struct A( ) { }")]
    [InlineData("delegate void D( );")]
    [InlineData("delegate void D( /* none */ );")]
    [InlineData("class A { void M( ) { } }")]
    [InlineData("class A<T> where T : new () { }")]
    [InlineData("class A<T> where T : class, new( ) { }")]
    [InlineData("class A { void M<T>() where T : class, new /* any */ ( /* none */ ) { } }")]
    [InlineData("class A { void M() { void L( ) { } L( ); } }")]
    [InlineData("class A { void M() { System.Action a = ( ) => { }; } }")]
    [InlineData("class A { void M() { System.Action a = delegate( ) { }; } }")]
    [InlineData("class A { void M() { new A( ); } }")]
    [InlineData("class A { [System.Obsolete( )] void M() { } }")]
    [InlineData("using System.Runtime.InteropServices; class A { [DllImport(\"a\")] static extern void M( ); }")]
    public void KeepWhatIsBetweenThem(string source)
    {
        RewriteRun(CSharp(source));
    }
}
