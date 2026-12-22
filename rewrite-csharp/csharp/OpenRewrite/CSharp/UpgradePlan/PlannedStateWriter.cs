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
using System.Security;
using NuGet.Versioning;
using OpenRewrite.Core;
using OpenRewrite.Xml;

namespace OpenRewrite.CSharp;

/// <summary>A target framework of a project's target state.</summary>
/// <param name="OriginalName">The framework it replaces, as the original marker names it; null when added.</param>
/// <param name="Name">The framework the project should have; null when removed.</param>
internal sealed record FrameworkTarget(string? OriginalName, string? Name, Recipe? Recipe,
    Func<string, IReadOnlySet<string>, string, string>? ConditionRewriter);

/// <summary>A direct reference to change for one target framework; a null version removes it.</summary>
/// <param name="Pin">Only the central version changes: it pins a package the project has transitively.</param>
internal sealed record PackageTarget(string OriginalFramework, string Framework, string Id, NuGetVersion? Version, Recipe? Recipe,
    bool Pin = false);

internal sealed record FrameworkReferenceTarget(string OriginalFramework, string Framework, string Name, bool Add, Recipe? Recipe);

/// <summary>A property whose definitions in the project file go away.</summary>
internal sealed record PropertyRemoval(string Name, Recipe? Recipe);

/// <summary>The project file's items of a type whose include matches a glob, which go away.</summary>
internal sealed record ItemRemoval(string ItemType, string Pattern, Recipe? Recipe);

/// <summary>What a project should end up with, as changes from what it has.</summary>
internal sealed record ProjectTarget(
    string SourcePath,
    IReadOnlyList<FrameworkTarget> Frameworks,
    IReadOnlyList<PackageTarget> Packages,
    IReadOnlyList<FrameworkReferenceTarget> FrameworkReferences,
    IReadOnlyList<PropertyRemoval> PropertyRemovals,
    IReadOnlyList<ItemRemoval> ItemRemovals);

internal sealed class WriteResult
{
    public List<BuildFileEdit> Edits { get; } = [];

    /// <summary>Projects whose target state cannot be written, with the reason.</summary>
    public Dictionary<string, string> Failures { get; } = new(StringComparer.OrdinalIgnoreCase);

    /// <summary>The build files each project's edits change.</summary>
    public Dictionary<string, HashSet<string>> FilesByProject { get; } = new(StringComparer.OrdinalIgnoreCase);
}

/// <summary>
/// Writes target states into the build files where MSBuild evaluation says the values are defined: the declaration of
/// the target frameworks, the version of a reference or of its central <c>PackageVersion</c>, or a property one of them
/// refers to. Edits address the original LSTs, so they can be applied to a temporary copy and, later, in the edit phase.
/// </summary>
internal static class PlannedStateWriter
{
    private sealed class WriteException(string message) : Exception(message);

    private sealed record Addition(string Framework, string Item, Recipe? Recipe);

    private sealed record Claim(string Project, string File, Guid TagId, string? Attribute, string Value, bool IsVersion, Recipe? Recipe);

    internal static WriteResult Write(IReadOnlyDictionary<string, Document> documents,
        IReadOnlyDictionary<string, ProjectEvaluation> evaluations, IEnumerable<ProjectTarget> targets)
    {
        var result = new WriteResult();
        var targetList = targets.ToList();
        var sharing = new Sharing(evaluations, targetList);
        var claims = new List<Claim>();
        var structural = new List<(string Project, BuildFileEdit Edit)>();
        foreach (var target in targetList)
        {
            var projectClaims = new List<Claim>();
            var projectEdits = new List<BuildFileEdit>();
            try
            {
                if (!evaluations.TryGetValue(target.SourcePath, out var evaluation))
                    throw new WriteException("MSBuild could not evaluate the project");
                WriteProject(documents, evaluation, target, sharing, projectClaims, projectEdits);
                claims.AddRange(projectClaims);
                structural.AddRange(projectEdits.Select(e => (target.SourcePath, e)));
            }
            catch (WriteException ex)
            {
                result.Failures[target.SourcePath] = ex.Message;
            }
        }

        foreach (var group in claims.GroupBy(c => (c.File, c.TagId, c.Attribute)))
        {
            var values = group.Select(c => c.Value).Distinct(StringComparer.Ordinal).ToList();
            if (values.Count > 1 && !group.All(c => c.IsVersion))
            {
                foreach (var claim in group)
                    result.Failures[claim.Project] =
                        $"{claim.File} is shared by projects that need different values there ({string.Join(", ", values)})";
            }
        }

        foreach (var group in claims.Where(c => !result.Failures.ContainsKey(c.Project)).GroupBy(c => (c.File, c.TagId, c.Attribute)))
        {
            var chosen = group.MaxBy(c => c.IsVersion && NuGetVersion.TryParse(c.Value, out var v) ? v : new NuGetVersion(0, 0, 0))!;
            result.Edits.Add(chosen.Attribute == null
                ? new BuildFileEdit.SetValue(chosen.File, chosen.Recipe, chosen.TagId, chosen.Value)
                : new BuildFileEdit.SetAttribute(chosen.File, chosen.Recipe, chosen.TagId, chosen.Attribute, chosen.Value));
            foreach (var claim in group)
                Touch(result, claim.Project, claim.File);
        }
        foreach (var (project, edit) in structural.Where(s => !result.Failures.ContainsKey(s.Project)))
        {
            result.Edits.Add(edit);
            Touch(result, project, edit.SourcePath);
        }
        return result;
    }

