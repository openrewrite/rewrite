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

// Package main implements a JSON-RPC 2.0 server for OpenRewrite Go language support.
// It communicates over stdin/stdout using Content-Length framed messages (LSP protocol).
package main

import (
	"bufio"
	"bytes"
	"encoding/csv"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/google/uuid"
	"github.com/grafana/pyroscope-go"
	"golang.org/x/mod/module"

	"github.com/openrewrite/rewrite/rewrite-go/pkg/diff"
	goparser "github.com/openrewrite/rewrite/rewrite-go/pkg/parser"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/preconditions"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/printer"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/recipe"
	recipes "github.com/openrewrite/rewrite/rewrite-go/pkg/recipe/golang"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/recipe/installer"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/rpc"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/tree/golang"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/tree/java"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/visitor"
)

type jsonRPCRequest struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id"`
	Method  string          `json:"method"`
	Params  json.RawMessage `json:"params"`
	Result  json.RawMessage `json:"result"` // present in responses
	Error   *rpcError       `json:"error"`  // present in error responses
}

type jsonRPCResponse struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id"`
	Result  any             `json:"result,omitempty"`
	Error   *rpcError       `json:"error,omitempty"`
}

type rpcError struct {
	Code    int    `json:"code"`
	Message string `json:"message"`
	Data    string `json:"data,omitempty"`
}

// evictCheckpoint is a peer's ref high-water before a file is visited: localRefsNext (send,
// Go→Java) and reverseRemoteRefsMax (receive, Java→Go), so evict rolls back exactly its refs.
type evictCheckpoint struct {
	localRefsNext        int
	reverseRemoteRefsMax int
}

type server struct {
	localObjects  map[string]any
	remoteObjects map[string]any    // forward direction: tracks what Java has from Go
	localRefs     *rpc.ReferenceMap // forward direction: tracks references sent to Java
	batchSize     int

	inProgressGetObjects map[string]*getObjectTransfer
	// Kept after its last batch is handed over, since the peer can still fail on that batch.
	lastGetObject *getObjectTransfer

	// Built exported-types batches awaiting drain, keyed by dependency coordinate.
	// Each DependencyTypes call returns one batchSize slice and pops it; the Java
	// client re-sends the same request until the list is exhausted. Unguarded
	// because RPC dispatch is strictly serial (see the loop in main), like
	// inProgressGetObjects above.
	pendingDependencyTypes map[string][]rpc.RpcObjectData

	// Root dir of the most recently parsed project, so versioned dependency
	// coordinates can resolve against its vendor/ tree.
	lastProjectDir string

	// Separate state for reverse GetObject (Java→Go) to avoid conflating
	// with forward direction state
	reverseRemoteObjects map[string]any
	reverseRemoteRefs    map[int]any

	reverseTypePool map[string]java.JavaType

	// Ref high-water marks captured before a source file is first visited, keyed by tree id,
	// so handleEvict can roll back exactly the refs that file introduced (see handleEvict).
	refCheckpoints map[string]evictCheckpoint

	// Prepared recipe instances keyed by unique ID
	preparedRecipes map[string]recipe.Recipe

	// Recipe name (fully qualified id) keyed by the same prepared recipe ID.
	// Used to produce a meaningful error when an edit/scan run is attempted
	// on a recipe that was registered descriptor-only (nil instance) — i.e.
	// the workspace binary is stale or missing its implementation.
	preparedRecipeNames map[string]string

	// Visitor names ("edit:<id>", "scan:<id>") whose preconditions.Check went to
	// the host at PrepareRecipe. Dispatch unwraps that Check, so only the host evaluates it.
	preparedHoistedVisitors map[string]bool

	// Per-prepared-recipe accumulator for ScanningRecipe. Lazily created on
	// the first scan Visit call. Lifetime = prepared recipe instance; freed
	// only on Reset (per the engineering review's D2 decision).
	preparedAccumulators map[string]any

	// ExecutionContext fetched from Java on first visit, cached for the
	// lifetime of the prepared recipe. Keyed by the ExecutionContext's
	// remote object id (the `p` value in Visit/Generate/BatchVisit).
	preparedContexts map[string]*recipe.ExecutionContext

	traceReceive bool
	traceSend    bool

	// Fixed at startup, unlike traceReceive/traceSend, which TraceGetObject
	// toggles per session. See tracef.
	traceCalls bool

	metricsCsv string

	configuredDataTableStore recipe.DataTableStore

	// Per-RPC metrics writer. Lazily opened in newServer when metricsCsv
	// is set. Writes are guarded by metricsMu so concurrent dispatch
	// (e.g. parallel BatchVisit handlers) can't interleave rows.
	metricsFile   *os.File
	metricsWriter *csv.Writer
	metricsMu     sync.Mutex

	reader    *bufio.Reader
	writer    io.Writer
	logger    *log.Logger
	registry  *recipe.Registry
	installer *installer.Installer

	// recipeOrigin maps a recipe name to the package that contributed it,
	// recorded at install time and read by GetMarketplace so each row is
	// attributed to its own bundle on the host.
	recipeOrigin map[string]string

	// recipeWorkspaceCleanup removes the temp recipe install dir created
	// when --recipe-install-dir was not supplied. Nil when the caller
	// provided the path (in which case lifetime is the caller's concern).
	recipeWorkspaceCleanup func()
}

type serverConfig struct {
	logFile          string
	traceRpcMessages bool
	metricsCsv       string
	recipeInstallDir string
}

var testActivators []recipe.Activator

func newServer(cfg serverConfig) *server {
	var logOut io.Writer
	if cfg.logFile != "" {
		f, err := os.OpenFile(cfg.logFile, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0644)
		if err != nil {
			logOut = os.Stderr
		} else {
			logOut = f
		}
	} else {
		f, err := os.CreateTemp("", "go-rpc-*.log")
		if err != nil {
			logOut = os.Stderr
		} else {
			logOut = f
		}
	}

	// Register the empty-body codec for ExecutionContext under the FQN
	// the Java side uses. Matches JS execution.ts:25-35: rpcSend writes
	// nothing, rpcReceive returns a fresh ctx.
	rpc.RegisterFactory("org.openrewrite.InMemoryExecutionContext", func() any {
		return recipe.NewExecutionContext()
	})
	rpc.RegisterValueType(reflect.TypeOf((*recipe.ExecutionContext)(nil)), "org.openrewrite.InMemoryExecutionContext")

	reg := recipe.NewRegistry()
	reg.Activate(recipes.Activate)
	reg.Activate(testActivators...)

	logger := log.New(logOut, "", log.LstdFlags)

	// Resolve the recipe install dir. When the caller (e.g. Moderne CLI)
	// passes --recipe-install-dir, use it verbatim. Otherwise create an
	// ephemeral workspace under the OS temp dir and remember to clean it
	// up on shutdown — mirrors the JS server's behavior.
	recipeInstallDir := cfg.recipeInstallDir
	var recipeWorkspaceCleanup func()
	if recipeInstallDir == "" {
		tmpDir, err := os.MkdirTemp("", "rewrite-go-recipes-")
		if err != nil {
			logger.Printf("could not create temp recipe install dir: %v — recipe installation will fail", err)
		} else {
			recipeInstallDir = tmpDir
			recipeWorkspaceCleanup = func() {
				if err := os.RemoveAll(tmpDir); err != nil {
					logger.Printf("recipe workspace cleanup failed for %s: %v", tmpDir, err)
				}
			}
		}
	}

	inst := installer.NewInstaller(recipeInstallDir)
	inst.Logger = logger.Printf

	s := &server{
		localObjects:            make(map[string]any),
		remoteObjects:           make(map[string]any),
		localRefs:               rpc.NewReferenceMap(),
		inProgressGetObjects:    make(map[string]*getObjectTransfer),
		pendingDependencyTypes:  make(map[string][]rpc.RpcObjectData),
		reverseRemoteObjects:    make(map[string]any),
		reverseRemoteRefs:       make(map[int]any),
		reverseTypePool:         make(map[string]java.JavaType),
		refCheckpoints:          make(map[string]evictCheckpoint),
		preparedRecipes:         make(map[string]recipe.Recipe),
		preparedRecipeNames:     make(map[string]string),
		preparedHoistedVisitors: make(map[string]bool),
		preparedAccumulators:    make(map[string]any),
		preparedContexts:        make(map[string]*recipe.ExecutionContext),
		batchSize:               1000,
		traceReceive:            cfg.traceRpcMessages,
		traceSend:               cfg.traceRpcMessages,
		traceCalls:              cfg.traceRpcMessages,
		metricsCsv:              cfg.metricsCsv,
		reader:                  bufio.NewReader(os.Stdin),
		writer:                  os.Stdout,
		logger:                  logger,
		registry:                reg,
		installer:               inst,
		recipeOrigin:            make(map[string]string),
		recipeWorkspaceCleanup:  recipeWorkspaceCleanup,
	}

	if cfg.metricsCsv != "" {
		f, err := os.OpenFile(cfg.metricsCsv, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0644)
		if err != nil {
			logger.Printf("metrics-csv: cannot open %q: %v — metrics disabled", cfg.metricsCsv, err)
		} else {
			s.metricsFile = f
			s.metricsWriter = csv.NewWriter(f)
			if err := s.metricsWriter.Write([]string{"timestamp", "method", "duration_ms", "error", "memory_used_bytes", "memory_max_bytes", "local_objects", "remote_objects", "refs"}); err != nil {
				logger.Printf("metrics-csv: cannot write header: %v", err)
			}
			s.metricsWriter.Flush()
		}
	}

	return s
}

// tracef logs detail that recurs once per RPC call or per resolved item, so it
// is written only under --trace-rpc-messages. Lifecycle and error lines use
// s.logger directly.
func (s *server) tracef(format string, v ...any) {
	if s.traceCalls {
		s.logger.Printf(format, v...)
	}
}

func (s *server) closeMetrics() {
	s.metricsMu.Lock()
	defer s.metricsMu.Unlock()
	if s.metricsWriter != nil {
		s.metricsWriter.Flush()
		s.metricsWriter = nil
	}
	if s.metricsFile != nil {
		if err := s.metricsFile.Close(); err != nil {
			s.logger.Printf("metrics-csv: close failed: %v", err)
		}
		s.metricsFile = nil
	}
}

// remoteObjectCount counts the ids in both directions, as the single remoteObjects map of the
// Java, JS, Python and C# peers does.
func (s *server) remoteObjectCount() int {
	n := len(s.remoteObjects)
	for id := range s.reverseRemoteObjects {
		if _, ok := s.remoteObjects[id]; !ok {
			n++
		}
	}
	return n
}

// recordMetric appends one row to the metrics CSV. Safe to call from
// concurrent goroutines; rows are written under metricsMu so they don't
// interleave. Errors are logged and dropped — metrics emission must never
// take down a request.
func (s *server) recordMetric(method string, duration time.Duration, rpcErr *rpcError) {
	s.metricsMu.Lock()
	defer s.metricsMu.Unlock()
	if s.metricsWriter == nil {
		return
	}
	errMsg := ""
	if rpcErr != nil {
		errMsg = rpcErr.Message
	}
	// Mirror the JS server's process.memoryUsage() self-report: HeapAlloc is
	// the live-heap analog of Node's heapUsed, Sys the OS-footprint analog of
	// heapTotal. Read only when metrics are enabled — ReadMemStats stops the
	// world, so the default (metrics-disabled) path returns above untouched.
	var mem runtime.MemStats
	runtime.ReadMemStats(&mem)
	row := []string{
		time.Now().UTC().Format(time.RFC3339Nano),
		method,
		strconv.FormatInt(duration.Milliseconds(), 10),
		errMsg,
		strconv.FormatUint(mem.HeapAlloc, 10),
		strconv.FormatUint(mem.Sys, 10),
		strconv.Itoa(len(s.localObjects)),
		strconv.Itoa(s.remoteObjectCount()),
		strconv.Itoa(s.localRefs.Len() + len(s.reverseRemoteRefs)),
	}
	if err := s.metricsWriter.Write(row); err != nil {
		s.logger.Printf("metrics-csv: write row failed: %v", err)
		return
	}
	s.metricsWriter.Flush()
}

func parseFlags() serverConfig {
	var cfg serverConfig
	flag.StringVar(&cfg.logFile, "log-file", "", "path to write server log; empty = OS temp file")
	flag.BoolVar(&cfg.traceRpcMessages, "trace-rpc-messages", false, "log every RPC call and every GetObject batch send/receive")
	flag.StringVar(&cfg.metricsCsv, "metrics-csv", "", "path to write per-RPC metrics as CSV")
	flag.StringVar(&cfg.recipeInstallDir, "recipe-install-dir", "", "directory used as the recipe installer workspace; if empty, a temporary directory is created and cleaned up on shutdown")
	flag.Parse()
	return cfg
}

// initPyroscope starts continuous profiling when PYROSCOPE_SERVER_ADDRESS is
// set. Tags inherited via PYROSCOPE_TAGS (k=v,k=v) are forwarded verbatim; a
// runtime=go tag is added so flame graphs in the shared modcli application
// can be sliced by which RPC subprocess produced them.
func initPyroscope() {
	server := os.Getenv("PYROSCOPE_SERVER_ADDRESS")
	if server == "" {
		return
	}
	appName := os.Getenv("PYROSCOPE_APPLICATION_NAME")
	if appName == "" {
		appName = "modcli"
	}
	tags := map[string]string{"runtime": "go"}
	for _, pair := range strings.Split(os.Getenv("PYROSCOPE_TAGS"), ",") {
		if i := strings.Index(pair, "="); i > 0 {
			tags[strings.TrimSpace(pair[:i])] = strings.TrimSpace(pair[i+1:])
		}
	}
	_, _ = pyroscope.Start(pyroscope.Config{
		ApplicationName: appName,
		ServerAddress:   server,
		Tags:            tags,
	})
}

func main() {
	initPyroscope()
	cfg := parseFlags()
	s := newServer(cfg)
	s.logger.Println("Go RPC server starting...")

	for {
		req, err := s.readMessage()
		if err != nil {
			if err == io.EOF {
				break
			}
			s.logger.Printf("Error reading message: %v", err)
			break
		}

		resp := s.safeHandleRequest(req)
		// Notifications (no id, e.g. Evict) get no reply — a null-id response would fail
		// every in-flight request on the Java reader.
		if isNotification(req.ID) {
			continue
		}
		if err := s.writeMessage(resp); err != nil {
			s.logger.Printf("Error writing response: %v", err)
			break
		}
	}

	s.logger.Println("Go RPC server shutting down...")
	s.closeMetrics()
	if s.recipeWorkspaceCleanup != nil {
		s.recipeWorkspaceCleanup()
	}
}

