#!/usr/bin/env python3
"""
OpenRewrite Python RPC Server

This server handles JSON-RPC requests from the Java OpenRewrite process.
It parses Python source files using Python's AST module and returns the
results in the OpenRewrite LST format.

Usage:
    python -m rewrite.rpc.server [options]

Options:
    --log-file PATH          Log file path
    --metrics-csv PATH       Metrics CSV output path
    --trace-rpc-messages     Enable RPC message tracing

Bidirectional RPC:
    This server supports bidirectional communication with Java. When Python
    needs an object that Java holds (e.g., for printing), it can send a
    GetObject request to Java and receive the serialized object data.
"""

import argparse
import ast
import csv
import json
import logging
import os
import select
import sys
import tempfile
import time
import traceback
import threading

from datetime import datetime, timezone
from pathlib import Path
from typing import Dict, Any, Iterator, Optional, List, Callable, Sequence, Set
from uuid import UUID, uuid4

try:
    import resource
except ImportError:  # not available on Windows
    resource = None

from rewrite.discovery import RecipeAttribution, RecipeName, _normalize_package_name
from rewrite.execution import ExecutionContext
from rewrite.python._version_detect import (
    detect_from_project, detect_from_source, requested_python_version, ty_python_version)
from rewrite.python.printer import PythonPrinter
from rewrite.result import Result
from rewrite.rpc import json_codec
from rewrite.rpc.reference import ReferenceMap

# Deeply nested LST nodes (e.g., 256 implicitly concatenated strings) can
# overflow the default recursion limit (1000) during RPC serialization.
sys.setrecursionlimit(sys.getrecursionlimit() * 2)

# Configure logging - log to file by default to avoid filling stderr buffer
# (which can cause deadlock if parent process doesn't read stderr)
_default_log_file = os.path.join(tempfile.gettempdir(), 'python-rpc.log')
logging.basicConfig(
    level=logging.INFO,
    format='%(asctime)s - %(levelname)s - %(message)s',
    filename=_default_log_file,
    filemode='a'
)
logger = logging.getLogger(__name__)

# Local object storage - maps object IDs to parsed trees (objects Python created)
local_objects: Dict[str, Any] = {}
# Remote object storage - maps object IDs to objects fetched from Java
remote_objects: Dict[str, Any] = {}
# Remote refs - maps reference IDs to objects for cyclic graph handling
remote_refs: Dict[int, Any] = {}
# Refs sent to Java, so a type sent for one source file is cited rather than resent
# by the next (mirrors RewriteRpc.localRefs).
local_refs = ReferenceMap()
# The latest transfer sent, as [object id, ref high-water before it], for AbortGetObject to undo.
_last_sent: List[Any] = []
# Per-source-file ref high-water on each side, captured before a file is first visited
# so handle_evict can roll back exactly the refs that file introduced. Keyed by tree id.
_ref_checkpoints: Dict[str, int] = {}
_local_ref_checkpoints: Dict[str, int] = {}


def _checkpoint_refs(tree_id: str) -> None:
    """Snapshot both directions' ref high-water before any of a file's data moves, so
    handle_evict rolls back exactly what that file introduced (first sight of the file wins)."""
    _ref_checkpoints.setdefault(tree_id, max(remote_refs.keys(), default=-1))
    _local_ref_checkpoints.setdefault(tree_id, local_refs.snapshot())


# Per-call metrics CSV (--metrics-csv), same schema as Go: cache-size ramp vs per-file-Evict sawtooth.
_metrics_file = None
_metrics_writer = None
_metrics_lock = threading.Lock()

# Request ID counter for outgoing requests
_request_id_counter = 0
_request_id_lock = threading.Lock()

# Ids of the calls currently on the stack, and responses that arrived for one of them
# while another was waiting; anything no listed call claims is dropped rather than kept.
_awaiting_ids: Set[Any] = set()
_pending_responses: Dict[Any, dict] = {}

# Flag for trace mode
_trace_rpc = False

# Python version to parse (read from environment, default to "3")
# Set REWRITE_PYTHON_VERSION to "2" or "2.7" to parse Python 2 code
_python_version = os.environ.get("REWRITE_PYTHON_VERSION", "3")

# Set via --recipe-install-dir; an InstallRecipes RPC for a not-yet-importable
# package pip installs it here before activating.
_recipe_install_dir: Optional[Path] = None

# Set via --child-bundle: the marketplace is scoped to exactly this distribution's recipes.
_child_bundle: Optional[str] = None

# The identity the host keys a local bundle by (its supplied path); None for a registry spec.
_attribution_name: Optional[str] = None

_facade = None


def _next_request_id() -> int:
    """Generate a unique request ID for outgoing requests."""
    global _request_id_counter
    with _request_id_lock:
        _request_id_counter += 1
        return _request_id_counter


def _issue_request(method: str, params: dict) -> Any:
    """Write a request and register its id, without waiting for the reply.

    Separating the write from the wait lets a caller keep a request in flight
    while it works; :func:`_await_response` collects it. A reply arriving for
    another registered id is stashed by that function rather than discarded.
    """
    request_id = _next_request_id()

    request = {
        'jsonrpc': '2.0',
        'id': request_id,
        'method': method,
        'params': params
    }

    if _trace_rpc:
        logger.debug(f"Sending request to Java: {json_codec.dumps(request).decode()}")

    # Send the request to Java via stdout
    write_message(request)

    _awaiting_ids.add(request_id)
    return request_id


def _await_response(request_id: Any, method: str, timeout_seconds: float = 30.0) -> Any:
    """Wait for the reply to a request :func:`_issue_request` already wrote."""
    try:
        while True:
            response = _pending_responses.pop(request_id, None)
            if response is None:
                try:
                    response = read_message_with_timeout(timeout_seconds)
                except TimeoutError as e:
                    raise RuntimeError(f"No response received for {method} request ({e})")
                if response is None:
                    raise RuntimeError(f"Host closed the stream while awaiting a response to {method}")

            # Java can call us while we are calling Java; serve it and keep waiting, as
            # the JS peer's connection does for a request arriving mid-call.
            if response.get('method') is not None:
                _serve(response)
                continue

            response_id = response.get('id')
            if response_id != request_id:
                if response_id in _awaiting_ids:
                    _pending_responses[response_id] = response
                else:
                    logger.warning(f"Discarding response for request {response_id}; "
                                   f"no call is awaiting it")
                continue

            if _trace_rpc:
                logger.debug(f"Received response from Java: {json_codec.dumps(response).decode()}")

            if 'error' in response:
                error = response['error']
                raise RuntimeError(f"RPC error from Java: {error.get('message', 'Unknown error')}")

            return response.get('result')
    finally:
        _awaiting_ids.discard(request_id)
        _pending_responses.pop(request_id, None)


def send_request(method: str, params: dict, timeout_seconds: float = 30.0) -> Any:
    """Send a JSON-RPC request to Java and wait for the response.

    This enables bidirectional communication - Python can request
    objects from Java while processing an incoming request.

    Args:
        method: The RPC method name
        params: The request parameters
        timeout_seconds: Maximum time to wait for response (default 30s)

    Returns:
        The result from the RPC response

    Raises:
        RuntimeError: If request times out or fails
    """
    return _await_response(_issue_request(method, params), method, timeout_seconds)


def _require_tree(tree: Any, source_file_type: Optional[str]) -> Any:
    """Validate that ``tree`` is a real Tree, not a generic dict fallback.

    When the receiver encounters a ``value_type`` it has no codec for, it
    falls back to returning a ``{'kind': value_type, ...}`` dict (see
    ``RpcReceiveQueue._new_obj`` / ``_do_change``). That fallback is
    appropriate for nested fragments the visitor framework never inspects
    directly, but a top-level SourceFile *must* be a Tree — otherwise the
    visitor crashes with a confusing ``AttributeError: 'dict' object has
    no attribute 'is_acceptable'``. Raise the same "No RPC codec" error
    that the ADD path raises so the failure mode is consistent regardless
    of which RPC message shape Java used.
    """
    from rewrite import Tree
    if isinstance(tree, Tree):
        return tree
    raise RuntimeError(
        f"No RPC codec registered on the Python side for '{source_file_type}'. "
        "The remote side has a codec and sent property messages that will not be consumed, "
        "causing RPC queue desynchronization."
    )


def get_object_from_java(obj_id: str, source_file_type: Optional[str] = None) -> Any:
    """Fetch an object from Java and deserialize it using PythonRpcReceiver.

    This ALWAYS sends a GetObject RPC to Java, even if we have a local copy.
    The local copy (in remote_objects) represents our understanding of what
    Java had at some point, and the GetObject response will contain any diffs
    that need to be applied to get the current state.

    This is how the RPC protocol works - each side tracks local and remote
    state, and GetObject transmits only the changes (diffs) between states.

    IMPORTANT: GetObject returns data in batches. We must keep calling GetObject
    until we receive a batch containing END_OF_OBJECT marker.
    """
    from rewrite.rpc.receive_queue import RpcReceiveQueue
    from rewrite.rpc.python_receiver import PythonRpcReceiver

    # Track whether we've received the complete object
    received_end = False
    # Id of a page asked for and not yet collected, so the peer serializes it while
    # this side turns the previous one into a tree. Only the stdio transport can
    # hold one: a client that replaces send_request writes and waits in one call,
    # with no seam to issue against, so there the pages are fetched on demand.
    pending_page = None
    can_prefetch = getattr(send_request, '_java_rpc_original', None) is None
    # True while a page is being waited for, when a failure is the peer's or the transport's.
    awaiting_page = False

    def pull_batch() -> List[Dict[str, Any]]:
        """Pull the next batch of RpcObjectData from Java.

        This is called by RpcReceiveQueue when it needs more data.
        We send GetObject requests repeatedly until END_OF_OBJECT is received.
        For large objects (>1000 items), Java sends data in multiple batches.

        IMPORTANT: We filter out END_OF_OBJECT from the returned batch to prevent
        it from being accidentally consumed during nested operations (like receive_list
        expecting positions). Java's RewriteRpc.java explicitly consumes END_OF_OBJECT
        after receive() completes (line 474), and we do the same by tracking received_end.
        """
        nonlocal received_end, pending_page, awaiting_page

        if pending_page is not None:
            page_id, pending_page = pending_page, None
            awaiting_page = True
            batch = _await_response(page_id, 'GetObject')
        elif received_end:
            return []
        else:
            awaiting_page = True
            batch = send_request('GetObject', {
                'id': obj_id,
                'sourceFileType': source_file_type
            })
        awaiting_page = False

        if not batch:
            received_end = True
            return []

        # Check if this batch contains END_OF_OBJECT (last item has state='END_OF_OBJECT')
        # The END_OF_OBJECT marker is always at the end of the final batch
        # We filter it out to prevent it from being consumed during nested operations
        if batch[-1].get('state') == 'END_OF_OBJECT':
            received_end = True
            batch = batch[:-1]  # Remove END_OF_OBJECT from the batch
        elif can_prefetch:
            # A batch ending in END_OF_OBJECT has no successor: the peer drops its
            # transfer state on that marker, so asking again would restart it.
            pending_page = _issue_request('GetObject', {
                'id': obj_id,
                'sourceFileType': source_file_type
            })

        return batch

    q = RpcReceiveQueue(remote_refs, source_file_type, pull_batch, trace=_trace_rpc)
    receiver = PythonRpcReceiver()

    # Get the "before" state - our understanding of what Java had
    # This is used to apply diffs from the GetObject response
    before = remote_objects.get(obj_id)

    # Receive and deserialize the object (applies diffs to before state)
    try:
        obj = receiver.receive(before, q)

        # After receive() completes, END_OF_OBJECT may still be pending in a
        # separate batch (happens when data items are an exact multiple of the
        # handler's batchSize). Drain it — analogous to Java's explicit
        # q.take() after receive().
        if not received_end:
            pull_batch()
        if not received_end:
            raise RuntimeError(f"Did not receive END_OF_OBJECT marker for object {obj_id}")
    except Exception:
        # Reset our tracking of the remote state so the next interaction
        # forces a full object sync (ADD) instead of a delta (CHANGE).
        remote_objects.pop(obj_id, None)
        if pending_page is not None:
            # A page was requested ahead and is still owed a reply. Collecting it
            # retires the request, so no id is left registered and at most one page
            # is ever in flight.
            try:
                _await_response(pending_page, 'GetObject')
            except Exception:
                pass
            pending_page = None
        if awaiting_page:
            # The peer failed to send it, and has dropped the refs it had assigned.
            q.roll_back_refs()
        else:
            # The failure is this side's, so the peer still counts the object and the refs it
            # sent with it as received. One without the method goes on citing those refs,
            # which is why they are dropped here only once it has dropped them too.
            try:
                if send_request('AbortGetObject', {'id': obj_id}) is True:
                    q.roll_back_refs()
            except Exception:
                pass
        raise

    if obj is not None:
        # Update our understanding of what Java has
        remote_objects[obj_id] = obj
        # Also update local_objects for consistency
        local_objects[obj_id] = obj

    return obj


def generate_id() -> str:
    """Generate a unique ID for objects."""
    return str(uuid4())


def _source_path(path: str, relative_to: Optional[str]) -> Path:
    """The path an LST carries: relative to the project root when it sits under it."""
    source_path = Path(path)
    if relative_to is not None:
        try:
            source_path = source_path.relative_to(relative_to)
        except ValueError:
            pass  # path is not under relative_to, keep absolute
    return source_path


def parse_python_file(path: str, relative_to: Optional[str] = None, ty_client=None,
                      language_level: Optional[str] = None,
                      project_language_level: Optional[str] = None,
                      check_print: bool = True) -> dict:
    """Parse a Python file and return its LST."""
    from rewrite.python._parser_visitor import read_source
    source, charset_name = read_source(path)
    return parse_python_source(source, path, relative_to, ty_client,
                               language_level=language_level,
                               project_language_level=project_language_level,
                               check_print=check_print,
                               charset_name=charset_name)


def parse_python_source(source: str, path: str = "<unknown>", relative_to: Optional[str] = None, ty_client=None,
                        language_level: Optional[str] = None,
                        project_language_level: Optional[str] = None,
                        check_print: bool = True,
                        charset_name: Optional[str] = None) -> dict:
    """Parse Python source code and return its LST.

    The parser used depends on the effective language version, resolved in
    this order (first non-empty wins):

    1. ``language_level`` — explicit per-parse override (from the RPC request).
    2. In-source signals: PEP-263-style ``# -*- python: 2 -*-`` magic comment,
       then ``#!/usr/bin/env python2`` shebang.
    3. ``project_language_level`` — project metadata (pyproject.toml /
       setup.cfg classifier or ``requires-python``); resolved once per RPC
       call by the handler.
    4. ``REWRITE_PYTHON_VERSION`` environment variable (process-wide default).

    Values starting with "2" select the parso-based Py2ParserVisitor; anything
    else uses the ast-based Python 3 parser.
    """

    effective_version = (
        language_level
        or detect_from_source(source)
        or project_language_level
        or _python_version
    )

    source_path = _source_path(path, relative_to)

    try:
        from rewrite import Markers

        if effective_version.startswith("2"):
            # Python 2: Try Python 3 ast-based parser first (handles most Python 2 code),
            # fall back to parso-based parser for Python 2-specific syntax
            from rewrite.python._parser_visitor import ParserVisitor
            try:
                source_for_ast = source[1:] if source.startswith('\ufeff') else source
                tree = ast.parse(source_for_ast, path)
                cu = ParserVisitor(source, path, ty_client).visit(tree)
            except SyntaxError:
                from rewrite.python._py2_parser_visitor import Py2ParserVisitor
                cu = Py2ParserVisitor(source, path, effective_version).parse()
        else:
            # Python 3: Use standard ast-based parser
            from rewrite.python._parser_visitor import ParserVisitor

            # Strip BOM before parsing (ParserVisitor handles it internally but ast.parse doesn't)
            source_for_ast = source[1:] if source.startswith('\ufeff') else source

            # Parse using Python AST
            tree = ast.parse(source_for_ast, path)

            # Convert to OpenRewrite LST
            cu = ParserVisitor(source, path, ty_client).visit(tree)

        cu = cu.replace(source_path=source_path, markers=Markers.EMPTY)
        if charset_name is not None:
            # what the host writes the file back in
            cu = cu.replace(charset_name=charset_name)

        if check_print:
            printed = PythonPrinter().print(cu)
            if printed != source:
                return _create_parse_error(
                    str(source_path),
                    f"{source_path} is not print idempotent. \n"
                    f"{Result.diff(source, printed, source_path)}",
                    source)

        # Store and return
        obj_id = str(cu.id)
        local_objects[obj_id] = cu
        return {
            'id': obj_id,
            'sourceFileType': 'org.openrewrite.python.tree.Py$CompilationUnit',
            'sourcePath': str(source_path)
        }
    except ImportError as e:
        logger.exception(f"Failed to import parser: {e}")
        return _create_parse_error(str(source_path), str(e), source)
    except SyntaxError as e:
        logger.error(f"Syntax error parsing {path}: {e}")
        return _create_parse_error(str(source_path), str(e), source)
    except Exception as e:
        logger.exception(f"Error parsing {path}: {e}")
        return _create_parse_error(str(source_path), str(e), source)


