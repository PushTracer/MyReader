"""Cancellable Windows change notifications for local library roots."""

import ctypes
import logging
from pathlib import Path
import stat
import struct
import sys
import threading
import time
from ctypes import wintypes


_LOG = logging.getLogger(__name__)
_NOTIFY_RECORD = struct.Struct("<III")
_BUFFER_SIZE = 64 * 1024
_MAX_PATHS = 4096
_DEBOUNCE_SECONDS = 0.25
_MAX_BATCH_SECONDS = 1.0
_INFINITE = 0xFFFFFFFF
_WAIT_TIMEOUT = 258
_ERROR_IO_PENDING = 997
_ERROR_NOTIFY_ENUM_DIR = 1022


class _Overlapped(ctypes.Structure):
    _fields_ = [
        ("internal", ctypes.c_size_t), ("internal_high", ctypes.c_size_t),
        ("offset", wintypes.DWORD), ("offset_high", wintypes.DWORD),
        ("event", wintypes.HANDLE),
    ]


class _WindowsApi:
    def __init__(self):
        kernel = ctypes.WinDLL("kernel32", use_last_error=True)
        dword, handle, boolean = wintypes.DWORD, wintypes.HANDLE, wintypes.BOOL
        overlapped = ctypes.POINTER(_Overlapped)
        count = ctypes.POINTER(dword)

        def bind(name, result, *args):
            function = getattr(kernel, name)
            function.restype = result
            function.argtypes = args
            return function

        self.drive_type = bind("GetDriveTypeW", wintypes.UINT, wintypes.LPCWSTR)
        self.open_directory = bind("CreateFileW", handle, wintypes.LPCWSTR, dword, dword,
                                   wintypes.LPVOID, dword, dword, handle)
        self.create_event = bind("CreateEventW", handle, wintypes.LPVOID, boolean, boolean, wintypes.LPCWSTR)
        self.reset_event = bind("ResetEvent", boolean, handle)
        self.set_event = bind("SetEvent", boolean, handle)
        self.close_handle = bind("CloseHandle", boolean, handle)
        self.read_changes = bind("ReadDirectoryChangesW", boolean, handle, wintypes.LPVOID, dword, boolean,
                                 dword, count, overlapped, wintypes.LPVOID)
        self.get_result = bind("GetOverlappedResult", boolean, handle, overlapped, count, boolean)
        self.cancel = bind("CancelIoEx", boolean, handle, overlapped)
        self.wait = bind("WaitForMultipleObjects", dword, dword, ctypes.POINTER(handle), boolean, dword)


def _changed_paths(root, data):
    """Decode one FILE_NOTIFY_INFORMATION buffer or signal reconciliation on overflow."""
    paths = set()
    offset = 0
    while offset + _NOTIFY_RECORD.size <= len(data):
        next_offset, action, name_length = _NOTIFY_RECORD.unpack_from(data, offset)
        start = offset + _NOTIFY_RECORD.size
        end = start + name_length
        if not name_length or name_length % 2 or end > len(data):
            break
        name = data[start:end].decode("utf-16-le", errors="surrogatepass")
        relative = Path(name)
        if not relative.anchor and relative.parts and all(not part.startswith(".") for part in relative.parts):
            path = root / relative
            # NTFS reports directory timestamps as modified when a child changes.
            # Directory name events still trigger subtree scans.
            try:
                directory_modified = action == 3 and stat.S_ISDIR(path.lstat().st_mode)
            except OSError:
                directory_modified = False
            if not directory_modified:
                paths.add(path)
        if next_offset == 0:
            return paths
        if next_offset < end - offset or next_offset % 4:
            break
        offset += next_offset
    return None


