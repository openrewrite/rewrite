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
using System.Text.RegularExpressions;
using NuGet.Versioning;

namespace OpenRewrite.CSharp;

/// <summary>
/// A package version as a recipe asks for it: an exact version (<c>9.0.0</c>), a NuGet range (<c>[14.0,)</c>),
/// a floating version (<c>10.0.x</c> or <c>10.0.*</c>) or <c>latest</c>. Ranges are only looked up when the plan
/// is resolved.
/// </summary>
public sealed class PackageVersionSpec
{
    private static readonly Regex TrailingX = new(@"\.x$", RegexOptions.IgnoreCase | RegexOptions.Compiled);

    public string Text { get; }

    public bool IncludePrerelease { get; }

    /// <summary>The exact version, when the spec names one.</summary>
    public NuGetVersion? Exact { get; }

    /// <summary>The range the spec allows, or null for <c>latest</c>.</summary>
    public VersionRange? Range { get; }

    public bool IsLatest { get; }

    private PackageVersionSpec(string text, bool includePrerelease, NuGetVersion? exact, VersionRange? range, bool latest)
    {
        Text = text;
        IncludePrerelease = includePrerelease;
        Exact = exact;
        Range = range;
        IsLatest = latest;
    }

    public static PackageVersionSpec? Parse(string? text, bool includePrerelease = false)
    {
        if (string.IsNullOrWhiteSpace(text))
            return null;
        var normalized = TrailingX.Replace(text.Trim(), ".*");
        if (normalized.StartsWith("latest", StringComparison.OrdinalIgnoreCase))
            return new PackageVersionSpec(text, includePrerelease, null, null, true);
        if (NuGetVersion.TryParse(normalized, out var exact))
            return new PackageVersionSpec(text, includePrerelease, exact, new VersionRange(exact, true, exact, true), false);
        return VersionRange.TryParse(normalized, out var range)
            ? new PackageVersionSpec(text, includePrerelease, null, range, false)
            : null;
    }

    public static PackageVersionSpec ExactVersion(NuGetVersion version) => Parse(version.ToNormalizedString())!;

    /// <summary>The lowest version the spec allows, used to test conditions before the spec is looked up.</summary>
    public NuGetVersion? MinVersion => Exact ?? Range?.MinVersion;

    /// <summary>
    /// The version this spec picks from <paramref name="available"/>, or its lowest version when nothing is known
    /// about the feed. Null when the feed has the package but no version in the spec.
    /// </summary>
    public NuGetVersion? Pick(IReadOnlyCollection<NuGetVersion> available)
    {
        if (Exact != null)
            return available.Count == 0 || available.Contains(Exact) ? Exact : null;
        var candidates = IncludePrerelease ? available : available.Where(v => !v.IsPrerelease).ToList();
        if (IsLatest)
            return candidates.Count == 0 ? null : candidates.Max();
        if (available.Count == 0)
            return Range!.MinVersion;
        return Range!.FindBestMatch(candidates);
    }

    /// <summary>Whether <paramref name="version"/> lies in the spec.</summary>
    public bool Allows(NuGetVersion version) => IsLatest || Range!.Satisfies(version);

    public override string ToString() => Text;
}