def _create_parse_error(path: str, message: str, source: str = '') -> dict:
    """Create a parse error result using the proper ParseError class.

    This creates a real ParseError SourceFile that can be properly serialized
    via the RPC protocol, rather than a dict that can't be handled.
    """
    from rewrite.parser import ParseError
    from rewrite.markers import Markers, ParseExceptionResult
    from rewrite import random_id

    # Create a ParseExceptionResult marker with the error info
    # We use 'PythonParser' as the parser type since we don't have a parser instance
    exception_marker = ParseExceptionResult(
        _id=random_id(),
        _parser_type='PythonParser',
        _exception_type='SyntaxError',
        _message=message
    )

    # Create the ParseError with the marker
    parse_error = ParseError(
        _id=random_id(),
        _markers=Markers(random_id(), [exception_marker]),
        _source_path=Path(path),
        _file_attributes=None,
        _charset_name='utf-8',
        _charset_bom_marked=False,
        _checksum=None,
        _text=source,
        _erroneous=None
    )

    obj_id = str(parse_error.id)
    local_objects[obj_id] = parse_error
    return {'id': obj_id, 'sourceFileType': 'org.openrewrite.tree.ParseError', 'sourcePath': path}


def _make_dirs(directory: str) -> List[str]:
    """``os.makedirs``, reporting the directories it had to create, deepest first."""
    created = []
    d = directory
    while d and not os.path.isdir(d):
        created.append(d)
        parent = os.path.dirname(d)
        if parent == d:
            break
        d = parent
    os.makedirs(directory, exist_ok=True)
    return created


# Files larger than this are recorded as Quarks rather than parsed into an AST.
# Matches the 1 MB cap in the JVM JavaScriptParser and the other RPC engines.
MAX_PARSEABLE_SIZE_BYTES = 1024 * 1024


def _create_quark(path: str, relative_to: Optional[str]) -> dict:
    """Represent a file that won't be parsed (currently: too large) as a Quark.

    No object is registered in ``local_objects``: the Java side builds the Quark
    from ``sourcePath`` locally, so no content crosses the wire.
    """
    from rewrite import random_id
    source_path = _source_path(path, relative_to)
    return {
        'id': str(random_id()),
        'sourceFileType': 'org.openrewrite.quark.Quark',
        'sourcePath': str(source_path),
    }


def _infer_project_root(inputs: list) -> Optional[str]:
    """Infer the project root from input paths.

    When relativeTo is not provided, look at the input paths to find a
    directory that contains a .venv or pyproject.toml — this is likely
    the project root that ty-types should use.
    """
    for item in inputs:
        path = None
        if isinstance(item, str):
            path = item
        elif isinstance(item, dict):
            path = item.get('sourcePath') or item.get('path')
        if path and os.path.isabs(path):
            parent = os.path.dirname(path)
            # Walk up looking for a project root marker
            for _ in range(10):
                if os.path.isdir(os.path.join(parent, '.venv')) or \
                   os.path.isfile(os.path.join(parent, 'pyproject.toml')):
                    return parent
                up = os.path.dirname(parent)
                if up == parent:
                    break
                parent = up
    return None


# The dependency environment of the most recent parse; DependencyTypes resolves
# pip coordinates against it.
_last_dependency_path: Optional[str] = None


def _require_print_equals_input(options: dict) -> bool:
    """Whether parse results must print back to their input, which they must
    unless the client says otherwise. Option maps are loosely typed across
    peers, so both the string and the bool form count."""
    value = options.get(ExecutionContext.REQUIRE_PRINT_EQUALS_INPUT)
    if isinstance(value, bool):
        return value
    if isinstance(value, str):
        return value.strip().lower() not in ('false', '0', 'no', 'off')
    return True


def handle_parse(params: dict) -> List[str]:
    """Handle a Parse RPC request."""
    import tempfile
    import shutil

    inputs = params.get('inputs', [])
    relative_to = params.get('relativeTo')
    # Where ty is rooted, and so where it finds its `ty.toml`. Separate from
    # `relative_to`: relativizing a source path against a config directory the
    # sources are not under silently leaves that path absolute.
    project_root = params.get('projectRoot')
    # Per-parse options forwarded from the client (e.g. {"languageLevel": "2.7"}).
    # Absent for older clients; absent or unknown keys are silently ignored.
    options = params.get('options') or {}
    language_level = options.get('languageLevel')
    check_print = _require_print_equals_input(options)
    # What materializing inline sources put on disk, removed once the batch is parsed so
    # a caller's own directory is left as it was found.
    created_files: List[str] = []
    created_dirs: List[str] = []
    # Path to a virtual environment with the project's dependencies installed,
    # provisioned and forwarded by the caller (the CLI build step in production;
    # a test/template helper in-repo). Points ty-types at the deps so supertypes
    # reaching into third-party packages resolve (e.g. a first-party class
    # extending pydantic.BaseModel). The handler never provisions deps itself.
    dependency_path = params.get('dependencyPath')
    if dependency_path:
        global _last_dependency_path
        _last_dependency_path = dependency_path
    results = []

    # Only roots ty: the host's other parsers keep its input paths as given when it
    # sent no `relativeTo`, so relativizing against an inferred root would desync them.
    if not project_root:
        project_root = relative_to or _infer_project_root(inputs)

    # Resolve project-level language version once per request; per-file
    # detection (shebang / magic comment) can still override this inside
    # parse_python_source. The manifests declaring it sit with the sources, which
    # `project_root` need not contain — it may hold only a ty config.
    project_language_level = detect_from_project(relative_to) if relative_to else None
    if project_language_level is None and project_root and project_root != relative_to:
        project_language_level = detect_from_project(project_root)
    ty_version = ty_python_version(language_level, project_language_level)

    # Create a ty-types client for this parse batch
    ty_client = None
    tmpdir = None
    ty_root = project_root
    try:
        from rewrite.python.ty_client import TyTypesClient
        # Point ty-types at the caller-provisioned dependency environment (if any)
        # so supertypes reaching into third-party packages resolve.
        ty_client = TyTypesClient(virtual_env=dependency_path,
                                  python_version=ty_version)
        if not ty_root:
            # A scratch root gives inline text inputs somewhere on disk that ty can see.
            tmpdir = tempfile.mkdtemp(prefix='rewrite-parse-')
            ty_root = tmpdir
        ty_client.initialize(ty_root)
    except (ImportError, RuntimeError):
        ty_client = None  # ty-types not available

    try:
        for input_item in inputs:
            # The client pairs this list to its input list by position, so every
            # input owes the batch one result — a file too broken to read included.
            path = '<unknown>'
            source = ''
            try:
                if isinstance(input_item, str):
                    path = input_item
                    result = parse_python_file(path, relative_to, ty_client,
                                               language_level=language_level,
                                               project_language_level=project_language_level,
                                               check_print=check_print)
                elif input_item.get('text') is None and input_item.get('source') is None:
                    # An input carrying no text names a file the peer reads itself.
                    named = (input_item.get('path') or input_item.get('sourcePath') or
                             input_item.get('relativePath'))
                    if named is None:
                        raise ValueError('input carries neither source text nor a path')
                    path = named
                    result = parse_python_file(path, relative_to, ty_client,
                                               language_level=language_level,
                                               project_language_level=project_language_level,
                                               check_print=check_print)
                else:
                    source = input_item.get('text')
                    if source is None:
                        source = input_item.get('source')
                    path = (input_item.get('sourcePath') or input_item.get('path') or
                            input_item.get('relativePath', '<unknown>'))
                    # ty analyses files from disk and resolves only what lies under the
                    # root it was initialized at, so materialize the source there. Passing
                    # that same root as the relativization base keeps the LST's source path
                    # equal to the caller's own.
                    base_dir = ty_root
                    if base_dir and not os.path.isabs(path):
                        disk_path = os.path.join(base_dir, path)
                        created_dirs.extend(_make_dirs(os.path.dirname(disk_path)))
                        if not os.path.exists(disk_path):
                            created_files.append(disk_path)
                        # ty must read the same bytes the LST was built from.
                        with open(disk_path, 'w', encoding='utf-8', newline='') as f:
                            f.write(source)
                        result = parse_python_source(source, disk_path, base_dir, ty_client,
                                                     language_level=language_level,
                                                     project_language_level=project_language_level,
                                                     check_print=check_print)
                    else:
                        result = parse_python_source(source, path, relative_to, ty_client,
                                                     language_level=language_level,
                                                     project_language_level=project_language_level,
                                                     check_print=check_print)
            except Exception as e:
                logger.exception(f"Error parsing {path}: {e}")
                result = _create_parse_error(str(_source_path(path, relative_to)), str(e), source)
            results.append(result['id'])
    finally:
        if ty_client is not None:
            ty_client.shutdown()
        if tmpdir is not None:
            shutil.rmtree(tmpdir, ignore_errors=True)
        for created in created_files:
            try:
                os.remove(created)
            except OSError:
                pass
        # rmdir only takes an empty directory, so one the caller had content in stays.
        for created in created_dirs:
            try:
                os.rmdir(created)
            except OSError:
                pass

    return results


# These nest anywhere in a project.
DEFAULT_PARSE_EXCLUSIONS = [
    '__pycache__', '.venv', 'venv', '.git', '.tox', '*.egg-info', '.moderne',
    'node_modules', '.pytest_cache', '.mypy_cache',
]

# Build output, which only ever sits at the project root; deeper down these are
# ordinary packages — ``src/build/`` is the PyPI ``build`` package's own layout.
ROOT_PARSE_EXCLUSIONS = ['/build', '/dist']


class _Exclusions:
    """Patterns as ``exclusions`` in ``ParseProjectOptions`` describes them."""

    def __init__(self, patterns: List[str]):
        self._names, self._paths = set(), set()
        self._name_globs, self._path_globs = [], []
        for pattern in patterns:
            anchored = '/' in pattern
            pattern = os.path.normcase(pattern.lstrip('/'))
            # A caller can list thousands of files, so a pattern without wildcards is a lookup.
            if any(c in pattern for c in '*?['):
                (self._path_globs if anchored else self._name_globs).append(pattern)
            else:
                (self._paths if anchored else self._names).add(pattern)

    def cover(self, name: str, path: str) -> bool:
        import fnmatch
        name, path = os.path.normcase(name), os.path.normcase(path)
        return (name in self._names or path in self._paths
                or any(fnmatch.fnmatch(name, glob) for glob in self._name_globs)
                or any(fnmatch.fnmatch(path, glob) for glob in self._path_globs))


def _walk_python_files(project_path: str, exclusions: List[str]) -> Iterator[str]:
    """Yield every ``.py`` path under ``project_path`` that no exclusion covers."""
    excluded = _Exclusions(exclusions + ROOT_PARSE_EXCLUSIONS)
    for root, dirs, files in os.walk(project_path):
        below = os.path.relpath(root, project_path)
        prefix = '' if below == os.curdir else below.replace(os.sep, '/') + '/'
        dirs[:] = [d for d in dirs if not excluded.cover(d, prefix + d)]

        for file in files:
            if file.endswith('.py') and not excluded.cover(file, prefix + file):
                yield os.path.join(root, file)


def handle_parse_project(params: dict) -> List[dict]:
    """Handle a ParseProject RPC request: list the project's files, each parsed only when it is
    first fetched, so a caller gets its first tree without waiting on the rest and a peer that
    evicts each tree it receives holds about one at a time."""
    project_path = params.get('projectPath', '.')
    exclusions = DEFAULT_PARSE_EXCLUSIONS + [
        excl for excl in (params.get('exclusions') or []) if excl not in DEFAULT_PARSE_EXCLUSIONS
    ]
    relative_to = params.get('relativeTo') or project_path
    # Per-request explicit override (mirror of the Parse RPC options carrier).
    options = params.get('options') or {}
    language_level = options.get('languageLevel')
    check_print = _require_print_equals_input(options)
    # Caller-provisioned dependency environment for ty-types (see handle_parse).
    dependency_path = params.get('dependencyPath')
    if dependency_path:
        global _last_dependency_path
        _last_dependency_path = dependency_path

    # Resolve project-level language version once for the whole walk; each
    # file may still override it via in-source signals inside parse_python_source.
    project_language_level = detect_from_project(project_path)
    ty_version = ty_python_version(language_level, project_language_level)

    ty_client = None
    try:
        from rewrite.python.ty_client import TyTypesClient
        # Point ty-types at the caller-provisioned dependency environment (if any)
        # so supertypes reaching into third-party packages resolve.
        ty_client = TyTypesClient(virtual_env=dependency_path,
                                  python_version=ty_version)
        ty_client.initialize(project_path)
    except (ImportError, RuntimeError):
        pass

    project = _ProjectParse(relative_to, ty_client, language_level, project_language_level, check_print)
    results = []
    try:
        for path in _walk_python_files(project_path, exclusions):
            try:
                oversize = os.path.getsize(path) > MAX_PARSEABLE_SIZE_BYTES
            except OSError:
                oversize = False  # let the parse surface the read error
            if oversize:
                results.append(_create_quark(path, relative_to))
                continue
            obj_id = str(uuid4())
            local_objects[obj_id] = _PendingParse(project, path)
            project.pending += 1
            results.append({
                'id': obj_id,
                # The parse may yet fail, but the receiver decodes the tree by the type it carries.
                'sourceFileType': 'org.openrewrite.python.tree.Py$CompilationUnit',
                'sourcePath': str(_source_path(path, relative_to)),
            })
    except BaseException:
        # The caller never learns these ids, so nothing would fetch them and end the ty session.
        for result in results:
            local_objects.pop(result['id'], None)
        project.close()
        raise
    project.close_if_done()
    return results


class _ProjectParse:
    """The settings and ty session that one ParseProject's files are parsed with."""

    def __init__(self, relative_to, ty_client, language_level, project_language_level, check_print):
        self.relative_to = relative_to
        self.ty_client = ty_client
        self.language_level = language_level
        self.project_language_level = project_language_level
        self.check_print = check_print
        self.pending = 0
        if ty_client is not None:
            _open_project_parses.add(self)

    def parse(self, path: str, obj_id: str):
        try:
            result = parse_python_file(path, self.relative_to, self.ty_client,
                                       language_level=self.language_level,
                                       project_language_level=self.project_language_level,
                                       check_print=self.check_print)
        except Exception as e:
            logger.exception(f"Error parsing {path}: {e}")
            result = _create_parse_error(str(_source_path(path, self.relative_to)), str(e))
        finally:
            self.pending -= 1
            self.close_if_done()
        return local_objects.pop(result['id']).replace(id=UUID(obj_id))

    def close_if_done(self) -> None:
        if self.pending == 0:
            self.close()

    def forget(self) -> None:
        """Account for a listed file that was evicted before anything fetched it."""
        self.pending -= 1
        self.close_if_done()

    def close(self) -> None:
        _open_project_parses.discard(self)
        if self.ty_client is not None:
            self.ty_client.shutdown()
            self.ty_client = None


class _PendingParse:
    """A file ParseProject listed, parsed when its tree is first fetched."""

    __slots__ = ('project', 'path')

    def __init__(self, project: _ProjectParse, path: str):
        self.project = project
        self.path = path


# Reset closes the ty sessions of callers that stopped taking files.
_open_project_parses: Set[_ProjectParse] = set()


def resolve_local_object(obj_id: str) -> Any:
    """The object this side holds under ``obj_id``, parsing it first when ParseProject listed it."""
    obj = local_objects.get(obj_id)
    if isinstance(obj, _PendingParse):
        obj = local_objects[obj_id] = obj.project.parse(obj.path, obj_id)
    return obj


def _richness(cls) -> int:
    """A classLiteral's completeness, used to keep the fullest of several
    same-FQN descriptors ty may emit for one class. Supertypes, interfaces, and
    type parameters count too, so a supertype-rich descriptor isn't dropped for
    a method-rich one.
    """
    n = (len(getattr(cls, '_methods', None) or [])
         + len(getattr(cls, '_members', None) or [])
         + len(getattr(cls, '_interfaces', None) or [])
         + len(getattr(cls, '_type_parameters', None) or []))
    if getattr(cls, '_supertype', None) is not None:
        n += 1
    return n


def _artifact_files(path: Path) -> List[str]:
    """The package's own .py/.pyi sources, with each stub (.pyi) ordered ahead of
    its runtime sibling (.py)."""
    files = [f for f in path.rglob('*') if f.suffix in ('.py', '.pyi')]
    files.sort(key=lambda f: (str(f.with_suffix('')), f.suffix != '.pyi'))
    return [str(f) for f in files]


