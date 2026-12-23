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
using OpenRewrite.Xml;
using Serilog;
using ExecutionContext = OpenRewrite.Core.ExecutionContext;

namespace OpenRewrite.CSharp;

/// <summary>
/// Captures the key build files from the repository so they can be
/// materialized to disk during reattestation (dotnet restore).
///
/// Stores raw LST <see cref="Document"/> objects for files in the LST stream
/// (printed only at materialization time) and raw string content for files
/// captured from disk that are not part of the LST stream.
///
/// Populated in two ways:
/// 1. From disk during ParseSolution (captures Directory.Build.props, .targets,
///    nuget.config, and other files not in the LST stream)
/// 2. From LSTs during the scan phase of <see cref="CsProjRecipe"/> implementations
///    (captures the raw Document objects being visited)
///
/// Retrieved by <see cref="MSBuildProjectHelper"/> when regenerating MSBuildProject markers.
/// </summary>
public class DotNetBuildContext
{
    internal const string ContextKey = "org.openrewrite.csharp.DotNetBuildContext";

    /// <summary>
    /// File extensions and names that are needed for a correct dotnet restore.
    /// </summary>
    private static readonly HashSet<string> BuildFileExtensions = new(StringComparer.OrdinalIgnoreCase)
    {
        ".csproj", ".vbproj", ".fsproj",
        ".sln", ".slnx",
        ".props", ".targets"
    };

    private static readonly HashSet<string> BuildFileNames = new(StringComparer.OrdinalIgnoreCase)
    {
        "nuget.config",
        // Needed so legacy projects can be reattested (synthesized restore graph) after edits.
        "packages.config"
    };

    /// <summary>
    /// LST documents captured during the scan phase. Printed at materialization time.
    /// </summary>
    public Dictionary<string, Document> Documents { get; } = new();

    /// <summary>
    /// Raw string content for files captured from disk (not in the LST stream).
    /// </summary>
    private readonly Dictionary<string, string> _diskFiles = new();

    private readonly Dictionary<string, string> _texts = new(StringComparer.OrdinalIgnoreCase);

    private readonly object _lock = new();

    /// <summary>
    /// Gets or creates the DotNetBuildContext from the ExecutionContext.
    /// </summary>
    public static DotNetBuildContext GetOrCreate(ExecutionContext ctx)
    {
        return ctx.ComputeMessageIfAbsent(ContextKey, _ => new DotNetBuildContext());
    }

    /// <summary>
    /// Gets the DotNetBuildContext if one exists, or null.
    /// </summary>
    public static DotNetBuildContext? Get(ExecutionContext ctx)
    {
        return ctx.GetMessage<DotNetBuildContext>(ContextKey);
    }

    /// <summary>
    /// Returns true if the given source path is a build-related file that should be captured.
    /// </summary>
    public static bool IsBuildFile(string sourcePath)
    {
        var fileName = Path.GetFileName(sourcePath);
        if (BuildFileNames.Contains(fileName))
            return true;

        var ext = Path.GetExtension(sourcePath);
        return ext.Length > 0 && BuildFileExtensions.Contains(ext);
    }

    /// <summary>
    /// Captures the raw LST Document if it is a build-related file.
    /// The document is stored as-is; printing is deferred to materialization.
    /// </summary>
    public void CaptureIfBuildFile(Document doc)
    {
        if (!IsBuildFile(doc.SourcePath))
            return;

        lock (_lock)
        {
            Documents[doc.SourcePath] = doc;
        }
    }

    /// <summary>
    /// Captures a file with explicit path and content (for files not in the LST stream).
    /// </summary>
    public void Capture(string relativePath, string content)
    {
        lock (_lock)
        {
            _diskFiles[relativePath] = content;
        }
    }

    /// <summary>
    /// Captures a plain-text file of the LST, which a project file can read while MSBuild evaluates it. It is written
    /// below the build files, so a build file of the same path wins.
    /// </summary>
    public void Capture(PlainText text)
    {
        lock (_lock)
        {
            _texts[text.SourcePath] = text.Print();
        }
    }