func (s *server) readMessage() (*jsonRPCRequest, error) {
	headerLine, err := s.reader.ReadString('\n')
	if err != nil {
		return nil, err
	}
	headerLine = strings.TrimSpace(headerLine)
	if !strings.HasPrefix(headerLine, "Content-Length:") {
		return nil, fmt.Errorf("invalid header: %s", headerLine)
	}
	lengthStr := strings.TrimSpace(strings.TrimPrefix(headerLine, "Content-Length:"))
	contentLength, err := strconv.Atoi(lengthStr)
	if err != nil {
		return nil, fmt.Errorf("invalid content length: %s", lengthStr)
	}

	if _, err := s.reader.ReadString('\n'); err != nil {
		return nil, err
	}

	body := make([]byte, contentLength)
	if _, err := io.ReadFull(s.reader, body); err != nil {
		return nil, err
	}

	var req jsonRPCRequest
	if err := json.Unmarshal(body, &req); err != nil {
		return nil, fmt.Errorf("invalid JSON: %w", err)
	}
	return &req, nil
}

// Only a page of object data, which is what every GetObject reply carries, goes through the
// encoder; every other reply keeps the reflective path.
func (s *server) writeMessage(resp *jsonRPCResponse) error {
	if batch, ok := resp.Result.([]rpc.RpcObjectData); ok && resp.Error == nil && resp.JSONRPC == "2.0" {
		bp := bodyPool.Get().(*[]byte)
		defer bodyPool.Put(bp)
		body, err := appendBatchResponse((*bp)[:0], resp.ID, batch)
		*bp = body
		if err != nil {
			return err
		}
		return s.writeFramed(body)
	}

	body, err := json.Marshal(resp)
	if err != nil {
		return err
	}
	return s.writeFramed(body)
}

// Bodies are pooled separately from frames because a framed write copies the body into a frame
// buffer, so both are live at once.
var bodyPool = sync.Pool{New: func() any { b := make([]byte, 0, 1<<16); return &b }}

// An id is a string, a number or null by the JSON-RPC spec — never a composite — so its raw bytes
// hold no whitespace for json.Marshal to have compacted, and can be appended as they arrived.
func appendBatchResponse(dst []byte, id json.RawMessage, batch []rpc.RpcObjectData) ([]byte, error) {
	dst = append(dst, `{"jsonrpc":"2.0","id":`...)
	if len(id) == 0 {
		dst = append(dst, "null"...)
	} else {
		dst = append(dst, id...)
	}
	dst = append(dst, `,"result":`...)
	dst, err := rpc.AppendBatch(dst, batch)
	if err != nil {
		return dst, err
	}
	return append(dst, '}'), nil
}

// Frame buffers are pooled rather than held on the server: a framed write is
// reachable from the request loop and from a transfer goroutine, so a shared
// scratch buffer would race.
var framePool = sync.Pool{New: func() any { b := make([]byte, 0, 1<<16); return &b }}

// Writes one Content-Length framed message in a single Write. The frame is
// assembled in a pooled buffer, so the payload is not copied into a freshly
// allocated one, and the header does not cost a second write.
func (s *server) writeFramed(body []byte) error {
	bp := framePool.Get().(*[]byte)
	b := append((*bp)[:0], "Content-Length: "...)
	b = strconv.AppendInt(b, int64(len(body)), 10)
	b = append(b, '\r', '\n', '\r', '\n')
	b = append(b, body...)
	_, err := s.writer.Write(b)
	*bp = b
	framePool.Put(bp)
	return err
}

// safeHandleRequest wraps handleRequest with panic recovery and per-RPC
// metrics capture. The metric row is written exactly once per request,
// after the response is determined (panic-recovered or not).
// isNotification reports whether a request has no id (a JSON-RPC notification, e.g. Evict).
func isNotification(id json.RawMessage) bool {
	trimmed := bytes.TrimSpace(id)
	return len(trimmed) == 0 || bytes.Equal(trimmed, []byte("null"))
}

func (s *server) safeHandleRequest(req *jsonRPCRequest) (resp *jsonRPCResponse) {
	start := time.Now()
	defer func() {
		if r := recover(); r != nil {
			buf := make([]byte, 4096)
			n := runtime.Stack(buf, false)
			s.logger.Printf("PANIC in %s: %v\n%s", req.Method, r, buf[:n])
			resp = &jsonRPCResponse{
				JSONRPC: "2.0",
				ID:      req.ID,
				Error:   &rpcError{Code: -32603, Message: fmt.Sprintf("Internal error: %v", r)},
			}
		}
		s.recordMetric(req.Method, time.Since(start), resp.Error)
	}()
	return s.handleRequest(req)
}

// handleRequest dispatches to the appropriate handler.
func (s *server) handleRequest(req *jsonRPCRequest) *jsonRPCResponse {
	s.tracef("Handling: %s", req.Method)

	var result any
	var rpcErr *rpcError

	switch req.Method {
	case "GetLanguages":
		result = s.handleGetLanguages()
	case "Parse":
		result, rpcErr = s.handleParse(req.Params)
	case "GetObject":
		result, rpcErr = s.handleGetObject(req.Params)
	case "AbortGetObject":
		result = s.handleAbortGetObject(req.Params)
	case "Print":
		result, rpcErr = s.handlePrint(req.Params)
	case "InstallRecipes":
		result, rpcErr = s.handleInstallRecipes(req.Params)
	case "Reset":
		result = s.handleReset()
	case "Evict":
		result = s.handleEvict(req.Params)
	case "GetMarketplace":
		result, rpcErr = s.handleGetMarketplace(req.Params)
	case "PrepareRecipe":
		result, rpcErr = s.handlePrepareRecipe(req.Params)
	case "Visit":
		result, rpcErr = s.handleVisit(req.Params)
	case "BatchVisit":
		result, rpcErr = s.handleBatchVisit(req.Params)
	case "Generate":
		result, rpcErr = s.handleGenerate(req.Params)
	case "SetDataTableStore":
		result, rpcErr = s.handleSetDataTableStore(req.Params)
	case "TraceGetObject":
		result, rpcErr = s.handleTraceGetObject(req.Params)
	case "ParseProject":
		result, rpcErr = s.handleParseProject(req.Params)
	case "DependencyTypes":
		result, rpcErr = s.handleDependencyTypes(req.Params)
	default:
		rpcErr = &rpcError{
			Code:    -32601,
			Message: fmt.Sprintf("Unknown method: %s", req.Method),
		}
	}

	return &jsonRPCResponse{
		JSONRPC: "2.0",
		ID:      req.ID,
		Result:  result,
		Error:   rpcErr,
	}
}

func (s *server) handleGetLanguages() []string {
	return []string{
		"org.openrewrite.golang.tree.Go$CompilationUnit",
		"org.openrewrite.golang.tree.GoMod",
		"org.openrewrite.golang.tree.GoSum",
	}
}

// parseRequest is the parameter type for Parse.
//
// `Module` and `GoModContent` are optional and let callers establish a
// project context for the batch: when present, the server parses the
// go.mod content into a GoResolutionResult, builds a ProjectImporter
// with the module's `require` entries plus all sibling .go inputs as
// known sources, and uses that importer for type attribution. Without
// them, the server falls back to per-file parsing with the stdlib
// importer (today's behavior).
type parseRequest struct {
	Inputs     []parseInput `json:"inputs"`
	RelativeTo *string      `json:"relativeTo"`
	Module     string       `json:"module,omitempty"`
	// ModuleRoot is the directory the module is rooted in, relative to RelativeTo, when the two
	// differ. An import path is derived from a source's path relative to the module root, so a
	// module staged below RelativeTo cannot be read from RelativeTo alone. Absent, the root is
	// found by walking from a source's own directory to its go.mod, which needs files on disk.
	ModuleRoot   string         `json:"moduleRoot,omitempty"`
	GoModContent string         `json:"goModContent,omitempty"`
	Options      map[string]any `json:"options,omitempty"`
	// No build context: a parse evaluates `//go:build` and filename suffixes against the host's
	// GOOS/GOARCH, and a caller cannot ask for another. GoParser.BuildContext says why, and what
	// adding one here would involve.
}

// parseInput can be a path-based or text-based input.
// It supports two JSON forms:
//   - A bare string (treated as a file path)
//   - A structured object with path, text, and sourcePath fields
type parseInput struct {
	Path       string `json:"path"`
	Text       string `json:"text"`
	SourcePath string `json:"sourcePath"`
}

func (p *parseInput) UnmarshalJSON(data []byte) error {
	var s string
	if err := json.Unmarshal(data, &s); err == nil {
		p.Path = s
		return nil
	}
	type alias parseInput
	var a alias
	if err := json.Unmarshal(data, &a); err != nil {
		return err
	}
	*p = parseInput(a)
	return nil
}

// Mirrors org.openrewrite.ExecutionContext.REQUIRE_PRINT_EQUALS_INPUT.
const requirePrintEqualsInputKey = "org.openrewrite.requirePrintEqualsInput"

// A variable so tests can substitute a printer that produces the mismatch
// this check exists to catch.
var printGoCompilationUnit = func(cu *golang.CompilationUnit) string {
	return printer.Print(cu)
}

// requirePrintEqualsInput reports whether parse results must print back to
// their input, which they must unless the client says otherwise. Option maps
// are loosely typed across peers, so both the string and bool forms count.
func requirePrintEqualsInput(options map[string]any) bool {
	switch v := options[requirePrintEqualsInputKey].(type) {
	case bool:
		return v
	case string:
		enabled, err := strconv.ParseBool(v)
		return err != nil || enabled
	}
	return true
}

// packageParseError describes, for the file at path, why it has no compilation
// unit: its own syntax error, or that of the sibling that stopped the package.
func packageParseError(err error, path string) error {
	var ppe *goparser.PackageParseError
	if errors.As(err, &ppe) && ppe.Path != path {
		return fmt.Errorf("package not parsed: %v", ppe)
	}
	return err
}

// printIdempotencyError reports a compilation unit that does not print back to
// the source it was parsed from. The message matches the JVM's
// Parser.requirePrintEqualsInput so both engines word the failure the same way.
func printIdempotencyError(cu *golang.CompilationUnit, source string) error {
	printed := printGoCompilationUnit(cu)
	if printed == source {
		return nil
	}
	return fmt.Errorf("%s is not print idempotent. \n%s", cu.SourcePath,
		diff.Unified(source, printed, cu.SourcePath))
}

// moduleRootOf finds the directory the module is rooted in, by walking from each source's own
// directory up to the nearest go.mod at or below relativeTo, and returns it relative to
// relativeTo. It reads the filesystem, so inputs carrying text rather than a file on disk, as a
// test's do, yield "." and have to state their root instead.
func moduleRootOf(sourcePaths []string, relativeTo *string) string {
	if relativeTo == nil || *relativeTo == "" {
		return "."
	}
	root := filepath.Clean(*relativeTo)
	for _, sourcePath := range sourcePaths {
		if !strings.HasSuffix(sourcePath, ".go") {
			continue
		}
		dir := filepath.Dir(filepath.Join(root, sourcePath))
		for strings.HasPrefix(dir, root) {
			if _, err := os.Stat(filepath.Join(dir, "go.mod")); err == nil {
				if rel, relErr := filepath.Rel(root, dir); relErr == nil {
					return rel
				}
				return "."
			}
			parent := filepath.Dir(dir)
			if parent == dir {
				break
			}
			dir = parent
		}
	}
	return "."
}

