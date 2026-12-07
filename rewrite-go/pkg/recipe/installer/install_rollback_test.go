/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://docs.moderne.io/licensing/moderne-source-available-license
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package installer

import (
	"os"
	"path/filepath"
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"

	"github.com/openrewrite/rewrite/rewrite-go/pkg/recipe"
)

const rewriteGoModule = "github.com/openrewrite/rewrite/rewrite-go"

func rewriteGoDir(t *testing.T) string {
	t.Helper()
	dir, err := filepath.Abs(filepath.Join("..", "..", ".."))
	require.NoError(t, err)
	return dir
}

func writeRecipeModule(t *testing.T, modulePath, activateBody string) string {
	t.Helper()
	dir := t.TempDir()
	goMod := "module " + modulePath + "\n\ngo 1.25.0\n\n" +
		"require " + rewriteGoModule + " v0.0.0\n\n" +
		"replace " + rewriteGoModule + " => " + rewriteGoDir(t) + "\n"
	require.NoError(t, os.WriteFile(filepath.Join(dir, "go.mod"), []byte(goMod), 0o644))
	src := "package recipes\n\nimport \"" + rewriteGoModule + "/pkg/recipe\"\n\n" +
		"func Activate(r *recipe.Registry) {\n" + activateBody + "\n}\n"
	require.NoError(t, os.WriteFile(filepath.Join(dir, "activate.go"), []byte(src), 0o644))
	return dir
}

func brokenRecipeModule(t *testing.T) string {
	return writeRecipeModule(t, "example.com/broken",
		`r.RegisterDescriptor(recipe.RecipeDescriptor{Name: "org.example.Broken"})
	doesNotCompile()`)
}

func workingRecipeModule(t *testing.T) string {
	return writeRecipeModule(t, "example.com/working",
		`r.RegisterDescriptor(recipe.RecipeDescriptor{Name: "org.example.Working", DisplayName: "Working", Description: "Works."})`)
}

func newWorkspace(t *testing.T, goMod string) *Installer {
	t.Helper()
	ws := t.TempDir()
	require.NoError(t, os.WriteFile(filepath.Join(ws, "go.mod"), []byte(goMod), 0o644))
	return NewInstaller(ws)
}

func recipeNames(info *RecipeModuleInfo) []string {
	var names []string
	for _, r := range info.Recipes {
		names = append(names, r.Name)
	}
	return names
}

func TestInstallFromPackageAfterFailedInstallReturnsOnlyItsOwnRecipes(t *testing.T) {
	if testing.Short() {
		t.Skip("builds recipe helper programs")
	}

	// given
	broken := brokenRecipeModule(t)
	working := workingRecipeModule(t)
	inst := newWorkspace(t, "module rewrite-recipe-workspace\n\ngo 1.25.0\n\n"+
		"replace "+rewriteGoModule+" => "+rewriteGoDir(t)+"\n\n"+
		"replace example.com/working => "+working+"\n")
	_, err := inst.InstallFromPath(broken, recipe.NewRegistry())
	require.Error(t, err, "installing a module whose Activate does not compile")

	// when
	version := "v0.0.0"
	registry := recipe.NewRegistry()
	info, err := inst.InstallFromPackage("example.com/working", &version, registry)

	// then
	require.NoError(t, err)
	assert.Equal(t, []string{"org.example.Working"}, recipeNames(info))
	assert.Equal(t, "example.com/working", info.ActivatePkg)
	_, found := registry.FindRecipe("org.example.Broken")
	assert.False(t, found)
}

func TestFailedInstallFromPathLeavesWorkspaceUnchanged(t *testing.T) {
	if testing.Short() {
		t.Skip("builds recipe helper programs")
	}

	// given
	broken := brokenRecipeModule(t)
	goMod := "module rewrite-recipe-workspace\n\ngo 1.25.0\n"
	inst := newWorkspace(t, goMod)

	// when
	_, err := inst.InstallFromPath(broken, recipe.NewRegistry())

	// then
	require.Error(t, err)
	after, readErr := os.ReadFile(filepath.Join(inst.WorkspaceDir, "go.mod"))
	require.NoError(t, readErr)
	assert.Equal(t, goMod, string(after))
	assert.NoFileExists(t, filepath.Join(inst.WorkspaceDir, "go.sum"))
	assert.NoDirExists(t, filepath.Join(inst.WorkspaceDir, "helper"))
}

func TestFailedInstallFromPathRestoresExistingGoSum(t *testing.T) {
	if testing.Short() {
		t.Skip("builds recipe helper programs")
	}

	// given
	working := workingRecipeModule(t)
	inst := newWorkspace(t, "module rewrite-recipe-workspace\n\ngo 1.25.0\n")
	_, err := inst.InstallFromPath(working, recipe.NewRegistry())
	require.NoError(t, err)
	goModBefore, err := os.ReadFile(filepath.Join(inst.WorkspaceDir, "go.mod"))
	require.NoError(t, err)
	goSumBefore, err := os.ReadFile(filepath.Join(inst.WorkspaceDir, "go.sum"))
	require.NoError(t, err)

	// when
	_, err = inst.InstallFromPath(brokenRecipeModule(t), recipe.NewRegistry())

	// then
	require.Error(t, err)
	goModAfter, err := os.ReadFile(filepath.Join(inst.WorkspaceDir, "go.mod"))
	require.NoError(t, err)
	goSumAfter, err := os.ReadFile(filepath.Join(inst.WorkspaceDir, "go.sum"))
	require.NoError(t, err)
	assert.Equal(t, string(goModBefore), string(goModAfter))
	assert.Equal(t, string(goSumBefore), string(goSumAfter))
}
