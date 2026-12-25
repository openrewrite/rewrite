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
using Microsoft.Build.Evaluation;
using Microsoft.CodeAnalysis;
using Microsoft.CodeAnalysis.CSharp;
using OpenRewrite.CSharp.NuGet;
using Serilog;
using MSBuildEvaluation = Microsoft.Build.Evaluation.Project;

namespace OpenRewrite.CSharp;

/// <summary>
/// What a .NET Framework project compiles, read off its project file. It is for a project MSBuild can't build, as one
/// that imports <c>Microsoft.CSHARP.Targets</c> where capitals count, or one whose own check for a missing file fails
/// it. A classic project file lists its sources and assemblies one by one, so what it compiles is known without a build.
/// </summary>
/// <param name="AssemblyName">The name of the assembly it compiles to.</param>
/// <param name="Sources">The C# files it compiles.</param>
/// <param name="References">The assemblies it compiles against, those of .NET Framework included.</param>
/// <param name="MissingReferences">The names of the assemblies it references that aren't on this machine.</param>
/// <param name="ProjectReferences">The project files of the projects it references.</param>
/// <param name="ParseOptions">The C# version and preprocessor symbols it is compiled with.</param>
/// <param name="CompilationOptions">How it is compiled.</param>
internal sealed record ClassicProject(
    string AssemblyName,
    IReadOnlyList<string> Sources,
    IReadOnlyList<string> References,
    IReadOnlyList<string> MissingReferences,
    IReadOnlyList<string> ProjectReferences,
    CSharpParseOptions ParseOptions,
    CSharpCompilationOptions CompilationOptions)
{
    /// <summary>The version MSBuild takes a classic project that names none to target.</summary>
    internal const string DefaultFrameworkVersion = "v4.0";

    private static readonly EnumerationOptions AnyCapitals = new()
    {
        MatchCasing = MatchCasing.CaseInsensitive,
        AttributesToSkip = FileAttributes.None
    };

    /// <summary>
    /// Reads a project file, or returns null when it isn't a .NET Framework project's or none of
    /// <paramref name="referenceAssemblyRoots"/> has its version's assemblies.
    /// </summary>
    public static ClassicProject? Read(string projectPath, IReadOnlyList<string> referenceAssemblyRoots,
        IDictionary<string, string> msbuildProperties)
    {
        MSBuildEnvironment.Ensure();
        try
        {
            using (MSBuildEnvironment.EnterOperatingEnvironment())
            {
                using var projects = new ProjectCollection();
                return Read(new MSBuildEvaluation(projectPath, msbuildProperties, null, projects,
                    ProjectLoadSettings.IgnoreMissingImports | ProjectLoadSettings.IgnoreEmptyImports |
                    ProjectLoadSettings.IgnoreInvalidImports), referenceAssemblyRoots);
            }
        }
        catch (Exception ex)
        {
            Log.Debug("ClassicProject: could not read {Project}: {ExType}: {ExMessage}",
                projectPath, ex.GetType().Name, ex.Message);
            return null;
        }
    }

    private static ClassicProject? Read(MSBuildEvaluation project, IReadOnlyList<string> referenceAssemblyRoots)
    {
        // What tells .NET Framework from what else has classic projects, as Silverlight and Xamarin, is the targets a
        // project imports.
        var imports = project.Xml.Imports
            .Select(import => import.Project[(import.Project.LastIndexOfAny(['\\', '/']) + 1)..])
            .ToHashSet(StringComparer.OrdinalIgnoreCase);
        var portable = imports.Contains("Microsoft.Portable.CSharp.targets");
        if (!portable && !imports.Contains("Microsoft.CSharp.targets"))
            return null;
        if (project.GetPropertyValue("TargetFrameworkIdentifier") is not ("" or ".NETFramework" or ".NETPortable"))
            return null;

        var version = project.GetPropertyValue("TargetFrameworkVersion");
        var framework = referenceAssemblyRoots
            .Select(root => Path.Combine(root, ".NETFramework", version.Length == 0 ? DefaultFrameworkVersion : version))
            .FirstOrDefault(directory => File.Exists(Path.Combine(directory, "mscorlib.dll")));
        if (framework == null)
            return null;

        var references = new List<string>();
        var missing = new List<string>();
        var named = new HashSet<string>(StringComparer.OrdinalIgnoreCase);

        void Reference(string? assembly, string name)
        {
            if (assembly == null)
                missing.Add(name);
            else if (named.Add(Path.GetFileNameWithoutExtension(assembly)))
                references.Add(assembly);
        }

        // The assemblies a project needn't name.
        Reference(Path.Combine(framework, "mscorlib.dll"), "mscorlib");
        if (FindFile(framework, "System.Core.dll") is { } core)
            Reference(core, "System.Core");
        foreach (var item in project.GetItems("Reference"))
        {
            var name = item.EvaluatedInclude.Split(',')[0].Trim();
            var hint = item.GetMetadataValue("HintPath");
            Reference((hint.Length == 0 ? null : FindFile(project.DirectoryPath, hint))
                      ?? FindFile(framework, name + ".dll")
                      ?? FindFile(project.DirectoryPath, item.EvaluatedInclude), name);
        }
        // A portable library's are .NET Framework's that each platform it runs on has, and it names none of them.
        if (portable)
            foreach (var assembly in Directory.EnumerateFiles(framework, "*.dll"))
                Reference(assembly, assembly);
        // Where the packages built for .NET Standard look for .NET's types.
        var facades = Path.Combine(framework, "Facades");
        if (Directory.Exists(facades))
            foreach (var assembly in Directory.EnumerateFiles(facades, "*.dll"))
                Reference(assembly, assembly);

        IReadOnlyList<string> FilesOf(string itemType) => project.GetItems(itemType)
            .Select(item => FindFile(project.DirectoryPath, item.EvaluatedInclude))
            .OfType<string>()
            .Distinct(StringComparer.Ordinal)
            .ToList();

        var assemblyName = project.GetPropertyValue("AssemblyName");
        return new ClassicProject(
            assemblyName.Length == 0 ? Path.GetFileNameWithoutExtension(project.FullPath) : assemblyName,
            FilesOf("Compile").Where(file => file.EndsWith(".cs", StringComparison.OrdinalIgnoreCase)).ToList(),
            references,
            missing,
            FilesOf("ProjectReference"),
            CSharpParseOptions.Default
                // MSBuild's C# version for .NET Framework.
                .WithLanguageVersion(LanguageVersionFacts.TryParse(project.GetPropertyValue("LangVersion"), out var chosen)
                    ? chosen
                    : LanguageVersion.CSharp7_3)
                .WithPreprocessorSymbols(project.GetPropertyValue("DefineConstants").Split([';', ',', ' '],
                    StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries)),
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary,
                allowUnsafe: project.GetPropertyValue("AllowUnsafeBlocks").Equals("true", StringComparison.OrdinalIgnoreCase)));
    }

    /// <summary>
    /// The file at a path a project file gives, which was written on Windows: its separators are backslashes, and its
    /// capitals needn't be the file's.
    /// </summary>
    private static string? FindFile(string directory, string path)
    {
        var file = Path.GetFullPath(Path.Combine(directory, path.Replace('\\', Path.DirectorySeparatorChar)));
        if (File.Exists(file))
            return file;
        return FindDirectory(Path.GetDirectoryName(file)) is { } parent && Path.GetFileName(file) is { Length: > 0 } name
            ? Directory.EnumerateFiles(parent, name, AnyCapitals).FirstOrDefault()
            : null;
    }

    private static string? FindDirectory(string? path)
    {
        if (path == null || Directory.Exists(path))
            return path;
        return FindDirectory(Path.GetDirectoryName(path)) is { } parent
            ? Directory.EnumerateDirectories(parent, Path.GetFileName(path), AnyCapitals).FirstOrDefault()
            : null;
    }
}