def _site_packages(virtual_env):
    """The venv's site-packages dir (Unix ``lib/pythonX.Y/site-packages`` or Windows ``Lib``)."""
    if not virtual_env:
        return None
    venv = Path(virtual_env)
    lib = venv / "lib"
    if lib.is_dir():
        for p in sorted(lib.glob("python*")):
            sp = p / "site-packages"
            if sp.is_dir():
                return str(sp)
    win = venv / "Lib" / "site-packages"
    return str(win) if win.is_dir() else None


def _module_name(fp: str, root: str) -> str:
    """The dotted module of ``fp`` relative to ``root`` (site-packages): e.g.
    ``google/cloud/storage/client.py`` -> ``google.cloud.storage.client`` (``__init__`` dropped)."""
    try:
        rel = Path(fp).resolve().relative_to(Path(root).resolve())
    except ValueError:
        return Path(fp).stem
    parts = list(rel.with_suffix('').parts)
    if parts and parts[-1] == '__init__':
        parts = parts[:-1]
    return '.'.join(parts)


def _module_class_literals(mapping, client, module: str):
    """The classLiterals of ``module`` a file's mapping sees: those its own response
    carried, then those earlier files' responses did, in the order ty sent them.
    Looked up by module rather than scanning the session's whole table per file."""
    own = mapping._type_registry
    for tid, descriptor in own.items():
        if descriptor.get('kind') == 'classLiteral' and (descriptor.get('moduleName') or '') == module:
            yield tid, descriptor
    for tid in getattr(client, 'session_classes_by_module', {}).get(module, ()):
        if tid not in own:
            yield tid, client.session_types[tid]


def _enumerate_artifact(artifact: str, root: str, client, by_fqn: Dict[str, Any],
                        processed_ids: Set[int]) -> None:
    """Collect the complete JavaType.Class for every class one package defines,
    plus a synthetic per-module class carrying its module-level functions and
    constants (see ``PythonTypeMapping.module_type``).

    Per-file attribution includes referenced classes in its registry. Filter
    by defining module so the listed definitions reflect the selected sources.

    ``processed_ids`` holds ty's session-stable type ids already enumerated. ty
    deduplicates descriptors across a session and back-fills them into later
    files' registries, so without this a class defined early is re-mapped once
    per subsequent file — O(files x classes) work ``by_fqn`` only ever discarded.
    Reset it per ty session (ids restart) but share it across the session's files.
    """
    from rewrite.python.type_mapping import PythonTypeMapping
    from rewrite.java import JavaType

    path = Path(artifact)
    if path.is_dir():
        files = _artifact_files(path)
    elif path.suffix in ('.py', '.pyi'):
        files = [str(path)]
    else:
        return

    for fp in files:
        own_module = _module_name(fp, root)
        # ty resolves a module with a stub to the stub, so the runtime file's
        # classes are ones no consumer can reference.
        if fp.endswith('.py') and os.path.exists(fp + 'i'):
            continue
        # A distribution's own test suite is no API of it, and inferring its test
        # bodies is most of what some packages cost: numpy's took 54 of 56 seconds.
        if 'tests' in own_module.split('.'):
            continue
        try:
            # Line endings as ty reads them: translated, every line of a CRLF file would put
            # the module-level bindings below one byte further from ty's nodes.
            with open(fp, 'r', encoding='utf-8', newline='') as fh:
                source = fh.read()
        except (OSError, UnicodeDecodeError):
            # A file in another encoding costs its own types, not the package's.
            continue
        try:
            mapping = PythonTypeMapping(source, file_path=fp, ty_client=client)
        except Exception:
            logger.warning("ExportedTypes: type mapping failed for %s", fp, exc_info=True)
            continue
        # A non-empty file with no node index means ty returned nothing for it
        # (its 30s timeout, or an error) — surface it per-file rather than only
        # in the final aggregate count.
        if source.strip() and not mapping._node_index:
            logger.warning("ExportedTypes: ty returned no types for %s", fp)
            continue
        # Keep only classes defined in this file's own module — precise per-file scoping so ty's
        # cross-file back-fill (which surfaces referenced types too) can't leak a sibling class,
        # and a dist sharing a namespace-package dir contributes only its own types.
        for tid, descriptor in _module_class_literals(mapping, client, own_module):
            if tid in processed_ids:
                continue
            processed_ids.add(tid)
            try:
                java_type = mapping._descriptor_to_java_type(descriptor)
            except Exception:
                continue
            if not isinstance(java_type, JavaType.Class):
                continue
            fqn = java_type.fully_qualified_name
            if not fqn:
                continue
            existing = by_fqn.get(fqn)
            if existing is None or _richness(java_type) > _richness(existing):
                by_fqn[fqn] = java_type
        # One module type per module FQN: the first file defines it, which the
        # stub-first file ordering makes the .pyi when one exists.
        if own_module not in by_fqn:
            module_type = mapping.module_type(own_module)
            if module_type is not None:
                by_fqn[own_module] = module_type


# DependencyTypes pages its (potentially hundreds-of-MB) response: the full list is
# built once and handed back in _DEPENDENCY_TYPES_BATCH_SIZE slices across the client's
# repeated identical requests. 1000 matches the Java/JS RewriteRpc default.
_DEPENDENCY_TYPES_BATCH_SIZE = 1000
_dependency_types_pending: Dict[tuple, List[dict]] = {}


def _typeshed_stdlib_dir() -> Path:
    """The typeshed ``stdlib`` dir named by REWRITE_PYTHON_TYPESHED, which may point
    at the checkout root or at stdlib itself (verified by its ``VERSIONS`` file)."""
    env = os.environ.get('REWRITE_PYTHON_TYPESHED')
    if not env:
        raise ValueError("REWRITE_PYTHON_TYPESHED is not set; cannot resolve standard-library modules")
    # ty canonicalizes paths internally; a symlinked root would break own-module attribution.
    root = Path(env).resolve()
    if (root / 'stdlib' / 'VERSIONS').is_file():
        return root / 'stdlib'
    if root.name == 'stdlib' and (root / 'VERSIONS').is_file():
        return root
    raise ValueError(f"no typeshed stdlib/VERSIONS under {env}")


def _write_stdlib_ty_config(stdlib: Path, python_version: Optional[str]) -> str:
    """Throwaway ty.toml dir pointing ty's typeshed at the checkout so it resolves as the
    stdlib and names modules os, not stdlib.os — matching the parser's stdlib attribution."""
    version = requested_python_version(python_version) \
              or '%d.%d' % (sys.version_info.major, sys.version_info.minor)
    ty_config_dir = tempfile.mkdtemp(prefix='ty-stdlib-')
    with open(os.path.join(ty_config_dir, 'ty.toml'), 'w') as f:
        f.write('[environment]\ntypeshed = "%s"\npython-version = "%s"\n'
                % (str(stdlib.parent), version))
    return ty_config_dir


def _write_site_packages_ty_config(site_packages: str, search_paths: Sequence[str] = ()) -> str:
    """Throwaway ty.toml dir making ``site_packages`` ty's first-party root. Rooted at the dir
    itself, ty takes a ``pyproject.toml`` or ``ty.toml`` above it (``proj/.venv/lib/...``) as
    the project and types none of the distribution's classes. ``search_paths`` become ty's
    ``extra-paths``, which it searches ahead of the first-party root."""
    ty_config_dir = tempfile.mkdtemp(prefix='ty-site-packages-')
    # TOML forbids the surrogate-pair escapes ensure_ascii writes for characters outside the BMP.
    with open(os.path.join(ty_config_dir, 'ty.toml'), 'w', encoding='utf-8') as f:
        f.write('[environment]\nroot = [%s]\n' % json.dumps(site_packages, ensure_ascii=False))
        if search_paths:
            f.write('extra-paths = %s\n' % json.dumps(list(search_paths), ensure_ascii=False))
    return ty_config_dir


def _dist_info_dir(site_packages: Path, name: str, version: str) -> Path:
    """The coordinate's dist-info dir: the exact ``<name>-<version>.dist-info``, else
    any whose dist name part normalizes to the requested name."""
    exact = site_packages / f"{name}-{version}.dist-info"
    if exact.is_dir():
        return exact
    target = _normalize_package_name(name)
    for cand in site_packages.glob('*.dist-info'):
        dist_name = cand.name[:-len('.dist-info')].rpartition('-')[0]
        if dist_name and _normalize_package_name(dist_name) == target:
            return cand
    raise ValueError(f"{name}=={version} is not installed in the dependency environment")


def _strip_data_scheme(record_path: str) -> str:
    """Some installers leave RECORD entries as ``<dist>.data/purelib/<path>`` (or ``platlib``)
    while installing the files at ``<path>`` in site-packages (libclang, tritonclient)."""
    head, sep, rest = record_path.partition('/')
    if sep and head.endswith('.data'):
        scheme, sep, tail = rest.partition('/')
        if sep and scheme in ('purelib', 'platlib'):
            return tail
    return record_path


def _resolve_dist_artifacts(name: str, version: str, site_packages: Path) -> List[str]:
    """The dist's own .py/.pyi files from its RECORD. A RECORD-less dist falls back to its
    import package dir(s). An entry is kept when its path lies under site-packages, whatever a
    symlink there points to, since a Bazel sandbox links every file in from outside."""
    dist_info = _dist_info_dir(site_packages, name, version)
    sp = Path(os.path.normpath(site_packages))
    record = dist_info / 'RECORD'
    if record.is_file():
        try:
            with open(record, newline='', encoding='utf-8') as fh:
                own = []
                for row in csv.reader(fh):
                    if not row or not row[0].endswith(('.py', '.pyi')):
                        continue
                    for candidate in (_strip_data_scheme(row[0]), row[0]):
                        p = Path(os.path.normpath(sp / candidate))
                        if p.is_file() and p.is_relative_to(sp):
                            own.append(p)
                            break
                # Stubs ahead of runtime siblings, matching _artifact_files ordering.
                own.sort(key=lambda f: (str(f.with_suffix('')), f.suffix != '.pyi'))
                if own:
                    return [str(f) for f in own]
        except OSError:
            pass
    try:
        tops = [t.strip() for t in (dist_info / 'top_level.txt').read_text(encoding='utf-8').splitlines()
                if t.strip()]
    except OSError:
        tops = []
    own = []
    for top in tops or [_normalize_package_name(name)]:
        if (site_packages / top).is_dir():
            own.append(str(site_packages / top))
        elif (site_packages / f"{top}.py").is_file():
            own.append(str(site_packages / f"{top}.py"))
    return own


def _enumerate_library_api(artifacts: List[str], root: str, client) -> Dict[str, Any]:
    from rewrite.java import JavaType
    from rewrite.python.type_mapping import PythonTypeMapping

    # Keep RECORD files as individual roots so a shared namespace stays scoped to the wheel.
    files = []
    for artifact in artifacts:
        path = Path(artifact)
        files.extend(_artifact_files(path) if path.is_dir() else [artifact])
    roots = []
    sources = {}
    for fp in files:
        if not os.path.isfile(fp) or (fp.endswith('.py') and os.path.isfile(fp + 'i')):
            continue
        module = _module_name(fp, root)
        if 'tests' in module.split('.'):
            continue
        roots.append(fp)
        package, sep, rest = module.partition('.')
        sources[package.removesuffix('-stubs') + sep + rest] = Path(fp)
    if not roots:
        return {}

    api = client.get_library_api(roots)
    if api is None:
        raise RuntimeError("ty-types did not return the dependency's library API")
    mapping = PythonTypeMapping.from_type_registry(api['types'])
    by_fqn: Dict[str, Any] = {}
    for tid, descriptor in mapping._type_registry.items():
        if descriptor.get('kind') != 'classLiteral':
            continue
        java_type = mapping._resolve_type(tid)
        if not isinstance(java_type, JavaType.Class):
            continue
        fqn = java_type.fully_qualified_name
        existing = by_fqn.get(fqn)
        if fqn and (existing is None or _richness(java_type) > _richness(existing)):
            by_fqn[fqn] = java_type

    for module_type in mapping.library_module_types(api['modules'], sources):
        by_fqn.setdefault(module_type.fully_qualified_name, module_type)
    return by_fqn


def _build_exported_types_data(own_artifacts: List[str], root: str, virtual_env: Optional[str],
                               stdlib: Optional[Path],
                               python_version: Optional[str] = None,
                               search_paths: Sequence[str] = ()) -> List[dict]:
    """Enumerate the public types ``own_artifacts`` define into the full ref-deduplicated
    RpcObjectData list terminated by END_OF_OBJECT (see ``handle_dependency_types``).
    ``root`` anchors module names: the typeshed stdlib dir, or the venv's site-packages
    so dotted paths resolve fully (e.g. google.cloud.storage for a namespace package).
    ``python_version`` picks the stdlib surface ty types against. ``search_paths`` resolve
    imports when there is no environment."""
    import shutil
    from rewrite.python.ty_client import TyTypesClient
    from rewrite.rpc.send_queue import RpcSendQueue, RpcObjectState
    from rewrite.rpc.python_sender import PythonRpcSender

    ty_config_dir = None
    if stdlib is not None:
        ty_config_dir = _write_stdlib_ty_config(stdlib, python_version)
    elif virtual_env is None:
        # With no environment, root is a search path only as ty's first-party root.
        ty_config_dir = _write_site_packages_ty_config(root, search_paths)
    ty_project_root = ty_config_dir or root

    by_fqn: Dict[str, Any] = {}
    if root and os.path.isdir(root):
        client = None
        try:
            try:
                # The stdlib ty.toml already pins the version, and a project config outranks the
                # client's user-level one, so passing it there only adds a retry that cannot help.
                client = TyTypesClient(virtual_env=virtual_env,
                                       python_version=python_version if stdlib is None else None)
                client.initialize(ty_project_root)
            except (ImportError, RuntimeError):
                client = None
            if client is not None and client.is_available:
                if stdlib is None:
                    by_fqn = _enumerate_library_api(own_artifacts, root, client)
                else:
                    processed_ids: Set[int] = set()
                    for artifact in own_artifacts:
                        _enumerate_artifact(artifact, root, client, by_fqn, processed_ids)
        finally:
            if client is not None:
                client.shutdown()
            if ty_config_dir is not None:
                shutil.rmtree(ty_config_dir, ignore_errors=True)

    types = list(by_fqn.values())
    logger.info(f"ExportedTypes: {len(own_artifacts)} own artifacts -> {len(types)} types")

    q = RpcSendQueue('org.openrewrite.java.tree.JavaType$Class')
    sender = PythonRpcSender()
    # FQN strings first, so the caller can tell the types this package defines from references up front.
    q.send_list(list(by_fqn.keys()), None, lambda s: s, None, as_ref=False)
    q.send_list(types, None, sender._type_signature,
                lambda t: sender._visit_type(t, q), as_ref=True)
    q.put({'state': RpcObjectState.END_OF_OBJECT})
    return q.q


def handle_dependency_types(params: dict) -> List[dict]:
    """Handle a DependencyTypes request: enumerate the public types of one dependency, named by
    its pip coordinate (a null version names a standard-library module), streamed back terminated
    by END_OF_OBJECT. Built once, returned in ``_DEPENDENCY_TYPES_BATCH_SIZE`` slices across the
    client's repeated pulls. An optional ``pythonVersion`` ("3.12") picks the stdlib stub surface
    for a stdlib module or a ``path`` request. An optional ``path`` is a site-packages-shaped
    directory holding the distribution. Its optional ``searchPaths`` are the directories its
    imports resolve in, such as the site-packages of its own dependencies. Without ``path``, the
    last parse's dependency environment supplies the distribution, its imports and, through its
    interpreter, the version.
    """
    name = params.get('name')
    version = params.get('version')
    path = params.get('path')
    search_paths = tuple(str(Path(p).resolve()) for p in params.get('searchPaths') or ())
    if search_paths and not path:
        raise ValueError("DependencyTypes takes searchPaths only together with a path")
    if path:
        # A symlinked root yields no types, as _typeshed_stdlib_dir notes for its own root.
        path = str(Path(path).resolve())
    # Stdlib stubs are version-conditioned; a malformed value falls back to the interpreter minor.
    python_version = requested_python_version(params.get('pythonVersion'))
    if not name:
        raise ValueError("DependencyTypes requires a dependency name")

    key = (name, version, python_version, path, search_paths)
    data = _dependency_types_pending.get(key)
    if data is None:
        if version is None:
            stdlib = _typeshed_stdlib_dir()
            artifact = stdlib / name
            if not artifact.is_dir():
                artifact = stdlib / f"{name}.pyi"
                if not artifact.is_file():
                    raise ValueError(f"standard-library module {name!r} not found in typeshed at {stdlib}")
            data = _build_exported_types_data([str(artifact)], str(stdlib), None, stdlib,
                                              python_version=python_version)
        elif path:
            own_artifacts = _resolve_dist_artifacts(name, version, Path(path))
            data = _build_exported_types_data(own_artifacts, path, None, None,
                                              python_version=python_version,
                                              search_paths=search_paths)
        else:
            dependency_path = _last_dependency_path or os.environ.get('VIRTUAL_ENV')
            if not dependency_path:
                raise ValueError("no dependency environment: parse with dependencyPath or set VIRTUAL_ENV")
            dependency_path = str(Path(dependency_path).resolve())
            site_packages = _site_packages(dependency_path)
            if site_packages is None:
                raise ValueError(f"no site-packages under {dependency_path}")
            own_artifacts = _resolve_dist_artifacts(name, version, Path(site_packages))
            data = _build_exported_types_data(own_artifacts, site_packages, dependency_path, None)
        _dependency_types_pending[key] = data

    batch = data[:_DEPENDENCY_TYPES_BATCH_SIZE]
    del data[:_DEPENDENCY_TYPES_BATCH_SIZE]
    if not data:
        del _dependency_types_pending[key]
    return batch