    /// <summary>
    /// Scans a root directory for build-related files and captures their content.
    /// Call this during ParseSolution to capture files that may not appear in the LST stream
    /// (e.g., Directory.Build.props, Directory.Build.targets, nuget.config).
    /// </summary>
    /// <param name="rootDir">The repository root directory to scan.</param>
    public void CaptureFromDisk(string rootDir)
    {
        try
        {
            foreach (var file in Directory.EnumerateFiles(rootDir, "*", SearchOption.AllDirectories))
            {
                // Skip common non-build directories
                var relativePath = Path.GetRelativePath(rootDir, file);
                if (relativePath.Contains($"{Path.DirectorySeparatorChar}bin{Path.DirectorySeparatorChar}") ||
                    relativePath.Contains($"{Path.DirectorySeparatorChar}obj{Path.DirectorySeparatorChar}") ||
                    relativePath.Contains($"{Path.DirectorySeparatorChar}.git{Path.DirectorySeparatorChar}") ||
                    relativePath.Contains($"{Path.DirectorySeparatorChar}node_modules{Path.DirectorySeparatorChar}") ||
                    relativePath.StartsWith($"bin{Path.DirectorySeparatorChar}") ||
                    relativePath.StartsWith($"obj{Path.DirectorySeparatorChar}") ||
                    relativePath.StartsWith($".git{Path.DirectorySeparatorChar}"))
                    continue;

                if (!IsBuildFile(file))
                    continue;

                try
                {
                    var content = File.ReadAllText(file);
                    lock (_lock)
                    {
                        _diskFiles.TryAdd(relativePath, content);
                    }
                }
                catch (Exception ex)
                {
                    Log.Debug("DotNetBuildContext: failed to read {Path}: {Error}", file, ex.Message);
                }
            }

            Log.Debug("DotNetBuildContext: captured {Count} build files from {RootDir}", _diskFiles.Count, rootDir);
        }
        catch (Exception ex)
        {
            Log.Debug("DotNetBuildContext: failed to scan {RootDir}: {Error}", rootDir, ex.Message);
        }
    }

    /// <summary>
    /// Stores this DotNetBuildContext into the given ExecutionContext.
    /// </summary>
    public void StoreIn(ExecutionContext ctx)
    {
        ctx.PutMessage(ContextKey, this);
    }

    /// <summary>
    /// Writes all captured files to the given root directory, preserving
    /// their relative path structure. LST documents are printed at this point.
    /// Entries excluded or superseded by LSTs are not validated or written. All remaining
    /// paths are validated before any directories or files are created. Paths must be
    /// relative paths without drive prefixes or parent segments. Native Windows separators
    /// are accepted on Windows; backslashes on other hosts are rejected conservatively.
    /// This provides lexical containment, not symlink or filesystem race protection.
    /// </summary>
    /// <param name="rootDir">The directory to write files into.</param>
    /// <param name="exclude">Optional path to exclude (e.g., the .csproj already written by the caller).</param>
    public void MaterializeAll(string rootDir, string? exclude = null) => MaterializeAll(rootDir, exclude, null);

    /// <summary>Writes all captured files to <paramref name="rootDir"/>, the LST documents with <paramref name="edits"/> applied.</summary>
    internal void MaterializeAll(string rootDir, IReadOnlyCollection<BuildFileEdit> edits)
    {
        var bySource = edits.GroupBy(e => e.SourcePath, StringComparer.OrdinalIgnoreCase)
            .ToDictionary(g => g.Key, g => g.ToList(), StringComparer.OrdinalIgnoreCase);
        MaterializeAll(rootDir, null, document =>
            bySource.TryGetValue(document.SourcePath.Replace('\\', '/'), out var forDocument)
                ? BuildFileEdit.Apply(document, forDocument)
                : document);
    }

    /// <summary>The captured LST documents, keyed by their source path with forward slashes.</summary>
    internal IReadOnlyDictionary<string, Document> DocumentSnapshot()
    {
        lock (_lock)
        {
            var snapshot = new Dictionary<string, Document>(StringComparer.OrdinalIgnoreCase);
            foreach (var (path, document) in Documents)
                snapshot[path.Replace('\\', '/')] = document;
            return snapshot;
        }
    }

