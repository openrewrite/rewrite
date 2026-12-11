"""Facade orchestration: bundles isolated from each other.

Installed bundles are keyed by distribution name, attached ones by the path of the venv their caller
built. The first installed bundle is hosted in the facade's own process when nothing else is loaded.
Every other bundle runs behind its own child, spawned on demand. Recipe ownership is first-wins across installed bundles,
and an attached bundle overrides it.

``activate`` hosts a bundle in this process, and ``None`` gives every bundle a child. It is
injected rather than imported: the server runs as ``__main__`` under ``python -m rewrite.rpc.server``,
so importing it by name here binds a second module object with its own, empty marketplace.
``venv_ops`` and ``spawn`` are injectable for testing.
"""
import os
from pathlib import Path

from rewrite.discovery import _normalize_package_name
from rewrite.rpc import venv_manager
from rewrite.rpc.child_connection import ChildConnection, child_command


class BundleChildren:
    def __init__(self, python_executable, venvs_root, upstream, *, activate, spawn=None,
                 venv_ops=None, on_child_replaced=None):
        self._python = python_executable
        self._venvs_root = Path(venvs_root)
        self._upstream = upstream
        # A fresh child starts with empty ref maps, so whatever mirrors the old one has to go.
        self._on_child_replaced = on_child_replaced or (lambda bundle_dist: None)
        self._spawn = spawn or ChildConnection.spawn
        self._venv_ops = venv_ops or venv_manager
        self._activate = activate
        self._hosted = None     # the bundle this process runs itself, if any
        self._imported = None   # the bundle whose packages it has imported, after which it takes no other
        # A bundle is a distribution name or an attached venv's path.
        self._children = {}     # bundle -> child connection
        self._descriptors = {}  # bundle -> list[marketplace row]
        self._owner = {}        # recipe name -> bundle (see _claim_owners)
        self._versions = {}     # bundle -> resolved version
        self._attribution = {}  # bundle -> attribution name (a local install's supplied path)
        self._attached = {}     # attached venv path -> its normalized distribution name
        self._data_table_store = None  # cached SetDataTableStore params, broadcast to every child

    @staticmethod
    def _key(bundle: str) -> str:
        return os.path.normpath(bundle) if os.path.isabs(bundle) else _normalize_package_name(bundle)

    def _venv_dir(self, bundle_dist: str) -> Path:
        return Path(bundle_dist) if bundle_dist in self._attached else self._venvs_root / bundle_dist

    def _ensure_child(self, bundle_dist: str):
        child = self._children.get(bundle_dist)
        if child is None:
            cmd = child_command(self._venv_dir(bundle_dist), self._attached.get(bundle_dist, bundle_dist),
                                attribution_name=self._attribution.get(bundle_dist))
            child = self._spawn(cmd,
                                upstream=lambda m, p, b=bundle_dist: self._upstream(m, p, b),
                                exclude_paths=(str(self._venvs_root),))
            self._children[bundle_dist] = child
            if self._data_table_store is not None:
                child.request("SetDataTableStore", self._data_table_store)
        return child

    def set_data_table_store(self, params: dict) -> None:
        self._data_table_store = params
        for child in self._children.values():
            child.request("SetDataTableStore", params)

    def evict(self, bundles, params: dict) -> None:
        for bundle in bundles:
            child = self._children.get(bundle)
            if child is not None:
                child.request("Evict", params)

    def broadcast_reset(self, params: dict) -> None:
        for child in self._children.values():
            child.request("Reset", params)

    def install(self, bundle_dist: str, spec: str, force: bool = False, attribution_name=None):
        """Create/reuse the bundle's venv, install ``spec``, activate its recipes, cache them.

        ``attribution_name`` labels the recipes with the identity the host keys the bundle by (a
        local install's supplied path); by default they carry the distribution's own name.
        """
        bundle_dist = _normalize_package_name(bundle_dist)
        if attribution_name:
            self._forget_attached(attribution_name)
        if self._hosted == bundle_dist and self._attribution.get(bundle_dist) != attribution_name:
            self._hosted = None  # activation attributes only the recipes new to the marketplace
        running = (self._versions.get(bundle_dist), self._attribution.get(bundle_dist))
        venv_dir = self._venv_dir(bundle_dist)
        if not self._venv_ops.is_usable_venv(venv_dir):
            if self._hosted == bundle_dist:
                self._hosted = None  # its modules were imported from the venv being replaced
            self._close_child(bundle_dist)
            self._venv_ops.create_venv(self._python, venv_dir, clear=venv_dir.exists())
        self._venv_ops.install_into_venv(venv_dir, spec, force=force)
        self._attribution[bundle_dist] = attribution_name   # None for a registry spec
        version = self._venv_ops.installed_version(venv_dir, bundle_dist)
        # A running child keeps the modules it imported and the attribution it was started with.
        # A forced install replaces the files even when the version stays the same.
        if force or (version, attribution_name) != running:
            self._close_child(bundle_dist)
        try:
            return self._load(bundle_dist, version)
        except BaseException:
            if bundle_dist not in self._descriptors:
                self._forget(bundle_dist)
            elif getattr(self._children.get(bundle_dist), "broken", False):
                self._close_child(bundle_dist)
            raise

    def attach(self, bundle_dist: str, venv: str, attribution_name: str):
        """Spawn the bundle's child on ``venv``, a venv the caller built and keeps current.

        Every attach starts a fresh child, because the caller may have rebuilt the venv in place. Any
        other bundle under the same ``attribution_name`` is let go.
        """
        if not os.path.isabs(venv) or not self._venv_ops.is_usable_venv(Path(venv)):
            raise ValueError(f"'{venv}' is not a usable venv")
        key = self._key(venv)
        bundle_dist = _normalize_package_name(bundle_dist)
        version = self._venv_ops.installed_version(Path(key), bundle_dist)
        if version is None:
            raise ValueError(f"'{bundle_dist}' is not installed in '{venv}'")
        for previous in {key, *(k for k, a in self._attribution.items() if a == attribution_name)}:
            self._forget(previous)
        self._attached[key] = bundle_dist
        self._attribution[key] = attribution_name
        try:
            return self._load(key, version)
        except BaseException:
            self._forget(key)
            raise

    def _close_child(self, key: str) -> None:
        """Stop the bundle's child, if it has one. The next request spawns a fresh one."""
        child = self._children.pop(key, None)
        if child is not None:
            child.close()
            self._on_child_replaced(key)

    def _forget_attached(self, attribution_name: str) -> None:
        for key in [k for k in self._attached if self._attribution.get(k) == attribution_name]:
            self._forget(key)

    def _load(self, key: str, version):
        rows = self._discover(key)
        self._versions[key] = version
        self._descriptors[key] = rows
        self._claim_owners()
        return self._descriptors[key]

    def _discover(self, key: str):
        """Bring a bundle's recipes within reach and return its marketplace rows.

        A bundle installed on its own has nothing to conflict with, so it is hosted here rather
        than behind a child of its own. It stays hosted when more bundles arrive, since the host may
        already hold recipes prepared here. Imports are permanent, so a process hosts one bundle,
        and only while the modules it imported are current. An attached venv may be rebuilt in place,
        so an attached bundle is never hosted.
        """
        venv_dir = self._venv_dir(key)
        if (self._activate is not None and key not in self._attached
                and (self._hosted == key or (self._imported is None and not self._children))
                and self._venv_ops.built_by_running_interpreter(venv_dir)):
            self._imported = key  # even an activation that fails may have imported part of it
            rows = self._activate(venv_dir, key, self._attribution.get(key))
            self._hosted = key
            return rows
        return self._ensure_child(key).request("GetMarketplace", {})

    def hosts(self, bundle: str) -> bool:
        return self._hosted == self._key(bundle)

    def hosting(self) -> bool:
        return self._hosted is not None

    def hosts_every_bundle(self) -> bool:
        """True when no installed bundle runs behind a child, so no request needs routing."""
        return self._descriptors.keys() <= {self._hosted}

    def _claim_owners(self) -> None:
        self._owner = {}
        for key, rows in self._descriptors.items():
            for row in rows:
                name = row["descriptor"]["name"]
                if key in self._attached:
                    self._owner[name] = key
                else:
                    self._owner.setdefault(name, key)

    def _forget(self, key: str) -> None:
        if self._hosted == key:
            self._hosted = None  # _imported still names it, since its modules stay here
        self._close_child(key)
        self._descriptors.pop(key, None)
        self._versions.pop(key, None)
        self._attribution.pop(key, None)
        self._attached.pop(key, None)
        self._claim_owners()

    def marketplace(self):
        """Installed bundles list a recipe once, first-wins. An attached bundle's rows are always
        listed, so the host-side reader keyed by its source path finds them."""
        merged, seen = [], set()
        for key, rows in self._descriptors.items():
            for row in rows:
                name = row["descriptor"]["name"]
                identity = (name, row.get("packageName")) if key in self._attached else name
                if identity in seen:
                    continue
                seen.add(identity)
                merged.append(row)
        return merged

    def owner(self, recipe_name: str):
        return self._owner.get(recipe_name)

    def resolved_version(self, bundle: str):
        return self._versions.get(self._key(bundle))

    def request(self, bundle: str, method: str, params: dict):
        key = self._key(bundle)
        if key not in self._descriptors:
            raise ValueError(f"No bundle '{bundle}' is installed")
        return self._ensure_child(key).request(method, params)

    def uninstall(self, bundle: str) -> None:
        """Drop the bundle and its child. An attached venv belongs to its caller, so it stays on disk."""
        key = self._key(bundle)
        attached = key in self._attached
        venv_dir = self._venv_dir(key)
        self._forget(key)
        if not attached:
            self._venv_ops.remove_venv(venv_dir)

    def shutdown(self) -> None:
        for child in self._children.values():
            child.close()
        self._children.clear()