def handle_get_object(params: dict) -> List[dict]:
    """Handle a GetObject RPC request.

    This serializes an object for RPC transfer as RpcObjectData[].
    Returns list of RpcObjectData objects that Java can deserialize.

    After sending, we update remote_objects to track that the remote (Java)
    now has this version of the object. This is essential for the diff-based
    RPC protocol to work correctly.
    """
    obj_id = params.get('id')
    source_file_type = params.get('sourceFileType')
    if obj_id is None:
        return [{'state': 'DELETE'}, {'state': 'END_OF_OBJECT'}]
    obj = resolve_local_object(obj_id)
    logger.debug(f"handle_get_object: id={obj_id}, type={type(obj).__name__ if obj else 'None'}")

    if obj is None:
        return [
            {'state': 'DELETE'},
            {'state': 'END_OF_OBJECT'}
        ]

    from rewrite.rpc.send_queue import RpcSendQueue

    # Get the "before" state - what we previously sent to Java
    before = remote_objects.get(obj_id)

    saved_refs = local_refs.snapshot()
    _last_sent[:] = [obj_id, saved_refs]
    q = RpcSendQueue(source_file_type, local_refs)
    try:
        result = q.generate(obj, before)
    except BaseException as e:
        # Java receives nothing of this exchange, so refs assigned during it name
        # objects it never got; citing them later would fail on its side.
        local_refs.rollback_to(saved_refs)
        remote_objects.pop(obj_id, None)
        source_path = getattr(obj, 'source_path', None)
        logger.error(f"Error serializing object {obj_id} (type={type(obj).__name__}, path={source_path}): {e}")
        raise

    # Update remote_objects to track that Java now has this version
    remote_objects[obj_id] = obj

    return result


def handle_abort_get_object(params: dict) -> bool:
    """Handle an AbortGetObject RPC request: undo the transfer of an object that its receiver
    failed to take. Forgetting that the peer holds it, and the refs assigned while sending it,
    has both next go out whole instead of as a delta or a bare ref the peer cannot resolve.
    """
    obj_id = params.get('id')
    if obj_id is None:
        return True
    remote_objects.pop(obj_id, None)
    if _last_sent and _last_sent[0] == obj_id:
        local_refs.rollback_to(_last_sent[1])
    else:
        # Not the latest transfer, so which refs it assigned is no longer known.
        local_refs.clear()
    return True


def _serialize_object_fallback(obj: Any) -> List[dict]:
    """Fallback serialization when sender is not available."""
    # For now, just return basic structure
    # This won't work for full LST transfer but is useful for debugging
    result = []

    if hasattr(obj, 'id'):
        result.append({'state': 'CHANGE', 'value': str(obj.id)})
    else:
        result.append({'state': 'NO_CHANGE'})

    result.append({'state': 'END_OF_OBJECT'})
    return result


def handle_get_languages(params: dict) -> List[str]:
    """Handle a GetLanguages RPC request."""
    return ['org.openrewrite.python.tree.Py$CompilationUnit']


def handle_print(params: dict) -> str:
    """Handle a Print RPC request.

    Fetches the tree from Java to ensure we have the latest version,
    including any modifications made by recipes. Java's GetObject handler
    runs on a separate thread (ForkJoinPool), so bidirectional RPC works.
    """
    # Java sends 'treeId', but also accept 'id' for compatibility
    obj_id = params.get('treeId') or params.get('id')
    source_file_type = params.get('sourceFileType')

    logger.debug(f"handle_print: treeId={obj_id}, sourceFileType={source_file_type}")

    if obj_id is None:
        logger.warning("No treeId or id provided")
        return ""

    # Fetch the object from Java to get the latest version (including recipe modifications)
    obj = get_object_from_java(obj_id, source_file_type)

    if obj is None:
        logger.warning(f"Object {obj_id} not found")
        return ""

    from rewrite.java import J
    if isinstance(obj, J):
        # Honor the requested marker printer: FENCED emits the {{uuid}} fences the diff
        # reader expects; SANITIZED strips markers; DEFAULT/unknown use default rendering.
        name = params.get('markerPrinter')
        from rewrite.python.printer import PythonPrinter, PrintOutputCapture
        from rewrite.tree import PrintOutputCapture as CorePrintOutputCapture
        marker_printer = {
            'FENCED': CorePrintOutputCapture.MarkerPrinter.FENCED,
            'SANITIZED': CorePrintOutputCapture.MarkerPrinter.SANITIZED,
            'SEARCH_MARKERS_ONLY': CorePrintOutputCapture.MarkerPrinter.SEARCH_MARKERS_ONLY,
        }.get(name)
        # A FENCED typo would otherwise silently fall back to /*~~>*/ and corrupt the diff.
        if marker_printer is None and name not in (None, 'DEFAULT'):
            logger.warning(f"Unknown markerPrinter '{name}'; using default rendering")
        # The ancestors of a subtree decide some of its syntax, such as `=` over `:=`.
        cursor_ids = params.get('cursor')
        cursor = _build_cursor(cursor_ids, source_file_type) if cursor_ids else None
        return PythonPrinter().print(obj, PrintOutputCapture(marker_printer), cursor)

    # Fallback: return stored source if available
    if hasattr(obj, 'source'):
        return obj.source
    if isinstance(obj, dict) and 'source' in obj:
        return obj['source']
    return ""


def handle_reset(params: dict) -> bool:
    """Handle a Reset RPC request - clears all cached state."""
    global local_objects, remote_objects, remote_refs
    for project in list(_open_project_parses):
        project.close()
    local_objects.clear()
    remote_objects.clear()
    remote_refs.clear()
    _prepared_recipes.clear()
    _delegating_recipes.clear()
    _prepared_unwrapped_editors.clear()
    _prepared_unwrapped_scanners.clear()
    _prepared_edit_preconditions.clear()
    _execution_contexts.clear()
    _local_object_ids.clear()
    _recipe_accumulators.clear()
    _recipe_phases.clear()
    _ref_checkpoints.clear()
    _local_ref_checkpoints.clear()
    local_refs.clear()
    _last_sent.clear()
    _hub_tree.clear()
    _hub_served.clear()
    _hub_send_refs.clear()
    _hub_recv_refs.clear()
    _hub_send_checkpoint.clear()
    _hub_recv_checkpoint.clear()
    _hub_last_served.clear()
    _hub_deleted.clear()
    # A half-drained page would resume mid-list for a host that expects to start over.
    _dependency_types_pending.clear()

    logger.info("Reset: cleared all cached state")
    return True


def handle_evict(params: dict) -> bool:
    """Handle an Evict RPC notification - drop one source file's tree and roll back the
    refs it introduced, bounding memory to roughly one source file at a time. Recipe,
    accumulator, and execution-context state (keyed separately) is left intact.

    Both directions roll back together, matching RewriteRpc.evict: Java drops this file's
    refs from both of its maps, so any kept here would name ids it no longer holds.
    """
    obj_id = params.get('id')
    if obj_id is None:
        return True
    if isinstance(evicted := local_objects.pop(obj_id, None), _PendingParse):
        evicted.project.forget()
    remote_objects.pop(obj_id, None)
    checkpoint = _ref_checkpoints.pop(obj_id, None)
    if checkpoint is not None:
        for ref_id in [k for k in remote_refs if k > checkpoint]:
            del remote_refs[ref_id]
    local_checkpoint = _local_ref_checkpoints.pop(obj_id, None)
    if local_checkpoint is not None:
        local_refs.rollback_to(local_checkpoint)
    return True


# Global marketplace instance (lazily initialized)
_marketplace = None

# Tracks which distribution's entry point activated which recipes. Used by
# handle_install_recipes to scope its response to the requested distribution
# and by handle_get_marketplace to filter the singleton marketplace down to
# a single package.
_attribution = RecipeAttribution()


def _get_marketplace():
    """Get or create the global marketplace instance.

    Discovery populates ``_attribution`` so each recipe is attributed to the
    distribution whose entry point activated it. Without that attribution, a
    later GetMarketplace or InstallRecipes for package X would incorrectly
    return every recipe in the singleton, including the built-in
    ``org.openrewrite.python.*`` recipes activated by the ``openrewrite``
    distribution itself.
    """
    global _marketplace
    if _marketplace is None:
        from rewrite.marketplace import RecipeMarketplace
        marketplace = RecipeMarketplace()

        if _child_bundle:
            from rewrite.discovery import discover_root_recipes
            discover_root_recipes(_child_bundle, marketplace=marketplace, attribution=_attribution,
                                  attribution_name=_attribution_name)
        elif not _facade_mode():
            # A facade's is scoped the same way, to the bundles activate_bundle_in_process
            # installs into it. Ambient discovery belongs to a plain server.
            from rewrite.discovery import discover_recipes, recipe_name_set
            from rewrite import activate

            discover_recipes(marketplace=marketplace, attribution=_attribution)

            before = recipe_name_set(marketplace)
            activate(marketplace)
            _attribution.record("openrewrite", recipe_name_set(marketplace) - before)

        _marketplace = marketplace

    return _marketplace


def _is_package_installed(package_name: str, version: Optional[str]) -> bool:
    try:
        import importlib.metadata
        installed = importlib.metadata.version(package_name)
    except Exception:
        return False
    return version is None or installed == version


def _pip_install_recipe_package(package_name: str, version: Optional[str], target_dir: Path) -> None:
    import importlib
    import subprocess

    target_dir.mkdir(parents=True, exist_ok=True)
    # Accept a full PEP 440 specifier (">=1.0", "~=1.4", "==1.0", …). A bare
    # version (no comparator) defaults to an exact "==" match.
    if version:
        spec = f"{package_name}{version}" if version[0] in "=<>!~" else f"{package_name}=={version}"
    else:
        spec = package_name
    # --upgrade is required: `pip install --target` refuses to replace an
    # already-populated package directory without it, otherwise leaving stale
    # files from a previously-installed version. The caller only reaches here
    # for a version not already present (see handle_install_recipes), so this
    # is the version-change path that must overwrite cleanly.
    cmd = [sys.executable, "-m", "pip", "install", "--upgrade", "--target", str(target_dir), spec]
    logger.info(f"pip install: {' '.join(cmd)}")
    result = subprocess.run(cmd, capture_output=True, text=True)
    if result.returncode != 0:
        raise RuntimeError(
            f"pip install failed for {spec} (target={target_dir}):\n{result.stderr}"
        )

    target_str = str(target_dir.resolve())
    if target_str not in sys.path:
        sys.path.insert(0, target_str)
    importlib.invalidate_caches()


def _pip_install_local_path(local_path: Path, target_dir: Path) -> None:
    import importlib
    import subprocess

    target_dir.mkdir(parents=True, exist_ok=True)
    # Local recipe sources are mutable, so --force-reinstall picks up changed
    # content even when the version is unchanged, and --upgrade lets pip replace
    # the existing files under --target (which it otherwise refuses to do).
    # `pip install <path>` also resolves and installs the local package's
    # dependencies — a Python source dir, unlike a packaged npm/NuGet artifact,
    # does not carry its dependencies alongside it.
    cmd = [
        sys.executable, "-m", "pip", "install",
        "--force-reinstall", "--upgrade",
        "--target", str(target_dir), str(local_path),
    ]
    logger.info(f"pip install: {' '.join(cmd)}")
    result = subprocess.run(cmd, capture_output=True, text=True)
    if result.returncode != 0:
        raise RuntimeError(
            f"pip install failed for {local_path} (target={target_dir}):\n{result.stderr}"
        )

    target_str = str(target_dir.resolve())
    if target_str not in sys.path:
        sys.path.insert(0, target_str)
    importlib.invalidate_caches()


def handle_install_recipes(params: dict) -> dict:
    """Handle an InstallRecipes RPC request.

    Activates a recipe package in the marketplace. When `--recipe-install-dir`
    is configured, the package is pip-installed into that directory before
    activation — a named spec that isn't already installed, or a local path
    together with its dependencies; otherwise the package must have been
    installed by the caller.

    Args:
        params: Dict containing either:
            - 'recipes': str - A local file path (installed into the recipe-install
              dir, with its dependencies, when one is configured)
            - 'recipes': {'packageName': str, 'version': str|None} - A package spec
            - 'venv': str - Only in facade mode, a prebuilt venv to run a local path's bundle on

    Returns:
        Dict with:
            - 'recipesInstalled': count of recipes added to the marketplace by
              this call (zero on idempotent reinstalls).
            - 'version': resolved version (if known).
            - 'recipes': cumulative list of {descriptor, categoryPaths} rows
              for recipes attributed to this distribution. Stable across
              reinstalls; this is what the caller binds to its bundle.
    """
    import importlib
    import importlib.util
    from rewrite.discovery import recipe_name_set

    marketplace = _get_marketplace()

    recipes = params.get('recipes')
    installed_version = None
    package_name: Optional[str] = None
    recipes_added = 0

    if params.get('venv'):
        raise ValueError("Attaching a prebuilt venv needs facade mode (--recipe-install-dir)")

    if isinstance(recipes, str):
        # Local file path. When a recipe-install dir is configured, install the
        # local package (and its dependencies) into it before activating — a
        # Python source dir doesn't carry its deps, so a direct import would fail
        # for any recipe with third-party dependencies. Without an install dir,
        # the package must have been provisioned by the caller.
        local_path = Path(recipes)
        if _recipe_install_dir is not None:
            logger.info(f"Installing recipes from local path: {recipes}")
            _pip_install_local_path(local_path, _recipe_install_dir)
        else:
            logger.info(f"Activating recipes from local path: {recipes}")

        # Attribution is the supplied path, not the distribution name — the identity the host
        # keys a local bundle by.
        package_name = _find_package_name(local_path)
        if package_name:
            before = recipe_name_set(marketplace)
            _import_and_activate_package(package_name, marketplace, local_path)
            added = recipe_name_set(marketplace) - before
            _attribution.record(recipes, added)
            recipes_added = len(added)

    elif isinstance(recipes, dict):
        package_name = recipes.get('packageName')
        version = recipes.get('version')

        if not package_name:
            raise ValueError("Package name is required")

        if _recipe_install_dir is not None and not _is_package_installed(package_name, version):
            _pip_install_recipe_package(package_name, version, _recipe_install_dir)

        logger.info(f"Activating recipes package: {package_name}")

        try:
            import importlib.metadata
            installed_version = importlib.metadata.version(package_name)
        except Exception:
            pass

        before = recipe_name_set(marketplace)
        _import_and_activate_package(package_name, marketplace)
        added = recipe_name_set(marketplace) - before
        _attribution.record(package_name, added)
        recipes_added = len(added)
    else:
        raise ValueError(f"Invalid recipes parameter: {recipes}")

    logger.info(f"InstallRecipes: {recipes_added} new for {package_name}")
    return {
        'recipesInstalled': recipes_added,
        'version': installed_version,
    }


def _add_source_to_path(local_path: Path) -> None:
    """Add the package source directory to sys.path so it can be imported.

    Reads [tool.setuptools.packages.find] 'where' from pyproject.toml to
    determine the source directory. Falls back to adding the local_path itself.
    """
    import sys
    if sys.version_info >= (3, 11):
        import tomllib
    else:
        try:
            import tomli as tomllib  # type: ignore[import-not-found]
        except ModuleNotFoundError:
            src_dir = str(local_path)
            if src_dir not in sys.path:
                sys.path.insert(0, src_dir)
            return

    source_dir = local_path
    pyproject_path = local_path / 'pyproject.toml'
    if pyproject_path.exists():
        try:
            with open(pyproject_path, 'rb') as f:
                data = tomllib.load(f)
                where = (data.get('tool', {}).get('setuptools', {})
                         .get('packages', {}).get('find', {}).get('where'))
                if where and isinstance(where, list) and len(where) > 0:
                    source_dir = local_path / where[0]
        except Exception as e:
            logger.warning(f"Failed to read source layout from pyproject.toml: {e}")

    src_str = str(source_dir)
    if src_str not in sys.path:
        logger.info(f"Adding to sys.path: {src_str}")
        sys.path.insert(0, src_str)


def _find_package_name(local_path: Path) -> Optional[str]:
    """Find the package name from a local path."""
    from rewrite.discovery import distribution_name_from_source
    return distribution_name_from_source(local_path)