// When req.Module + req.GoModContent are set, the handler builds a
// ProjectImporter from the parsed go.mod (requires) plus every .go input
// in the batch (siblings) and uses it for type attribution. Inputs in the
// same package directory are parsed together so cross-file references
// resolve. Without module context the handler parses each input in
// isolation with the stdlib-only importer.
func (s *server) handleParse(params json.RawMessage) (any, *rpcError) {
	var req parseRequest
	if err := json.Unmarshal(params, &req); err != nil {
		return nil, &rpcError{Code: -32602, Message: fmt.Sprintf("Invalid params: %v", err)}
	}

	// Resolve every input to (sourcePath, source) before deciding how to
	// parse. This lets us build the ProjectImporter with knowledge of all
	// siblings and lets us group by package directory.
	type resolved struct {
		idx        int
		sourcePath string
		source     string
	}
	resolvedInputs := make([]resolved, 0, len(req.Inputs))
	for i, input := range req.Inputs {
		var sourcePath, source string
		if input.Text != "" {
			source = input.Text
			sourcePath = input.SourcePath
			if sourcePath == "" {
				sourcePath = "<unknown>"
			}
		} else {
			filePath := input.Path
			if filePath == "" {
				filePath = input.SourcePath
			}
			if filePath == "" {
				continue
			}
			absPath := filePath
			data, err := os.ReadFile(absPath)
			if err != nil {
				return nil, &rpcError{Code: -32603, Message: fmt.Sprintf("Failed to read file: %v", err)}
			}
			source = string(data)
			if req.RelativeTo != nil && *req.RelativeTo != "" {
				if rel, err := filepath.Rel(*req.RelativeTo, absPath); err == nil {
					sourcePath = rel
				} else {
					sourcePath = absPath
				}
			} else {
				sourcePath = absPath
			}
		}
		resolvedInputs = append(resolvedInputs, resolved{idx: i, sourcePath: sourcePath, source: source})
	}

	p := goparser.NewGoParser()

	// Build a ProjectImporter when module context is provided. Recognize
	// the requires from go.mod content; register every .go input as a
	// sibling source so intra-project imports type-check against real
	// sources, and third-party imports declared in `require` resolve to
	// stub *types.Package objects. When req.RelativeTo is set, the vendor
	// walker scans `<RelativeTo>/vendor/<importPath>/` for real
	// resolution — replace directives in the go.mod redirect that walk.
	if req.Module != "" {
		pi := goparser.NewProjectImporter(req.Module, nil)
		// A source's import path is derived from its path relative to the module root, which is
		// the directory holding go.mod. A project staged under a directory of its own puts that
		// root below RelativeTo, so relativizing against RelativeTo would carry the project
		// directory into every import path and leave a sibling package unresolvable.
		moduleDir := req.ModuleRoot
		if moduleDir == "" {
			paths := make([]string, 0, len(resolvedInputs))
			for _, r := range resolvedInputs {
				paths = append(paths, r.sourcePath)
			}
			moduleDir = moduleRootOf(paths, req.RelativeTo)
		}
		if req.RelativeTo != nil && *req.RelativeTo != "" {
			root := *req.RelativeTo
			if moduleDir != "." && moduleDir != "" {
				root = filepath.Join(root, moduleDir)
			}
			pi.SetProjectRoot(root)
		}
		if req.GoModContent != "" {
			if mrr, err := goparser.ParseGoMod("go.mod", req.GoModContent); err == nil && mrr != nil {
				for _, r := range mrr.Requires {
					pi.AddRequire(r.ModulePath)
					pi.AddModule(r.ModulePath, "", r.Version)
				}
				for _, r := range mrr.Replaces {
					pi.AddReplace(r.OldPath, r.NewPath, r.NewVersion)
				}
			}
		}
		for _, r := range resolvedInputs {
			if !strings.HasSuffix(r.sourcePath, ".go") {
				continue
			}
			rel := r.sourcePath
			if moduleDir != "." && moduleDir != "" {
				if stripped, err := filepath.Rel(moduleDir, rel); err == nil {
					rel = stripped
				}
			}
			// AddSource derives the import path with the slash-based path.Dir, so a path
			// carrying this platform's separator would register every file under the module
			// root and leave a sibling package's import unresolved.
			pi.AddSource(filepath.ToSlash(rel), r.source)
		}
		p.Importer = pi
	}

	// Group .go inputs by package directory. Each group parses together
	// via parser.ParsePackage so file-A-references-file-B resolves.
	type fileEntry struct {
		idx   int
		input goparser.FileInput
	}
	groups := map[string][]fileEntry{}
	for _, r := range resolvedInputs {
		if !strings.HasSuffix(r.sourcePath, ".go") {
			continue
		}
		dir := filepath.Dir(r.sourcePath)
		groups[dir] = append(groups[dir], fileEntry{idx: r.idx, input: goparser.FileInput{Path: r.sourcePath, Content: r.source}})
	}

	// Parse each group; collect CUs by their original input index so the
	// returned IDs land in input-order. Every file is parsed: those outside
	// the parser's BuildContext keep their syntax and carry a BuildConstraint
	// marker (ParsePackage type-checks only the matching subset), so the
	// post-parse `cus` slice aligns 1:1 with the group.
	cuByIdx := make(map[int]*golang.CompilationUnit, len(resolvedInputs))
	parseErrByIdx := make(map[int]error)
	checkPrint := requirePrintEqualsInput(req.Options)
	for _, group := range groups {
		included := make([]fileEntry, 0, len(group))
		files := make([]goparser.FileInput, 0, len(group))
		for _, g := range group {
			included = append(included, g)
			files = append(files, g.input)
		}
		if len(files) == 0 {
			continue
		}
		cus, err := func() (out []*golang.CompilationUnit, err error) {
			defer func() {
				if r := recover(); r != nil {
					err = fmt.Errorf("panic: %v", r)
				}
			}()
			return p.ParsePackage(files)
		}()
		if err != nil {
			// Whole-package parse failure — record per-file ParseErrors
			// for every file the build context didn't exclude.
			for _, g := range included {
				parseErrByIdx[g.idx] = packageParseError(err, g.input.Path)
			}
			continue
		}
		for i, cu := range cus {
			if checkPrint {
				if perr := printIdempotencyError(cu, included[i].input.Content); perr != nil {
					parseErrByIdx[included[i].idx] = perr
					continue
				}
			}
			cuByIdx[included[i].idx] = cu
		}
	}

	// Parse every go.mod input into a lossless GoMod LST, attaching a
	// GoResolutionResult marker so recipes can read module metadata
	// without re-parsing. Mirrors the .go path but produces a GoMod
	// SourceFile instead of a CompilationUnit.
	goModByIdx := make(map[int]*golang.GoMod, len(resolvedInputs))
	for _, r := range resolvedInputs {
		if filepath.Base(r.sourcePath) != "go.mod" {
			continue
		}
		gm, err := goparser.ParseGoModFile(r.sourcePath, r.source)
		if err != nil {
			parseErrByIdx[r.idx] = err
			continue
		}
		if mrr, err := goparser.ParseGoMod(r.sourcePath, r.source); err == nil && mrr != nil && mrr.ModulePath != "" {
			gm.Markers = java.AddMarker(gm.Markers, *mrr)
		}
		goModByIdx[r.idx] = gm
	}

	// Index each go.mod's GoResolutionResult by directory for sibling go.sum.
	mrrByDir := make(map[string]*golang.GoResolutionResult, len(goModByIdx))
	for _, gm := range goModByIdx {
		for _, entry := range gm.Markers.Entries() {
			if mrr, ok := entry.(golang.GoResolutionResult); ok {
				mrrByDir[filepath.Dir(gm.SourcePath)] = &mrr
				break
			}
		}
	}

	goSumByIdx := make(map[int]*golang.GoSum, len(resolvedInputs))
	for _, r := range resolvedInputs {
		if filepath.Base(r.sourcePath) != "go.sum" {
			continue
		}
		gs, err := goparser.ParseGoSumFile(r.sourcePath, r.source)
		if err != nil {
			parseErrByIdx[r.idx] = err
			continue
		}
		if mrr, ok := mrrByDir[filepath.Dir(r.sourcePath)]; ok && mrr != nil {
			gs.Markers = java.AddMarker(gs.Markers, *mrr)
		}
		goSumByIdx[r.idx] = gs
	}

	ids := make([]string, 0, len(req.Inputs))
	for _, r := range resolvedInputs {
		if cu, ok := cuByIdx[r.idx]; ok && cu != nil {
			id := cu.ID.String()
			s.localObjects[id] = cu
			ids = append(ids, id)
			continue
		}
		if gm, ok := goModByIdx[r.idx]; ok && gm != nil {
			id := gm.Ident.String()
			s.localObjects[id] = gm
			ids = append(ids, id)
			continue
		}
		if gs, ok := goSumByIdx[r.idx]; ok && gs != nil {
			id := gs.Ident.String()
			s.localObjects[id] = gs
			ids = append(ids, id)
			continue
		}
		err := parseErrByIdx[r.idx]
		if err == nil {
			err = fmt.Errorf("no compilation unit produced")
		}
		s.logger.Printf("Parse error for %s: %v", r.sourcePath, err)
		pe := java.NewParseError(r.sourcePath, r.source, err)
		id := pe.Ident.String()
		s.localObjects[id] = pe
		ids = append(ids, id)
	}

	return ids, nil
}

type getObjectRequest struct {
	ID             string `json:"id"`
	SourceFileType string `json:"sourceFileType"`
}

type getObjectBatch struct {
	data []rpc.RpcObjectData
	err  error
}

type getObjectTransfer struct {
	id         string
	after      any
	batches    chan getObjectBatch
	cancel     chan struct{}
	cancelOnce sync.Once
	sendQueue  *rpc.SendQueue
}

type getObjectTransferCanceled struct{}

func (t *getObjectTransfer) stop() {
	t.cancelOnce.Do(func() {
		close(t.cancel)
	})
}

func (s *server) startGetObjectTransfer(id string, after, before any) *getObjectTransfer {
	t := &getObjectTransfer{
		id:      id,
		after:   after,
		batches: make(chan getObjectBatch, 1),
		cancel:  make(chan struct{}),
	}

	// Reference IDs are scoped to the Go→Java direction and persist until
	// Reset, matching the lifetime of Java's receive table. GetObject exchanges
	// are serialized so a ref cannot be reused before its defining page arrives.
	q := rpc.NewSendQueue(s.batchSize, func(batch []rpc.RpcObjectData) {
		select {
		case t.batches <- getObjectBatch{data: batch}:
		case <-t.cancel:
			panic(getObjectTransferCanceled{})
		}
	}, s.localRefs)
	t.sendQueue = q

	go func() {
		defer close(t.batches)
		defer func() {
			if recovered := recover(); recovered != nil {
				q.DiscardNewReferences()

				if _, canceled := recovered.(getObjectTransferCanceled); canceled {
					return
				}

				buf := make([]byte, 4096)
				n := runtime.Stack(buf, false)
				s.logger.Printf("PANIC producing GetObject %s: %v\n%s", id, recovered, buf[:n])
				err := fmt.Errorf("GetObject traversal failed: %v", recovered)
				select {
				case t.batches <- getObjectBatch{err: err}:
				case <-t.cancel:
				}
			}
		}()

		// Only a tree is sent field by field. Anything else goes out under its
		// Java type or as its value, either of which the peer can decode.
		var sendFields func(any)
		if _, ok := after.(java.Tree); ok {
			sender := rpc.NewGoSender()
			sendFields = func(v any) { sender.Visit(v.(java.Tree), q) }
		}
		q.Send(after, before, sendFields)
		q.Put(rpc.RpcObjectData{State: rpc.EndOfObject})
		q.Flush()
	}()

	return t
}

func (s *server) handleGetObject(params json.RawMessage) (any, *rpcError) {
	var req getObjectRequest
	if err := json.Unmarshal(params, &req); err != nil {
		return nil, &rpcError{Code: -32602, Message: fmt.Sprintf("Invalid params: %v", err)}
	}
	t := s.inProgressGetObjects[req.ID]
	if t == nil {
		for activeID := range s.inProgressGetObjects {
			return nil, &rpcError{
				Code: -32603,
				Message: fmt.Sprintf("GetObject %s is still in progress; cannot start %s",
					activeID, req.ID),
			}
		}

		obj := s.localObjects[req.ID]
		if obj == nil {
			return []rpc.RpcObjectData{
				{State: rpc.Delete},
				{State: rpc.EndOfObject},
			}, nil
		}

		t = s.startGetObjectTransfer(req.ID, obj, s.remoteObjects[req.ID])
		s.inProgressGetObjects[req.ID] = t
		s.lastGetObject = t
	}

	batch, ok := <-t.batches
	if !ok {
		t.sendQueue.DiscardNewReferences()
		delete(s.inProgressGetObjects, req.ID)
		delete(s.remoteObjects, req.ID)
		return nil, &rpcError{Code: -32603, Message: "GetObject traversal ended without END_OF_OBJECT"}
	}
	if batch.err != nil {
		t.sendQueue.DiscardNewReferences()
		delete(s.inProgressGetObjects, req.ID)
		delete(s.remoteObjects, req.ID)
		return nil, &rpcError{Code: -32603, Message: batch.err.Error()}
	}

	if len(batch.data) > 0 && batch.data[len(batch.data)-1].State == rpc.EndOfObject {
		delete(s.inProgressGetObjects, req.ID)
		s.remoteObjects[req.ID] = t.after
	}

	return batch.data, nil
}

// handleAbortGetObject undoes the transfer of an object that the peer failed
// to take, which this side cannot otherwise know. The next GetObject for it
// sends the object whole, and whole again every object the transfer had made
// a reference of, none of which the peer kept.
func (s *server) handleAbortGetObject(params json.RawMessage) bool {
	var req struct {
		ID string `json:"id"`
	}
	if err := json.Unmarshal(params, &req); err != nil {
		return true
	}
	delete(s.inProgressGetObjects, req.ID)
	delete(s.remoteObjects, req.ID)

	t := s.lastGetObject
	if t == nil || t.id != req.ID {
		// Not the latest transfer, so which refs it assigned is no longer known.
		s.localRefs.Clear()
		return true
	}
	t.stop()
	for range t.batches {
		// the traversal has let go of its queue once this closes
	}
	t.sendQueue.DiscardNewReferences()
	return true
}

type printRequest struct {
	TreeID         string   `json:"treeId"`
	SourcePath     string   `json:"sourcePath"`
	SourceFileType string   `json:"sourceFileType"`
	MarkerPrinter  *string  `json:"markerPrinter"`
	Cursor         []string `json:"cursor"`
}

func (s *server) handlePrint(params json.RawMessage) (any, *rpcError) {
	var req printRequest
	if err := json.Unmarshal(params, &req); err != nil {
		return nil, &rpcError{Code: -32602, Message: fmt.Sprintf("Invalid params: %v", err)}
	}

	obj := s.getObjectFromJava(req.TreeID, req.SourceFileType)
	if obj == nil {
		return "", nil
	}

	tree, ok := obj.(java.Tree)
	if !ok {
		return "", &rpcError{Code: -32603, Message: "Object is not a Tree"}
	}
	cursor := s.cursorFromIds(req.Cursor, req.SourceFileType)
	return printer.PrintWithCursor(tree, cursor, mapMarkerPrinter(req.MarkerPrinter)), nil
}

func mapMarkerPrinter(mp *string) printer.MarkerPrinter {
	if mp == nil {
		return nil
	}
	switch *mp {
	case "DEFAULT":
		return printer.DefaultMarkerPrinter
	case "SEARCH_MARKERS_ONLY":
		return printer.SearchOnlyMarkerPrinter
	case "FENCED":
		return printer.FencedMarkerPrinter
	case "SANITIZED":
		return printer.SanitizedMarkerPrinter
	default:
		return nil
	}
}

// getObjectFromJava fetches an object from the Java side via bidirectional RPC.
// For Print, Java holds the (potentially modified) tree. We need to request it back.
// Supports multi-batch transfers: each GetObject call returns one batch, and
// subsequent calls are made until the END_OF_OBJECT marker is received.
func (s *server) getObjectFromJava(id string, sourceFileType string) any {
	// Use reverse-direction tracking if available; otherwise fall back to
	// localObjects (the tree Go originally parsed and sent to Java via forward
	// GetObject). This matches Java's remoteObjects baseline.
	before := s.reverseRemoteObjects[id]
	if before == nil {
		before = s.localObjects[id]
	}

	strIntern := make(map[string]string)

	requestPage := func() error {
		reqParams := getObjectRequest{ID: id, SourceFileType: sourceFileType}
		paramsJSON, _ := json.Marshal(reqParams)
		rpcReq := map[string]any{
			"jsonrpc": "2.0",
			"id":      "go-GetObject",
			"method":  "GetObject",
			"params":  json.RawMessage(paramsJSON),
		}
		body, _ := json.Marshal(rpcReq)
		return s.writeFramed(body)
	}

	// The request for the next page goes out before the current one is handed back,
	// so Java serializes it while Go is still deserializing what it already has.
	// At most one request is outstanding, and drainPage below consumes it before
	// this call returns -- an unread response would otherwise be read as the reply
	// to whatever request comes next.
	outstanding := false
	drainPage := func() {
		if !outstanding {
			return
		}
		outstanding = false
		// A message carrying a method is a request Java initiated, which Go cannot
		// answer from here; it is read past so the page behind it still arrives.
		for {
			msg, err := s.readMessage()
			if err != nil {
				s.logger.Printf("Error draining prefetched page: %v", err)
				return
			}
			if msg.Method == "" {
				return
			}
			s.logger.Printf("Expected the prefetched GetObject page, got a %s request", msg.Method)
		}
	}

	fetchBatch := func() []rpc.RpcObjectData {
		if !outstanding {
			if err := requestPage(); err != nil {
				s.logger.Printf("Error requesting object page: %v", err)
				return nil
			}
		}
		outstanding = false

		// A reply that cannot be turned into a batch panics: the receive queue indexes
		// whatever this returns, so an empty batch would surface as "index out of range"
		// naming nothing. The recover in the caller turns a panic into one clear error.
		resp, err := s.readMessage()
		if err != nil {
			panic(fmt.Errorf("GetObject %s: reading the reply failed: %w", id, err))
		}

		if resp.Error != nil {
			if resp.Error.Data != "" {
				// The peer's own frames go to the log; the message travels back to it.
				s.logger.Printf("GetObject %s failed on the peer:\n%s", id, resp.Error.Data)
			}
			panic(fmt.Errorf("GetObject %s failed on the peer: %s", id, resp.Error.Message))
		}

		resultData := resp.Result
		if resultData == nil {
			resultData = resp.Params
		}
		if resultData == nil {
			panic(fmt.Errorf("GetObject %s: reply carried no result", id))
		}

		batch, err := rpc.DecodeBatch(resultData, strIntern)
		if err != nil {
			panic(fmt.Errorf("GetObject %s: decoding the reply failed: %w", id, err))
		}
		// END_OF_OBJECT closes the transfer, so a page carrying it has no successor
		// to ask for; asking anyway would restart the transfer on the Java side.
		if len(batch) > 0 && batch[len(batch)-1].State != rpc.EndOfObject {
			if err = requestPage(); err != nil {
				s.logger.Printf("Error requesting next object page: %v", err)
			} else {
				outstanding = true
			}
		}
		return batch
	}

	q := rpc.NewReceiveQueue(s.reverseRemoteRefs, fetchBatch).WithTypePool(s.reverseTypePool)

	receiver := rpc.NewGoReceiver()

	var obj any
	func() {
		// Registered first so it runs last, after the recover below re-panics.
		defer drainPage()
		// A panic mid-receive leaves Go's per-id baseline diverged from Java's:
		// Java records remoteObjects[id] when it generates the diff, so its next
		// send would be a CHANGE delta against a baseline Go never finished
		// applying — desyncing the wire and cascading "expected CHANGE with
		// positions" / position panics into unrelated later requests. Drop our
		// baseline so the next GetObject for this id re-syncs as a full ADD.
		// Mirrors the getObject recovery in RewriteRpc (Java) and rewrite-rpc.ts
		// (JS): on failure they `remoteObjects.remove(id)` and rethrow.
		//
		// Java also counts every ref it sent as received, and would send the
		// next use of one bare. Telling it the transfer failed has it send
		// them whole again, so the ones recorded here are dropped with it. A
		// peer that cannot roll back keeps sending them bare, and they stay.
		defer func() {
			if r := recover(); r != nil {
				delete(s.reverseRemoteObjects, id)
				drainPage()
				if s.abortGetObject(id) {
					q.RollBackRefs()
				}
				panic(r) // surface as one clear error via safeHandleRequest
			}
		}()

		obj = q.Receive(before, func(v any) any {
			// ExecutionContext uses an empty-body codec (matches JS execution.ts):
			// the type tag arrives via the queue envelope; no field messages follow.
			if ctx, ok := v.(*recipe.ExecutionContext); ok {
				return ctx
			}
			if t, ok := v.(java.Tree); ok {
				return receiver.Visit(t, q)
			}
			return v
		})

		// Taking the marker pulls the page still in flight — there is one whenever the
		// last page did not end in END_OF_OBJECT — so a failure the peer reported on it
		// reaches the recover above. Java's RewriteRpc.getObject and JS's rewrite-rpc.ts
		// take the marker inside their failure scope for the same reason.
		if msg := q.Take(); msg.State != rpc.EndOfObject {
			panic(fmt.Errorf("GetObject %s: expected END_OF_OBJECT, got %v", id, msg.State))
		}
	}()

	if obj != nil {
		s.reverseRemoteObjects[id] = obj
		s.localObjects[id] = obj
	}

	return obj
}