    private void MaterializeAll(string rootDir, string? exclude, Func<Document, Document>? transform)
    {
        Dictionary<string, Document> lstFiles;
        Dictionary<string, string> diskFiles;
        Dictionary<string, string> texts;
        lock (_lock)
        {
            lstFiles = new Dictionary<string, Document>(Documents);
            diskFiles = new Dictionary<string, string>(_diskFiles);
            texts = new Dictionary<string, string>(_texts);
        }

        // Collect all paths that have LST versions (they take precedence)
        var lstPaths = new HashSet<string>(lstFiles.Keys, StringComparer.OrdinalIgnoreCase);

        var root = Path.GetFullPath(rootDir);
        var pending = new List<(string Destination, string? Content, Document? Document)>();

        // Select and validate the complete snapshot before performing any writes.
        // Preserve disk/LST precedence and exclusion using the original path keys.
        foreach (var (relativePath, content) in diskFiles)
        {
            if (exclude != null && string.Equals(relativePath, exclude, StringComparison.OrdinalIgnoreCase))
                continue;
            if (lstPaths.Contains(relativePath))
                continue;

            pending.Add((ResolveDestination(root, relativePath), content, null));
        }

        // Select LST-captured files (printed at materialization time)
        foreach (var (relativePath, doc) in lstFiles)
        {
            if (exclude != null && string.Equals(relativePath, exclude, StringComparison.OrdinalIgnoreCase))
                continue;

            pending.Add((ResolveDestination(root, relativePath), null, doc));
        }

        // The global.json files the projects' markers recorded: MSBuild resolves SDKs such as Arcade through their
        // msbuild-sdks. The SDK pin is left out, so the installed SDK evaluates them.
        var written = new HashSet<string>(pending.Select(p => p.Destination), StringComparer.OrdinalIgnoreCase);
        foreach (var marker in lstFiles.Values.Select(d => d.Markers.FindFirst<MSBuildProject>()).OfType<MSBuildProject>())
        {
            if (marker.GlobalJsonPath is not { } path || marker.GlobalJson is not { } globalJson)
                continue;
            string destination;
            try
            {
                destination = ResolveDestination(root, path);
            }
            catch (ArgumentException)
            {
                continue;
            }
            if (written.Add(destination))
                pending.Add((destination, WithoutSdkPin(globalJson), null));
        }

        foreach (var (relativePath, text) in texts)
        {
            if (exclude != null && string.Equals(relativePath, exclude, StringComparison.OrdinalIgnoreCase))
                continue;
            string destination;
            try
            {
                destination = ResolveDestination(root, relativePath);
            }
            catch (ArgumentException)
            {
                continue;
            }
            if (written.Add(destination))
                pending.Add((destination, text, null));
        }

        foreach (var (destination, content, document) in pending)
        {
            WriteFile(destination, document == null ? content! : XmlParser.Print(transform == null ? document : transform(document)));
        }
    }

    /// <summary><paramref name="globalJson"/> without its <c>sdk</c> section, or unchanged when it cannot be read as JSON.</summary>
    internal static string WithoutSdkPin(string globalJson)
    {
        try
        {
            var node = System.Text.Json.Nodes.JsonNode.Parse(globalJson, documentOptions: new System.Text.Json.JsonDocumentOptions
            {
                CommentHandling = System.Text.Json.JsonCommentHandling.Skip,
                AllowTrailingCommas = true
            });
            if (node is not System.Text.Json.Nodes.JsonObject json || !json.Remove("sdk"))
                return globalJson;
            return json.ToJsonString();
        }
        catch (System.Text.Json.JsonException)
        {
            return globalJson;
        }
    }

    internal static string ResolveDestination(string root, string relativePath)
    {
        // Check Windows syntax on every host as well as the host's own rooted syntax.
        if (string.IsNullOrWhiteSpace(relativePath) || relativePath.Contains('\0') ||
            (!OperatingSystem.IsWindows() && relativePath.Contains('\\')) || relativePath.Contains(':') ||
            relativePath.Replace('\\', '/').StartsWith('/') || Path.IsPathRooted(relativePath) ||
            relativePath.Replace('\\', '/').Split('/').Contains(".."))
            throw new ArgumentException("Captured build file path must be a supported relative path without parent segments.", nameof(relativePath));

        var destination = Path.GetFullPath(Path.Combine(root, relativePath));
        var prefix = Path.EndsInDirectorySeparator(root) ? root : root + Path.DirectorySeparatorChar;
        var comparison = OperatingSystem.IsWindows() ? StringComparison.OrdinalIgnoreCase : StringComparison.Ordinal;
        if (!destination.StartsWith(prefix, comparison) || destination.Equals(root, comparison))
            throw new ArgumentException("Captured build file path must resolve beneath the materialization root.", nameof(relativePath));
        return destination;
    }

    private static void WriteFile(string fullPath, string content)
    {
        var dir = Path.GetDirectoryName(fullPath);
        if (dir != null)
            Directory.CreateDirectory(dir);

        File.WriteAllText(fullPath, content);
    }
}