def _import_and_activate_package(package_name: str, marketplace, local_path: Optional[Path] = None):
    """Import a package and call its activate function using entry points.

    Uses importlib.metadata to discover entry points registered under
    the 'openrewrite.recipes' group and calls their activate functions.
    Since matching package names to entry points is unreliable (hyphens vs
    underscores, different naming conventions), we activate ALL entry points
    but the marketplace handles deduplication.

    If entry points aren't found (e.g., package not pip-installed) and a
    local_path is provided, the source directory is added to sys.path
    as a fallback so the module can be imported directly.

    Activation goes into a marketplace of its own, merged into ``marketplace`` only once every
    entry point has succeeded, so a failed install leaves none of its recipes behind.
    """
    from importlib.metadata import entry_points
    from rewrite.marketplace import RecipeMarketplace

    staged = RecipeMarketplace()

    # Normalize package name for comparison
    def normalize(name: str) -> str:
        return name.replace('-', '_').replace('.', '_').lower()

    normalized_name = normalize(package_name)

    # Find all entry points in the openrewrite.recipes group
    eps = entry_points(group='openrewrite.recipes')
    activated = False

    for ep in eps:
        # Try to match this entry point to our package using the dist attribute
        dist_name = None
        if hasattr(ep, 'dist') and ep.dist is not None:
            dist_name = ep.dist.name if hasattr(ep.dist, 'name') else str(ep.dist)

        # Check if this entry point belongs to our package
        matches_package = False
        if dist_name and normalize(dist_name) == normalized_name:
            matches_package = True
        elif ep.name and normalize(ep.name) == normalized_name:
            matches_package = True
        elif ':' in ep.value:
            # Check module name in value (e.g., "sample_recipe:activate")
            module_name = ep.value.split(':')[0]
            if normalize(module_name) == normalized_name:
                matches_package = True

        if matches_package:
            logger.info(f"Loading entry point: {ep.name} -> {ep.value} (dist: {dist_name})")
            try:
                activate_fn = ep.load()
                activate_fn(staged)
            except Exception as e:
                raise RuntimeError(f"Failed to activate recipes from entry point {ep.name}: {e}") from e
            activated = True
            logger.info(f"Successfully activated {ep.name}")

    if not activated:
        # Fallback: try direct module import (for packages without entry points)
        # If a local path was provided, add its source directory to sys.path
        if local_path is not None:
            _add_source_to_path(local_path)

        import importlib
        module_name = package_name.replace('-', '_')
        try:
            if module_name in sys.modules:
                importlib.reload(sys.modules[module_name])
            else:
                importlib.import_module(module_name)

            module = sys.modules.get(module_name)
            if module and hasattr(module, 'activate'):
                logger.info(f"Calling activate() on {module_name}")
                module.activate(staged)
            else:
                logger.warning(f"Package {package_name} does not have an activate() function")
        except ImportError as e:
            logger.warning(f"Could not import {module_name}: {e}")

    marketplace.merge(staged)


def handle_get_marketplace(params: dict) -> List[dict]:
    """Handle a GetMarketplace RPC request.

    Returns recipes organized by category in a format compatible with Java.

    Args:
        params: Optional dict with a 'packageName' key. When supplied, the
            response is filtered to recipes attributed to that distribution,
            so callers requesting a specific bundle don't get every recipe
            in the singleton marketplace.

    Returns:
        List of dicts with 'descriptor' and 'categoryPaths' for each recipe.
    """
    marketplace = _get_marketplace()

    recipe_filter: Optional[Set[RecipeName]] = None
    if isinstance(params, dict):
        package_name = params.get('packageName')
        if isinstance(package_name, str) and package_name:
            recipe_filter = _attribution.recipes_for(package_name)

    rows = _collect_marketplace_rows(marketplace, recipe_filter=recipe_filter)
    logger.info(f"GetMarketplace: returning {len(rows)} recipes")
    return rows


def _collect_marketplace_rows(
    marketplace,
    recipe_filter: Optional[Set[RecipeName]] = None,
) -> List[dict]:
    """Walk the marketplace and return recipe rows in GetMarketplaceResponse shape.

    A recipe that appears in multiple categories produces one row whose
    ``categoryPaths`` lists each path. When ``recipe_filter`` is provided,
    recipes whose name isn't in the set are skipped.
    """
    rows: List[dict] = []

    def collect(category, category_path: List[dict]) -> None:
        current_path = [*category_path, _category_descriptor_to_dict(category.descriptor)]

        for _recipe_name, (recipe_desc, _recipe_class) in category.recipes.items():
            if recipe_filter is not None and recipe_desc.name not in recipe_filter:
                continue
            existing = next((r for r in rows if r['descriptor']['name'] == recipe_desc.name), None)
            if existing:
                existing['categoryPaths'].append(current_path)
            else:
                rows.append({
                    'descriptor': _recipe_descriptor_to_dict(recipe_desc),
                    'categoryPaths': [current_path],
                    'packageName': _attribution.package_for(recipe_desc.name),
                })

        for subcategory in category.categories:
            collect(subcategory, current_path)

    for category in marketplace.categories():
        collect(category, [])

    return rows


def activate_bundle_in_process(venv_dir: Path, bundle_dist: str,
                               attribution_name: Optional[str] = None) -> List[dict]:
    """Activate a recipe bundle in the facade's own process and return its marketplace rows.

    The bundle's venv joins this process's path, which is what ``--child-bundle`` on the venv
    interpreter buys a child. ``addsitedir`` appends, so the engine keeps the precedence
    ``_child_env`` gives it in a child, and it processes the venv's ``.pth`` files. The shared
    recipe-install directory leaves the path, as ``_child_env`` keeps it off a child's.
    """
    import importlib
    import site

    from rewrite.discovery import discover_root_recipes
    from rewrite.rpc import venv_manager

    if _recipe_install_dir is not None:
        install_root = os.path.realpath(_recipe_install_dir)
        sys.path[:] = [p for p in sys.path if not p or os.path.realpath(p) != install_root]
    packages = venv_manager.site_packages(venv_dir)
    if packages is not None:
        site.addsitedir(str(packages))
        importlib.invalidate_caches()

    marketplace = _get_marketplace()
    discover_root_recipes(bundle_dist, marketplace=marketplace, attribution=_attribution,
                          attribution_name=attribution_name)
    return _collect_marketplace_rows(
        marketplace, recipe_filter=_attribution.recipes_for(attribution_name or bundle_dist))


def _category_descriptor_to_dict(descriptor) -> dict:
    """Convert a CategoryDescriptor to a dict for JSON serialization."""
    return {
        'displayName': descriptor.display_name,
        'packageName': descriptor.package_name,
        'description': descriptor.description,
        'tags': list(descriptor.tags),
        'root': descriptor.root,
        'priority': descriptor.priority,
        'synthetic': descriptor.synthetic,
    }


def _delegate_descriptor(name: str) -> dict:
    """Minimal stand-in descriptor for a recipe the host resolves locally via a delegatesTo
    response. The host reads only delegatesTo for delegated recipes and ignores this descriptor,
    but the response shape requires one."""
    return {
        'name': name,
        'displayName': name,
        'description': '',
        'tags': [],
        'estimatedEffortPerOccurrence': None,
        'options': [],
        'preconditions': [],
        'recipeList': [],
        'dataTables': [],
        'maintainers': [],
        'contributors': [],
        'examples': [],
    }


def _recipe_descriptor_to_dict(descriptor) -> dict:
    """Convert a RecipeDescriptor to a dict for JSON serialization."""
    return {
        'name': descriptor.name,
        'displayName': descriptor.display_name,
        'description': descriptor.description,
        'tags': descriptor.tags,
        'estimatedEffortPerOccurrence': descriptor.estimated_effort_per_occurrence,
        'options': [
            {
                'name': name,
                'value': _serialize_value(value),
                'displayName': opt.display_name,
                'description': opt.description,
                'example': opt.example,
                'required': opt.required,
                'valid': opt.valid,
            }
            for name, value, opt in descriptor.options
        ],
        'preconditions': [],
        'recipeList': [_recipe_descriptor_to_dict(r) for r in descriptor.recipe_list],
        'dataTables': descriptor.data_tables,
        'maintainers': [],
        'contributors': [],
        'examples': [],
    }


def _serialize_value(value) -> Any:
    """Serialize a value to JSON-compatible format."""
    if value is None or isinstance(value, (str, int, float, bool)):
        return value
    if isinstance(value, (list, tuple)):
        return [_serialize_value(v) for v in value]
    if isinstance(value, dict):
        return {k: _serialize_value(v) for k, v in value.items()}
    return str(value)


# Prepared recipes storage - maps recipe IDs to recipe instances
_prepared_recipes: Dict[str, Any] = {}
# RpcRecipe references discovered in a composite's recipe_list(), keyed by the
# referenced recipe id. An RpcRecipe has no Python implementation and no no-arg
# constructor, so it cannot live in the marketplace. We register it here when a
# composite is prepared; when the JVM later round-trips PrepareRecipe for the
# referenced id (from its RpcRecipe.getRecipeList()), handle_prepare_recipe
# resolves it here and answers with a delegatesTo response so the JVM runs the
# real recipe natively.
_delegating_recipes: Dict[str, Any] = {}
# Prepared recipe ids whose recipe.editor() is a Preconditions.check wrapper
# with every precondition sent in editPreconditions. The host evaluates those,
# so dispatching edit:<id> unwraps the editor to keep them from running twice.
_prepared_unwrapped_editors: Set[str] = set()
# The same for a scanning recipe's scanner() and its scanPreconditions.
_prepared_unwrapped_scanners: Set[str] = set()
# Per-recipe-edit-phase precondition wire entries collected at PrepareRecipe
# time from a Preconditions.check(...) wrapper around recipe.editor().
_prepared_edit_preconditions: Dict[str, List[Dict[str, Any]]] = {}
# Execution contexts storage - maps context IDs to ExecutionContext instances
_execution_contexts: Dict[str, Any] = {}
# Identity-keyed registry backing local_object(). Holds a strong reference to
# each registered object so its id() — and therefore its minted RPC id — can
# never be reused for a different object while a peer still diffs against it.
_local_object_ids: Dict[int, Any] = {}


def local_object(obj: Any) -> str:
    """The stable id under which a peer can fetch ``obj`` via GetObject,
    minted on first use — the counterpart of ``RewriteRpc.localObject`` in the
    Java and JavaScript runtimes.

    An ExecutionContext is also entered into ``_execution_contexts`` so that
    an inbound Visit carrying the id resolves to this very context (see
    ``_context_for``) instead of fabricating a fresh one.
    """
    from rewrite.execution import ExecutionContext

    entry = _local_object_ids.get(id(obj))
    if entry is not None and entry[0] is obj:
        return entry[1]
    obj_id = str(uuid4())
    _local_object_ids[id(obj)] = (obj, obj_id)
    local_objects[obj_id] = obj
    if isinstance(obj, ExecutionContext):
        _execution_contexts[obj_id] = obj
    return obj_id
# Accumulator storage for ScanningRecipes - maps recipe IDs to accumulators
_recipe_accumulators: Dict[str, Any] = {}
# Phase tracking for recipes - maps recipe IDs to 'scan' or 'edit'
_recipe_phases: Dict[str, str] = {}
# Host-configured store (via SetDataTableStore); None means per-context in-memory default.
_configured_data_table_store: Optional[Any] = None

# Registry mapping fully-qualified visitor names to visitor classes.
# Used to instantiate visitors by name when dispatched via RPC (e.g., auto-format).
# Lazily initialized to avoid circular imports.
_VISITOR_REGISTRY: Optional[Dict[str, Any]] = None


def _get_visitor_registry() -> Dict[str, Any]:
    """Built-in visitors Java can dispatch by name, each a factory taking the request's
    ``visitorOptions`` dict so an argument-taking visitor (``AddImport``) is built from the wire."""
    global _VISITOR_REGISTRY
    if _VISITOR_REGISTRY is None:
        from rewrite.python.add_import import AddImport, AddImportOptions
        from rewrite.python.remove_import import RemoveImport, RemoveImportOptions
        from rewrite.python.format.auto_format import AutoFormatVisitor

        def _add_import(options: Dict[str, Any]):
            return AddImport(AddImportOptions(
                module=options['module'],
                name=options.get('name'),
                alias=options.get('alias'),
                only_if_referenced=bool(options.get('only_if_referenced', True)),
            ))

        def _remove_import(options: Dict[str, Any]):
            return RemoveImport(RemoveImportOptions(
                module=options['module'],
                name=options.get('name'),
                only_if_unused=bool(options.get('only_if_unused', True)),
            ))

        _VISITOR_REGISTRY = {
            'org.openrewrite.python.AddImport': _add_import,
            'org.openrewrite.python.RemoveImport': _remove_import,
            'org.openrewrite.python.format.AutoFormatVisitor': lambda options: AutoFormatVisitor(),
        }
    return _VISITOR_REGISTRY


def _prepare_instance(recipe, marketplace, accepts_causes_another_cycle: bool = False) -> dict:
    """Prepare a recipe instance and, recursively, its whole child tree — storing every node in
    _prepared_recipes and returning the response with ``recipeList`` populated, so the host builds
    the tree locally instead of a PrepareRecipe round trip per child.

    Mirrors the C# and JS servers. Required options are validated as each node is prepared, which
    covers the whole tree (the root against the caller's options and each child against the values
    its parent set). A child hosted on the peer (an RpcRecipe) carries only ``delegatesTo`` for the
    host to resolve; every other child carries its own ``recipeList``. Delegating recipes forward
    validation to the recipe they delegate to, so they are not validated here.
    """
    from rewrite.recipe import ScanningRecipe
    from rewrite.rpc.rpc_recipe import RpcRecipe

    prepared_id = generate_id()
    _prepared_recipes[prepared_id] = recipe

    descriptor = recipe.descriptor()
    is_delegating = hasattr(recipe, 'java_recipe_name')

    # Reported on this node rather than raised, so the host can name the rejected option instead of
    # showing a traceback. `message` completes "<option> was '<value>' but it ...", as it renders.
    validations = []
    if not is_delegating:
        for name, value, opt in descriptor.options:
            if opt.required and value is None:
                validations.append({'option': name, 'message': 'is required'})

    is_scanning = isinstance(recipe, ScanningRecipe)

    # A Preconditions.check(...) wrapper around the editor or scanner is sent as editPreconditions
    # or scanPreconditions, so the host can skip the visit RPC for files that don't match.
    edit_preconditions: List[Dict[str, Any]] = list(_get_preconditions(recipe, 'edit'))
    if not is_scanning:
        try:
            editor_visitor = recipe.editor()
        except Exception:
            editor_visitor = None
        if editor_visitor is not None:
            extracted = _extract_preconditions(editor_visitor)
            if extracted is not None:
                _prepared_unwrapped_editors.add(prepared_id)
                edit_preconditions.extend(extracted[1])
    _prepared_edit_preconditions[prepared_id] = edit_preconditions

    scan_preconditions: List[Dict[str, Any]] = []
    if is_scanning:
        scan_preconditions.extend(_get_preconditions(recipe, 'scan'))
        # No run has started, so the scanner gets a fresh accumulator of its own.
        from rewrite import InMemoryExecutionContext
        try:
            scanner = recipe.scanner(recipe.initial_value(InMemoryExecutionContext()))
        except Exception:
            scanner = None
        if scanner is not None:
            extracted = _extract_preconditions(scanner)
            if extracted is not None:
                _prepared_unwrapped_scanners.add(prepared_id)
                scan_preconditions.extend(extracted[1])

    response = {
        'id': prepared_id,
        'descriptor': _recipe_descriptor_to_dict(descriptor),
        'editVisitor': f'edit:{prepared_id}',
        'editPreconditions': edit_preconditions,
        'scanVisitor': f'scan:{prepared_id}' if is_scanning else None,
        'scanPreconditions': scan_preconditions,
    }
    if validations:
        response['validations'] = validations
    # Older Java hosts reject unknown response fields, so this is only sent when asked.
    if accepts_causes_another_cycle and getattr(recipe, 'causes_another_cycle', False):
        response['causesAnotherCycle'] = True

    if is_delegating:
        response['delegatesTo'] = {
            'recipeName': recipe.java_recipe_name,
            'options': getattr(recipe, 'delegates_to_options', {}),
        }
        return response

    # Whole-tree: prepare each child here so the host builds the tree locally. A child hosted on
    # the peer (an RpcRecipe) is emitted as delegatesTo for the host to resolve; the rest are
    # prepared recursively. Children are also registered (in the marketplace, or _delegating_recipes
    # for an RpcRecipe) so a peer that re-prepares children by name — rather than consuming
    # recipeList — can still resolve them.
    child_responses: List[dict] = []
    for child in recipe.recipe_list():
        if isinstance(child, RpcRecipe):
            _delegating_recipes[child.java_recipe_name] = child
            child_id = generate_id()
            child_responses.append({
                'id': child_id,
                'descriptor': _delegate_descriptor(child.java_recipe_name),
                'editVisitor': f'edit:{child_id}',
                'editPreconditions': [],
                'scanVisitor': None,
                'scanPreconditions': [],
                'delegatesTo': {
                    'recipeName': child.java_recipe_name,
                    'options': getattr(child, 'delegates_to_options', {}),
                },
            })
        else:
            if not marketplace.find_recipe(child.name):
                marketplace.install(type(child), [])
            child_responses.append(_prepare_instance(child, marketplace, accepts_causes_another_cycle))
    response['recipeList'] = child_responses

    return response


