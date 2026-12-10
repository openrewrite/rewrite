/*
 * Copyright 2025 the original author or authors.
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
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"text/template"

	"golang.org/x/mod/modfile"

	"github.com/openrewrite/rewrite/rewrite-go/pkg/recipe"
)

type RecipeModuleInfo struct {
	ImportPath string
	// ActivatePkg is the full Go import path of the package that contains
	// func Activate(*recipe.Registry). Equal to ImportPath when the module
	// root itself defines Activate; otherwise ImportPath + "/" + subdir.
	// Callers (e.g. Moderne CLI) use this to import the recipe module from
	// a generated RPC main when they rebuild rewrite-go-rpc.
	ActivatePkg string
	Version     string
	Recipes     []recipe.RecipeDescriptor
}

// Installer manages the Go recipe workspace and installs recipe modules.
type Installer struct {
	WorkspaceDir string               // workspace directory provided by the caller
	Logger       func(string, ...any) // optional logger
}

// The caller is responsible for choosing (and, where appropriate, cleaning
// up) the directory; the installer does not impose a default location.
func NewInstaller(workspaceDir string) *Installer {
	return &Installer{
		WorkspaceDir: workspaceDir,
	}
}

func (inst *Installer) ensureWorkspace() error {
	if err := os.MkdirAll(inst.WorkspaceDir, 0755); err != nil {
		return fmt.Errorf("create workspace: %w", err)
	}
	goMod := filepath.Join(inst.WorkspaceDir, "go.mod")
	if _, err := os.Stat(goMod); os.IsNotExist(err) {
		content := "module rewrite-recipe-workspace\n\ngo 1.23\n"
		if err := os.WriteFile(goMod, []byte(content), 0644); err != nil {
			return fmt.Errorf("write go.mod: %w", err)
		}
	}
	return nil
}

var workspaceFiles = []string{"go.mod", "go.sum"}

func (inst *Installer) transactionally(install func() (*RecipeModuleInfo, error)) (*RecipeModuleInfo, error) {
	if err := inst.ensureWorkspace(); err != nil {
		return nil, err
	}
	snapshot := make(map[string][]byte, len(workspaceFiles))
	for _, name := range workspaceFiles {
		data, err := os.ReadFile(filepath.Join(inst.WorkspaceDir, name))
		if err != nil && !os.IsNotExist(err) {
			return nil, fmt.Errorf("read %s: %w", name, err)
		}
		snapshot[name] = data
	}
	defer os.RemoveAll(inst.helperDir())

	info, err := install()
	if err == nil {
		return info, nil
	}
	for _, name := range workspaceFiles {
		path := filepath.Join(inst.WorkspaceDir, name)
		var restoreErr error
		if snapshot[name] == nil {
			restoreErr = os.Remove(path)
			if os.IsNotExist(restoreErr) {
				restoreErr = nil
			}
		} else {
			restoreErr = os.WriteFile(path, snapshot[name], 0644)
		}
		if restoreErr != nil {
			err = errors.Join(err, fmt.Errorf("restore %s: %w", name, restoreErr))
		}
	}
	return nil, err
}

func (inst *Installer) helperDir() string {
	return filepath.Join(inst.WorkspaceDir, "helper")
}

// InstallFromPath installs recipes from a local Go module path.
func (inst *Installer) InstallFromPath(localPath string, registry *recipe.Registry) (*RecipeModuleInfo, error) {
	return inst.transactionally(func() (*RecipeModuleInfo, error) {
		return inst.installFromPath(localPath, registry)
	})
}

func (inst *Installer) installFromPath(localPath string, registry *recipe.Registry) (*RecipeModuleInfo, error) {
	// Resolve absolute path
	absPath, err := filepath.Abs(localPath)
	if err != nil {
		return nil, fmt.Errorf("resolve path: %w", err)
	}

	// Read the module path from the local module's go.mod
	modulePath, err := readModulePath(absPath)
	if err != nil {
		return nil, fmt.Errorf("read module path from %s: %w", absPath, err)
	}

	// Add replace directive to workspace go.mod
	if err := inst.addReplace(modulePath, absPath); err != nil {
		return nil, err
	}

	// Propagate replace directives from the installed module's go.mod
	// so transitive local dependencies (e.g., rewrite-go) are resolved.
	if err := inst.propagateReplaces(absPath); err != nil {
		return nil, fmt.Errorf("propagate replaces from %s: %w", absPath, err)
	}

	// Add require directive
	if err := inst.addRequire(modulePath, "v0.0.0"); err != nil {
		return nil, err
	}

	// Discover the import path of the package containing Activate.
	activatePkg, err := findActivatePackage(absPath, modulePath)
	if err != nil {
		return nil, fmt.Errorf("find Activate package: %w", err)
	}

	// Generate the helper source BEFORE tidy, so tidy sees the
	// imports and keeps the require/replace directives.
	if err := inst.writeHelper(activatePkg); err != nil {
		return nil, err
	}

	// Run go mod tidy
	if err := inst.goCmd("mod", "tidy"); err != nil {
		return nil, fmt.Errorf("go mod tidy: %w", err)
	}

	// Build and run the helper to discover recipes. Producing an
	// executable RPC binary that links the recipe module is the
	// responsibility of the caller (e.g. Moderne CLI).
	return inst.loadRecipes(modulePath, activatePkg, registry)
}

// InstallFromPackage installs recipes from a remote Go module.
func (inst *Installer) InstallFromPackage(packageName string, version *string, registry *recipe.Registry) (*RecipeModuleInfo, error) {
	return inst.transactionally(func() (*RecipeModuleInfo, error) {
		return inst.installFromPackage(packageName, version, registry)
	})
}

func (inst *Installer) installFromPackage(packageName string, version *string, registry *recipe.Registry) (*RecipeModuleInfo, error) {
	// Determine version spec
	versionSpec := "latest"
	if version != nil && *version != "" {
		versionSpec = *version
	}

	// Run go get to fetch the module
	getArg := packageName + "@" + versionSpec
	if err := inst.goCmd("get", getArg); err != nil {
		// The public module proxy (proxy.golang.org) occasionally fails to
		// serve a module it cannot fetch from the source host, returning
		// 403/410. Retry once fetching directly from the source VCS by
		// marking the module path as private, which bypasses both the proxy
		// and the checksum database for that module while leaving public
		// dependencies proxied and verified as usual.
		if isProxyFetchError(err) {
			if inst.Logger != nil {
				inst.Logger("proxy fetch of %s failed (%v); retrying directly from source", getArg, err)
			}
			directEnv := []string{"GOPRIVATE=" + packageName}
			if fbErr := inst.goCmdEnv(directEnv, "get", getArg); fbErr != nil {
				return nil, fmt.Errorf("go get %s (direct fallback after proxy failure): %w", getArg, fbErr)
			}
		} else {
			return nil, fmt.Errorf("go get %s: %w", getArg, err)
		}
	}

	// Read resolved version from go.mod
	resolvedVersion := inst.readResolvedVersion(packageName)

	// For remote modules we don't introspect subpackages; the convention is
	// that the module root defines Activate.
	info, err := inst.loadRecipes(packageName, packageName, registry)
	if err != nil {
		return nil, err
	}
	if resolvedVersion != "" {
		info.Version = resolvedVersion
	}
	return info, nil
}

// loadRecipes builds and runs a short-lived helper program that imports the
// installed recipe module, calls its Activate, and prints recipe descriptors
// as JSON. Descriptors are registered in the session registry.
//
// Producing an executable RPC binary that links the recipe module is
// intentionally out of scope: Moderne CLI builds and places the custom
// rewrite-go-rpc binary based on the workspace prepared here.
func (inst *Installer) loadRecipes(modulePath, activatePkg string, registry *recipe.Registry) (*RecipeModuleInfo, error) {
	if err := inst.writeHelper(activatePkg); err != nil {
		return nil, err
	}
	helperDir := inst.helperDir()

	helperBin := helperBinaryPath(helperDir, runtime.GOOS)
	cmd := exec.Command("go", "build", "-o", helperBin, ".")
	cmd.Dir = helperDir
	cmd.Env = append(os.Environ(), "GO111MODULE=on")
	if output, err := cmd.CombinedOutput(); err != nil {
		return nil, fmt.Errorf("build helper: %s: %w", string(output), err)
	}

	cmd = exec.Command(helperBin)
	cmd.Dir = helperDir
	output, err := cmd.Output()
	if err != nil {
		return nil, fmt.Errorf("run helper: %w", err)
	}

	var entries []helperOutput
	if err := json.Unmarshal(output, &entries); err != nil {
		return nil, fmt.Errorf("parse helper output: %w", err)
	}

	var descriptors []recipe.RecipeDescriptor
	for _, entry := range entries {
		desc := recipe.RecipeDescriptor{
			Name:        entry.Descriptor.Name,
			DisplayName: entry.Descriptor.DisplayName,
			Description: entry.Descriptor.Description,
		}
		var cats []recipe.CategoryDescriptor
		for _, c := range entry.Categories {
			cats = append(cats, recipe.CategoryDescriptor{
				DisplayName: c.DisplayName,
				Description: c.Description,
			})
		}
		registry.RegisterWithCategories(desc, cats)
		descriptors = append(descriptors, desc)
	}

	return &RecipeModuleInfo{
		ImportPath:  modulePath,
		ActivatePkg: activatePkg,
		Recipes:     descriptors,
	}, nil
}

// helperOutput is the JSON format output by the helper program.
type helperOutput struct {
	Descriptor RecipeDescriptorJSON     `json:"descriptor"`
	Categories []CategoryDescriptorJSON `json:"categories"`
}

// RecipeDescriptorJSON is the JSON form of recipe.RecipeDescriptor.
type RecipeDescriptorJSON struct {
	Name        string `json:"name"`
	DisplayName string `json:"displayName"`
	Description string `json:"description"`
}

// CategoryDescriptorJSON is the JSON form of recipe.CategoryDescriptor.
type CategoryDescriptorJSON struct {
	DisplayName string `json:"displayName"`
	Description string `json:"description"`
}

// helperBinaryPath returns the helper binary path, adding the Windows .exe that
// `go build -o` appends so exec.Command can find it.
func helperBinaryPath(helperDir, goos string) string {
	bin := filepath.Join(helperDir, "helper")
	if goos == "windows" {
		bin += ".exe"
	}
	return bin
}

// helperTemplate is the Go source template for the recipe discovery helper program.
var helperTemplate = template.Must(template.New("helper").Parse(`package main

import (
	"encoding/json"
	"fmt"
	"os"

	"github.com/openrewrite/rewrite/rewrite-go/pkg/recipe"
	recipes "{{.ModulePath}}"
)

type output struct {
	Descriptor struct {
		Name        string ` + "`" + `json:"name"` + "`" + `
		DisplayName string ` + "`" + `json:"displayName"` + "`" + `
		Description string ` + "`" + `json:"description"` + "`" + `
	} ` + "`" + `json:"descriptor"` + "`" + `
	Categories []struct {
		DisplayName string ` + "`" + `json:"displayName"` + "`" + `
		Description string ` + "`" + `json:"description"` + "`" + `
	} ` + "`" + `json:"categories"` + "`" + `
}

func main() {
	reg := recipe.NewRegistry()
	recipes.Activate(reg)

	var results []output
	for _, r := range reg.AllRegistrations() {
		o := output{}
		o.Descriptor.Name = r.Descriptor.Name
		o.Descriptor.DisplayName = r.Descriptor.DisplayName
		o.Descriptor.Description = r.Descriptor.Description
		for _, c := range r.Categories {
			o.Categories = append(o.Categories, struct {
				DisplayName string ` + "`" + `json:"displayName"` + "`" + `
				Description string ` + "`" + `json:"description"` + "`" + `
			}{DisplayName: c.DisplayName, Description: c.Description})
		}
		results = append(results, o)
	}
	data, err := json.Marshal(results)
	if err != nil {
		fmt.Fprintf(os.Stderr, "marshal error: %v\n", err)
		os.Exit(1)
	}
	fmt.Print(string(data))
}
`))

func (inst *Installer) writeHelper(activatePkg string) error {
	if err := os.MkdirAll(inst.helperDir(), 0755); err != nil {
		return fmt.Errorf("create helper dir: %w", err)
	}
	if err := generateHelper(filepath.Join(inst.helperDir(), "main.go"), activatePkg); err != nil {
		return fmt.Errorf("generate helper: %w", err)
	}
	return nil
}

// generateHelper creates a Go program that imports the recipe module,
// calls Activate, and outputs recipe descriptors as JSON.
func generateHelper(path string, modulePath string) error {
	f, err := os.Create(path)
	if err != nil {
		return err
	}
	defer f.Close()

	return helperTemplate.Execute(f, map[string]string{
		"ModulePath": modulePath,
	})
}

func (inst *Installer) goCmd(args ...string) error {
	return inst.goCmdEnv(nil, args...)
}

// goCmdEnv runs a go command in the workspace directory with the given extra
// environment variables appended to the process environment (later entries
// override earlier ones, so callers can override inherited values).
func (inst *Installer) goCmdEnv(extraEnv []string, args ...string) error {
	cmd := exec.Command("go", args...)
	cmd.Dir = inst.WorkspaceDir
	cmd.Env = append(os.Environ(), "GO111MODULE=on")
	cmd.Env = append(cmd.Env, extraEnv...)
	output, err := cmd.CombinedOutput()
	if err != nil {
		return fmt.Errorf("%s: %s", strings.Join(args, " "), string(output))
	}
	if inst.Logger != nil {
		inst.Logger("go %s: %s", strings.Join(args, " "), string(output))
	}
	return nil
}

// isProxyFetchError reports whether a go command failure looks like the module
// proxy being unable to serve a module (e.g. proxy.golang.org returning 403 or
// 410 while reading a module zip/info). These failures are typically transient
// or proxy-specific and are recoverable by fetching directly from the source.
func isProxyFetchError(err error) bool {
	if err == nil {
		return false
	}
	msg := err.Error()
	if !strings.Contains(msg, "proxy.golang.org") && !strings.Contains(msg, "/@v/") {
		return false
	}
	return strings.Contains(msg, "403") ||
		strings.Contains(msg, "Forbidden") ||
		strings.Contains(msg, "410") ||
		strings.Contains(msg, "Gone") ||
		strings.Contains(msg, "404") ||
		strings.Contains(msg, "Not Found")
}

func (inst *Installer) addReplace(modulePath, localPath string) error {
	return inst.goCmd("mod", "edit", "-replace="+modulePath+"="+localPath)
}

func (inst *Installer) addRequire(modulePath, version string) error {
	return inst.goCmd("mod", "edit", "-require="+modulePath+"@"+version)
}

// findActivatePackage discovers the Go import path of the package that contains
// func Activate. It walks the module directory looking for a .go file with
// "func Activate(". Returns the full import path (modulePath + relative subdir).
func findActivatePackage(moduleDir, modulePath string) (string, error) {
	var activatePkg string
	err := filepath.Walk(moduleDir, func(path string, info os.FileInfo, err error) error {
		if err != nil || info.IsDir() || !strings.HasSuffix(path, ".go") {
			return nil
		}
		data, readErr := os.ReadFile(path)
		if readErr != nil {
			return nil
		}
		if strings.Contains(string(data), "func Activate(") {
			rel, err := filepath.Rel(moduleDir, filepath.Dir(path))
			if err != nil {
				return nil
			}
			if rel == "." {
				activatePkg = modulePath
			} else {
				activatePkg = modulePath + "/" + filepath.ToSlash(rel)
			}
			return filepath.SkipAll
		}
		return nil
	})
	if err != nil {
		return "", err
	}
	if activatePkg == "" {
		// Fall back to the module path itself
		return modulePath, nil
	}
	return activatePkg, nil
}

func readModulePath(dir string) (string, error) {
	data, err := os.ReadFile(filepath.Join(dir, "go.mod"))
	if err != nil {
		return "", err
	}
	for _, line := range strings.Split(string(data), "\n") {
		line = strings.TrimSpace(line)
		if strings.HasPrefix(line, "module ") {
			return strings.TrimSpace(strings.TrimPrefix(line, "module ")), nil
		}
	}
	return "", fmt.Errorf("no module directive found in go.mod")
}

// propagateReplaces reads replace directives from the module's go.mod and adds
// them to the workspace go.mod, resolving relative paths against the module dir.
func (inst *Installer) propagateReplaces(moduleDir string) error {
	data, err := os.ReadFile(filepath.Join(moduleDir, "go.mod"))
	if err != nil {
		return nil // No go.mod to read replaces from
	}

	lines := strings.Split(string(data), "\n")
	inReplaceBlock := false
	for _, line := range lines {
		trimmed := strings.TrimSpace(line)

		if trimmed == "replace (" {
			inReplaceBlock = true
			continue
		}
		if inReplaceBlock && trimmed == ")" {
			inReplaceBlock = false
			continue
		}

		var replaceLine string
		if strings.HasPrefix(trimmed, "replace ") && !strings.HasSuffix(trimmed, "(") {
			replaceLine = strings.TrimPrefix(trimmed, "replace ")
		} else if inReplaceBlock && trimmed != "" {
			replaceLine = trimmed
		}

		if replaceLine == "" {
			continue
		}

		parts := strings.SplitN(replaceLine, " => ", 2)
		if len(parts) != 2 {
			continue
		}

		target := strings.TrimSpace(parts[1])
		// Resolve relative paths against the module directory
		if !strings.Contains(target, "@") && (strings.HasPrefix(target, ".") || strings.HasPrefix(target, "/")) {
			absTarget := target
			if !filepath.IsAbs(target) {
				absTarget = filepath.Join(moduleDir, target)
			}
			absTarget, err = filepath.Abs(absTarget)
			if err != nil {
				continue
			}
			target = absTarget
		}

		source := strings.TrimSpace(parts[0])
		// Skip if we already have a replace for this module
		if err := inst.addReplace(source, target); err != nil {
			// Non-fatal: workspace might already have a conflicting replace
			continue
		}
	}
	return nil
}

func (inst *Installer) readResolvedVersion(modulePath string) string {
	data, err := os.ReadFile(filepath.Join(inst.WorkspaceDir, "go.mod"))
	if err != nil {
		return ""
	}
	f, err := modfile.Parse("go.mod", data, nil)
	if err != nil {
		return ""
	}
	for _, r := range f.Require {
		if r.Mod.Path == modulePath {
			return r.Mod.Version
		}
	}
	return ""
}