// abortGetObject tells the peer that this side failed to take the object it
// sent, and reports whether the peer undid the transfer. It waits for the
// answer, since nothing else may be asked of the peer until it has.
func (s *server) abortGetObject(id string) bool {
	params, _ := json.Marshal(map[string]string{"id": id})
	body, _ := json.Marshal(map[string]any{
		"jsonrpc": "2.0",
		"id":      "go-AbortGetObject",
		"method":  "AbortGetObject",
		"params":  json.RawMessage(params),
	})
	if err := s.writeFramed(body); err != nil {
		return false
	}
	for {
		msg, err := s.readMessage()
		if err != nil {
			return false
		}
		if msg.Method == "" {
			return msg.Error == nil
		}
		s.logger.Printf("Expected the AbortGetObject reply, got a %s request", msg.Method)
	}
}

// installRecipesResponse is the response type for InstallRecipes.
//
// ActivatePkg is the full Go import path of the package that defines
// func Activate(*recipe.Registry) inside the just-installed module. The
// caller (e.g. Moderne CLI) needs it to generate the import line when
// rebuilding rewrite-go-rpc with the recipe module linked in.
type installRecipesResponse struct {
	RecipesInstalled int     `json:"recipesInstalled"`
	Version          *string `json:"version"`
	ActivatePkg      string  `json:"activatePkg"`
}

// handleInstallRecipes handles recipe installation requests.
// The request params contain a "recipes" field that is either:
//   - a string (local file path)
//   - an object with "packageName" and optional "version" fields
func (s *server) handleInstallRecipes(params json.RawMessage) (any, *rpcError) {
	var raw map[string]json.RawMessage
	if err := json.Unmarshal(params, &raw); err != nil {
		return nil, &rpcError{Code: -32602, Message: fmt.Sprintf("Invalid params: %v", err)}
	}

	recipesRaw, ok := raw["recipes"]
	if !ok {
		return nil, &rpcError{Code: -32602, Message: "Missing 'recipes' parameter"}
	}

	beforeCount := len(s.registry.AllRecipes())

	// Try to parse as a string (local path) first
	var localPath string
	if err := json.Unmarshal(recipesRaw, &localPath); err == nil {
		s.logger.Printf("InstallRecipes from local path: %s", localPath)
		info, err := s.installer.InstallFromPath(localPath, s.registry)
		if err != nil {
			return nil, &rpcError{Code: -32603, Message: fmt.Sprintf("Install from path failed: %v", err)}
		}
		for _, r := range info.Recipes {
			s.recipeOrigin[r.Name] = localPath
		}
		afterCount := len(s.registry.AllRecipes())
		return &installRecipesResponse{
			RecipesInstalled: afterCount - beforeCount,
			Version:          nil,
			ActivatePkg:      info.ActivatePkg,
		}, nil
	}

	// Otherwise parse as a package spec
	var pkg struct {
		PackageName string  `json:"packageName"`
		Version     *string `json:"version"`
	}
	if err := json.Unmarshal(recipesRaw, &pkg); err != nil {
		return nil, &rpcError{Code: -32602, Message: fmt.Sprintf("Invalid recipes parameter: %v", err)}
	}

	s.logger.Printf("InstallRecipes package: %s version: %v", pkg.PackageName, pkg.Version)
	info, err := s.installer.InstallFromPackage(pkg.PackageName, pkg.Version, s.registry)
	if err != nil {
		return nil, &rpcError{Code: -32603, Message: fmt.Sprintf("Install package failed: %v", err)}
	}

	// Attribute the recipes this package contributed to it, so GetMarketplace can tag each row
	// with its origin and the host can bind it to the right bundle. A local-path install has no
	// package identity, so its recipes stay unattributed and fall back to the requested bundle.
	for _, r := range info.Recipes {
		s.recipeOrigin[r.Name] = pkg.PackageName
	}

	afterCount := len(s.registry.AllRecipes())
	var version *string
	if info.Version != "" {
		version = &info.Version
	}
	return &installRecipesResponse{
		RecipesInstalled: afterCount - beforeCount,
		Version:          version,
		ActivatePkg:      info.ActivatePkg,
	}, nil
}

func (s *server) handleReset() bool {
	for _, transfer := range s.inProgressGetObjects {
		transfer.stop()
	}
	s.inProgressGetObjects = make(map[string]*getObjectTransfer)
	s.lastGetObject = nil
	s.localObjects = make(map[string]any)
	s.remoteObjects = make(map[string]any)
	s.localRefs = rpc.NewReferenceMap()
	s.reverseRemoteObjects = make(map[string]any)
	s.reverseRemoteRefs = make(map[int]any)
	s.reverseTypePool = make(map[string]java.JavaType)
	s.refCheckpoints = make(map[string]evictCheckpoint)
	s.preparedRecipes = make(map[string]recipe.Recipe)
	s.preparedRecipeNames = make(map[string]string)
	s.preparedHoistedVisitors = make(map[string]bool)
	s.preparedAccumulators = make(map[string]any)
	s.preparedContexts = make(map[string]*recipe.ExecutionContext)
	s.refCheckpoints = make(map[string]evictCheckpoint)
	return true
}

// captureRefCheckpoint records the ref high-water before a file is first visited (first visit
// wins), keyed by tree id, so handleEvict rolls back exactly the refs that file introduced.
func (s *server) captureRefCheckpoint(treeID string) {
	if _, ok := s.refCheckpoints[treeID]; ok {
		return
	}
	maxKey := -1
	for k := range s.reverseRemoteRefs {
		if k > maxKey {
			maxKey = k
		}
	}
	s.refCheckpoints[treeID] = evictCheckpoint{
		localRefsNext:        s.localRefs.NextID(),
		reverseRemoteRefsMax: maxKey,
	}
}

// handleEvict drops one source file's tree and rolls back the refs it introduced. Recipe/
// accumulator/context state (keyed separately) is preserved. Fire-and-forget, so it never errors.
func (s *server) handleEvict(params json.RawMessage) bool {
	var req struct {
		ID string `json:"id"`
	}
	if err := json.Unmarshal(params, &req); err != nil || req.ID == "" {
		return true
	}
	if t, ok := s.inProgressGetObjects[req.ID]; ok {
		t.stop()
		delete(s.inProgressGetObjects, req.ID)
	}
	delete(s.localObjects, req.ID)
	delete(s.remoteObjects, req.ID)
	delete(s.reverseRemoteObjects, req.ID)
	if cp, ok := s.refCheckpoints[req.ID]; ok {
		s.localRefs.RollbackTo(cp.localRefsNext)
		for k := range s.reverseRemoteRefs {
			if k > cp.reverseRemoteRefsMax {
				delete(s.reverseRemoteRefs, k)
			}
		}
		delete(s.refCheckpoints, req.ID)
	}
	return true
}

// resolveExecutionContext returns a usable ExecutionContext for a Visit /
// Generate / BatchVisit call. If pid is nil or empty, a fresh local ctx is
// returned. Otherwise the ctx is fetched from Java once (via the empty-body
// codec) and cached under the pid for subsequent calls in the same recipe run.
//
// It then installs the host-configured DataTableStore (see installDataTableStore).
func (s *server) resolveExecutionContext(pid *string) *recipe.ExecutionContext {
	var ctx *recipe.ExecutionContext
	if pid == nil || *pid == "" {
		ctx = recipe.NewExecutionContext()
	} else if cached, ok := s.preparedContexts[*pid]; ok {
		return cached
	} else {
		obj := s.getObjectFromJava(*pid, "org.openrewrite.InMemoryExecutionContext")
		var ok bool
		ctx, ok = obj.(*recipe.ExecutionContext)
		if !ok || ctx == nil {
			ctx = recipe.NewExecutionContext()
		}
		s.preparedContexts[*pid] = ctx
	}
	s.installDataTableStore(ctx)
	return ctx
}

// getOrCreateAccumulator returns the accumulator for a ScanningRecipe,
// creating it lazily on the first call. The accumulator's lifetime is
// tied to the prepared recipe instance — freed only on Reset.
func (s *server) getOrCreateAccumulator(recipeID string, sr recipe.ScanningRecipe, ctx *recipe.ExecutionContext) any {
	if acc, ok := s.preparedAccumulators[recipeID]; ok {
		return acc
	}
	acc := sr.InitialValue(ctx)
	s.preparedAccumulators[recipeID] = acc
	return acc
}

// seedCursor rebuilds the cursor a Visit request names and seeds it onto
// the visitor. Visitors that don't expose SetCursor silently skip.
func (s *server) seedCursor(v recipe.TreeVisitor, ids []string, sourceFileType string) {
	type cursorAware interface {
		SetCursor(c *visitor.Cursor)
	}
	if ca, ok := v.(cursorAware); ok {
		if cursor := s.cursorFromIds(ids, sourceFileType); cursor != nil {
			ca.SetCursor(cursor)
		}
	}
}

// cursorFromIds rebuilds a cursor from the object ids of its path, fetching
// each from the peer.
func (s *server) cursorFromIds(ids []string, sourceFileType string) *visitor.Cursor {
	return buildCursor(ids, func(id string) any { return s.getObjectFromJava(id, sourceFileType) })
}

// buildCursor resolves a cursor path, which every peer sends innermost value
// first. Between its trees the path holds padding and the root marker, under
// ids that are not UUIDs; a Go cursor holds trees only, so those are skipped.
func buildCursor(ids []string, fetch func(id string) any) *visitor.Cursor {
	var values []java.Tree
	for i := len(ids) - 1; i >= 0; i-- {
		if _, err := uuid.Parse(ids[i]); err != nil {
			continue
		}
		if t, ok := fetch(ids[i]).(java.Tree); ok {
			values = append(values, t)
		}
	}
	return visitor.BuildChain(values)
}

// installDataTableStore installs the host-configured store onto the ctx. When
// none was configured, the ctx is left untouched so an InMemoryDataTableStore
// is created lazily on the first InsertRow.
func (s *server) installDataTableStore(ctx *recipe.ExecutionContext) {
	if s.configuredDataTableStore != nil {
		ctx.PutMessage(recipe.DataTableStoreKey, s.configuredDataTableStore)
	}
}

// setDataTableStore is the wire form of the data table store configuration,
// mirroring org.openrewrite.rpc.request.SetDataTableStore.
type setDataTableStore interface {
	toDataTableStore() (recipe.DataTableStore, error)
}

type csvDataTableStore struct {
	OutputDir string `json:"outputDir"`
	// Raw JSON to preserve the host's key order; Go maps are unordered.
	PrefixColumns json.RawMessage `json:"prefixColumns"`
	SuffixColumns json.RawMessage `json:"suffixColumns"`
}

func (c *csvDataTableStore) toDataTableStore() (recipe.DataTableStore, error) {
	if c.OutputDir == "" {
		return recipe.NewInMemoryDataTableStore(), nil
	}
	prefix, err := parseOrderedColumns(c.PrefixColumns)
	if err != nil {
		return nil, fmt.Errorf("prefixColumns: %w", err)
	}
	suffix, err := parseOrderedColumns(c.SuffixColumns)
	if err != nil {
		return nil, fmt.Errorf("suffixColumns: %w", err)
	}
	return recipe.NewCsvDataTableStoreWithColumns(c.OutputDir, prefix, suffix)
}

type noOpDataTableStore struct{}

func (noOpDataTableStore) toDataTableStore() (recipe.DataTableStore, error) {
	return recipe.NewInMemoryDataTableStore(), nil
}

func parseSetDataTableStore(params json.RawMessage) (setDataTableStore, error) {
	var tag struct {
		Kind string `json:"kind"`
	}
	if err := json.Unmarshal(params, &tag); err != nil {
		return nil, err
	}
	if tag.Kind == "CSV" {
		var c csvDataTableStore
		if err := json.Unmarshal(params, &c); err != nil {
			return nil, err
		}
		return &c, nil
	}
	return noOpDataTableStore{}, nil
}

// handleSetDataTableStore remembers the reconstructed store as the configured
// store. Mirrors the JS SetDataTableStore.handle.
func (s *server) handleSetDataTableStore(params json.RawMessage) (any, *rpcError) {
	cfg, err := parseSetDataTableStore(params)
	if err != nil {
		return nil, &rpcError{Code: -32602, Message: fmt.Sprintf("Invalid params: %v", err)}
	}
	store, err := cfg.toDataTableStore()
	if err != nil {
		return nil, &rpcError{Code: -32603, Message: fmt.Sprintf("Cannot reconstruct data table store: %v", err)}
	}
	s.configuredDataTableStore = store
	return true, nil
}