def handle_prepare_recipe(params: dict) -> dict:
    """Handle a PrepareRecipe RPC request.

    Prepares a recipe for execution by:
    1. Looking up the recipe in the marketplace
    2. Instantiating it with the provided options
    3. Storing it with a unique ID
    4. Returning the descriptor and visitor info

    Args:
        params: dict with 'id' (recipe name) and optional 'options'

    Returns:
        dict with 'id', 'descriptor', 'editVisitor', and precondition info
    """
    recipe_name = params.get('id')
    if recipe_name is None:
        raise ValueError("Recipe 'id' is required")
    options = params.get('options', {})

    logger.debug(f"PrepareRecipe: id={recipe_name}, options={options}")

    # An RpcRecipe referenced from a composite's recipe_list() has no Python
    # implementation: answer with a delegatesTo response so the JVM instantiates
    # and runs the real recipe natively (full ScanningRecipe lifecycle,
    # non-Python source files). See _install_sub_recipes / _delegating_recipes.
    if recipe_name in _delegating_recipes:
        recipe = _delegating_recipes[recipe_name]
        prepared_id = generate_id()
        _prepared_recipes[prepared_id] = recipe
        return {
            'id': prepared_id,
            'descriptor': _recipe_descriptor_to_dict(recipe.descriptor()),
            'editVisitor': f'edit:{prepared_id}',
            'editPreconditions': [],
            'scanVisitor': None,
            'scanPreconditions': [],
            'delegatesTo': {
                'recipeName': recipe.java_recipe_name,
                'options': recipe.delegates_to_options,
            },
        }

    marketplace = _get_marketplace()

    # Look up the recipe - returns (RecipeDescriptor, Type[Recipe]) tuple
    recipe_info = marketplace.find_recipe(recipe_name)
    if recipe_info is None:
        # The host re-prepares every sub-recipe of a composite by id while building
        # RpcRecipe.getRecipeList(). A sub-recipe that delegates to a Java recipe and was not
        # captured in _delegating_recipes is not in this marketplace, so a miss means the host
        # owns this recipe: answer with a delegatesTo response so the JVM resolves the id locally
        # (the Java recipe is on its classpath), rather than failing with "Recipe not found".
        prepared_id = generate_id()
        return {
            'id': prepared_id,
            'descriptor': _delegate_descriptor(recipe_name),
            'editVisitor': f'edit:{prepared_id}',
            'editPreconditions': [],
            'scanVisitor': None,
            'scanPreconditions': [],
            'delegatesTo': {
                'recipeName': recipe_name,
                'options': options,
            },
        }

    _descriptor, recipe_class = recipe_info
    if recipe_class is None:
        raise ValueError(f"Recipe class not found for: {recipe_name}")

    # Instantiate the recipe with options, then prepare it and its whole child tree.
    recipe = recipe_class(**options) if options else recipe_class()

    response = _prepare_instance(recipe, marketplace, params.get('acceptsCausesAnotherCycle') is True)
    logger.debug(f"PrepareRecipe response: {response}")
    return response


def _get_preconditions(recipe, phase: str) -> List[dict]:
    """Baseline preconditions for a recipe phase.

    Always includes the language gate (only visit Python source files). Recipe-
    declared preconditions from a ``Preconditions.check(...)`` wrapper around
    ``recipe.editor()`` or ``recipe.scanner()`` are added on top by
    ``_prepare_instance`` — see :func:`_extract_preconditions`.
    """
    return [{
        'visitorName': 'org.openrewrite.rpc.internal.FindTreesOfType',
        'visitorOptions': {'type': 'org.openrewrite.python.tree.Py'}
    }]


def _extract_preconditions(visitor):
    """Walk a ``Preconditions.check(...)`` wrapper chain on an editor or scanner.

    If ``visitor`` is a :class:`rewrite.preconditions.Check`, returns a
    tuple ``(bare_visitor, [precondition_wire_entry, ...])`` where ``bare_visitor``
    is the innermost non-Check visitor and the wire entries describe each
    precondition in evaluation order. Returns ``None`` if no Check wrapper
    is present.

    Each precondition wire entry has shape ``{'visitorName': str,
    'visitorOptions': dict | None}`` matching ``PrepareRecipeResponse.Precondition``.

    Supported precondition shapes:
      * ``RecipeCheck`` — uses the wrapped recipe's wire identity
        (``edit:<id>``) when known.
      * ``Check`` wrapping a :class:`PreparedJavaRecipe` — uses its
        ``edit_visitor`` directly.
      * ``Check`` wrapping a recipe with ``java_recipe_name`` — emits the
        Java recipe name and options for Java-side instantiation.

    Anything else (a generic in-process ``TreeVisitor`` for unit tests) is
    not propagated to the wire — those would have to round-trip back to
    Python anyway, which defeats the point of the precondition optimization.
    For the in-process / test path the wrapper still works because Python
    keeps using the wrapper (no override cached); see :class:`Check.visit`.
    """
    from rewrite.preconditions import Check, RecipeCheck

    if not isinstance(visitor, Check):
        return None

    wire_entries: List[Dict[str, Any]] = []
    inner: Any = visitor
    while isinstance(inner, Check):
        wire = _check_wire_entry(inner)
        if wire is None:
            # Cannot serialize this check to the wire; abort the optimization
            # for this visitor. Returning None leaves the wrapper intact so
            # the precondition runs Python-side as a fallback.
            return None
        wire_entries.append(wire)
        inner = inner.wrapped
    return inner, wire_entries


def _check_wire_entry(check) -> Optional[Dict[str, Any]]:
    """Translate a single :class:`Check` to a precondition wire entry."""
    from rewrite.preconditions import RecipeCheck

    if isinstance(check, RecipeCheck):
        recipe = check.recipe
        prepared_id = _find_prepared_id(recipe)
        if prepared_id is not None:
            return {'visitorName': f'edit:{prepared_id}', 'visitorOptions': None}
        java_name = getattr(recipe, 'java_recipe_name', None)
        if java_name is not None:
            options = getattr(recipe, 'delegates_to_options', {})
            return {'visitorName': java_name, 'visitorOptions': dict(options)}
        return None

    return _condition_wire_entry(check.check)


def _condition_wire_entry(condition) -> Optional[Dict[str, Any]]:
    """Translate a precondition condition (operand) to a wire entry.

    Mirrors ``PrepareRecipeResponse.Precondition``: leaves carry
    ``visitorName`` + ``visitorOptions``; composites carry ``op`` +
    ``operands`` (a list of nested wire entries). Returns ``None`` when
    the condition can't be serialized — the caller leaves the wrapper
    intact so the gate runs Python-side as a fallback.
    """
    from rewrite.preconditions import CompositePrecondition, RecipeRef
    from rewrite.rpc.rpc_recipe import PreparedJavaRecipe

    if isinstance(condition, CompositePrecondition):
        operands: List[Dict[str, Any]] = []
        for operand in condition.operands:
            entry = _condition_wire_entry(operand)
            if entry is None:
                return None
            operands.append(entry)
        return {'op': condition.op, 'operands': operands}

    # Common case: helpers like uses_method/uses_type return a lightweight
    # RecipeRef so the recipe author can declare a precondition without firing
    # an RPC at editor() time. Java's PreparedRecipeCache.instantiateVisitor
    # constructs the named Recipe via Jackson and uses its visitor.
    if isinstance(condition, RecipeRef):
        return {
            'visitorName': condition.recipe_name,
            'visitorOptions': dict(condition.options),
        }
    if isinstance(condition, PreparedJavaRecipe):
        return {'visitorName': condition.edit_visitor, 'visitorOptions': None}
    java_name = getattr(condition, 'java_recipe_name', None)
    if java_name is not None:
        options = getattr(condition, 'delegates_to_options', {})
        return {'visitorName': java_name, 'visitorOptions': dict(options)}
    return None


def _find_prepared_id(recipe) -> Optional[str]:
    for prep_id, prep_recipe in _prepared_recipes.items():
        if prep_recipe is recipe:
            return prep_id
    return None


def handle_set_data_table_store(params: dict) -> bool:
    """Install the host-configured store: ``CSV`` writes raw CSV at ``outputDir``, else in-memory."""
    global _configured_data_table_store

    from rewrite.data_table import CsvDataTableStore, InMemoryDataTableStore

    kind = params.get('kind')
    output_dir = params.get('outputDir')
    if kind == 'CSV' and output_dir:
        prefix_columns = params.get('prefixColumns') or {}
        suffix_columns = params.get('suffixColumns') or {}
        _configured_data_table_store = CsvDataTableStore(
            output_dir, prefix_columns, suffix_columns)
        logger.info(f"SetDataTableStore: CSV store at {output_dir}")
    else:
        _configured_data_table_store = InMemoryDataTableStore()
        logger.info("SetDataTableStore: in-memory (NOOP) store")

    return True


def _install_data_table_store(ctx) -> None:
    """Install the host-configured store on a recipe-run context (no-op when unconfigured)."""
    if _configured_data_table_store is not None:
        from rewrite.data_table import DATA_TABLE_STORE
        ctx.put_message(DATA_TABLE_STORE, _configured_data_table_store)


def _context_for(p_id: Optional[str]):
    """The execution context the host identified by ``p``, created and remembered on first use."""
    if p_id and p_id in _execution_contexts:
        ctx = _execution_contexts[p_id]
    else:
        from rewrite import InMemoryExecutionContext
        ctx = InMemoryExecutionContext()
        if p_id:
            _execution_contexts[p_id] = ctx
            local_objects[p_id] = ctx
    _install_data_table_store(ctx)
    return ctx


def _build_cursor(cursor_ids: Optional[List[str]], source_file_type: Optional[str]):
    """Rebuild the host's cursor chain, consuming the innermost-to-outermost IDs in reverse to build
    it from the root inward (matching the JS implementation)."""
    from rewrite.visitor import Cursor
    cursor = Cursor(None, Cursor.ROOT_VALUE)
    for cursor_id in reversed(cursor_ids or []):
        cursor_obj = get_object_from_java(cursor_id, source_file_type)
        if cursor_obj is not None:
            cursor = Cursor(cursor, cursor_obj)
    return cursor


def handle_visit(params: dict) -> dict:
    """Handle a Visit RPC request.

    Applies a visitor to a tree and returns whether it was modified.

    Args:
        params: dict with 'visitor', 'sourceFileType', 'treeId', 'p' (context id), 'cursor'

    Returns:
        dict with 'modified' boolean
    """
    visitor_name = params.get('visitor')
    visitor_options = params.get('visitorOptions')
    source_file_type = params.get('sourceFileType')
    tree_id = params.get('treeId')
    p_id = params.get('p')
    cursor_ids = params.get('cursor')

    if visitor_name is None:
        raise ValueError("'visitor' is required")
    if tree_id is None:
        raise ValueError("'treeId' is required")

    logger.debug(f"Visit: visitor={visitor_name}, treeId={tree_id}, p={p_id}")

    ctx = _context_for(p_id)

    _checkpoint_refs(tree_id)

    # Always fetch the tree from Java to ensure we have the latest version.
    # Java may have modified the tree (e.g., via a Java-side recipe) since our last sync.
    tree = get_object_from_java(tree_id, source_file_type)

    if tree is None:
        raise ValueError(f"Tree not found: {tree_id}")

    tree = _require_tree(tree, source_file_type)

    # Instantiate the visitor
    visitor = _instantiate_visitor(visitor_name, ctx, visitor_options)

    cursor = _build_cursor(cursor_ids, source_file_type)

    before = tree
    after = visitor.visit(tree, ctx, cursor)

    # Update local objects with the result and determine if modified
    # Use referential equality (identity comparison) to detect modifications
    if after is None:
        # Tree was deleted
        if tree_id in local_objects:
            del local_objects[tree_id]
        modified = True
    elif after is not before:
        # Tree object changed - update both the tree_id entry and the new id entry
        local_objects[tree_id] = after
        if str(after.id) != tree_id:
            local_objects[str(after.id)] = after
        modified = True
    else:
        modified = False

    logger.debug(f"Visit result: modified={modified}, tree_id={tree_id}, before.id={before.id}, after.id={after.id if after else None}")
    return {'modified': modified}


def handle_batch_visit(params: dict) -> dict:
    """Handle a BatchVisit RPC request.

    Runs multiple visitors in sequence on the same tree, collecting
    per-visitor metadata (modified, deleted, new search result IDs).
    """
    tree_id = params.get('treeId')
    source_file_type = params.get('sourceFileType')
    p_id = params.get('p')
    visitors = params.get('visitors', [])

    if not tree_id:
        raise ValueError("'treeId' is required")

    logger.debug(f"BatchVisit: treeId={tree_id}, visitors={len(visitors)}")

    ctx = _context_for(p_id)

    _checkpoint_refs(tree_id)

    # Fetch tree once from Java
    tree = get_object_from_java(tree_id, source_file_type)
    if tree is None:
        raise ValueError(f"Tree not found: {tree_id}")

    tree = _require_tree(tree, source_file_type)

    from rewrite.visitor import Cursor
    from rewrite.markers import SearchResult
    cursor = Cursor(None, Cursor.ROOT_VALUE)

    results = []
    known_ids = _collect_search_result_ids(tree)

    for item in visitors:
        visitor_name = item.get('visitor', '')

        # Instantiate and run visitor
        visitor = _instantiate_visitor(visitor_name, ctx, item.get('visitorOptions'))
        before = tree
        after = visitor.visit(tree, ctx, cursor)

        modified = after is not before
        deleted = after is None

        # Diff SearchResult IDs against the running set. When the visitor
        # didn't modify the tree, no new SearchResult markers were added
        # — skip the full-tree walk in that case.
        if deleted or not modified:
            search_result_ids = []
        else:
            after_ids = _collect_search_result_ids(after)
            search_result_ids = list(after_ids - known_ids)
            known_ids.update(search_result_ids)

        results.append({
            'modified': modified,
            'deleted': deleted,
            'hasNewMessages': False,
            'searchResultIds': search_result_ids,
        })

        if deleted:
            if tree_id in local_objects:
                del local_objects[tree_id]
            break

        if modified:
            tree = after

    # Store final tree in localObjects for subsequent GetObject
    if tree is not None:
        local_objects[str(tree.id)] = tree
        if str(tree.id) != tree_id:
            local_objects[tree_id] = tree

    return {'results': results}


def _collect_search_result_ids(tree) -> set:
    """Collect all SearchResult marker UUIDs from a tree."""
    from rewrite.markers import SearchResult
    ids = set()
    if tree is None:
        return ids

    from rewrite.python.visitor import PythonVisitor
    class _Collector(PythonVisitor):
        def visit_marker(self, marker, p):
            if isinstance(marker, SearchResult):
                p.add(str(marker.id))
            return marker
    _Collector().visit(tree, ids)
    return ids


def _instantiate_visitor(visitor_name: str, ctx, visitor_options: Optional[Dict[str, Any]] = None):
    """Instantiate a visitor from its name.

    Visitor names can be:
    - 'edit:<recipe_id>' - get the editor from a prepared recipe
    - 'scan:<recipe_id>' - get the scanner from a prepared scanning recipe
    - a fully-qualified built-in visitor name, constructed from ``visitor_options``

    For ScanningRecipes, the accumulator is persisted across calls so that
    data collected during the scan phase is available during the edit and
    generate phases.
    """
    if visitor_name.startswith('edit:'):
        recipe_id = visitor_name[5:]
        recipe = _prepared_recipes.get(recipe_id)
        if recipe is None:
            raise ValueError(f"Prepared recipe not found: {recipe_id}")

        # Track phase transition
        _recipe_phases[recipe_id] = 'edit'

        # For ScanningRecipe, use the accumulated data from scan phase
        from rewrite.recipe import ScanningRecipe
        if isinstance(recipe, ScanningRecipe):
            # Get existing accumulator or create new one
            if recipe_id not in _recipe_accumulators:
                _recipe_accumulators[recipe_id] = recipe.initial_value(ctx)
            acc = _recipe_accumulators[recipe_id]
            return recipe.editor_with_data(acc)

        # A fresh editor per dispatch, as in Recipe.run, so state an editor
        # keeps on self does not carry over to the next file.
        editor = recipe.editor()
        if recipe_id in _prepared_unwrapped_editors:
            from rewrite.preconditions import Check
            while isinstance(editor, Check):
                editor = editor.wrapped
        return editor

    elif visitor_name.startswith('scan:'):
        recipe_id = visitor_name[5:]
        recipe = _prepared_recipes.get(recipe_id)
        if recipe is None:
            raise ValueError(f"Prepared recipe not found: {recipe_id}")
        from rewrite.recipe import ScanningRecipe
        if not isinstance(recipe, ScanningRecipe):
            raise ValueError(f"Recipe is not a scanning recipe: {recipe_id}")

        # Check for phase transition (edit -> scan = new cycle)
        # If we're transitioning from edit back to scan, clear the accumulator
        if _recipe_phases.get(recipe_id) == 'edit':
            _recipe_accumulators.pop(recipe_id, None)
        _recipe_phases[recipe_id] = 'scan'

        # Get existing accumulator or create new one
        if recipe_id not in _recipe_accumulators:
            _recipe_accumulators[recipe_id] = recipe.initial_value(ctx)
        acc = _recipe_accumulators[recipe_id]

        scanner = recipe.scanner(acc)
        if recipe_id in _prepared_unwrapped_scanners:
            from rewrite.preconditions import Check
            while isinstance(scanner, Check):
                scanner = scanner.wrapped
        return scanner

    else:
        # Look up visitor by fully-qualified name from registry
        factory = _get_visitor_registry().get(visitor_name)
        if factory is None:
            raise ValueError(f"Unknown visitor name format: {visitor_name}")
        return factory(visitor_options or {})