    private static void Touch(WriteResult result, string project, string file)
    {
        if (!result.FilesByProject.TryGetValue(project, out var files))
            result.FilesByProject[project] = files = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        files.Add(file);
    }

    private static void WriteProject(IReadOnlyDictionary<string, Document> documents, ProjectEvaluation evaluation,
        ProjectTarget target, Sharing sharing, List<Claim> claims, List<BuildFileEdit> edits)
    {
        var project = target.SourcePath;
        var projectDocument = Document(documents, project);
        WriteFrameworks(documents, evaluation, target, projectDocument, claims);

        var finalFrameworks = target.Frameworks.Where(f => f.Name != null).Select(f => f.Name!).ToList();
        var additions = new List<Addition>();
        var removed = new HashSet<Guid>();
        foreach (var package in target.Packages)
        {
            var framework = FrameworkOf(evaluation, package.OriginalFramework);
            var reference = framework.Packages.GetValueOrDefault(package.Id);
            if (package.Version == null)
            {
                // A reference declared in an import is left alone: removing it is not the project's choice.
                if (reference?.Element == null || !reference.InProjectFile)
                    continue;
                var tag = Tag(documents, reference.Element);
                if (removed.Add(tag.Id))
                    edits.Add(new BuildFileEdit.Remove(reference.Element.File, package.Recipe, tag.Id));
                continue;
            }

            var version = package.Version.ToNormalizedString();
            if (reference != null)
            {
                var source = reference.VersionSource ??
                             throw new WriteException($"the version of {package.Id} is not written in the repository's build files");
                var sameForAllFrameworks = evaluation.Frameworks
                    .Where(f => f.Packages.TryGetValue(package.Id, out var r) && r.Element != null && r.Element == reference.Element)
                    .All(f => target.Packages.Any(p => p.Version == package.Version &&
                                                       p.Id.Equals(package.Id, StringComparison.OrdinalIgnoreCase) &&
                                                       ReferenceEquals(FrameworkOf(evaluation, p.OriginalFramework), f)));
                if (sameForAllFrameworks && sharing.Isolated(source, version))
                {
                    claims.Add(ClaimFor(documents, project, source, version, true, package.Recipe));
                    continue;
                }
                // A property or central version that other projects keep is left to them: this project's own item gets
                // the version, as an override under Central Package Management. An item an import declares, or one the
                // project's other frameworks keep, is updated from the project file for the frameworks that change.
                if (reference.Element == null)
                    throw new WriteException($"the version of {package.Id} is shared with projects that keep it");
                var metadata = framework.CentralVersions ? "VersionOverride" : "Version";
                if (!reference.InProjectFile || !sameForAllFrameworks)
                {
                    additions.Add(new Addition(package.Framework,
                        $"<PackageReference Update=\"{Escape(package.Id)}\" {metadata}=\"{version}\" />", package.Recipe));
                    continue;
                }
                var item = Tag(documents, reference.Element);
                var child = item.GetChildren().FirstOrDefault(c => BuildFileLocator.LocalName(c.Name).Equals(metadata, StringComparison.OrdinalIgnoreCase));
                claims.Add(child != null
                    ? new Claim(project, reference.Element.File, child.Id, null, version, true, package.Recipe)
                    : new Claim(project, reference.Element.File, item.Id, metadata, version, true, package.Recipe));
                continue;
            }

            if (framework.CentralVersions)
            {
                if (framework.CentralPackageVersions.TryGetValue(package.Id, out var central))
                {
                    claims.Add(ClaimFor(documents, project, central ??
                        throw new WriteException($"the central version of {package.Id} is not written in the repository's build files"),
                        version, true, package.Recipe));
                    if (package.Pin)
                        continue;
                }
                else
                {
                    if (package.Pin)
                        continue;
                    var first = framework.FirstCentralPackageVersion ??
                                throw new WriteException($"no central PackageVersion file to add {package.Id} to");
                    var centralDocument = Document(documents, first.File);
                    var parent = BuildFileLocator.Parent(centralDocument, Tag(documents, first).Id)!;
                    var item = $"<PackageVersion Include=\"{Escape(package.Id)}\" Version=\"{version}\" />";
                    if (!edits.OfType<BuildFileEdit.Append>().Any(a => a.Xml == item))
                        edits.Add(new BuildFileEdit.Append(first.File, package.Recipe, parent.Id, item));
                }
                additions.Add(new Addition(package.Framework, $"<PackageReference Include=\"{Escape(package.Id)}\" />", package.Recipe));
            }
            else
            {
                additions.Add(new Addition(package.Framework, $"<PackageReference Include=\"{Escape(package.Id)}\" Version=\"{version}\" />", package.Recipe));
            }
        }

        foreach (var reference in target.FrameworkReferences)
        {
            var framework = FrameworkOf(evaluation, reference.OriginalFramework);
            var present = framework.FrameworkReferences.TryGetValue(reference.Name, out var location);
            if (reference.Add && !present)
                additions.Add(new Addition(reference.Framework, $"<FrameworkReference Include=\"{Escape(reference.Name)}\" />", reference.Recipe));
            else if (!reference.Add && present)
            {
                if (location == null || !location.File.Equals(project.Replace('\\', '/'), StringComparison.OrdinalIgnoreCase))
                    continue;
                var tag = Tag(documents, location);
                if (removed.Add(tag.Id))
                    edits.Add(new BuildFileEdit.Remove(location.File, reference.Recipe, tag.Id));
            }
        }

        WriteAdditions(documents, evaluation, projectDocument, finalFrameworks, additions, edits);

        // As for references, a definition in an import is not the project's own to remove.
        var projectFile = project.Replace('\\', '/');
        foreach (var removal in target.PropertyRemovals)
        foreach (var definition in evaluation.PropertyDefinitions.Where(d =>
                     d.ElementName.Equals(removal.Name, StringComparison.OrdinalIgnoreCase) &&
                     d.File.Equals(projectFile, StringComparison.OrdinalIgnoreCase)))
        {
            var tag = BuildFileLocator.Find(projectDocument, definition) ??
                      throw new WriteException($"{definition.File} has no element {definition.ElementName} where MSBuild found it");
            if (removed.Add(tag.Id))
                edits.Add(new BuildFileEdit.Remove(definition.File, removal.Recipe, tag.Id));
        }
        foreach (var removal in target.ItemRemovals)
        foreach (var item in evaluation.Items.Where(i => i.ItemType.Equals(removal.ItemType, StringComparison.OrdinalIgnoreCase) &&
                                                         i.Element.File.Equals(projectFile, StringComparison.OrdinalIgnoreCase) &&
                                                         DotNetUpgradePlan.GlobMatches(i.Include, removal.Pattern)))
        {
            var tag = Tag(documents, item.Element);
            if (removed.Add(tag.Id))
                edits.Add(new BuildFileEdit.Remove(item.Element.File, removal.Recipe, tag.Id));
        }
    }