// parseOrderedColumns decodes a JSON object into ordered (name, value) pairs;
// key order must be preserved, so a plain (unordered) map won't do.
func parseOrderedColumns(raw json.RawMessage) ([]recipe.ColumnValue, error) {
	if len(raw) == 0 || string(raw) == "null" {
		return nil, nil
	}
	dec := json.NewDecoder(bytes.NewReader(raw))
	tok, err := dec.Token()
	if err != nil {
		return nil, err
	}
	if d, ok := tok.(json.Delim); !ok || d != '{' {
		return nil, fmt.Errorf("expected JSON object, got %v", tok)
	}
	var cols []recipe.ColumnValue
	for dec.More() {
		keyTok, err := dec.Token()
		if err != nil {
			return nil, err
		}
		key, ok := keyTok.(string)
		if !ok {
			return nil, fmt.Errorf("expected string key, got %v", keyTok)
		}
		var val string
		if err := dec.Decode(&val); err != nil {
			return nil, err
		}
		cols = append(cols, recipe.ColumnValue{Name: key, Value: val})
	}
	return cols, nil
}

type marketplaceRow struct {
	Descriptor    marketplaceDescriptor   `json:"descriptor"`
	CategoryPaths [][]marketplaceCategory `json:"categoryPaths"`
	// PackageName is the package that contributed this recipe (nil when unattributed, e.g. a
	// local-path install), so the host attributes each row to its own bundle.
	PackageName *string `json:"packageName"`
}

type marketplaceDescriptor struct {
	Name                         string                  `json:"name"`
	DisplayName                  string                  `json:"displayName"`
	InstanceName                 string                  `json:"instanceName"`
	Description                  string                  `json:"description"`
	Tags                         []string                `json:"tags"`
	EstimatedEffortPerOccurrence *string                 `json:"estimatedEffortPerOccurrence"`
	Options                      []marketplaceOption     `json:"options"`
	Preconditions                []marketplaceDescriptor `json:"preconditions"`
	RecipeList                   []marketplaceDescriptor `json:"recipeList"`
	DataTables                   []any                   `json:"dataTables"`
	Maintainers                  []any                   `json:"maintainers"`
	Contributors                 []any                   `json:"contributors"`
	Examples                     []any                   `json:"examples"`
	Source                       *string                 `json:"source"`
}

type marketplaceOption struct {
	Name        string  `json:"name"`
	DisplayName string  `json:"displayName"`
	Description string  `json:"description"`
	Example     *string `json:"example"`
	Required    bool    `json:"required"`
	Type        string  `json:"type"`
	Value       any     `json:"value"`
	Valid       []any   `json:"valid"`
}

type marketplaceCategory struct {
	DisplayName string   `json:"displayName"`
	PackageName string   `json:"packageName"`
	Description string   `json:"description"`
	Tags        []string `json:"tags"`
	Root        bool     `json:"root"`
	Priority    int      `json:"priority"`
}

// handleGetMarketplace returns available recipes from the Go registry.
// The Java side expects a JSON array of Row{descriptor, categoryPaths}.
func (s *server) handleGetMarketplace(params json.RawMessage) (any, *rpcError) {
	var rows []marketplaceRow
	for _, reg := range s.registry.AllRegistrations() {
		desc := reg.Descriptor

		var categoryPath []marketplaceCategory
		for _, cat := range reg.Categories {
			categoryPath = append(categoryPath, marketplaceCategory{
				DisplayName: cat.DisplayName,
				PackageName: "",
				Description: cat.Description,
				Tags:        []string{},
				Root:        false,
				Priority:    0,
			})
		}

		var packageName *string
		if origin, ok := s.recipeOrigin[desc.Name]; ok {
			packageName = &origin
		}
		rows = append(rows, marketplaceRow{
			Descriptor:    marketplaceDescriptorFromRecipe(desc),
			CategoryPaths: [][]marketplaceCategory{categoryPath},
			PackageName:   packageName,
		})
	}
	if rows == nil {
		rows = []marketplaceRow{}
	}
	return rows, nil
}

// marketplaceDescriptorFromRecipe converts a recipe.RecipeDescriptor to the
// wire-format marketplaceDescriptor expected by Java. Recursive fields
// (recipeList, preconditions) are populated. Cycle protection is handled
// upstream by recipe.Describe.
// delegateDescriptor builds a minimal stand-in descriptor for a recipe the host will resolve
// locally via the delegatesTo response. The host reads only delegatesTo for delegated recipes
// and ignores this descriptor, but the response type requires one.
func delegateDescriptor(name string) marketplaceDescriptor {
	return marketplaceDescriptor{
		Name:          name,
		DisplayName:   name,
		InstanceName:  name,
		Description:   "",
		Tags:          []string{},
		Options:       []marketplaceOption{},
		Preconditions: []marketplaceDescriptor{},
		RecipeList:    []marketplaceDescriptor{},
		DataTables:    []any{},
		Maintainers:   []any{},
		Contributors:  []any{},
		Examples:      []any{},
	}
}

func marketplaceDescriptorFromRecipe(desc recipe.RecipeDescriptor) marketplaceDescriptor {
	options := make([]marketplaceOption, 0, len(desc.Options))
	for _, opt := range desc.Options {
		var example *string
		if opt.Example != "" {
			example = &opt.Example
		}
		valid := make([]any, 0, len(opt.Valid))
		for _, v := range opt.Valid {
			valid = append(valid, v)
		}
		options = append(options, marketplaceOption{
			Name:        opt.Name,
			DisplayName: opt.DisplayName,
			Description: opt.Description,
			Example:     example,
			Required:    opt.Required,
			Type:        opt.TypeName(),
			Value:       opt.Value,
			Valid:       valid,
		})
	}

	recipeList := make([]marketplaceDescriptor, 0, len(desc.RecipeList))
	for _, sub := range desc.RecipeList {
		recipeList = append(recipeList, marketplaceDescriptorFromRecipe(sub))
	}

	preconditions := make([]marketplaceDescriptor, 0, len(desc.Preconditions))
	for _, pre := range desc.Preconditions {
		preconditions = append(preconditions, marketplaceDescriptorFromRecipe(pre))
	}

	dataTables := make([]any, 0, len(desc.DataTables))
	for _, dt := range desc.DataTables {
		dataTables = append(dataTables, marketplaceDataTable{
			Name:        dt.Name,
			DisplayName: dt.DisplayName,
			Description: dt.Description,
			Columns:     marketplaceColumns(dt.Columns),
		})
	}

	maintainers := make([]any, 0, len(desc.Maintainers))
	for _, m := range desc.Maintainers {
		maintainers = append(maintainers, marketplaceMaintainer{
			Name: m.Name, Email: m.Email, Logo: m.Logo,
		})
	}

	contributors := make([]any, 0, len(desc.Contributors))
	for _, c := range desc.Contributors {
		contributors = append(contributors, marketplaceContributor{
			Name: c.Name, Email: c.Email, LineCount: c.LineCount,
		})
	}

	examples := make([]any, 0, len(desc.Examples))
	for _, ex := range desc.Examples {
		sources := make([]any, 0, len(ex.Sources))
		for _, src := range ex.Sources {
			sources = append(sources, marketplaceExampleSource{
				Before: src.Before, After: src.After,
				Path: src.Path, Language: src.Language,
			})
		}
		examples = append(examples, marketplaceExample{
			Description: ex.Description,
			Sources:     sources,
			Parameters:  nonNil(ex.Parameters),
		})
	}

	return marketplaceDescriptor{
		Name:          desc.Name,
		DisplayName:   desc.DisplayName,
		InstanceName:  desc.DisplayName,
		Description:   desc.Description,
		Tags:          nonNil(desc.Tags),
		Options:       options,
		Preconditions: preconditions,
		RecipeList:    recipeList,
		DataTables:    dataTables,
		Maintainers:   maintainers,
		Contributors:  contributors,
		Examples:      examples,
	}
}

func marketplaceColumns(cols []recipe.ColumnDescriptor) []marketplaceColumn {
	out := make([]marketplaceColumn, 0, len(cols))
	for _, c := range cols {
		out = append(out, marketplaceColumn{
			Name: c.Name, DisplayName: c.DisplayName,
			Description: c.Description, Type: c.Type,
		})
	}
	return out
}

type marketplaceDataTable struct {
	Name        string              `json:"name"`
	DisplayName string              `json:"displayName"`
	Description string              `json:"description"`
	Columns     []marketplaceColumn `json:"columns"`
}

type marketplaceColumn struct {
	Name        string `json:"name"`
	DisplayName string `json:"displayName"`
	Description string `json:"description"`
	Type        string `json:"type"`
}

type marketplaceMaintainer struct {
	Name  string `json:"name"`
	Email string `json:"email,omitempty"`
	Logo  string `json:"logo,omitempty"`
}

type marketplaceContributor struct {
	Name      string `json:"name"`
	Email     string `json:"email,omitempty"`
	LineCount int    `json:"lineCount"`
}

type marketplaceExample struct {
	Description string   `json:"description"`
	Sources     []any    `json:"sources"`
	Parameters  []string `json:"parameters"`
}

type marketplaceExampleSource struct {
	Before   string `json:"before"`
	After    string `json:"after"`
	Path     string `json:"path,omitempty"`
	Language string `json:"language,omitempty"`
}

func nonNil(s []string) []string {
	if s == nil {
		return []string{}
	}
	return s
}

type prepareRecipeRequest struct {
	ID      string         `json:"id"`
	Options map[string]any `json:"options"`
	// Older Java hosts reject unknown response fields, so causesAnotherCycle is only sent when asked.
	AcceptsCausesAnotherCycle bool `json:"acceptsCausesAnotherCycle"`
}

// prepareRecipeResponse contains the prepared recipe info.
type prepareRecipeResponse struct {
	ID                string                `json:"id"`
	Descriptor        marketplaceDescriptor `json:"descriptor"`
	EditVisitor       string                `json:"editVisitor"`
	EditPreconditions []any                 `json:"editPreconditions"`
	ScanVisitor       *string               `json:"scanVisitor,omitempty"`
	ScanPreconditions []any                 `json:"scanPreconditions"`
	DelegatesTo       *delegatesToResponse  `json:"delegatesTo,omitempty"`
	// RecipeList carries the prepared child recipes of a composite so the host builds the tree
	// locally instead of re-preparing each child by name. Always emitted (an empty list for a
	// leaf; null only for a delegating recipe, whose children the host resolves itself).
	RecipeList         []prepareRecipeResponse `json:"recipeList"`
	CausesAnotherCycle bool                    `json:"causesAnotherCycle,omitempty"`
}

type delegatesToResponse struct {
	RecipeName string         `json:"recipeName"`
	Options    map[string]any `json:"options"`
}

// handlePrepareRecipe instantiates a recipe by name with options.
func (s *server) handlePrepareRecipe(params json.RawMessage) (any, *rpcError) {
	var req prepareRecipeRequest
	if err := json.Unmarshal(params, &req); err != nil {
		return nil, &rpcError{Code: -32602, Message: fmt.Sprintf("Invalid params: %v", err)}
	}

	reg, ok := s.registry.FindRecipe(req.ID)
	if !ok {
		// The host re-prepares every sub-recipe of a composite by id while building
		// RpcRecipe.getRecipeList(). A sub-recipe that delegates to a Java recipe is not
		// registered here, so a miss means the host owns this recipe: answer with delegatesTo
		// so the host resolves the id locally (the Java recipe is on its classpath) rather than
		// failing with "Unknown recipe".
		options := req.Options
		if options == nil {
			options = map[string]any{}
		}
		recipeID := uuid.New().String()
		return prepareRecipeResponse{
			ID:                recipeID,
			Descriptor:        delegateDescriptor(req.ID),
			EditVisitor:       "edit:" + recipeID,
			EditPreconditions: []any{},
			ScanPreconditions: []any{},
			DelegatesTo: &delegatesToResponse{
				RecipeName: req.ID,
				Options:    options,
			},
		}, nil
	}

	// Create recipe instance with options. A nil instance means an installer-loaded recipe with no
	// constructor (the bootstrap binary's descriptor-only registration) — it can't run here, only
	// be described, so return the stored descriptor with no prepared child tree. Execution happens
	// in the CLI-built binary, where the recipe module is linked and its constructor exists, so
	// prepareInstance below runs and returns the whole tree.
	instance := reg.Constructor(req.Options)
	if instance == nil {
		recipeID := uuid.New().String()
		// Store the nil instance keyed by id so a later Visit can fail loudly by recipe name
		// (stale/missing CLI-built binary) instead of "Unknown recipe: <uuid>".
		s.preparedRecipes[recipeID] = instance
		s.preparedRecipeNames[recipeID] = req.ID
		return prepareRecipeResponse{
			ID:                recipeID,
			Descriptor:        marketplaceDescriptorFromRecipe(reg.Descriptor),
			EditVisitor:       "edit:" + recipeID,
			EditPreconditions: []any{},
			ScanPreconditions: []any{},
			RecipeList:        []prepareRecipeResponse{},
		}, nil
	}

	resp, rerr := s.prepareInstance(instance, req.ID, req.AcceptsCausesAnotherCycle)
	if rerr != nil {
		return nil, rerr
	}
	return resp, nil
}

// prepareInstance prepares a recipe instance and, recursively, its whole child tree — storing every
// node in preparedRecipes and returning the response with recipeList populated, so the host builds
// the tree locally instead of a PrepareRecipe round trip per child.
//
// Mirrors the C#, JS, and Python servers. Required options are validated as each node is prepared,
// which covers the whole tree (the root against the caller's options and each child against the
// values its parent set). A child that delegates to a Java recipe is emitted as delegatesTo for the
// host to resolve; the rest are prepared and validated recursively. Delegating recipes forward
// validation to the recipe they delegate to, so they are not validated here.
func (s *server) prepareInstance(instance recipe.Recipe, name string, acceptsCausesAnotherCycle bool) (prepareRecipeResponse, *rpcError) {
	desc := recipe.Describe(instance)

	_, isDelegating := instance.(recipe.DelegatesTo)
	if !isDelegating {
		for _, opt := range instance.Options() {
			if opt.Required && opt.Value == nil {
				return prepareRecipeResponse{}, &rpcError{
					Code:    -32602,
					Message: fmt.Sprintf("Missing required option `%s` for recipe `%s`.", opt.Name, desc.Name),
				}
			}
		}
	}

	recipeID := uuid.New().String()
	s.preparedRecipes[recipeID] = instance
	s.preparedRecipeNames[recipeID] = name

	resp := prepareRecipeResponse{
		ID:                recipeID,
		Descriptor:        marketplaceDescriptorFromRecipe(desc),
		EditVisitor:       "edit:" + recipeID,
		EditPreconditions: []any{},
		ScanPreconditions: []any{},
	}
	if c, ok := instance.(recipe.CausesAnotherCycle); ok && acceptsCausesAnotherCycle {
		resp.CausesAnotherCycle = c.CausesAnotherCycle()
	}

	sr, isScan := instance.(recipe.ScanningRecipe)
	if isScan {
		scanVis := "scan:" + recipeID
		resp.ScanVisitor = &scanVis
	}

	if del, ok := instance.(recipe.DelegatesTo); ok {
		resp.DelegatesTo = &delegatesToResponse{
			RecipeName: del.JavaRecipeName(),
			Options:    del.JavaOptions(),
		}
		return resp, nil
	}

	// A scanning recipe's editor depends on its accumulator, so only its scanner is hoisted.
	if isScan {
		resp.ScanPreconditions = s.hoistPreconditions(*resp.ScanVisitor, builtOutsideARun(func() recipe.TreeVisitor {
			return sr.Scanner(sr.InitialValue(recipe.NewExecutionContext()))
		}))
	} else {
		resp.EditPreconditions = s.hoistPreconditions(resp.EditVisitor, builtOutsideARun(instance.Editor))
	}

	// Whole-tree: prepare each child. A child that delegates to a Java recipe is emitted as
	// delegatesTo for the host to resolve; the rest are prepared and validated recursively.
	childResponses := []prepareRecipeResponse{}
	for _, child := range instance.RecipeList() {
		if del, ok := child.(recipe.DelegatesTo); ok {
			childID := uuid.New().String()
			childResponses = append(childResponses, prepareRecipeResponse{
				ID:                childID,
				Descriptor:        delegateDescriptor(del.JavaRecipeName()),
				EditVisitor:       "edit:" + childID,
				EditPreconditions: []any{},
				ScanPreconditions: []any{},
				DelegatesTo: &delegatesToResponse{
					RecipeName: del.JavaRecipeName(),
					Options:    del.JavaOptions(),
				},
			})
		} else {
			childResp, rerr := s.prepareInstance(child, recipe.Describe(child).Name, acceptsCausesAnotherCycle)
			if rerr != nil {
				return prepareRecipeResponse{}, rerr
			}
			childResponses = append(childResponses, childResp)
		}
	}
	resp.RecipeList = childResponses

	return resp, nil
}