def handle_generate(params: dict) -> dict:
    """Handle a Generate RPC request.

    Called by the recipe run cycle to generate new source files from scanning recipes.
    For non-scanning recipes, returns an empty list.

    The accumulator used here is the same one that was populated during the scan phase,
    allowing recipes to generate files based on data collected across all source files.

    Args:
        params: dict with 'id' (prepared recipe id) and 'p' (context id)

    Returns:
        dict with 'ids' list and 'sourceFileTypes' list
    """
    recipe_id = params.get('id')
    p_id = params.get('p')

    if recipe_id is None:
        raise ValueError("'id' is required")

    logger.debug(f"Generate: id={recipe_id}, p={p_id}")

    recipe = _prepared_recipes.get(recipe_id)
    if recipe is None:
        raise ValueError(f"Prepared recipe not found: {recipe_id}")

    # Get or create execution context
    if p_id and p_id in _execution_contexts:
        ctx = _execution_contexts[p_id]
    else:
        from rewrite import InMemoryExecutionContext
        ctx = InMemoryExecutionContext()
        if p_id:
            _execution_contexts[p_id] = ctx
            local_objects[p_id] = ctx

    _install_data_table_store(ctx)

    # Only scanning recipes can generate files
    from rewrite.recipe import ScanningRecipe
    from rewrite.rpc.receive_queue import get_java_type_name
    if isinstance(recipe, ScanningRecipe):
        # Use the persisted accumulator from the scan phase, or create new one if not available
        if recipe_id in _recipe_accumulators:
            acc = _recipe_accumulators[recipe_id]
        else:
            acc = recipe.initial_value(ctx)
            _recipe_accumulators[recipe_id] = acc

        generated = recipe.generate(acc, ctx)

        ids = []
        source_file_types = []
        for sf in generated:
            sf_id = str(sf.id)
            local_objects[sf_id] = sf
            ids.append(sf_id)
            # The host builds each file from this name, so it is the Java type the file is
            # registered as, `org.openrewrite.python.tree.Py$CompilationUnit` for Python source.
            source_file_types.append(get_java_type_name(type(sf))
                                     or sf.__class__.__module__ + '.' + sf.__class__.__name__)

        return {'ids': ids, 'sourceFileTypes': source_file_types}

    # Non-scanning recipes don't generate files
    return {'ids': [], 'sourceFileTypes': []}


# The facade owns the working source file and keeps one RPC ref table per connection: its own
# facade<->Java table (remote_objects/remote_refs) plus one per child. Each bundle runs as a
# "sub-BatchVisit": the child is served the current tree over that child's table, runs its visitors,
# and its edit is pulled back as a diff and applied before the next bundle starts.
#
# Deserializing and re-generating per child keeps every hop a diff between a matched send/receive
# pair, so one child's ref numbering never has to mean anything to another child. Relaying a
# child's stream directly to a sibling is unsafe.
_hub_tree: Dict[str, Any] = {}              # obj_id -> the facade's authoritative tree
_hub_send_refs: Dict[str, ReferenceMap] = {}  # bundle -> send ref map      (facade -> child)
_hub_recv_refs: Dict[str, Dict[int, Any]] = {}  # bundle -> receive ref map (child -> facade)
_hub_served: Dict[tuple, Any] = {}          # (bundle, obj_id) -> what that child was last served
_hub_send_checkpoint: Dict[tuple, int] = {}  # (bundle, obj_id) -> send ref counter before this file
_hub_recv_checkpoint: Dict[tuple, int] = {}  # (bundle, obj_id) -> highest received ref before this file
_hub_last_served: Dict[str, tuple] = {}     # bundle -> (obj_id, send ref counter before it), its latest transfer
_hub_deleted: Set[str] = set()              # obj_ids a visit deleted, which Java holds until their Evict

def _hub_acquire(obj_id: str, source_file_type: Optional[str], refresh: bool = False):
    """The facade's copy of the in-flight tree, fetched from Java (over the facade<->Java table) when
    the facade holds none or ``refresh`` asks for Java's current one. Between fetches the facade's
    copy is authoritative, as a child's pulled edit puts it ahead of Java."""
    if obj_id is None:
        return None
    tree = None if refresh else _hub_tree.get(obj_id)
    if tree is None:
        tree = get_object_from_java(obj_id, source_file_type)
        if tree is not None:
            _hub_tree[obj_id] = tree
            local_objects[obj_id] = tree
    return tree


def _hub_serve_child(bundle: str, obj_id: str, source_file_type: Optional[str]) -> Any:
    """Serve a child its view of the facade's tree over that child's ref table: a diff against
    whatever that child was last served, or a full object the first time."""
    from rewrite.rpc.send_queue import RpcSendQueue

    refs = _hub_send_refs.setdefault(bundle, ReferenceMap())
    # Serve only from what the facade already holds. Fetching from Java here would deadlock: we are
    # inside a child's callback, the child is blocked on us, and Java is blocked on the request that
    # got us here. handle_request acquires the tree at the top level before dispatching instead.
    tree = _hub_tree.get(obj_id)
    # Remember where this child's ref numbering stood before this file, so Evict can roll it back
    # in lockstep with the child's own rollback (see _hub_release). Recorded for a visited tree the
    # facade does not hold too, as the child checkpointed its own refs and only its Evict drops that.
    # No Evict names any other id, such as a cursor's.
    if tree is not None or obj_id in _ref_checkpoints:
        _hub_send_checkpoint.setdefault((bundle, obj_id), refs.snapshot())
    if tree is None:
        return [{'state': 'DELETE'}, {'state': 'END_OF_OBJECT'}]

    _hub_last_served[bundle] = (obj_id, refs.snapshot())
    data = RpcSendQueue(source_file_type, refs).generate(tree, _hub_served.get((bundle, obj_id)))
    _hub_served[(bundle, obj_id)] = tree
    return data


def _hub_abort_child(bundle: str, obj_id: Optional[str]) -> bool:
    """A child failed to take what it was served: forget that it holds the tree, and the refs
    assigned while serving it, so that it is next served both whole."""
    if obj_id is None:
        return True
    _hub_served.pop((bundle, obj_id), None)
    refs = _hub_send_refs.get(bundle)
    if refs is not None:
        last = _hub_last_served.get(bundle)
        if last is not None and last[0] == obj_id:
            refs.rollback_to(last[1])
        else:
            # Not the latest transfer, so which refs it assigned is no longer known.
            refs.clear()
    return True


def _hub_pull_child_edit(children, bundle: str, obj_id: str, source_file_type: Optional[str],
                         may_delete: bool = False, checkpoint: bool = True) -> None:
    """Pull a child's edit back as a diff against what it was served and apply it to the facade's
    tree, so the next bundle starts from this bundle's result.

    ``checkpoint=False`` pulls a file the child generated. The child checkpoints a file's refs only
    when it is visited, so the refs that carried the generated file survive its Evict there, and
    must here too."""
    from rewrite.rpc.receive_queue import RpcReceiveQueue

    served = _hub_served.get((bundle, obj_id))
    # The child's send map spans its connection, so a bundle pulled twice — a BatchVisit whose
    # owners alternate, or a later file — cites on the second pull a ref it ADDed on the first.
    refs = _hub_recv_refs.setdefault(bundle, {})
    if checkpoint:
        _hub_recv_checkpoint.setdefault((bundle, obj_id), max(refs, default=-1))
    remaining = [children.request(bundle, 'GetObject',
                                  {'id': obj_id, 'sourceFileType': source_file_type})]

    def pull():
        if not remaining:
            return []
        return [d for d in remaining.pop(0) if d.get('state') != 'END_OF_OBJECT']

    q = RpcReceiveQueue(refs, source_file_type, pull)
    try:
        edited = q.receive(served, None)
    except Exception:
        # The child counts its edit and the refs sent with it as received. Its baseline and
        # those refs are dropped here only once it has dropped them, as a child without the
        # method goes on answering against both.
        try:
            if children.request(bundle, 'AbortGetObject', {'id': obj_id}) is True:
                q.roll_back_refs()
                _hub_served.pop((bundle, obj_id), None)
        except Exception:
            pass
        raise
    if edited is None:
        if not may_delete:
            raise RuntimeError(f"{bundle} reported {obj_id} as modified but no longer holds it")
        _hub_forget(obj_id)
    else:
        _hub_tree[obj_id] = edited
        _hub_served[(bundle, obj_id)] = edited
        local_objects[obj_id] = edited
        if str(getattr(edited, 'id', obj_id)) != obj_id:
            local_objects[str(edited.id)] = edited


def _hub_drop_bundle(bundle: str) -> None:
    """Forget everything the hub holds on one bundle's behalf, for when its child is replaced."""
    _hub_send_refs.pop(bundle, None)
    _hub_recv_refs.pop(bundle, None)
    _hub_last_served.pop(bundle, None)
    for table in (_hub_served, _hub_send_checkpoint, _hub_recv_checkpoint):
        for key in [k for k in table if k[0] == bundle]:
            del table[key]


def _hub_forget(obj_id: str) -> None:
    """Let go of a file a visit deleted while leaving every child's ref numbering where it stands.
    This is the half of _hub_release that is safe without an Evict: a child that has not been told to
    roll back still holds this file's refs, and dropping ours would strand the ones it goes on to cite."""
    _hub_tree.pop(obj_id, None)
    local_objects.pop(obj_id, None)
    for key in [k for k in _hub_served if k[1] == obj_id]:
        del _hub_served[key]
    _hub_deleted.add(obj_id)


def _hub_release(obj_id: str) -> None:
    """The rollback must be symmetric with the child's own Evict, in both directions: the child drops
    this file's refs from both of its maps, so a ref kept here would name an id the child no longer
    holds ("Received reference to unknown object").
    """
    _hub_forget(obj_id)
    _hub_deleted.discard(obj_id)
    for key in [k for k in _hub_send_checkpoint if k[1] == obj_id]:
        checkpoint = _hub_send_checkpoint.pop(key)
        refs = _hub_send_refs.get(key[0])
        if refs is not None:
            refs.rollback_to(checkpoint)
    for key in [k for k in _hub_recv_checkpoint if k[1] == obj_id]:
        checkpoint = _hub_recv_checkpoint.pop(key)
        refs = _hub_recv_refs.get(key[0])
        if refs is not None:
            for ref_id in [r for r in refs if r > checkpoint]:
                del refs[ref_id]


def _hub_is_local_visitor(visitor_name: Optional[str]) -> bool:
    """True for a built-in visitor, or one of a recipe prepared in this process."""
    if not visitor_name:
        return False
    if visitor_name.startswith(('edit:', 'scan:')):
        return visitor_name[5:] in _prepared_recipes
    return visitor_name in _get_visitor_registry()


def _hub_local_visit(visitor_items: List[dict], params: dict) -> List[dict]:
    """Run visitors that belong to no child against the facade's own tree in order, threading each
    result into the next as a child would sequence a BatchVisit."""
    tree_id = params.get('treeId')
    source_file_type = params.get('sourceFileType')
    tree = _hub_acquire(tree_id, source_file_type)
    if tree is None:
        raise ValueError(f"Tree not found: {tree_id}")
    tree = _require_tree(tree, source_file_type)

    ctx = _context_for(params.get('p'))
    cursor = _build_cursor(params.get('cursor'), source_file_type)

    results = []
    known_ids = None  # collected on the first edit, as most visits edit nothing
    for item in visitor_items:
        before = tree
        visitor = _instantiate_visitor(item['visitor'], ctx, item.get('visitorOptions'))
        after = visitor.visit(before, ctx, cursor)
        search_result_ids = []
        if after is not None and after is not before:
            if known_ids is None:
                known_ids = _collect_search_result_ids(before)
            search_result_ids = list(_collect_search_result_ids(after) - known_ids)
            known_ids.update(search_result_ids)
        results.append({
            'modified': after is not before,
            'deleted': after is None,
            'hasNewMessages': False,
            'searchResultIds': search_result_ids,
        })
        if after is None:
            _hub_forget(tree_id)
            tree = None
            break
        tree = after

    # Advance the facade's tree only. _hub_served must keep pointing at what each child was last
    # served, because that is the "before" the next _hub_serve_child diffs against — leaving it
    # behind is exactly what makes this edit travel down to the children. Updating it here would
    # make the facade claim the children already have this tree and silently drop the edit.
    if tree is not None and tree is not _hub_tree.get(tree_id):
        _hub_tree[tree_id] = tree
        local_objects[tree_id] = tree
        if str(tree.id) != tree_id:
            local_objects[str(tree.id)] = tree
    return results


def _serve_child_object(method: str, params: dict, bundle: Optional[str] = None) -> Any:
    """A child's upstream callback: GetObject is answered from the facade's tree, the rest relays
    to Java."""
    if method == 'AbortGetObject' and bundle is not None:
        # It is the facade that served this child, so relaying would have Java undo a transfer of its own.
        return _hub_abort_child(bundle, params.get('id'))
    if method != 'GetObject':
        return send_request(method, params)

    obj_id = params.get('id')
    if obj_id is None:
        return [{'state': 'DELETE'}, {'state': 'END_OF_OBJECT'}]
    if bundle is None:
        return send_request('GetObject', params)
    return _hub_serve_child(bundle, obj_id, params.get('sourceFileType'))


def _facade_mode() -> bool:
    return _recipe_install_dir is not None and _child_bundle is None


def _get_facade():
    global _facade
    if _facade is None:
        from rewrite.rpc import venv_manager
        from rewrite.rpc.bundle_children import BundleChildren
        from rewrite.rpc.facade import Facade
        removed = venv_manager.purge_non_venv_entries(_recipe_install_dir)
        if removed:
            logger.info("Cleared %d pre-venv recipe artifact(s) from %s: %s",
                        len(removed), _recipe_install_dir, ", ".join(removed))
        _facade = Facade(BundleChildren(sys.executable, _recipe_install_dir,
                                        upstream=_serve_child_object,
                                        activate=activate_bundle_in_process,
                                        on_child_replaced=_hub_drop_bundle),
                         hub_pull=_hub_pull_child_edit,
                         hub_drop=_hub_forget,
                         local_visit=_hub_local_visit,
                         is_local_visitor=_hub_is_local_visitor,
                         local_prepare=handle_prepare_recipe,
                         local_generate=handle_generate)
    return _facade