    private static void WriteFrameworks(IReadOnlyDictionary<string, Document> documents, ProjectEvaluation evaluation,
        ProjectTarget target, Document projectDocument, List<Claim> claims)
    {
        var renames = new List<(string Alias, string Name, FrameworkTarget Target)>();
        var removedAliases = new List<string>();
        foreach (var framework in evaluation.Frameworks)
        {
            var folder = framework.Framework.GetShortFolderName();
            var planned = target.Frameworks.FirstOrDefault(f =>
                f.OriginalName != null && TargetFrameworkMatch.Matches(f.OriginalName, folder));
            if (planned == null)
                continue;
            if (planned.Name == null)
                removedAliases.Add(framework.Alias);
            else if (!TargetFrameworkMatch.Matches(planned.Name, folder) && !TargetFrameworkMatch.Matches(planned.Name, framework.Alias))
                renames.Add((framework.Alias, planned.Name, planned));
        }
        var added = target.Frameworks.Where(f => f.OriginalName == null && f.Name != null).ToList();
        if (renames.Count == 0 && removedAliases.Count == 0 && added.Count == 0)
            return;

        var source = evaluation.TargetFrameworksSource ??
                     throw new WriteException("the target frameworks are not declared in the repository's build files");
        var entries = source.Value.Split(';').Select(e => e.Trim()).Where(e => e.Length > 0).ToList();
        var result = new List<string>();
        var handled = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        foreach (var entry in entries)
        {
            if (removedAliases.Contains(entry, StringComparer.OrdinalIgnoreCase))
            {
                handled.Add(entry);
                continue;
            }
            var rename = renames.FirstOrDefault(r => r.Alias.Equals(entry, StringComparison.OrdinalIgnoreCase));
            if (rename.Name != null)
                handled.Add(entry);
            var value = rename.Name ?? entry;
            if (!result.Contains(value, StringComparer.OrdinalIgnoreCase))
                result.Add(value);
        }
        var unwritten = renames.Select(r => r.Alias).Concat(removedAliases).Where(a => !handled.Contains(a)).ToList();
        if (unwritten.Count > 0)
            throw new WriteException($"the target framework {string.Join(", ", unwritten)} is not written literally in {source.File}");
        foreach (var framework in added)
            if (!result.Contains(framework.Name!, StringComparer.OrdinalIgnoreCase))
                result.Add(framework.Name!);
        if (result.Count != 1 && evaluation.TargetFrameworksProperty == "TargetFramework")
            throw new WriteException("the project declares a single TargetFramework, not a list");

        var recipe = renames.Select(r => r.Target.Recipe).Concat(added.Select(a => a.Recipe)).FirstOrDefault(r => r != null)
                     ?? target.Frameworks.FirstOrDefault(f => f.Name == null)?.Recipe;
        claims.Add(ClaimFor(documents, target.SourcePath, source, string.Join(";", result), false, recipe));

        var conditions = new Dictionary<Guid, (string Value, Recipe? Recipe)>();
        foreach (var (alias, name, framework) in renames)
        {
            if (framework.ConditionRewriter == null)
                continue;
            var targets = new HashSet<string>([alias], StringComparer.OrdinalIgnoreCase);
            foreach (var tag in BuildFileLocator.Conditioned(projectDocument))
            {
                var current = conditions.TryGetValue(tag.Id, out var c) ? c.Value : tag.GetAttributeValue("Condition")!;
                var rewritten = framework.ConditionRewriter(current, targets, name);
                if (rewritten != current)
                    conditions[tag.Id] = (rewritten, framework.Recipe);
            }
        }
        foreach (var (id, (value, conditionRecipe)) in conditions)
            claims.Add(new Claim(target.SourcePath, projectDocument.SourcePath, id, "Condition", value, false, conditionRecipe));
    }

