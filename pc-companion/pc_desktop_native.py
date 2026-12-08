"""Windows desktop instance handoff and native file intake."""

import ctypes
import hmac
import json
import os
import secrets
import socket
import stat
import tempfile
import threading
import time
from contextlib import suppress
from pathlib import Path

from pc_engines import _COMIC_ZIP_POOL, is_in_vault, safe_filename, safe_path


class DesktopInstance:
    """Hold an OS-owned file lock and accept authenticated loopback activations."""

    def __init__(self, directory):
        self.directory = Path(directory)
        self.lock_file = None
        self.listener = None
        self.thread = None
        self.endpoint = self.directory / "desktop-instance.json"

    def claim(self):
        import msvcrt

        self.directory.mkdir(parents=True, exist_ok=True)
        self.lock_file = (self.directory / "desktop.lock").open("a+b")
        self.lock_file.seek(0)
        try:
            msvcrt.locking(self.lock_file.fileno(), msvcrt.LK_NBLCK, 1)
        except OSError:
            self.lock_file.close()
            self.lock_file = None
            return False
        self.endpoint.unlink(missing_ok=True)
        return True

    def listen(self, activate):
        from pc_engines import atomic_json

        secret = secrets.token_hex(32)
        self.listener = socket.socket()
        self.listener.bind(("127.0.0.1", 0))
        self.listener.listen(8)
        self.listener.settimeout(0.25)
        atomic_json(self.endpoint, {"port": self.listener.getsockname()[1], "secret": secret, "pid": os.getpid()})

        def receive():
            while True:
                try:
                    client, _ = self.listener.accept()
                except TimeoutError:
                    continue
                except OSError:
                    return
                with client:
                    client.settimeout(2)
                    try:
                        with client.makefile("rb") as stream:
                            request = json.loads(stream.readline(131_073))
                        paths = request["paths"]
                        token = request["secret"]
                        if (not isinstance(token, str) or not token.isascii() or not hmac.compare_digest(token, secret)
                                or not isinstance(paths, list) or len(paths) > 64
                                or any(not isinstance(path, str) or len(path) > 32767 for path in paths)):
                            continue
                        activate(paths)
                        client.sendall(b"OK\n")
                    except (OSError, ValueError, TypeError, KeyError):
                        continue

        self.thread = threading.Thread(target=receive, name="MyReader desktop activation", daemon=True)
        self.thread.start()

    def forward(self, paths):
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            try:
                target = json.loads(self.endpoint.read_text(encoding="utf-8"))
                packet = json.dumps({"secret": target["secret"], "paths": paths}).encode() + b"\n"
                if len(paths) > 64 or len(packet) > 131_072:
                    raise ValueError("Too many paths to open in the running desktop")
                pid = target.get("pid")
                if type(pid) is int and 0 < pid < 2 ** 32:
                    ctypes.windll.user32.AllowSetForegroundWindow(ctypes.c_uint32(pid))
                with socket.create_connection(("127.0.0.1", target["port"]), timeout=1) as client:
                    client.sendall(packet)
                    with client.makefile("rb") as stream:
                        if stream.readline(4) == b"OK\n":
                            return
            except (OSError, KeyError, json.JSONDecodeError):
                pass
            time.sleep(0.1)
        raise RuntimeError("The running MyReader desktop did not accept the activation")

    def close(self):
        if self.listener is not None:
            self.listener.close()
        if self.thread is not None:
            self.thread.join()
            self.thread = None
        self.listener = None
        if self.lock_file is not None:
            with suppress(OSError):
                self.endpoint.unlink(missing_ok=True)
            self.lock_file.close()
            self.lock_file = None


def _regular_entry(path):
    info = path.lstat()
    if not (stat.S_ISREG(info.st_mode) or stat.S_ISDIR(info.st_mode)) or (
            getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT):
        raise ValueError("Links and special files cannot be imported")
    return stat.S_ISDIR(info.st_mode)


def _folder_files(path, extensions, *, move):
    pending = [path]
    total = 0
    comic = (path / ".myreader_comic").is_file()
    while pending:
        directory = pending.pop()
        with os.scandir(directory) as entries:
            for entry in entries:
                total += 1
                if total > 10_000:
                    raise ValueError("A dropped folder can have at most 10,000 entries")
                if entry.name.startswith(".") and not move and not (comic and entry.name == ".myreader_comic"):
                    continue
                child = Path(entry.path)
                if is_in_vault(child):
                    raise ValueError("A private vault cannot be imported")
                if _regular_entry(child):
                    pending.append(child)
                elif child.suffix.lower() in extensions or (comic and child.name == ".myreader_comic"):
                    yield child


def _linked_destination(path, root, dest, files):
    # Look only at names that the existing collision rule could have assigned.
    for suffix in range(10_000):
        candidate = root / (path.name if suffix == 0 else f"{path.stem}_{suffix}{path.suffix}")
        if candidate == dest:
            return None
        if not safe_path(candidate, root):
            continue
        with suppress(OSError):
            if files is None:
                if candidate.samefile(path):
                    return candidate
            elif candidate.is_dir() and all(
                safe_path(candidate / relative, candidate) and file.samefile(candidate / relative)
                for file, relative in ((file, file.relative_to(path)) for file in files)
            ):
                return candidate
    return None


def ingest_paths(index, paths, mode, extensions):
    """Link or rename native files into the local library without copying their contents."""
    if mode not in ("add", "move"):
        raise ValueError("Invalid import mode")
    targets, failures = [], []
    with index.storage_write():
        for raw in paths:
            path = Path(raw)
            try:
                path = Path(os.path.abspath(path))
                directory = _regular_entry(path)
                resolved = path.resolve(strict=True)
                if resolved != path or is_in_vault(resolved) or path.name.startswith("."):
                    raise ValueError("Links and private paths cannot be imported")
                if index._is_scan_path(path):
                    targets.append((path, directory))
                    continue
                root = index.primary_dir
                if directory and any(scan == path or scan.is_relative_to(path) or path.is_relative_to(scan)
                                     for scan in index.scan_dirs):
                    raise ValueError("The selected folder overlaps a library root")
                files = None
                if directory:
                    files = list(_folder_files(path, extensions, move=mode == "move"))
                    if not files:
                        raise ValueError("No supported files in the folder")
                elif path.suffix.lower() not in extensions:
                    raise ValueError("Unsupported file type")
                with index._lock:
                    dest = index._upload_destination(root / safe_filename(path.name), None)
                    if mode == "add" and (linked := _linked_destination(path, root, dest, files)) is not None:
                        targets.append((linked, directory))
                        continue
                    if mode == "move":
                        _COMIC_ZIP_POOL.invalidate(path)
                        path.rename(dest)
                    elif directory:
                        with tempfile.TemporaryDirectory(prefix=".desktop-import-", dir=root) as temp:
                            stage = Path(temp) / "folder"
                            for file in files:
                                linked = stage / file.relative_to(path)
                                linked.parent.mkdir(parents=True, exist_ok=True)
                                os.link(file, linked)
                            stage.rename(dest)
                    else:
                        os.link(path, dest)
                    targets.append((dest, directory))
            except (OSError, ValueError, RuntimeError) as exc:
                failures.append(f"{path.name}: {exc}")
        if targets:
            index.rescan()
        with index._lock:
            items = [{"id": item["id"], "direct": any(Path(item["_path"]) == target for target, _ in targets)}
                     for item in index._items_by_id.values()
                     if any(Path(item["_path"]) == target or (directory and Path(item["_path"]).is_relative_to(target))
                            for target, directory in targets)]
    return {"items": items, "errors": failures}
