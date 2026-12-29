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
using Rewrite.Core.Rpc;
using OpenRewrite.Core.Rpc;

namespace OpenRewrite.Core;

/// <summary>
/// A source file held as unstructured text. Mirrors org.openrewrite.text.PlainText.
/// </summary>
public sealed class PlainText(
    Guid id,
    Markers markers,
    string sourcePath,
    string? charsetName,
    bool charsetBomMarked,
    Checksum? checksum,
    FileAttributes? fileAttributes,
    string text,
    IList<PlainText.Snippet> snippets
) : SourceFile, IRpcCodec<PlainText>
{
    public Guid Id { get; } = id;
    public Markers Markers { get; } = markers;
    public string SourcePath { get; } = sourcePath;
    public string? CharsetName { get; } = charsetName;
    public bool CharsetBomMarked { get; } = charsetBomMarked;
    public Checksum? Checksum { get; } = checksum;
    public FileAttributes? FileAttributes { get; } = fileAttributes;
    public string Text { get; } = text;
    public IList<Snippet> Snippets { get; } = snippets;

    public Tree WithId(Guid id) =>
        id == Id ? this : new PlainText(id, Markers, SourcePath, CharsetName, CharsetBomMarked, Checksum, FileAttributes, Text, Snippets);

    public PlainText WithMarkers(Markers markers) =>
        ReferenceEquals(markers, Markers) ? this : new PlainText(Id, markers, SourcePath, CharsetName, CharsetBomMarked, Checksum, FileAttributes, Text, Snippets);

    public SourceFile WithSourcePath(string sourcePath) =>
        sourcePath == SourcePath ? this : new PlainText(Id, Markers, sourcePath, CharsetName, CharsetBomMarked, Checksum, FileAttributes, Text, Snippets);

    /// <summary>The file's text with its snippets, as Java's PlainTextPrinter prints it.</summary>
    public string Print() => Snippets.Count == 0 ? Text : Text + string.Concat(Snippets.Select(s => s.Text));

    public void RpcSend(PlainText after, RpcSendQueue q)
    {
        q.GetAndSend(after, t => t.Id);
        q.GetAndSend(after, t => Reference.AsRef(t.Markers));
        q.GetAndSend(after, t => t.SourcePath);
        q.GetAndSend(after, t => t.CharsetName);
        q.GetAndSend(after, t => (object)t.CharsetBomMarked);
        q.GetAndSend(after, t => (object?)t.Checksum);
        q.GetAndSend(after, t => (object?)t.FileAttributes);
        q.GetAndSend(after, t => t.Text);
        q.GetAndSendList(after, t => t.Snippets, s => s.Id, s =>
        {
            q.GetAndSend(s, x => x.Id);
            q.GetAndSend(s, x => Reference.AsRef(x.Markers));
            q.GetAndSend(s, x => x.Text);
        });
    }

    public PlainText RpcReceive(PlainText before, RpcReceiveQueue q)
    {
        var id = q.ReceiveAndGet<Guid, string>(before.Id, Guid.Parse);
        var markers = q.Receive(before.Markers);
        var sourcePath = q.Receive(before.SourcePath);
        var charsetName = q.Receive(before.CharsetName);
        var charsetBomMarked = q.Receive(before.CharsetBomMarked);
        var checksum = q.Receive(before.Checksum);
        var fileAttributes = q.Receive(before.FileAttributes);
        var text = q.Receive(before.Text);
        var snippets = q.ReceiveList(before.Snippets, s => new Snippet(
            q.ReceiveAndGet<Guid, string>(s.Id, Guid.Parse),
            q.Receive(s.Markers) ?? Markers.Empty,
            q.Receive(s.Text)!));
        return new PlainText(id, markers ?? Markers.Empty, sourcePath!, charsetName, charsetBomMarked, checksum, fileAttributes,
            text ?? "", snippets ?? []);
    }

    /// <summary>A marked span of a <see cref="PlainText"/>'s text. Mirrors org.openrewrite.text.PlainText.Snippet.</summary>
    public sealed class Snippet(Guid id, Markers markers, string text) : Tree
    {
        public Guid Id { get; } = id;
        public Markers Markers { get; } = markers;
        public string Text { get; } = text;

        public Tree WithId(Guid id) => id == Id ? this : new Snippet(id, Markers, Text);

        public Snippet WithMarkers(Markers markers) => ReferenceEquals(markers, Markers) ? this : new Snippet(Id, markers, Text);
    }
}

/// <summary>
/// A scanner that is handed the plain-text files of a run. No other visitor visits them: a visitor of this side visits
/// only the trees it was written for.
/// </summary>
internal interface IPlainTextScanner
{
    void Scan(PlainText text, ExecutionContext ctx);

    /// <summary>The plain-text scanner <paramref name="visitor"/> is, or wraps in a precondition.</summary>
    static IPlainTextScanner? Of(ITreeVisitor<ExecutionContext> visitor) =>
        (visitor is Check check ? check.Visitor : visitor) as IPlainTextScanner;
}