    private static void WriteAdditions(IReadOnlyDictionary<string, Document> documents, ProjectEvaluation evaluation,
        Document projectDocument, List<string> finalFrameworks, List<Addition> additions, List<BuildFileEdit> edits)
    {
        if (additions.Count == 0)
            return;
        var everywhere = additions.GroupBy(a => a.Item)
            .Where(g => finalFrameworks.All(f => g.Any(a => TargetFrameworkMatch.Matches(a.Framework, f) || TargetFrameworkMatch.Matches(f, a.Framework))))
            .Select(g => g.First()).ToList();
        if (everywhere.Count > 0)
        {
            Guid? group = null;
            if (evaluation.PackageReferenceGroup is { } first &&
                first.File.Equals(projectDocument.SourcePath.Replace('\\', '/'), StringComparison.OrdinalIgnoreCase))
                group = BuildFileLocator.Parent(projectDocument, Tag(documents, first).Id)?.Id;
            // Package references join the project's package references; anything else gets an item group of its own.
            var joining = group == null ? [] : everywhere.Where(a => a.Item.StartsWith("<PackageReference ", StringComparison.Ordinal)).ToList();
            foreach (var addition in joining)
                edits.Add(new BuildFileEdit.Append(projectDocument.SourcePath, addition.Recipe, group!.Value, addition.Item));
            var own = everywhere.Except(joining).ToList();
            if (own.Count > 0)
            {
                var body = string.Join("\n", own.Select(a => "  " + a.Item));
                edits.Add(new BuildFileEdit.Append(projectDocument.SourcePath, own[0].Recipe, projectDocument.Root.Id,
                    $"<ItemGroup>\n{body}\n</ItemGroup>"));
            }
        }

        var shared = everywhere.Select(a => a.Item).ToHashSet(StringComparer.Ordinal);
        foreach (var perFramework in additions.Where(a => !shared.Contains(a.Item)).GroupBy(a => a.Framework, StringComparer.OrdinalIgnoreCase))
        {
            var body = string.Join("\n", perFramework.Select(a => "  " + a.Item).Distinct());
            edits.Add(new BuildFileEdit.Append(projectDocument.SourcePath, perFramework.First().Recipe, projectDocument.Root.Id,
                $"<ItemGroup Condition=\"'$(TargetFramework)' == '{perFramework.Key}'\">\n{body}\n</ItemGroup>"));
        }
    }