// hoistPreconditions returns the wire preconditions of the visitor dispatched as visitorName.
// A Check whose precondition has a Java implementation goes to the host, which then skips the
// files it rejects. A Go visitor also gets the language gate.
func (s *server) hoistPreconditions(visitorName string, v recipe.TreeVisitor) []any {
	entries := []any{}
	if check, ok := v.(*preconditions.CheckVisitor); ok {
		if entry, ok := preconditionWireEntry(check.Check); ok {
			entries = append(entries, entry)
			s.preparedHoistedVisitors[visitorName] = true
		}
		v = check.V
	}
	if _, ok := v.(visitor.VisitorI); ok {
		entries = append(entries, goLanguageGate)
	}
	return entries
}

// builtOutsideARun returns the visitor build makes at PrepareRecipe, outside a run, or nil if
// build panics there. The peer then keeps that visitor's precondition.
func builtOutsideARun(build func() recipe.TreeVisitor) (v recipe.TreeVisitor) {
	defer func() {
		if recover() != nil {
			v = nil
		}
	}()
	return build()
}

// goLanguageGate is an "or" because a Go visitor visits three Java tree types that share no
// narrower supertype than SourceFile.
var goLanguageGate = map[string]any{"op": "or", "operands": []any{
	findTreesOfType("org.openrewrite.golang.tree.Go"),
	findTreesOfType("org.openrewrite.golang.tree.GoMod"),
	findTreesOfType("org.openrewrite.golang.tree.GoSum"),
}}

func findTreesOfType(javaType string) map[string]any {
	return map[string]any{
		"visitorName":    "org.openrewrite.rpc.internal.FindTreesOfType",
		"visitorOptions": map[string]any{"type": javaType},
	}
}

// preconditionWireEntry translates a precondition condition (operand) to
// a wire entry matching org.openrewrite.rpc.request.PrepareRecipeResponse.Precondition.
//
// Leaves carry visitorName + visitorOptions; composites carry op +
// operands (a list of nested wire entries). Returns ok=false when the
// condition can't be serialized (e.g. an opaque local TreeVisitor with
// no recipe identity) — the caller leaves the wrapper intact so the
// peer evaluates it.
func preconditionWireEntry(condition preconditions.CheckArg) (map[string]any, bool) {
	switch c := condition.(type) {
	case *preconditions.RecipeRef:
		return javaRecipeWireEntry(c.RecipeName, c.Options), true
	case recipe.DelegatesTo:
		return javaRecipeWireEntry(c.JavaRecipeName(), c.JavaOptions()), true
	case *preconditions.Composite:
		operands := make([]any, 0, len(c.Operands))
		for _, operand := range c.Operands {
			nested, ok := preconditionWireEntry(operand)
			if !ok {
				return nil, false
			}
			operands = append(operands, nested)
		}
		return map[string]any{"op": c.Op, "operands": operands}, true
	default:
		return nil, false
	}
}

func javaRecipeWireEntry(recipeName string, options map[string]any) map[string]any {
	entry := map[string]any{"visitorName": recipeName}
	if len(options) > 0 {
		entry["visitorOptions"] = options
	}
	return entry
}

type visitRequest struct {
	Visitor        string   `json:"visitor"`
	TreeID         string   `json:"treeId"`
	SourceFileType string   `json:"sourceFileType"`
	PID            *string  `json:"p"`
	Cursor         []string `json:"cursor"`
}

type visitResponse struct {
	Modified bool `json:"modified"`
}

func (s *server) handleVisit(params json.RawMessage) (any, *rpcError) {
	var req visitRequest
	if err := json.Unmarshal(params, &req); err != nil {
		return nil, &rpcError{Code: -32602, Message: fmt.Sprintf("Invalid params: %v", err)}
	}

	// Parse visitor name: "edit:<recipeId>" or "scan:<recipeId>"
	parts := strings.SplitN(req.Visitor, ":", 2)
	if len(parts) != 2 {
		return nil, &rpcError{Code: -32602, Message: "Invalid visitor name: " + req.Visitor}
	}
	phase := parts[0]
	recipeID := parts[1]

	// Look up the prepared recipe
	r, ok := s.preparedRecipes[recipeID]
	if !ok {
		return nil, &rpcError{Code: -32602, Message: "Unknown recipe: " + recipeID}
	}
	if r == nil {
		// The recipe was registered descriptor-only (nil instance) yet an
		// edit/scan run is being dispatched against it. A descriptor-only
		// registration exists purely so the recipe can be listed in the
		// marketplace; the real implementation is supposed to overwrite it
		// when the recipe binary is activated (see Registry.RegisterWithCategories).
		// Reaching here means it never was — fail loudly rather than silently
		// reporting "no changes", which masks a stale or missing workspace binary.
		name := s.preparedRecipeNames[recipeID]
		if name == "" {
			name = recipeID
		}
		return nil, &rpcError{
			Code:    -32603,
			Message: fmt.Sprintf("recipe %q is registered as metadata only and has no executable implementation in this server build; the workspace binary is stale or missing", name),
		}
	}

	if phase != "edit" && phase != "scan" {
		return nil, &rpcError{Code: -32602, Message: "Unknown phase: " + phase}
	}

	// Get the tree from Java via bidirectional RPC
	s.captureRefCheckpoint(req.TreeID)
	treeObj := s.getObjectFromJava(req.TreeID, req.SourceFileType)
	if treeObj == nil {
		return &visitResponse{Modified: false}, nil
	}

	// Resolve ctx first because ScanningRecipe.InitialValue may need it.
	ctx := s.resolveExecutionContext(req.PID)

	v := s.instantiateVisitor(req.Visitor, ctx)
	if v == nil {
		return &visitResponse{Modified: false}, nil
	}

	// Apply the visitor
	treeNode, ok := treeObj.(java.Tree)
	if !ok {
		return &visitResponse{Modified: false}, nil
	}
	s.seedCursor(v, req.Cursor, req.SourceFileType)
	before := treeNode
	after := v.Visit(treeNode, ctx)
	if after == nil {
		if q, ok := v.(visitor.AfterVisitsProvider); ok {
			q.AfterVisits()
		}
		delete(s.localObjects, req.TreeID)
		return &visitResponse{Modified: true}, nil
	}
	// Drain any after-visits queued via GoVisitor.DoAfterVisit during
	// the main visit. Mirrors JavaVisitor's afterVisit drain — recipes
	// use this to compose follow-ups (e.g. AddImport as a side-effect).
	after = visitor.DrainAfterVisits(v, after, ctx)

	// Check if modified by pointer identity (not value equality,
	// since tree nodes contain slices which are not comparable).
	modified := !treeIdentical(before, after)

	// Store the result — update both localObjects (for forward GetObject)
	// and reverseRemoteObjects (baseline for reverse getObjectFromJava in Print)
	s.localObjects[req.TreeID] = after
	s.reverseRemoteObjects[req.TreeID] = after

	return &visitResponse{Modified: modified}, nil
}

type generateRequest struct {
	ID  string  `json:"id"`
	PID *string `json:"p"`
}

type generateResponse struct {
	IDs             []string `json:"ids"`
	SourceFileTypes []string `json:"sourceFileTypes"`
}

// stringSet builds a set from a list of strings; used as a snapshot
// helper for hasNewMessages tracking in BatchVisit.
func stringSet(xs []string) map[string]struct{} {
	out := make(map[string]struct{}, len(xs))
	for _, x := range xs {
		out[x] = struct{}{}
	}
	return out
}

// instantiateVisitor parses a visitor name like "edit:UUID" or "scan:UUID"
// and returns the configured visitor for that prepared recipe. Returns nil
// for installer-loaded recipes (no Go-side implementation) or unknown phases.
func (s *server) instantiateVisitor(visitorName string, ctx *recipe.ExecutionContext) recipe.TreeVisitor {
	parts := strings.SplitN(visitorName, ":", 2)
	if len(parts) != 2 {
		return nil
	}
	phase := parts[0]
	recipeID := parts[1]

	r, ok := s.preparedRecipes[recipeID]
	if !ok || r == nil {
		return nil
	}

	switch phase {
	case "edit":
		if sr, ok := r.(recipe.ScanningRecipe); ok {
			acc := s.getOrCreateAccumulator(recipeID, sr, ctx)
			return sr.EditorWithData(acc)
		}
		return s.withoutHoistedPrecondition(visitorName, r.Editor())
	case "scan":
		if sr, ok := r.(recipe.ScanningRecipe); ok {
			acc := s.getOrCreateAccumulator(recipeID, sr, ctx)
			if scanner := s.withoutHoistedPrecondition(visitorName, sr.Scanner(acc)); scanner != nil {
				return &scanOnlyVisitor{scanner: scanner}
			}
		}
		return nil
	}
	return nil
}

func (s *server) withoutHoistedPrecondition(visitorName string, v recipe.TreeVisitor) recipe.TreeVisitor {
	if check, ok := v.(*preconditions.CheckVisitor); ok && s.preparedHoistedVisitors[visitorName] {
		return check.V
	}
	return v
}

// scanOnlyVisitor runs a scanner for its effect on the accumulator and hands
// back the tree it was given, as the Java and JS peers do: a scanner can
// neither change nor delete a source file.
type scanOnlyVisitor struct {
	scanner recipe.TreeVisitor
}

func (v *scanOnlyVisitor) Visit(t java.Tree, p any) java.Tree {
	if after := v.scanner.Visit(t, p); after != nil {
		visitor.DrainAfterVisits(v.scanner, after, p)
	}
	return t
}

func (v *scanOnlyVisitor) SetCursor(c *visitor.Cursor) {
	if ca, ok := v.scanner.(interface{ SetCursor(c *visitor.Cursor) }); ok {
		ca.SetCursor(c)
	}
}

// batchVisitRequest is the parameter type for BatchVisit.
// Wire shape mirrors JS rewrite-javascript/rewrite/src/rpc/request/batch-visit.ts.
type batchVisitRequest struct {
	SourceFileType string           `json:"sourceFileType"`
	TreeID         string           `json:"treeId"`
	PID            *string          `json:"p"`
	Cursor         []string         `json:"cursor"`
	Visitors       []batchVisitItem `json:"visitors"`
}

type batchVisitItem struct {
	Visitor        string         `json:"visitor"`
	VisitorOptions map[string]any `json:"visitorOptions"`
}

// batchVisitResponse must use the four-field per-result shape Java expects:
// {modified, deleted, hasNewMessages, searchResultIds}.
type batchVisitResponse struct {
	Results []batchVisitResult `json:"results"`
}

type batchVisitResult struct {
	Modified        bool     `json:"modified"`
	Deleted         bool     `json:"deleted"`
	HasNewMessages  bool     `json:"hasNewMessages"`
	SearchResultIDs []string `json:"searchResultIds"`
}

// handleBatchVisit runs N visitors sequentially against a single tree,
// piping the output of visitor N into visitor N+1. On deletion, the
// pipeline stops and remaining visitors are not run.
func (s *server) handleBatchVisit(params json.RawMessage) (any, *rpcError) {
	var req batchVisitRequest
	if err := json.Unmarshal(params, &req); err != nil {
		return nil, &rpcError{Code: -32602, Message: fmt.Sprintf("Invalid params: %v", err)}
	}

	ctx := s.resolveExecutionContext(req.PID)

	s.captureRefCheckpoint(req.TreeID)
	treeObj := s.getObjectFromJava(req.TreeID, req.SourceFileType)
	current, _ := treeObj.(java.Tree)
	if current == nil {
		return &batchVisitResponse{Results: []batchVisitResult{}}, nil
	}

	// Track search-result marker IDs already visible on the tree before any
	// visitor runs. Per-visitor, we diff against this set so each result
	// only carries the IDs *newly added* by that visitor (matches
	// JS batch-visit.ts:46+).
	knownIDs := map[string]struct{}{}
	for _, id := range visitor.CollectSearchResultIDs(current) {
		knownIDs[id.String()] = struct{}{}
	}

	results := make([]batchVisitResult, 0, len(req.Visitors))
	for _, item := range req.Visitors {
		v := s.instantiateVisitor(item.Visitor, ctx)
		if v == nil {
			results = append(results, batchVisitResult{SearchResultIDs: []string{}})
			continue
		}
		s.seedCursor(v, req.Cursor, req.SourceFileType)
		before := current
		// Snapshot the ctx message keys so we can detect whether the
		// visitor added any new ones (`hasNewMessages`).
		preKeys := stringSet(ctx.MessageKeys())
		after := v.Visit(current, ctx)
		if t, ok := after.(java.Tree); ok {
			// Part of this visitor's edit, on the same terms as in handleVisit.
			after = visitor.DrainAfterVisits(v, t, ctx)
		} else if q, ok := v.(visitor.AfterVisitsProvider); ok {
			// A deleted tree leaves nothing to apply them to, and an editor
			// instance can be shared across files: emptying the queue is what
			// keeps them off the next one.
			q.AfterVisits()
		}

		deleted := after == nil
		modified := !deleted && !treeIdentical(before, after)

		hasNewMessages := false
		for _, k := range ctx.MessageKeys() {
			if _, ok := preKeys[k]; !ok {
				hasNewMessages = true
				break
			}
		}

		var newSearchResultIDs []string
		if !deleted {
			afterTree, _ := after.(java.Tree)
			if afterTree != nil {
				for _, id := range visitor.CollectSearchResultIDs(afterTree) {
					sid := id.String()
					if _, seen := knownIDs[sid]; seen {
						continue
					}
					knownIDs[sid] = struct{}{}
					newSearchResultIDs = append(newSearchResultIDs, sid)
				}
			}
		}
		if newSearchResultIDs == nil {
			newSearchResultIDs = []string{}
		}

		results = append(results, batchVisitResult{
			Modified:        modified,
			Deleted:         deleted,
			HasNewMessages:  hasNewMessages,
			SearchResultIDs: newSearchResultIDs,
		})

		if deleted {
			delete(s.localObjects, req.TreeID)
			current = nil
			break
		}
		if modified {
			if t, ok := after.(java.Tree); ok {
				current = t
			}
		}
	}

	// Store the final tree under both req.treeId and its own id (if different),
	// matching the JS pattern.
	if current != nil {
		s.localObjects[req.TreeID] = current
		s.reverseRemoteObjects[req.TreeID] = current
	}

	return &batchVisitResponse{Results: results}, nil
}

