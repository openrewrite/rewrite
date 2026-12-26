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
using System.Net;
using System.Net.Http.Headers;
using NuGet.Common;
using NuGet.Protocol;

namespace OpenRewrite.CSharp.NuGet;

/// <summary>
/// A read-only, seekable view of a file on a package feed that fetches only the blocks that are read, with HTTP range
/// requests sent through NuGet's <see cref="HttpSource"/> (and so its credentials, proxy and retry handling).
/// </summary>
internal sealed class HttpRangeStream : Stream
{
    internal const int BlockSize = 64 * 1024;

    private readonly HttpSource _source;
    private readonly Uri _uri;
    private readonly ILogger _log;
    private readonly List<(long Start, byte[] Bytes)> _segments = new();
    private long _position;

    private HttpRangeStream(HttpSource source, Uri uri, ILogger log, long length)
    {
        _source = source;
        _uri = uri;
        _log = log;
        Length = length;
    }

    /// <summary>Requests made, for diagnostics.</summary>
    internal int Requests { get; private set; }

    /// <summary>Bytes fetched, for diagnostics.</summary>
    internal long BytesFetched { get; private set; }

    /// <summary>
    /// Opens the file with one request for its last block, which holds a package's zip directory. Null when the feed
    /// does not have the file or does not answer range requests.
    /// </summary>
    internal static async Task<HttpRangeStream?> OpenAsync(HttpSource source, Uri uri, ILogger log, CancellationToken token)
    {
        var tail = await source.ProcessResponseAsync(
            new HttpSourceRequest(() =>
            {
                var request = new HttpRequestMessage(HttpMethod.Get, uri);
                request.Headers.Range = new RangeHeaderValue(null, BlockSize);
                return request;
            }) { IgnoreNotFounds = true, MaxTries = 1 },
            async response =>
            {
                if (response.StatusCode != HttpStatusCode.PartialContent || response.Content.Headers.ContentRange is not { Length: { } total, From: { } from })
                    return ((long, long, byte[])?)null;
                return (total, from, await response.Content.ReadAsByteArrayAsync(token));
            },
            log,
            token);
        if (tail is not var (total, from, bytes))
            return null;
        var stream = new HttpRangeStream(source, uri, log, total) { Requests = 1, BytesFetched = bytes.Length };
        stream._segments.Add((from, bytes));
        return stream;
    }

    public override bool CanRead => true;
    public override bool CanSeek => true;
    public override bool CanWrite => false;
    public override long Length { get; }

    public override long Position
    {
        get => _position;
        set => _position = value is >= 0 ? value : throw new ArgumentOutOfRangeException(nameof(value));
    }

    public override int Read(byte[] buffer, int offset, int count)
    {
        var read = 0;
        while (read < count && _position < Length)
        {
            var (start, bytes) = Segment(_position);
            var n = (int)Math.Min(count - read, start + bytes.Length - _position);
            Buffer.BlockCopy(bytes, (int)(_position - start), buffer, offset + read, n);
            read += n;
            _position += n;
        }
        return read;
    }

    public override long Seek(long offset, SeekOrigin origin) => Position = origin switch
    {
        SeekOrigin.Begin => offset,
        SeekOrigin.Current => _position + offset,
        _ => Length + offset
    };

    public override void Flush() { }
    public override void SetLength(long value) => throw new NotSupportedException();
    public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();

    /// <summary>The fetched bytes that hold <paramref name="position"/>, fetching the block around it if needed.</summary>
    private (long Start, byte[] Bytes) Segment(long position)
    {
        foreach (var segment in _segments)
            if (position >= segment.Start && position < segment.Start + segment.Bytes.Length)
                return segment;
        var start = position / BlockSize * BlockSize;
        var end = Math.Min(start + BlockSize, Length) - 1;
        var bytes = _source.ProcessResponseAsync(
            new HttpSourceRequest(() =>
            {
                var request = new HttpRequestMessage(HttpMethod.Get, _uri);
                request.Headers.Range = new RangeHeaderValue(start, end);
                return request;
            }) { MaxTries = 1 },
            async response =>
            {
                if (response.StatusCode != HttpStatusCode.PartialContent || response.Content.Headers.ContentRange?.From != start)
                    throw new IOException($"{_uri} did not answer the range request for bytes {start}-{end}");
                return await response.Content.ReadAsByteArrayAsync();
            },
            _log,
            CancellationToken.None).GetAwaiter().GetResult();
        Requests++;
        BytesFetched += bytes.Length;
        _segments.Add((start, bytes));
        return (start, bytes);
    }
}