    /// <summary>Which projects use each version location, and whether all of them plan the same version there.</summary>
    private sealed class Sharing
    {
        private readonly Dictionary<(string, string, bool, int, string?), List<(string Project, string Framework, string Id)>> _consumers = new();
        private readonly Dictionary<(string, string), List<(string Framework, string Version)>> _planned = new();
        private readonly HashSet<(string Project, string Framework, string Id)> _removed = new();

        public Sharing(IReadOnlyDictionary<string, ProjectEvaluation> evaluations, IEnumerable<ProjectTarget> targets)
        {
            foreach (var (project, evaluation) in evaluations)
            foreach (var framework in evaluation.Frameworks)
            foreach (var reference in framework.Packages.Values)
            {
                if (reference.VersionSource is not { } source)
                    continue;
                var key = Key(source);
                if (!_consumers.TryGetValue(key, out var list))
                    _consumers[key] = list = [];
                list.Add((project, framework.Framework.GetShortFolderName(), reference.Id));
            }
            foreach (var target in targets)
            foreach (var package in target.Packages.Where(p => p.Version == null))
                _removed.Add((target.SourcePath.ToLowerInvariant(), package.OriginalFramework.ToLowerInvariant(), package.Id.ToLowerInvariant()));
            foreach (var target in targets)
            foreach (var package in target.Packages.Where(p => p.Version != null))
            {
                var key = (target.SourcePath.ToLowerInvariant(), package.Id.ToLowerInvariant());
                if (!_planned.TryGetValue(key, out var list))
                    _planned[key] = list = [];
                list.Add((package.OriginalFramework, package.Version!.ToNormalizedString()));
            }
        }

        /// <summary>
        /// Whether every project and framework that evaluates its version from <paramref name="source"/>, and keeps the
        /// reference, plans <paramref name="version"/>.
        /// </summary>
        public bool Isolated(ValueLocation source, string version) =>
            !_consumers.TryGetValue(Key(source), out var consumers) || consumers.All(c =>
                _removed.Any(r => r.Project == c.Project.ToLowerInvariant() && r.Id == c.Id.ToLowerInvariant() &&
                                  TargetFrameworkMatch.Matches(r.Framework, c.Framework)) ||
                _planned.TryGetValue((c.Project.ToLowerInvariant(), c.Id.ToLowerInvariant()), out var planned) &&
                planned.Any(p => p.Version == version && TargetFrameworkMatch.Matches(p.Framework, c.Framework)));

        private static (string, string, bool, int, string?) Key(ValueLocation location) =>
            (location.File.ToLowerInvariant(), location.ElementName.ToLowerInvariant(), location.IsItem, location.Ordinal, location.Metadata?.ToLowerInvariant());
    }

    private static EvaluatedFramework FrameworkOf(ProjectEvaluation evaluation, string originalFramework) =>
        evaluation.Frameworks.FirstOrDefault(f => TargetFrameworkMatch.Matches(originalFramework, f.Framework.GetShortFolderName()))
        ?? throw new WriteException($"MSBuild evaluation of the project has no target framework {originalFramework}");

    private static Claim ClaimFor(IReadOnlyDictionary<string, Document> documents, string project, ValueLocation location,
        string value, bool isVersion, Recipe? recipe)
    {
        var document = Document(documents, location.File);
        var tag = BuildFileLocator.Find(document, location) ??
                  throw new WriteException($"{location.File} has no element {location.ElementName} where MSBuild found it");
        return location.IsItem && location.AsAttribute
            ? new Claim(project, location.File, tag.Id, location.Metadata, value, isVersion, recipe)
            : new Claim(project, location.File, tag.Id, null, value, isVersion, recipe);
    }

    private static Tag Tag(IReadOnlyDictionary<string, Document> documents, ItemLocation location) =>
        BuildFileLocator.Find(Document(documents, location.File), location) ??
        throw new WriteException($"{location.File} has no element {location.ItemType} where MSBuild found it");

    private static Document Document(IReadOnlyDictionary<string, Document> documents, string file) =>
        documents.GetValueOrDefault(file) ?? documents.GetValueOrDefault(file.Replace('/', Path.DirectorySeparatorChar)) ??
        throw new WriteException($"{file} is not part of the repository's LST, so it cannot be changed");

    private static string Escape(string value) => SecurityElement.Escape(value);
}