// handleGenerate returns any new source files generated by a scanning recipe.
// req.ID is the per-instance UUID returned by PrepareRecipe.
func (s *server) handleGenerate(params json.RawMessage) (any, *rpcError) {
	var req generateRequest
	if err := json.Unmarshal(params, &req); err != nil {
		return nil, &rpcError{Code: -32602, Message: fmt.Sprintf("Invalid params: %v", err)}
	}

	r, ok := s.preparedRecipes[req.ID]
	if !ok || r == nil {
		return &generateResponse{IDs: []string{}, SourceFileTypes: []string{}}, nil
	}
	sr, ok := r.(recipe.ScanningRecipe)
	if !ok {
		return &generateResponse{IDs: []string{}, SourceFileTypes: []string{}}, nil
	}

	ctx := s.resolveExecutionContext(req.PID)
	acc := s.getOrCreateAccumulator(req.ID, sr, ctx)

	generated := sr.Generate(acc, ctx)
	resp := &generateResponse{
		IDs:             make([]string, 0, len(generated)),
		SourceFileTypes: make([]string, 0, len(generated)),
	}
	for _, t := range generated {
		if t == nil {
			continue
		}
		// New trees get a fresh UUID; Java fetches them via GetObject.
		newID := uuid.New().String()
		s.localObjects[newID] = t
		resp.IDs = append(resp.IDs, newID)
		resp.SourceFileTypes = append(resp.SourceFileTypes, rpc.JavaClassName(t))
	}
	return resp, nil
}

type traceGetObjectRequest struct {
	Receive bool `json:"receive"`
	Send    bool `json:"send"`
}

func (s *server) handleTraceGetObject(params json.RawMessage) (any, *rpcError) {
	var req traceGetObjectRequest
	if err := json.Unmarshal(params, &req); err != nil {
		return nil, &rpcError{Code: -32602, Message: fmt.Sprintf("Invalid params: %v", err)}
	}

	s.traceReceive = req.Receive
	s.traceSend = req.Send
	s.logger.Printf("TraceGetObject: receive=%v send=%v", req.Receive, req.Send)

	return true, nil
}

type parseProjectRequest struct {
	ProjectPath string         `json:"projectPath"`
	Exclusions  []string       `json:"exclusions"`
	RelativeTo  *string        `json:"relativeTo"`
	Options     map[string]any `json:"options,omitempty"`
}

type parseProjectResponseItem struct {
	ID             string `json:"id"`
	SourceFileType string `json:"sourceFileType"`
	SourcePath     string `json:"sourcePath"`
}

// handleParseProject discovers and parses all Go files in a project
// directory. When a sibling go.mod exists, files are grouped by their
// closest-ancestor module and parsed together so cross-file references
// inside a package resolve. Each parsed compilation unit gets the owning
// module's GoResolutionResult attached as a marker so Java-side recipes
// can read module dependency info without re-parsing go.mod themselves.
//
// Multi-module repos (root go.mod plus nested submodules) are honored:
// each .go file resolves against its closest-ancestor go.mod, not the
// project root's.
// Files larger than this are recorded as Quarks rather than parsed into an AST.
// Matches the 1 MB cap in the JVM JavaScriptParser and the other RPC engines.
const maxParseableSizeBytes = 1 << 20

// filterGitIgnored removes paths that git would ignore under projectPath, so
// build output and other gitignored sources are not parsed into the LST. Paths
// are evaluated relative to projectPath via a single `git check-ignore --stdin`
// call, which is index-aware: a tracked (e.g. force-added) file under an ignored
// directory is never reported ignored and is kept. Fails open — if git is
// unavailable, projectPath is not a work tree, or the invocation errors, every
// path is returned unchanged.
func filterGitIgnored(projectPath string, paths []string) []string {
	if len(paths) == 0 {
		return paths
	}
	if _, err := exec.LookPath("git"); err != nil {
		return paths
	}

	// NUL-delimited I/O (-z) so paths containing a newline can't corrupt the
	// protocol, matching the C# peer (GitCli.CheckIgnored).
	var in bytes.Buffer
	rels := make([]string, len(paths))
	for i, p := range paths {
		rel, err := filepath.Rel(projectPath, p)
		if err != nil || strings.HasPrefix(rel, "..") {
			continue // outside the work tree: not subject to its ignore rules
		}
		rel = filepath.ToSlash(rel)
		rels[i] = rel
		in.WriteString(rel)
		in.WriteByte(0)
	}
	if in.Len() == 0 {
		return paths
	}

	cmd := exec.Command("git", "check-ignore", "--stdin", "-z")
	cmd.Dir = projectPath
	cmd.Stdin = &in
	var out bytes.Buffer
	cmd.Stdout = &out
	if err := cmd.Run(); err != nil {
		// Exit code 1 means "nothing ignored" (empty output), which is not an
		// error for us. Anything else (128 = not a repo, git missing, ...) fails open.
		if ee, ok := err.(*exec.ExitError); !ok || ee.ExitCode() != 1 {
			return paths
		}
	}

	ignored := make(map[string]struct{})
	for _, line := range strings.Split(out.String(), "\x00") {
		if line != "" {
			ignored[line] = struct{}{}
		}
	}
	if len(ignored) == 0 {
		return paths
	}

	kept := make([]string, 0, len(paths))
	for i, p := range paths {
		if _, skip := ignored[rels[i]]; skip {
			continue
		}
		kept = append(kept, p)
	}
	return kept
}

// versionOfResolved is the version a module's sources live under: the
// replacement's when a replace applies. A local-path replacement names a
// directory rather than a version, so it has none.
func versionOfResolved(d golang.GoResolvedDependency) string {
	if d.ReplacePath == "" {
		return d.Version
	}
	return d.ReplaceVersion
}

