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
using Nerdbank.Streams;
using OpenRewrite.CSharp.Rpc;
using StreamJsonRpc;

namespace OpenRewrite.Tests.Rpc;

/// <summary>
/// What code in the server's process writes to Console.Out, as Avalonia.Native's source generator does while the
/// project compiles, stays out of the stream the server writes its messages to.
/// </summary>
[Collection(ProcessEnvironmentCollection.Name)]
public class ConsoleOutputTest
{
    [Fact]
    public async Task ALineWrittenToConsoleOutLeavesTheConnectionOpen()
    {
        var (serverSide, javaSide) = FullDuplexStream.CreatePair();
        var consoleOut = Console.Out;
        // As in the server's own process, where Console.Out writes to stdout, the stream its messages go to
        Console.SetOut(new StreamWriter(serverSide) { AutoFlush = true });
        using var stop = new CancellationTokenSource();
        var server = RewriteRpcServer.RunAsync(serverSide, serverSide, null, null, null, stop.Token);
        try
        {
            using var java = JsonRpc.Attach(javaSide);
            Assert.NotEmpty(await java.InvokeAsync<string[]>("GetLanguages"));

            Console.WriteLine();
            Console.WriteLine("Generated 12 interfaces");

            Assert.NotEmpty(await java.InvokeAsync<string[]>("GetLanguages"));
        }
        finally
        {
            stop.Cancel();
            await Assert.ThrowsAnyAsync<OperationCanceledException>(() => server);
            Console.SetOut(consoleOut);
        }
    }
}