class WindowsDirectoryWatcher:
    """Debounce subtree changes per root. The callback should only enqueue work."""

    def __init__(self, roots, on_changes):
        self._roots = tuple(dict.fromkeys(roots))
        self._on_changes = on_changes
        self._lifecycle = threading.Lock()
        self._active_lock = threading.Lock()
        self._active = set()
        self._closed = threading.Event()
        self._threads = []
        self._stop_handle = None

    @property
    def active_roots(self):
        with self._active_lock:
            return frozenset(self._active)

    def start(self):
        if sys.platform != "win32":
            return
        with self._lifecycle:
            if self._stop_handle or self._closed.is_set():
                return
            try:
                self._api = _WindowsApi()
                self._stop_handle = self._api.create_event(None, True, False, None)
            except (AttributeError, OSError):
                return
            if not self._stop_handle:
                return
            ready_events = []
            for root in self._roots:
                # DRIVE_REMOVABLE, DRIVE_FIXED, DRIVE_RAMDISK. UNC and mapped network
                # roots keep the periodic reconciler, including when disconnected.
                if not root.anchor or self._api.drive_type(root.anchor) not in (2, 3, 6):
                    continue
                ready = threading.Event()
                thread = threading.Thread(target=self._watch, args=(root, ready), daemon=True,
                                          name="MyReader directory watcher")
                thread.start()
                self._threads.append(thread)
                ready_events.append(ready)
            deadline = time.monotonic() + 1
            for ready in ready_events:
                ready.wait(max(0, deadline - time.monotonic()))

    def close(self):
        with self._lifecycle:
            self._closed.set()
            if self._stop_handle:
                self._api.set_event(self._stop_handle)
                for thread in self._threads:
                    thread.join()
                self._api.close_handle(self._stop_handle)
                self._stop_handle = None
                self._threads.clear()

    def _notify(self, root, paths):
        if self._closed.is_set():
            return
        try:
            self._on_changes(root, None if paths is None else frozenset(paths))
        except Exception:
            _LOG.exception("Directory change callback failed for %s", root)

    def _watch(self, root, ready):
        api = self._api
        directory = event = None
        pending = False
        overlapped = _Overlapped()
        size = wintypes.DWORD()
        try:
            # FILE_LIST_DIRECTORY, share read/write/delete, OPEN_EXISTING,
            # FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OVERLAPPED.
            name = str(root)
            if len(name) >= 248 and not name.startswith("\\\\?\\"):
                name = "\\\\?\\" + name
            directory = api.open_directory(name, 0x0001, 0x0007, None, 3, 0x42000000, None)
            if directory == ctypes.c_void_p(-1).value:
                directory = None
            if not directory:
                return
            event = api.create_event(None, True, False, None)
            if not event:
                return
            buffer = ctypes.create_string_buffer(_BUFFER_SIZE)
            handles = (wintypes.HANDLE * 2)(self._stop_handle, event)
            batch, started, deadline = set(), None, None
            while not self._closed.is_set():
                if not pending:
                    api.reset_event(event)
                    overlapped = _Overlapped(event=event)
                    # File/dir names, attributes, size, last write and creation.
                    if not api.read_changes(directory, buffer, len(buffer), True, 0x5F, None,
                                            ctypes.byref(overlapped), None):
                        if ctypes.get_last_error() != _ERROR_IO_PENDING:
                            return
                    pending = True
                    if not ready.is_set():
                        with self._active_lock:
                            self._active.add(root)
                        ready.set()

                now = time.monotonic()
                if deadline is not None and now >= deadline:
                    self._notify(root, batch)
                    batch, started, deadline = set(), None, None
                timeout = _INFINITE if deadline is None else max(1, int((deadline - now) * 1000 + 1))
                result = api.wait(2, handles, False, timeout)
                if result == 0:
                    return
                if result == _WAIT_TIMEOUT:
                    continue
                if result != 1:
                    return
                pending = False
                if api.get_result(directory, ctypes.byref(overlapped), ctypes.byref(size), False):
                    changes = _changed_paths(root, buffer[:size.value])
                elif ctypes.get_last_error() == _ERROR_NOTIFY_ENUM_DIR:
                    changes = None
                else:
                    return
                if not changes and changes is not None:
                    continue
                if changes is None:
                    batch = None
                elif batch is not None:
                    batch.update(changes)
                    if len(batch) > _MAX_PATHS:
                        batch = None
                now = time.monotonic()
                if started is None:
                    started = now
                deadline = min(started + _MAX_BATCH_SECONDS, now + _DEBOUNCE_SECONDS)
        finally:
            with self._active_lock:
                was_active = root in self._active
                self._active.discard(root)
            ready.set()
            if pending:
                # The buffer and OVERLAPPED remain alive until the cancelled I/O completes.
                api.cancel(directory, ctypes.byref(overlapped))
                api.get_result(directory, ctypes.byref(overlapped), ctypes.byref(size), True)
            if event:
                api.close_handle(event)
            if directory:
                api.close_handle(directory)
            if was_active:
                self._notify(root, None)