func (s *server) handleParseProject(params json.RawMessage) (any, *rpcError) {
	var req parseProjectRequest
	if err := json.Unmarshal(params, &req); err != nil {
		return nil, &rpcError{Code: -32602, Message: fmt.Sprintf("Invalid params: %v", err)}
	}

	s.logger.Printf("ParseProject: path=%s", req.ProjectPath)
	s.lastProjectDir = req.ProjectPath

	// Discover all .go files AND every go.mod in the project tree.
	type discovered struct {
		goFiles       []string
		oversizeFiles []string
		goMods        []string
	}
	var disc discovered
	err := filepath.Walk(req.ProjectPath, func(path string, info os.FileInfo, err error) error {
		if err != nil {
			return err
		}
		if info.IsDir() {
			base := filepath.Base(path)
			// Skip common non-source directories. vendor/ is handled by
			// the (3-tier) ProjectImporter for symbol resolution; we
			// don't want to parse vendored code as project sources.
			if base == "vendor" || base == "node_modules" || base == ".git" || base == "testdata" || base == ".moderne" {
				return filepath.SkipDir
			}
			for _, excl := range req.Exclusions {
				if matched, _ := filepath.Match(excl, base); matched {
					return filepath.SkipDir
				}
			}
			return nil
		}
		switch {
		case filepath.Base(path) == "go.mod":
			disc.goMods = append(disc.goMods, path)
		case strings.HasSuffix(path, ".go"):
			// Files too large to parse into an AST are recorded as Quarks below.
			if info.Size() > maxParseableSizeBytes {
				disc.oversizeFiles = append(disc.oversizeFiles, path)
			} else {
				disc.goFiles = append(disc.goFiles, path)
			}
		}
		return nil
	})
	if err != nil {
		return nil, &rpcError{Code: -32603, Message: fmt.Sprintf("Walk error: %v", err)}
	}

	// Go has no build-output directory convention, so name-based pruning can't
	// find generated sources (they land wherever the build tooling chose). Let
	// .gitignore decide instead: drop anything git would ignore. Index-aware, so
	// a force-added file under an ignored directory survives.
	disc.goFiles = filterGitIgnored(req.ProjectPath, disc.goFiles)
	disc.oversizeFiles = filterGitIgnored(req.ProjectPath, disc.oversizeFiles)
	disc.goMods = filterGitIgnored(req.ProjectPath, disc.goMods)

	// Parse every go.mod once; index by directory so we can find the
	// closest ancestor for each .go file. Failing to parse a go.mod is
	// non-fatal — the affected files just lose module context and fall
	// back to stdlib-only attribution.
	type modCtx struct {
		dir string // absolute directory containing go.mod
		mrr *golang.GoResolutionResult
		// buildList is what `go list -m` selected: one version per module path.
		// mrr.ResolvedDependencies merges go.sum in and so names several
		// versions of the same module, only one of which is on disk.
		buildList []golang.GoResolvedDependency
		goProject golang.GoProject // lightweight per-CU marker; one shared instance per module
		// unresolved lists imports that resolved to no module; when non-empty the
		// package->module map was withheld and a warning is attached to the go.mod.
		unresolved []string
	}
	mods := make(map[string]*modCtx, len(disc.goMods))
	for _, modPath := range disc.goMods {
		data, err := os.ReadFile(modPath)
		if err != nil {
			s.logger.Printf("ParseProject: skip go.mod %s: %v", modPath, err)
			continue
		}
		mrr, err := goparser.ParseGoMod(modPath, string(data))
		if err != nil || mrr == nil {
			s.logger.Printf("ParseProject: skip malformed go.mod %s: %v", modPath, err)
			continue
		}
		// modPath is absolute (directory walk), but the marker rides on the LST where paths
		// are project-root-relative — recipes correlating it with source paths match nothing.
		if req.RelativeTo != nil && *req.RelativeTo != "" {
			if rel, relErr := filepath.Rel(*req.RelativeTo, modPath); relErr == nil {
				mrr.Path = rel
			}
		}
		// If a sibling go.sum exists, populate ResolvedDependencies too.
		sumPath := filepath.Join(filepath.Dir(modPath), "go.sum")
		if sumData, err := os.ReadFile(sumPath); err == nil {
			mrr.ResolvedDependencies = goparser.ParseGoSum(string(sumData))
		}
		// Enrich the resolved build list with go list/go mod graph metadata + the
		// package->module map. Best-effort: on any toolchain/network failure keep
		// the go.sum-only result (never fail the parse).
		moduleDir := filepath.Dir(modPath)
		var buildList []golang.GoResolvedDependency
		var unresolved []string
		if resolved, pkgs, rerr := goparser.ResolveModuleGraph(moduleDir); rerr != nil {
			mrr.ResolutionStatus = golang.GoResolutionGoSumOnly
			mrr.ResolutionError = rerr.Error()
			s.logger.Printf("ParseProject: module resolution failed for %s (go.sum-only): %v", moduleDir, rerr)
		} else {
			buildList = resolved
			mrr.ResolvedDependencies = goparser.MergeResolvedDependencies(mrr.ResolvedDependencies, resolved)
			// A partial package->module map omits the modules that failed to resolve, so a
			// still-used require would look unused. Withhold it and let require-removal
			// no-op (its gate is len(PackageModules)==0) rather than break the build.
			if pkgs.Incomplete {
				mrr.ResolutionStatus = golang.GoResolutionIncomplete
				mrr.UnresolvedImports = pkgs.Unresolved
				unresolved = pkgs.Unresolved
				s.logger.Printf("ParseProject: incomplete module resolution for %s; withholding package->module map to avoid unsafe require removal (unresolved imports: %v)", moduleDir, pkgs.Unresolved)
			} else {
				mrr.ResolutionStatus = golang.GoResolutionResolved
				mrr.PackageModules = pkgs.Packages
			}
		}
		mods[filepath.Dir(modPath)] = &modCtx{
			dir:        filepath.Dir(modPath),
			mrr:        mrr,
			buildList:  buildList,
			goProject:  golang.NewGoProject(mrr.ModulePath, mrr.ModulePath),
			unresolved: unresolved,
		}
	}

	// closestModule walks up `dir` looking for the deepest known go.mod
	// directory. Returns nil when no ancestor module exists (tree-relative
	// stdlib-only parse).
	closestModule := func(dir string) *modCtx {
		for cur := dir; ; {
			if m, ok := mods[cur]; ok {
				return m
			}
			parent := filepath.Dir(cur)
			if parent == cur {
				return nil
			}
			cur = parent
		}
	}

	// Pre-read every .go file so each is touched once even if used both
	// as a ProjectImporter source and as a parse input.
	contents := make(map[string]string, len(disc.goFiles))
	for _, goFile := range disc.goFiles {
		data, err := os.ReadFile(goFile)
		if err != nil {
			s.logger.Printf("ParseProject: skip %s: %v", goFile, err)
			continue
		}
		contents[goFile] = string(data)
	}

	// Build a ProjectImporter per module, populated with every .go file
	// that belongs to that module so cross-package resolution works.
	// Project root is the module's go.mod dir so the vendor walker
	// scans the right tree; replace directives are forwarded too.
	piByModule := make(map[string]*goparser.ProjectImporter, len(mods))
	for _, m := range mods {
		pi := goparser.NewProjectImporter(m.mrr.ModulePath, nil)
		pi.SetProjectRoot(m.dir)
		for _, r := range m.mrr.Requires {
			pi.AddRequire(r.ModulePath)
		}
		for _, r := range m.mrr.Replaces {
			pi.AddReplace(r.OldPath, r.NewPath, r.NewVersion)
		}
		// The build list names the version MVS selected, which is the coordinate
		// whose sources the module cache holds. Without toolchain resolution the
		// go.mod requires name the minimum versions, which MVS selects for every
		// module no other requirement raises.
		if len(m.buildList) > 0 {
			for _, d := range m.buildList {
				if !d.Main {
					pi.AddModule(d.ModulePath, d.ReplacePath, versionOfResolved(d))
				}
			}
		} else {
			for _, r := range m.mrr.Requires {
				pi.AddModule(r.ModulePath, "", r.Version)
			}
		}
		piByModule[m.dir] = pi
	}
	for _, goFile := range disc.goFiles {
		src, ok := contents[goFile]
		if !ok {
			continue
		}
		// Test files are parseable project sources, but they must not feed
		// sibling-package symbol resolution: Go's importer never exposes a
		// package's `_test.go` files, and a black-box `package foo_test`
		// file would corrupt the imported package's type-check.
		if strings.HasSuffix(goFile, "_test.go") {
			continue
		}
		m := closestModule(filepath.Dir(goFile))
		if m == nil {
			continue
		}
		rel, err := filepath.Rel(m.dir, goFile)
		if err != nil {
			s.logger.Printf("ParseProject: cannot relativize %s to module %s: %v", goFile, m.dir, err)
			continue
		}
		piByModule[m.dir].AddSource(filepath.ToSlash(rel), src)
	}

	// Group files by (owning module, package directory). Each group
	// parses together via ParsePackage so file-A-references-file-B
	// resolves within a package.
	// pkgName is the literal `package` clause, so it splits a directory by
	// the package each file actually declares. Production code and white-box
	// `_test.go` files share `package foo` (pkgName "foo"); black-box tests
	// declare `package foo_test` (pkgName "foo_test") and thus form a second
	// group. Without this split they'd share a key and go/types would
	// silently drop every file whose clause disagrees with the group's first.
	type groupKey struct{ moduleDir, pkgDir, pkgName string }
	type fileEntry struct {
		idx        int
		path       string
		sourcePath string
		content    string
	}
	groups := make(map[groupKey][]fileEntry)
	type ordered struct {
		idx        int
		path       string
		sourcePath string
		modCtx     *modCtx
	}
	order := make([]ordered, 0, len(disc.goFiles))
	for i, goFile := range disc.goFiles {
		src, ok := contents[goFile]
		if !ok {
			continue
		}
		sourcePath := goFile
		if req.RelativeTo != nil && *req.RelativeTo != "" {
			if rel, err := filepath.Rel(*req.RelativeTo, goFile); err == nil {
				sourcePath = rel
			}
		}
		m := closestModule(filepath.Dir(goFile))
		moduleDir := ""
		if m != nil {
			moduleDir = m.dir
		}
		key := groupKey{moduleDir: moduleDir, pkgDir: filepath.Dir(goFile), pkgName: goparser.PackageNameOf(goFile, src)}
		groups[key] = append(groups[key], fileEntry{
			idx:        i,
			path:       goFile,
			sourcePath: sourcePath,
			content:    src,
		})
		order = append(order, ordered{idx: i, path: goFile, sourcePath: sourcePath, modCtx: m})
	}

	// Parse each group; collect CUs by original input index so the
	// returned IDs land in input-order. Every file is parsed: those outside
	// the parser's BuildContext keep their syntax and carry a BuildConstraint
	// marker (ParsePackage type-checks only the matching subset), so the
	// post-parse `cus` slice aligns with the entries.
	cuByIdx := make(map[int]*golang.CompilationUnit, len(disc.goFiles))
	parseErrByIdx := make(map[int]error)
	checkPrint := requirePrintEqualsInput(req.Options)
	// One parser per module, since packages of a module share its importer and so its types.
	parserByModule := make(map[string]*goparser.GoParser, len(mods))
	for key, entries := range groups {
		p, ok := parserByModule[key.moduleDir]
		if !ok {
			p = goparser.NewGoParser()
			if pi, ok := piByModule[key.moduleDir]; ok {
				p.Importer = pi
			}
			parserByModule[key.moduleDir] = p
		}
		included := make([]fileEntry, 0, len(entries))
		inputs := make([]goparser.FileInput, 0, len(entries))
		for _, e := range entries {
			included = append(included, e)
			inputs = append(inputs, goparser.FileInput{Path: e.sourcePath, Content: e.content})
		}
		if len(inputs) == 0 {
			continue
		}
		cus, err := func() (out []*golang.CompilationUnit, err error) {
			defer func() {
				if r := recover(); r != nil {
					err = fmt.Errorf("panic: %v", r)
				}
			}()
			return p.ParsePackage(inputs)
		}()
		if err != nil {
			for _, e := range included {
				s.logger.Printf("ParseProject: parse error in %s: %v", e.path, err)
				parseErrByIdx[e.idx] = packageParseError(err, e.sourcePath)
			}
			continue
		}
		for i, cu := range cus {
			if checkPrint {
				if perr := printIdempotencyError(cu, included[i].content); perr != nil {
					s.logger.Printf("ParseProject: %v", perr)
					parseErrByIdx[included[i].idx] = perr
					continue
				}
			}
			cuByIdx[included[i].idx] = cu
		}
	}

	// Emit results in input order, attaching the owning module's marker
	// to each cu so Java-side recipes can read module dependency info.
	items := make([]parseProjectResponseItem, 0, len(disc.goFiles))
	for _, o := range order {
		cu, ok := cuByIdx[o.idx]
		if !ok || cu == nil {
			// Two ways to reach this: the BuildContext excluded the file, which
			// stays out of the response, or parsing failed, which is reported so
			// the file still reaches the JVM.
			if perr := parseErrByIdx[o.idx]; perr != nil {
				pe := java.NewParseError(o.sourcePath, contents[o.path], perr)
				id := pe.Ident.String()
				s.localObjects[id] = pe
				items = append(items, parseProjectResponseItem{
					ID:             id,
					SourceFileType: "org.openrewrite.tree.ParseError",
					SourcePath:     o.sourcePath,
				})
			}
			continue
		}
		if o.modCtx != nil {
			// Attach only the lightweight GoProject (module path) per CU; the
			// full GoResolutionResult stays on the go.mod/go.sum, looked up by
			// sibling path — mirroring MavenResolutionResult on pom.xml and
			// NodeResolutionResult on package.json.
			cu.Markers = java.AddMarker(cu.Markers, o.modCtx.goProject)
		}
		id := cu.ID.String()
		s.localObjects[id] = cu
		items = append(items, parseProjectResponseItem{
			ID:             id,
			SourceFileType: "org.openrewrite.golang.tree.Go$CompilationUnit",
			SourcePath:     o.sourcePath,
		})
	}

	// Oversize .go files aren't parsed; emit each as a Quark the Java side
	// builds locally from its path (no content over the wire, no localObjects entry).
	for _, goFile := range disc.oversizeFiles {
		sourcePath := goFile
		if req.RelativeTo != nil && *req.RelativeTo != "" {
			if rel, err := filepath.Rel(*req.RelativeTo, goFile); err == nil {
				sourcePath = rel
			}
		}
		items = append(items, parseProjectResponseItem{
			ID:             uuid.New().String(),
			SourceFileType: "org.openrewrite.quark.Quark",
			SourcePath:     sourcePath,
		})
	}

	// Emit each go.mod as a lossless GoMod LST so recipes operate on the
	// module file directly instead of plain text. Mirrors the single-file
	// Parse path; the GoResolutionResult — already parsed above for module
	// context — is attached as a marker when available.
	for _, modPath := range disc.goMods {
		data, err := os.ReadFile(modPath)
		if err != nil {
			continue
		}
		// Relativize before building the LST so the GoMod's own SourcePath
		// matches the response item (and the compilation units) — the Java
		// side reads SourcePath off the serialized object, not the item.
		sourcePath := modPath
		if req.RelativeTo != nil && *req.RelativeTo != "" {
			if rel, err := filepath.Rel(*req.RelativeTo, modPath); err == nil {
				sourcePath = rel
			}
		}
		gm, err := goparser.ParseGoModFile(sourcePath, string(data))
		if err != nil {
			s.logger.Printf("ParseProject: skip go.mod LST %s: %v", modPath, err)
			continue
		}
		if m, ok := mods[filepath.Dir(modPath)]; ok && m.mrr != nil {
			gm.Markers = java.AddMarker(java.AddMarker(gm.Markers, *m.mrr), m.goProject)
			if m.mrr.ResolutionStatus == golang.GoResolutionGoSumOnly {
				gm.Markers = java.MarkupWarnDetail(gm.Markers,
					"Go module resolution failed, so dependencies were derived from go.sum alone. go.sum records every version ever seen rather than the selected build list, so the dependency set is incomplete and may name older versions. Recipes that depend on the resolved module graph (e.g. go mod tidy) must not be trusted for this module until resolution succeeds.",
					m.mrr.ResolutionError)
			} else if len(m.unresolved) > 0 {
				gm.Markers = java.MarkupWarnDetail(gm.Markers,
					"Go module resolution was incomplete, so unused-require removal was skipped to avoid dropping a still-used dependency. Re-run once the modules below can be resolved.",
					"unresolved imports: "+strings.Join(m.unresolved, ", "))
			}
		}
		id := gm.Ident.String()
		s.localObjects[id] = gm
		items = append(items, parseProjectResponseItem{
			ID:             id,
			SourceFileType: "org.openrewrite.golang.tree.GoMod",
			SourcePath:     sourcePath,
		})
	}

	// Emit each sibling go.sum as a GoSum LST, carrying the module's marker.
	for _, modPath := range disc.goMods {
		sumPath := filepath.Join(filepath.Dir(modPath), "go.sum")
		data, err := os.ReadFile(sumPath)
		if err != nil {
			continue
		}
		sourcePath := sumPath
		if req.RelativeTo != nil && *req.RelativeTo != "" {
			if rel, err := filepath.Rel(*req.RelativeTo, sumPath); err == nil {
				sourcePath = rel
			}
		}
		gs, err := goparser.ParseGoSumFile(sourcePath, string(data))
		if err != nil {
			s.logger.Printf("ParseProject: skip go.sum LST %s: %v", sumPath, err)
			continue
		}
		if m, ok := mods[filepath.Dir(modPath)]; ok && m.mrr != nil {
			gs.Markers = java.AddMarker(java.AddMarker(gs.Markers, *m.mrr), m.goProject)
		}
		id := gs.Ident.String()
		s.localObjects[id] = gs
		items = append(items, parseProjectResponseItem{
			ID:             id,
			SourceFileType: "org.openrewrite.golang.tree.GoSum",
			SourcePath:     sourcePath,
		})
	}

	s.logger.Printf("ParseProject: parsed %d sources across %d module(s)", len(items), len(mods))
	return items, nil
}

type dependencyRequest struct {
	ModulePath string `json:"modulePath"`
	Version    string `json:"version"` // empty = absent: modulePath is a stdlib import path
}

type typeListHolder struct {
	types []java.FullyQualified
}

// resolveDependencyDir maps a dependency coordinate to its on-disk source dir: a versionless
// coordinate is a stdlib import path under $GOROOT/src; a versioned one resolves against the
// parsed project's vendor/ tree first, then the module cache.
func (s *server) resolveDependencyDir(modulePath, version string) (string, error) {
	if version == "" {
		goroot := os.Getenv("GOROOT")
		if goroot == "" {
			goroot = runtime.GOROOT()
		}
		dir := filepath.Join(goroot, "src", filepath.FromSlash(modulePath))
		if fi, err := os.Stat(dir); err != nil || !fi.IsDir() {
			return "", fmt.Errorf("no stdlib source for %q under %s", modulePath, filepath.Join(goroot, "src"))
		}
		return dir, nil
	}
	if s.lastProjectDir != "" {
		// Only a vendored dir that kept its go.mod is enumerable (go mod vendor strips them);
		// otherwise fall through to the module cache.
		vendored := filepath.Join(s.lastProjectDir, "vendor", filepath.FromSlash(modulePath))
		if fi, err := os.Stat(vendored); err == nil && fi.IsDir() {
			if _, err := os.Stat(filepath.Join(vendored, "go.mod")); err == nil {
				return vendored, nil
			}
		}
	}
	escPath, err := module.EscapePath(modulePath)
	if err != nil {
		return "", fmt.Errorf("invalid module path %q: %v", modulePath, err)
	}
	escVer, err := module.EscapeVersion(version)
	if err != nil {
		return "", fmt.Errorf("invalid module version %q: %v", version, err)
	}
	dir := filepath.Join(goparser.GoModCache(), escPath+"@"+escVer)
	if fi, err := os.Stat(dir); err != nil || !fi.IsDir() {
		return "", fmt.Errorf("module %s@%s not found in vendor tree or module cache", modulePath, version)
	}
	return dir, nil
}

// handleDependencyTypes enumerates one dependency's public API, resolving its module coordinate
// to a source dir, and streams it back as ref-deduplicated RpcObjectData terminated by
// END_OF_OBJECT. Paginated across the client's repeated identical requests: the full list is
// built once, cached by coordinate, and handed back one batchSize slice per call until drained
// (the Java RpcReceiveQueue re-sends when its batch empties).
func (s *server) handleDependencyTypes(params json.RawMessage) (any, *rpcError) {
	var req dependencyRequest
	if err := json.Unmarshal(params, &req); err != nil {
		return nil, &rpcError{Code: -32602, Message: fmt.Sprintf("Invalid params: %v", err)}
	}

	key := req.ModulePath + "\x00" + req.Version
	data, cached := s.pendingDependencyTypes[key]
	if !cached {
		dir, err := s.resolveDependencyDir(req.ModulePath, req.Version)
		if err != nil {
			return nil, &rpcError{Code: -32603, Message: err.Error()}
		}
		s.tracef("DependencyTypes: %s %s -> %s", req.ModulePath, req.Version, dir)
		types := goparser.ExportedTypes([]string{dir}, nil)

		q := rpc.NewSendQueue(s.batchSize, func(batch []rpc.RpcObjectData) {
			data = append(data, batch...)
		}, rpc.NewReferenceMap())
		sender := rpc.NewJavaTypeSender()
		// FQN strings first, so the caller can tell the types this package defines from references up front.
		fqns := make([]any, len(types))
		for i, t := range types {
			fqns[i] = t.GetFullyQualifiedName()
		}
		q.GetAndSendList(fqns, func(any) []any { return fqns }, func(v any) any { return v }, nil)
		q.GetAndSendListAsRef(&typeListHolder{types: types},
			func(v any) []any { return fullyQualifiedSlice(v.(*typeListHolder).types) },
			func(v any) any { return java.TypeSignature(v.(java.JavaType)) },
			func(v any) { sender.Visit(v.(java.JavaType), q) })
		q.Put(rpc.RpcObjectData{State: rpc.EndOfObject})
		q.Flush()
		s.tracef("DependencyTypes: %d types, %d items", len(types), len(data))
	}

	n := s.batchSize
	if n > len(data) {
		n = len(data)
	}
	batch, rest := data[:n], data[n:]
	if len(rest) == 0 {
		delete(s.pendingDependencyTypes, key)
	} else {
		s.pendingDependencyTypes[key] = rest
	}
	return batch, nil
}

func fullyQualifiedSlice(in []java.FullyQualified) []any {
	if in == nil {
		return nil
	}
	out := make([]any, len(in))
	for i, t := range in {
		out[i] = t
	}
	return out
}

// treeIdentical compares two tree nodes by pointer identity.
// Tree nodes contain slices (uncomparable in Go), so we compare
// the underlying pointer addresses via reflect.
func treeIdentical(a, b any) bool {
	if a == nil && b == nil {
		return true
	}
	if a == nil || b == nil {
		return false
	}
	va := reflect.ValueOf(a)
	vb := reflect.ValueOf(b)
	if va.Kind() == reflect.Ptr && vb.Kind() == reflect.Ptr {
		return va.Pointer() == vb.Pointer()
	}
	return false
}