def handle_request(method: str, params: dict) -> Any:
    """Handle an RPC request."""
    if _facade_mode():
        facade = _get_facade()

        # Bundle lifecycle is always the facade's. SetDataTableStore, Evict and Reset also fall
        # through to the server's own handlers, which serve a bundle hosted in this process.
        if method == 'InstallRecipes':
            return facade.install_recipes(params)
        if method == 'GetMarketplace':
            return facade.get_marketplace(params)
        if method == 'SetDataTableStore':
            facade.set_data_table_store(params)
        elif method == 'Evict':
            obj_id = params.get('id')
            # A child holds a file only once it has been served it or generated it, so only those
            # children have anything to evict. The facade adds the one that generated it.
            facade.evict({bundle for bundle, served in _hub_send_checkpoint if served == obj_id}, params)
            _hub_release(obj_id)
        elif method == 'Reset':
            facade.reset(params)
        elif facade.routes_to_children():
            facade_handlers = {
                'PrepareRecipe': facade.prepare_recipe,
                'Visit': facade.visit,
                'BatchVisit': facade.batch_visit,
                'Generate': facade.generate,
            }
            facade_handler = facade_handlers.get(method)
            if facade_handler:
                # Acquire at the top level, before any child runs — acquiring inside a child's
                # GetObject callback would deadlock (the child waits on us, Java on this request).
                # Refreshed on every request, as a Java recipe may have edited the file since the last
                # one and Java evicts a file only after the cycle has run every recipe on it.
                if method in ('Visit', 'BatchVisit'):
                    tree_id = params.get('treeId')
                    if tree_id is not None:
                        # The facade routes these past handle_visit, which checkpoints a plain server's refs.
                        _checkpoint_refs(tree_id)
                    _hub_acquire(tree_id, params.get('sourceFileType'), refresh=True)
                return facade_handler(params)
            if method in ('Print', 'GetObject'):
                obj_id = params.get('treeId') or params.get('id')
                source_file_type = params.get('sourceFileType')
                if method == 'GetObject' and obj_id is not None and obj_id not in _hub_tree \
                        and obj_id not in _hub_deleted:
                    facade.pull_generated(obj_id, source_file_type)
                # Java fetches non-tree objects by id as well (the execution context, cursors).
                # `GetObject.sourceFileType` is nullable and only set for trees, so it is what tells
                # the two apart. Acquiring a non-tree would hand its property messages to a receiver
                # that has no codec for them, desynchronizing the queue for every later object.
                # Acquiring a deleted file would hand Java back its own copy and undo the deletion.
                # A tree Java fetches that this side holds and the hub does not is one this side
                # produced, such as a parse result. Java has no copy of it to hand over first.
                if (obj_id is not None and source_file_type and obj_id not in _hub_tree
                        and obj_id not in _hub_deleted
                        and not (method == 'GetObject' and obj_id in local_objects)):
                    _hub_acquire(obj_id, source_file_type)

    handlers = {
        'Parse': handle_parse,
        'ParseProject': handle_parse_project,
        'DependencyTypes': handle_dependency_types,
        'GetObject': handle_get_object,
        'AbortGetObject': handle_abort_get_object,
        'GetLanguages': handle_get_languages,
        'Print': handle_print,
        'Reset': handle_reset,
        'Evict': handle_evict,
        'InstallRecipes': handle_install_recipes,
        'GetMarketplace': handle_get_marketplace,
        'PrepareRecipe': handle_prepare_recipe,
        'SetDataTableStore': handle_set_data_table_store,
        'Visit': handle_visit,
        'BatchVisit': handle_batch_visit,
        'Generate': handle_generate,
    }

    handler = handlers.get(method)
    if handler:
        return handler(params)
    else:
        raise ValueError(f"Unknown method: {method}")


class _ProtocolError(Exception):
    """The stream can no longer be framed, so no later message can be trusted."""


class _StdinBuffer:
    """Buffered reader for raw stdin file descriptor.

    Reads in chunks to reduce syscall overhead.  A single module-level
    instance is shared by read_message() and read_message_with_timeout().
    """

    # For the reads that cannot say how much is wanted: the header scan, and a body read that
    # fell through to the loop below. A sized body read instead asks for the whole frame, since
    # a read returns what it asks for, not what the pipe holds.
    _CHUNK_SIZE = 65536

    def __init__(self):
        self._fd: Optional[int] = None
        self._buf = bytearray()
        self.at_eof = False
        self._pending_read: Optional[threading.Thread] = None
        self._pending_chunk: list = []

    def _get_fd(self) -> int:
        fd = self._fd
        if fd is None:
            fd = sys.stdin.fileno()
            self._fd = fd
        return fd

    def read_line(self, deadline: Optional[float] = None) -> Optional[bytes]:
        """Read until ``\\n``.  Returns the line including the newline,
        or ``None`` on EOF/timeout."""
        while True:
            idx = self._buf.find(b'\n')
            if idx >= 0:
                line = bytes(self._buf[:idx + 1])
                del self._buf[:idx + 1]
                return line
            if not self._fill(deadline):
                return None

    def read_bytes(self, n: int, deadline: Optional[float] = None) -> Optional[bytes]:
        """Read exactly *n* bytes.  Returns ``None`` on EOF/timeout.

        The bytes object ``os.read`` allocates for a frame-sized read is already what this
        returns, so with nothing buffered there is no append, slice or second copy — the general
        path below costs three. Skipped when a deadline applies, because :meth:`_fill` then reads
        through ``select`` or a thread.
        """
        # Positive n only: os.read(fd, 0) returns b'' and cannot be told from end of stream, and
        # a negative n raises where the general path below slices silently.
        if n > 0 and not self._buf and deadline is None:
            chunk = os.read(self._get_fd(), n)
            if not chunk:
                self.at_eof = True
                return None
            if len(chunk) == n:
                return chunk
            self._buf += chunk

        while len(self._buf) < n:
            if not self._fill(deadline):
                return None
        result = bytes(self._buf[:n])
        del self._buf[:n]
        return result

    def _fill(self, deadline: Optional[float] = None) -> bool:
        """Read more data into the internal buffer.

        When *deadline* is set, uses ``select()`` to respect the timeout
        on Unix, or a background-thread read on Windows (where ``select()``
        does not work on pipes).  Returns ``False`` on EOF or timeout.
        """
        if deadline is not None:
            remaining = deadline - time.time()
            if remaining <= 0:
                return False
            if os.name == 'nt':
                # Windows: select() doesn't support pipes, so a thread does the read. It
                # takes from the pipe whether or not this call is still waiting for it, so
                # the thread and its chunk belong to the buffer -- a later _fill collects
                # what an in-flight read returned, keeping those bytes in the stream.
                if self._pending_read is None:
                    self._pending_chunk = []
                    pending = self._pending_chunk

                    def _read():
                        try:
                            pending.append(os.read(self._get_fd(), self._CHUNK_SIZE))
                        except OSError:
                            pending.append(b'')

                    self._pending_read = threading.Thread(target=_read, daemon=True)
                    self._pending_read.start()

                self._pending_read.join(timeout=remaining)
                if self._pending_read.is_alive():
                    return False
                self._pending_read = None
                chunk = self._pending_chunk[0] if self._pending_chunk else b''
            else:
                readable, _, _ = select.select([self._get_fd()], [], [], remaining)
                if not readable:
                    return False
                chunk = os.read(self._get_fd(), self._CHUNK_SIZE)
        else:
            chunk = os.read(self._get_fd(), self._CHUNK_SIZE)
        if not chunk:
            self.at_eof = True
            return False
        self._buf += chunk
        return True


_stdin_buffer = _StdinBuffer()


def _read_body(header_line: bytes) -> Optional[dict]:
    """Read the remainder of a message whose header line has been consumed.

    No deadline applies past the header. A message the reader walks away from
    half-read leaves its body to be parsed as the next message's header, which
    desynchronizes every read that follows.

    Returns:
        Parsed JSON message

    Raises:
        _ProtocolError: If the frame cannot be parsed or ends early
    """
    header_str = header_line.decode('utf-8', 'replace').strip()
    if not header_str.startswith('Content-Length:'):
        raise _ProtocolError(f"invalid header: {header_str}")

    try:
        content_length = int(header_str.split(':')[1].strip())
    except ValueError:
        raise _ProtocolError(f"invalid content length: {header_str}")

    # The separator line. A stream ending mid-frame has truncated a message rather
    # than closed between two, so it is a fault and not the host hanging up.
    if _stdin_buffer.read_line() is None:
        raise _ProtocolError("stream ended before the message body")

    content_bytes = _stdin_buffer.read_bytes(content_length)
    if content_bytes is None:
        raise _ProtocolError(f"stream ended inside a {content_length} byte message body")

    try:
        return json_codec.loads(content_bytes)
    except (UnicodeDecodeError, json.JSONDecodeError) as e:
        raise _ProtocolError(f"invalid message body: {e}")


def read_message_with_timeout(timeout_seconds: float) -> Optional[dict]:
    """Read a JSON-RPC message from stdin, bounding the wait for it to *start*.

    Args:
        timeout_seconds: Maximum time to wait for a message to begin arriving

    Returns:
        Parsed JSON message, or None if the host closed the stream

    Raises:
        TimeoutError: If no message begins arriving within the deadline
        _ProtocolError: If the frame cannot be parsed or ends early
    """
    header_line = _stdin_buffer.read_line(time.time() + timeout_seconds)
    if header_line is None:
        if _stdin_buffer.at_eof:
            return None
        raise TimeoutError(f"no RPC message arrived within {timeout_seconds}s")
    return _read_body(header_line)


def read_message() -> Optional[dict]:
    """Read a JSON-RPC message from stdin (blocking, no timeout). None on EOF."""
    header_line = _stdin_buffer.read_line()
    if not header_line:
        return None
    return _read_body(header_line)


def write_message(response: dict):
    """Write a JSON-RPC message to stdout.

    Uses unbuffered binary I/O to avoid line-ending translation on Windows
    that would corrupt the JSON-RPC protocol headers. Mirrors the pattern
    used by read_message() which uses os.read() on the read side.

    Header and body go out as separate writes: concatenating copies the whole body to prepend a
    short header, a cost that scales with the message where the extra syscall does not.
    ``os.writev`` avoids both but is absent on Windows, and measured no better where it exists.
    """
    content_bytes = json_codec.dumps(response)
    header = f"Content-Length: {len(content_bytes)}\r\n\r\n".encode('utf-8')
    fd = sys.stdout.fileno()
    os.write(fd, header)
    os.write(fd, content_bytes)


def _error_response(request_id: Any, e: Exception) -> dict:
    """Must be called while handling ``e``, so the traceback reaches the host."""
    return {
        'jsonrpc': '2.0',
        'id': request_id,
        'error': {
            'code': -32603,
            'message': str(e),
            'data': traceback.format_exc()
        }
    }


def _write_response(response: dict) -> None:
    """Send a response, substituting an error when the result cannot be encoded.

    Encoding sits outside the guard around the handler, and a value JSON cannot
    represent is that one request's failure rather than the server's.
    """
    try:
        if _trace_rpc:
            logger.debug(f"Sending: {json_codec.dumps(response).decode()}")
        write_message(response)
    except (TypeError, ValueError) as e:
        request_id = response.get('id')
        logger.exception(f"Error encoding response for request {request_id}: {e}")
        write_message(_error_response(request_id, e))


def _serve(message: dict) -> None:
    """Handle one inbound request and reply to it."""
    request_id = message.get('id')
    method = message.get('method')
    params = message.get('params', {})

    if method is None:
        logger.error("Missing 'method' in request")
        return

    if _trace_rpc:
        logger.debug(f"Received: {json_codec.dumps(message).decode()}")

    metric_start = time.monotonic()
    metric_error = ''
    try:
        response = {
            'jsonrpc': '2.0',
            'id': request_id,
            'result': handle_request(method, params)
        }
    except _ProtocolError:
        # A nested call can raise this. Answering it as a request-level error would
        # leave main() reading on, so let it through and end the process.
        raise
    except Exception as e:
        logger.exception(f"Error handling request: {e}")
        metric_error = str(e)
        response = _error_response(request_id, e)
    _record_metric(method, (time.monotonic() - metric_start) * 1000.0, metric_error)

    # Notifications (no id, e.g. Evict) get no reply — a null-id response would
    # fail every in-flight request on the Java reader.
    if request_id is not None:
        _write_response(response)


def _init_pyroscope() -> None:
    """Start continuous profiling when PYROSCOPE_SERVER_ADDRESS is set.

    Tags inherited via PYROSCOPE_TAGS (k=v,k=v) are forwarded verbatim; a
    `runtime=python` tag is added so flame graphs in the shared `modcli`
    application can be sliced by which RPC subprocess produced them.
    """
    server = os.environ.get("PYROSCOPE_SERVER_ADDRESS")
    if not server:
        return
    try:
        import pyroscope  # type: ignore[import-not-found]
    except ImportError:
        logger.warning("PYROSCOPE_SERVER_ADDRESS set but pyroscope-io not installed; profiling disabled")
        return
    tags: Dict[str, str] = {"runtime": "python"}
    for pair in os.environ.get("PYROSCOPE_TAGS", "").split(","):
        if "=" in pair:
            k, v = pair.split("=", 1)
            tags[k.strip()] = v.strip()
    pyroscope.configure(
        application_name=os.environ.get("PYROSCOPE_APPLICATION_NAME", "modcli"),
        server_address=server,
        tags=tags,
    )


_METRICS_HEADER = ['timestamp', 'method', 'duration_ms', 'error', 'memory_used_bytes',
                   'memory_max_bytes', 'local_objects', 'remote_objects', 'refs']


def _init_metrics_csv(path: str) -> None:
    """Open the per-call metrics CSV and write its header. Best-effort: a failure here
    disables metrics but never blocks the server."""
    global _metrics_file, _metrics_writer
    try:
        _metrics_file = open(path, 'w', newline='')
        _metrics_writer = csv.writer(_metrics_file)
        _metrics_writer.writerow(_METRICS_HEADER)
        _metrics_file.flush()
    except OSError as e:
        logger.warning(f"metrics-csv: cannot open {path!r}: {e} - metrics disabled")
        _metrics_file = _metrics_writer = None


def _rss_bytes():
    """Best-effort (current, peak) RSS in bytes; blank without /proc or the resource module (Windows).
    The RewriteRpcProcess RSS sampler is the source of truth; these columns just annotate each row."""
    current = ''
    peak = ''
    try:
        with open('/proc/self/statm') as f:
            current = int(f.read().split()[1]) * os.sysconf('SC_PAGE_SIZE')
    except (OSError, ValueError, IndexError):
        pass
    if resource is not None:
        maxrss = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss
        # macOS reports ru_maxrss in bytes; Linux and most others in kilobytes.
        peak = maxrss if sys.platform == 'darwin' else maxrss * 1024
        if current == '':
            current = peak
    return current, peak


def _record_metric(method: str, duration_ms: float, error: str) -> None:
    """Append one row of timing + cache residency. refs counts both connection-scoped ref
    tables, the ones handle_evict rolls back: what Java sent us and what we sent Java."""
    if _metrics_writer is None:
        return
    used, peak = _rss_bytes()
    with _metrics_lock:
        if _metrics_writer is None:
            return
        try:
            _metrics_writer.writerow([
                datetime.now(timezone.utc).isoformat(), method, f"{duration_ms:.0f}", error,
                used, peak, len(local_objects), len(remote_objects),
                len(remote_refs) + len(local_refs)])
            _metrics_file.flush()
        except OSError as e:
            logger.warning(f"metrics-csv: write failed: {e}")


def _close_metrics() -> None:
    global _metrics_file, _metrics_writer
    with _metrics_lock:
        if _metrics_file is not None:
            try:
                _metrics_file.flush()
                _metrics_file.close()
            except OSError:
                pass
        _metrics_file = _metrics_writer = None


# Exit status for a fault, distinguishing it from the 0 of a host-closed stream.
# Matches the JS server's `process.on('uncaughtException') -> process.exit(8)`.
FATAL_EXIT_CODE = 8


def main():
    """Main entry point for the RPC server."""
    global _trace_rpc

    parser = argparse.ArgumentParser(description='OpenRewrite Python RPC Server')
    parser.add_argument('--log-file', help='Log file path')
    parser.add_argument('--metrics-csv', help='Metrics CSV output path')
    parser.add_argument('--trace-rpc-messages', action='store_true', help='Enable RPC message tracing')
    parser.add_argument('--recipe-install-dir', help='Directory where recipe pip packages are installed')
    parser.add_argument('--child-bundle',
                        help='Run as a single-bundle child scoped to this distribution name')
    parser.add_argument('--attribution-name',
                        help='Label this child\'s recipes with this identity (a local install\'s '
                             'supplied path) instead of the distribution name')
    args = parser.parse_args()

    _init_pyroscope()

    if args.metrics_csv:
        _init_metrics_csv(args.metrics_csv)

    if args.recipe_install_dir:
        global _recipe_install_dir
        _recipe_install_dir = Path(args.recipe_install_dir)

    if args.child_bundle:
        global _child_bundle
        _child_bundle = args.child_bundle

    if args.attribution_name:
        global _attribution_name
        _attribution_name = args.attribution_name

    if args.log_file:
        file_handler = logging.FileHandler(args.log_file)
        file_handler.setFormatter(logging.Formatter('%(asctime)s - %(levelname)s - %(message)s'))
        logger.addHandler(file_handler)

    if args.trace_rpc_messages:
        logger.setLevel(logging.DEBUG)
        _trace_rpc = True

    logger.info("Python RPC server starting...")

    exit_code = 0
    try:
        while True:
            message = read_message()
            if message is None:
                break
            _serve(message)
    except _ProtocolError as e:
        logger.error(f"Protocol error, cannot continue: {e}")
        exit_code = FATAL_EXIT_CODE
    except Exception as e:
        logger.exception(f"Fatal error: {e}")
        exit_code = FATAL_EXIT_CODE

    # No ty-types cleanup needed here — clients are scoped per parse batch

    _close_metrics()
    logger.info("Python RPC server shutting down...")

    if exit_code:
        sys.exit(exit_code)


if __name__ == '__main__':
    main()
