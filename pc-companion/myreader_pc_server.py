#!/usr/bin/env python3
"""
MyReader PC Companion Storage Server (Zero Third-Party Dependencies)
--------------------------------------------------------------------
Turns any Windows / macOS / Linux PC into a high-capacity LAN storage &
live-streaming node for MyReader Android phones and tablets.

Features:
- UDP auto-discovery beacon on port 18924 (Android MyReader discovers PC automatically)
- Multi-threaded HTTP/1.1 with RFC 7233 Range (206 Partial Content) for instant 4K video streaming
- Streaming Phone -> PC file offload (POST /api/upload) with constant 64KB RAM usage
- Persistent reading progress, folder tags & bookmarks (.myreader_pc_meta.json)
- Built-in modern PC Web Management Dashboard (http://localhost:18923/)
"""

import argparse
import base64
import ctypes
import errno
import hashlib
import html
import ipaddress
import json
import math
import mimetypes
import os
import re
import shutil
import socket
import stat
import struct
import subprocess
import sys
import threading
import time
import urllib.parse
import uuid
import webbrowser
import xml.etree.ElementTree as ET
from collections import deque
from contextlib import ExitStack, contextmanager, suppress
from http.client import HTTPConnection, HTTPException
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from socketserver import ThreadingMixIn
from urllib.error import URLError
from xml.parsers.expat import ExpatError
from zipfile import BadZipFile

from pc_engines import (
    CHUNK_SIZE, LAN_IPV4_NETWORKS, LEGADO_DOWNLOAD_LIMIT, THUMB_DIR_NAME, VAULT_NAME,
    ComicArchiveParser, DocxParser, ImageExifReader,
    PcBackgroundTaskManager, PcLanPeerManager, PcPdfToolkit, PcReadingStats, PcRemotePreviewCache,
    PcReverseBridgeManager, PcStorageAnalyzer, PcThumbnailManager, PcWebNovelScraper, PeerAddressForbidden, PptxParser,
    RemotePreviewTooLarge, TextBookParser, WebDownloadTooLarge,
    atomic_json, copy_chunks, download_comic_to_cbz, fetch_legado_json, fetch_online_image,
    is_in_vault, online_image_user_agent, parse_legado_sources, safe_filename, safe_path, source_identity,
    source_type, staged_path,
)

DEFAULT_HTTP_PORT = 18923
DEFAULT_STORAGE_DIR = Path.home() / "MyReaderStorage"
TRANSFER_FOLDER = "移动端转存"
DISCOVERY_UDP_PORT = 18924
EXCLUDED_IPV4_NETWORKS = tuple(ipaddress.IPv4Network(network) for network in (
    "127.0.0.0/8", "169.254.0.0/16", "198.18.0.0/15",
))
STATIC_DIR = Path(getattr(sys, "_MEIPASS", Path(__file__).resolve().parent)) / "static"
STATIC_MIME = {
    ".html": "text/html; charset=utf-8", ".css": "text/css; charset=utf-8",
    ".js": "text/javascript; charset=utf-8", ".mjs": "text/javascript; charset=utf-8",
    ".svg": "image/svg+xml", ".png": "image/png", ".wasm": "application/wasm",
    ".woff2": "font/woff2",
}

EXT_TO_MEDIA_TYPE = {
    ".pdf": "PDF",
    ".jpg": "IMAGE", ".jpeg": "IMAGE", ".png": "IMAGE", ".webp": "IMAGE",
    ".gif": "IMAGE", ".bmp": "IMAGE", ".heic": "IMAGE", ".heif": "IMAGE",
    ".txt": "TEXT", ".md": "TEXT",
    ".epub": "EPUB",
    ".cbz": "COMIC", ".zip": "COMIC",
    ".docx": "WORD",
    ".pptx": "PPT",
    ".mp4": "VIDEO", ".mkv": "VIDEO", ".webm": "VIDEO", ".mov": "VIDEO", ".avi": "VIDEO",
}

MEDIA_TO_EXT = {
    "PDF": ".pdf", "VIDEO": ".mp4", "TEXT": ".txt", "TXT": ".txt", "EPUB": ".epub",
    "IMAGE": ".jpg", "WORD": ".docx", "DOCX": ".docx", "PPT": ".pptx", "PPTX": ".pptx",
    "COMIC": ".cbz",
}


def now_ms():
    return int(time.time() * 1000)


def public_item(item):
    return {key: value for key, value in item.items() if key != "_path"}


class ApiError(Exception):
    def __init__(self, status, message):
        super().__init__(message)
        self.status = status


class ThreadingHTTPServer(ThreadingMixIn, HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


class EmbeddedHTTPServer(ThreadingHTTPServer):
    daemon_threads = False

    def __init__(self, *args, **kwargs):
        self._connections = set()
        self._connections_lock = threading.Lock()
        self._closing = False
        super().__init__(*args, **kwargs)

    def server_bind(self):
        if sys.platform == "win32":
            # Winsock's address reuse can allow two servers to bind the same port.
            self.allow_reuse_address = False
            self.socket.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        super().server_bind()

    def get_request(self):
        request, address = super().get_request()
        with self._connections_lock:
            self._connections.add(request)
        return request, address

    def shutdown_request(self, request):
        with self._connections_lock:
            try:
                super().shutdown_request(request)
            finally:
                self._connections.discard(request)

    def handle_error(self, request, client_address):
        if not self._closing or not isinstance(sys.exc_info()[1], OSError):
            super().handle_error(request, client_address)

    def server_close(self):
        with self._connections_lock:
            self._closing = True
            for request in self._connections:
                try:
                    request.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass
                # Winsock requires closing the handle to interrupt a pending read.
                # Socket.makefile() can otherwise defer socket.close().
                try:
                    socket.close(request.detach())
                except OSError:
                    pass
        super().server_close()


def storage_config_path(override=None):
    configured = override or os.environ.get("MYREADER_CONFIG_FILE")
    if configured:
        return Path(configured).expanduser().resolve()
    if sys.platform == "win32":
        return Path(os.environ.get("APPDATA", Path.home())) / "MyReader" / "config.json"
    return Path.home() / ".config" / "myreader" / "config.json"


def _storage_path(value):
    if not isinstance(value, str) or not value.strip() or "\x00" in value:
        raise ValueError("请输入有效的仓库路径")
    path = Path(value.strip()).expanduser().absolute()
    try:
        resolved = path.resolve()
    except RuntimeError as exc:
        raise ValueError("无法解析仓库路径") from exc
    if any(is_in_vault(candidate) or THUMB_DIR_NAME in (part.casefold() for part in candidate.parts)
           for candidate in (path, resolved)):
        raise ValueError("仓库位置不能设在保险箱或缩略图缓存内")
    return resolved


def configured_storage_dirs(storage_dirs=None, config_file=None):
    if isinstance(storage_dirs, (str, os.PathLike)):
        storage_dirs = [storage_dirs]
    if storage_dirs:
        return [Path(directory).expanduser() for directory in storage_dirs]
    try:
        config = json.loads(storage_config_path(config_file).read_text(encoding="utf-8"))
        primary = _storage_path(config["primaryDir"])
        if primary.is_dir():
            extras = config.get("extraDirs", [])
            dirs = [primary]
            if isinstance(extras, list):
                for extra in extras:
                    with suppress(OSError, ValueError):
                        path = _storage_path(extra)
                        if path.is_dir():
                            dirs.append(path)
            return dirs
    except (OSError, ValueError, TypeError, KeyError, RuntimeError):
        pass
    return [DEFAULT_STORAGE_DIR]


class PcLibraryIndex:
    SCAN_INTERVAL_SECONDS = 5.0
    PROGRESS_FIELDS = ("lastPosition", "totalUnits", "progress", "lastOpenedAt")
    PROGRESS_HISTORY_LIMIT = 4096
    NOVEL_SOURCES_SEED_VERSION = 2
    NOVEL_SOURCES_SEED_KEYS = {"novelSourcesSeeded", "novelSourcesSeededVersion"}
    NOVEL_SOURCES_V2_ADDITIONS = {
        "builtin_novel_zongheng", "builtin_novel_sfacg", "builtin_novel_jjwxc", "builtin_comic_mangadex",
    }

    def __init__(self, primary_dir: Path, extra_dirs: list[Path], device_name: str, *, config_file=None):
        self.primary_dir = primary_dir.resolve()
        if any(is_in_vault(root.resolve()) for root in (primary_dir, *extra_dirs)):
            raise ValueError("The vault cannot be a library storage root")
        self.scan_dirs = list(dict.fromkeys([self.primary_dir, *(d.resolve() for d in extra_dirs)]))
        if any(THUMB_DIR_NAME in (part.casefold() for part in root.parts) for root in self.scan_dirs):
            raise ValueError("The thumbnail cache cannot be a library storage root")
        for d in self.scan_dirs:
            d.mkdir(parents=True, exist_ok=True)

        self.device_name = device_name
        self.device_id = hashlib.sha256(f"{socket.gethostname()}:{self.primary_dir}".encode("utf-8")).hexdigest()[:32]
        self.config_file = storage_config_path(config_file)
        self.meta_file = self.primary_dir / ".myreader_pc_meta.json"
        self._lock = threading.RLock()
        self._library_version = 1
        self._progress_version = 1
        self._progress_changes = deque(maxlen=self.PROGRESS_HISTORY_LIMIT)
        self._scan_stop = threading.Event()
        self._scan_thread = None
        self._scan_lock = threading.Lock()
        self._comic_checks = {}
        self._scan_files = {}
        self._last_change_summary = ""
        self._active_storage_writes = 0
        self._relocating = False
        self._meta = self._load_meta()
        self._upgrade_novel_sources()
        if isinstance(device_id := self._meta.get("deviceId"), str) and device_id:
            self.device_id = device_id
        self._items_by_id: dict[str, dict] = {}
        self.vault = PcVault(self.primary_dir)
        self.thumbnails = PcThumbnailManager(self.primary_dir / THUMB_DIR_NAME)
        receipts = self.primary_dir / ".myreader_pc_tasks.json"
        self.tasks = PcBackgroundTaskManager(receipts if safe_path(receipts, self.primary_dir) else None)
        self.bridges = PcReverseBridgeManager(self.lan_device_info)
        self.lan = PcLanPeerManager(self.device_id, DISCOVERY_UDP_PORT,
                                    paired_peers=self._meta["pairedPeers"], save_peers=self._save_paired_peers,
                                    bridges=self.bridges)
        self._handshake_stop = threading.Event()
        self._handshake_thread = None
        self._firewall_lock = threading.Lock()
        self.remote_previews = PcRemotePreviewCache()
        try:
            with self._lock:
                self._items_by_id = self._scan_items()
        except BaseException:
            self.close()
            raise

    def _load_meta(self, root=None) -> dict:
        root = self.primary_dir if root is None else root
        path = root / self.meta_file.name
        result = {}
        if safe_path(path, root) and path.is_file():
            try:
                loaded = json.loads(path.read_text(encoding="utf-8"))
                if isinstance(loaded, dict):
                    result = loaded
            except (OSError, ValueError):
                pass
        for key in ("progress", "bookmarks", "pathIds", "settings", "readingStats"):
            if not isinstance(result.get(key), dict):
                result[key] = {}
        online_reads = result.get("onlineReads")
        if isinstance(online_reads, list):
            result["onlineReads"] = {item["key"]: item for item in online_reads
                                     if isinstance(item, dict) and isinstance(item.get("key"), str)}
        elif isinstance(online_reads, dict):
            result["onlineReads"] = {key: item for key, item in online_reads.items() if isinstance(item, dict)}
        else:
            result["onlineReads"] = {}
        if not isinstance(result.get("pairedPeers"), list):
            result["pairedPeers"] = []
        if not isinstance(result.get("novelSources"), list):
            result.pop("novelSources", None)
        return result

    def _save_meta(self):
        if not safe_path(self.meta_file, self.primary_dir):
            raise OSError("Metadata path is outside storage")
        atomic_json(self.meta_file, self._meta)

    def _upgrade_novel_sources(self):
        settings = self._meta["settings"]
        version = settings.get("novelSourcesSeededVersion")
        if type(version) is not int:
            version = 1 if settings.get("novelSourcesSeeded") else 0
        if version >= self.NOVEL_SOURCES_SEED_VERSION:
            return
        existing = {source["id"]: source for source in self._meta.get("novelSources", [])}
        builtins = {source["id"]: source for source in PcWebNovelScraper.default_sources()}
        if version == 1:
            additions = {key: source for key, source in builtins.items() if key in self.NOVEL_SOURCES_V2_ADDITIONS}
            sources = {**additions, **existing}
        else:
            sources = {**existing, **{key: source for key, source in builtins.items() if key not in existing}}
        self._meta["novelSources"] = list(sources.values())
        settings.update(novelSourcesSeeded=True, novelSourcesSeededVersion=self.NOVEL_SOURCES_SEED_VERSION)
        self._save_meta()

    def _set_meta(self, key, value):
        previous = self._meta.get(key)
        self._meta[key] = value
        try:
            self._save_meta()
        except Exception:
            if previous is None:
                self._meta.pop(key, None)
            else:
                self._meta[key] = previous
            raise

    def _save_paired_peers(self, peers):
        with self._lock:
            self._set_meta("pairedPeers", peers)

    def _stable_id(self, file_path: Path) -> str:
        path = os.path.normcase(str(file_path))
        mapped = self._meta["pathIds"].get(path)
        if mapped:
            return mapped
        natural = "pc_" + hashlib.sha1(str(file_path).encode("utf-8")).hexdigest()[:16]
        suffix = 0
        candidate = natural
        while candidate in self._reserved_ids:
            suffix += 1
            candidate = "pc_" + hashlib.sha1(f"{suffix}:{path}".encode("utf-8")).hexdigest()[:16]
        return candidate

    def _is_scan_path(self, path: Path) -> bool:
        return not is_in_vault(path) and any(
            safe_path(path, root) and all(not part.startswith(".") for part in path.relative_to(root).parts)
            for root in self.scan_dirs
        )

    def rescan(self) -> list[dict]:
        self._refresh_index()
        return self.catalog_dtos()

    def start_index_refresh(self):
        if self._scan_thread is not None:
            return

        def refresh_periodically():
            while not self._scan_stop.wait(self.SCAN_INTERVAL_SECONDS):
                self._refresh_index(background=True)

        self._scan_thread = threading.Thread(target=refresh_periodically, daemon=True, name="MyReader index refresh")
        self._scan_thread.start()

    def _refresh_index(self, *, background=False):
        with self._scan_lock:
            while not self._scan_stop.is_set():
                with self._lock:
                    if self._relocating:
                        return
                    version = self._library_version
                    roots, previous_checks = tuple(self.scan_dirs), self._comic_checks
                scanned, comic_checks = self._collect_scan(roots, previous_checks)
                files = self._scan_fingerprints(scanned)
                with self._lock:
                    if self._relocating or self._scan_stop.is_set():
                        return
                    if version == self._library_version:
                        self._comic_checks = comic_checks
                        if files != self._scan_files:
                            discovered = self._index_scanned(scanned, files, self._scan_files)
                            self._scan_files = files
                            if discovered != self._items_by_id:
                                self._items_by_id = discovered
                                self._bump_library_version()
                        return
                # A write already updated the index. An explicit refresh retries against that snapshot.
                if background:
                    return

    def _scan_items(self):
        scanned, checks = self._collect_scan(self.scan_dirs, self._comic_checks)
        self._comic_checks = checks
        self._scan_files = self._scan_fingerprints(scanned)
        return self._index_scanned(scanned, self._scan_files, {})

    @staticmethod
    def _scan_fingerprints(scanned):
        return {(path, root): (info.st_mtime_ns, info.st_ctime_ns, info.st_size) for path, root, info in scanned}

    def _index_scanned(self, scanned, files, previous):
        self._reserved_ids = set(self._meta["pathIds"].values())
        discovered = {}
        for path, root, info in scanned:
            item = None
            if previous.get((path, root)) == files[path, root]:
                item = self._items_by_id.get(self._stable_id(path))
                if item and item["_path"] != str(path):
                    item = None
            if item is None:
                item = self._record_item(path, root, info)
            discovered.setdefault(item["id"], item)
        return discovered

    def _collect_scan(self, roots, previous_checks):
        scanned, comic_checks = [], {}
        for root in roots:
            directories = [root]
            while directories and not self._scan_stop.is_set():
                directory = directories.pop()
                try:
                    if directory == root:
                        if root.resolve(strict=True) != root or not root.is_dir():
                            continue
                    elif not safe_path(directory, root):
                        continue
                    with os.scandir(directory) as entries:
                        for entry in entries:
                            if self._scan_stop.is_set():
                                break
                            if entry.name.startswith("."):
                                continue
                            try:
                                path = Path(entry.path)
                                if entry.is_dir(follow_symlinks=False):
                                    directories.append(path)
                                    continue
                                media = EXT_TO_MEDIA_TYPE.get(path.suffix.lower())
                                if not media:
                                    continue
                                info = entry.stat(follow_symlinks=False)
                                if not stat.S_ISREG(info.st_mode) or getattr(info, "st_file_attributes", 0) & 0x400:
                                    continue
                                if media == "COMIC":
                                    signature = info.st_mtime_ns, info.st_ctime_ns, info.st_size
                                    previous = previous_checks.get(path)
                                    valid = (previous[1] if previous and previous[0] == signature
                                             else safe_path(path, root) and ComicArchiveParser.is_valid(path))
                                    comic_checks[path] = signature, valid
                                    if not valid:
                                        continue
                                scanned.append((path, root, info))
                            except OSError:
                                continue
                except (OSError, RuntimeError):
                    continue
        return scanned, comic_checks

    def _bump_library_version(self, summary=""):
        with self._lock:
            self._library_version += 1
            self._last_change_summary = summary

    def library_version(self):
        with self._lock:
            return {"version": self._library_version, "libraryVersion": self._library_version,
                    "progressVersion": self._progress_version, "itemCount": len(self._items_by_id),
                    "primaryDir": str(self.primary_dir), "lastEvent": self._last_change_summary}

    def progress_snapshot(self, since=None):
        with self._lock:
            oldest = self._progress_changes[0][0] - 1 if self._progress_changes else self._progress_version
            reset = since is None or not oldest <= since <= self._progress_version
            if reset:
                ids = [key for key, record in self._meta["progress"].items() if "lastOpenedAt" in record]
            else:
                ids = dict.fromkeys(key for version, key in self._progress_changes if version > since)
            items = [
                {"id": item["id"], **{field: item[field] for field in self.PROGRESS_FIELDS}}
                for key in ids if (item := self._items_by_id.get(key)) is not None
            ]
            return {"progressVersion": self._progress_version, "reset": reset, "items": items}

    @contextmanager
    def storage_write(self):
        with self._lock:
            if self._relocating:
                raise ApiError(409, "仓库正在搬运，请完成后重试")
            self._active_storage_writes += 1
        try:
            yield
        finally:
            with self._lock:
                self._active_storage_writes -= 1

    def pull_item_from_peer(self, target, item_id, body):
        name = safe_filename(body.get("fileName"))
        if Path(name).suffix.lower() not in EXT_TO_MEDIA_TYPE:
            raise ValueError("Unsupported file type")
        size = body.get("fileSizeBytes", 0)
        if type(size) is not int or size < 0:
            raise ValueError("Invalid peer file size")
        title = body.get("title") or Path(name).stem
        folder_tag = body.get("folderTag") or TRANSFER_FOLDER
        if not isinstance(title, str) or not isinstance(folder_tag, str):
            raise ValueError("Invalid title or folder tag")
        bookmarks = body.get("bookmarks", [])
        if not isinstance(bookmarks, list) or any(not isinstance(mark, dict) for mark in bookmarks):
            raise ValueError("Bookmarks must be an array of objects")
        progress = float(body.get("progress", 0))
        if not math.isfinite(progress):
            raise ValueError("Invalid progress")
        metadata = {"title": title, "folder_tag": folder_tag, "bookmarks": bookmarks, "progress": progress,
                    "last_position": int(body.get("lastPosition", 0)), "total_units": int(body.get("totalUnits", 0)),
                    "last_opened_at": int(body.get("lastOpenedAt", now_ms())),
                    "change_summary": f"收到手机转存：《{title}》"}
        directory = self.primary_dir / TRANSFER_FOLDER
        if not safe_path(directory, self.primary_dir):
            raise ApiError(409, "Transfer folder is linked to another directory")
        directory.mkdir(exist_ok=True)
        route = "/api/file/" + urllib.parse.quote(item_id, safe="")
        with staged_path(directory) as temp:
            try:
                with self.lan.open_peer(target, route, timeout=120) as response, temp.open("wb") as output:
                    if response.status != 200:
                        raise ApiError(502, f"Peer returned HTTP {response.status}")
                    length = response.length
                    if size and length is not None and length != size:
                        raise ApiError(502, "Peer file size changed")
                    saved = copy_chunks(response, output, size or length)
                    if size and length is None and response.read(1):
                        raise ApiError(502, "Peer sent more bytes than expected")
            except (HTTPException, EOFError, OSError) as exc:
                raise ApiError(502, "Peer file transfer was interrupted") from exc
            item = self.commit_upload(temp, directory / name, saved, **metadata)
        return {"ok": True, "savedBytes": saved, "item": public_item(item)}

    @staticmethod
    def _default_folder(path, root):
        folder = path.parent.relative_to(root)
        return folder.as_posix() if folder.parts else f"电脑·{root.name}"

    def _record_item(self, path, root, info):
        key = self._stable_id(path)
        progress = self._meta["progress"].get(key, {})
        modified = info.st_mtime_ns // 1_000_000
        media_type = EXT_TO_MEDIA_TYPE[path.suffix.lower()]
        has_cover = media_type in PcThumbnailManager.COVER_MEDIA_TYPES or (
            sys.platform == "win32" and media_type in ("WORD", "PPT"))
        return {
            "id": key, "title": progress.get("title") or path.stem,
            "mediaType": media_type, "fileSizeBytes": info.st_size,
            "hasCover": has_cover, "lastPosition": int(progress.get("lastPosition", 0)),
            "totalUnits": int(progress.get("totalUnits", 0)), "progress": float(progress.get("progress", 0)),
            "folderTag": progress.get("folderTag") or self._default_folder(path, root),
            "createdAt": modified, "lastOpenedAt": int(progress.get("lastOpenedAt", modified)),
            "bookmarkCount": len(self._meta["bookmarks"].get(key, [])), "_path": str(path),
        }

    def catalog_dtos(self) -> list[dict]:
        with self._lock:
            items = [public_item(item) for item in self._items_by_id.values()]
            items.sort(key=lambda x: x["lastOpenedAt"], reverse=True)
            return items

    def _indexed_path(self, item_id: str) -> Path | None:
        item = self._items_by_id.get(item_id)
        if not item:
            return None
        path = Path(item["_path"])
        try:
            # Revalidate the indexed path in case it was replaced with a link since the scan.
            if self._is_scan_path(path) and path.is_file():
                return path
        except (OSError, RuntimeError):
            pass
        return None

    def open_file(self, item_id: str):
        with self._lock:
            path = self._indexed_path(item_id)
            if path is None:
                return None
            try:
                return path, path.open("rb")
            except OSError:
                return None

    def delete_file(self, item_id: str) -> bool:
        with self._lock:
            path = self._indexed_path(item_id)
            if path is None:
                return False
            previous = self._meta
            progress, bookmarks = dict(previous["progress"]), dict(previous["bookmarks"])
            progress.pop(item_id, None)
            bookmarks.pop(item_id, None)
            with staged_path(path.parent) as backup:
                path.replace(backup)
                self._meta = dict(previous, progress=progress, bookmarks=bookmarks)
                try:
                    self._save_meta()
                except Exception:
                    self._meta = previous
                    backup.replace(path)
                    raise
            self._items_by_id.pop(item_id)
            self._bump_library_version()
            return True

    def _upload_destination(self, path, replace_size):
        if path.parent != self.primary_dir and not self._is_scan_path(path.parent):
            raise OSError("Upload folder is outside storage")
        for suffix in range(10_000):
            candidate = path if suffix == 0 else path.with_name(f"{path.stem}_{suffix}{path.suffix}")
            if self._is_scan_path(candidate) and (
                not candidate.exists() or
                (replace_size is not None and candidate.is_file() and candidate.stat().st_size == replace_size)
            ):
                return candidate
        raise OSError("Could not reserve a safe upload destination")

    def commit_upload(self, temp_path: Path, dest_path: Path, size: int, **metadata) -> dict:
        with self._lock, ExitStack() as stack:
            candidate = self._upload_destination(dest_path, size)
            backup = None
            if candidate.exists():
                backup = stack.enter_context(staged_path(candidate.parent))
                backup.unlink()
                try:
                    os.link(candidate, backup)
                except OSError:
                    shutil.copyfile(candidate, backup)
            temp_path.replace(candidate)
            try:
                return self.register_uploaded_file(saved_path=candidate, **metadata)
            except Exception:
                if backup:
                    backup.replace(candidate)
                else:
                    candidate.unlink(missing_ok=True)
                raise

    def get_bookmarks(self, item_id: str) -> list[dict]:
        with self._lock:
            return list(self._meta["bookmarks"].get(item_id, []))

    def update_progress(self, update: dict) -> bool:
        with self._lock:
            item_id = update.get("itemId", "")
            target = self._items_by_id.get(item_id)
            if not target:
                # Match by title + mediaType + fileSizeBytes for cross-device items
                for it in self._items_by_id.values():
                    if (
                        it["title"] == update.get("title")
                        and it["mediaType"] == update.get("mediaType")
                        and it["fileSizeBytes"] == update.get("fileSizeBytes")
                    ):
                        target = it
                        item_id = it["id"]
                        break
            if not target:
                return False

            incoming_ts = int(update.get("lastOpenedAt", int(time.time() * 1000)))
            if incoming_ts < target["lastOpenedAt"]:
                return False

            progress = float(update.get("progress", 0.0))
            if not math.isfinite(progress):
                raise ValueError("Invalid progress")
            fields = {
                "lastPosition": int(update.get("lastPosition", 0)),
                "totalUnits": int(update.get("totalUnits", 0)),
                "progress": progress,
                "lastOpenedAt": incoming_ts,
            }
            progress_records = self._meta["progress"]
            self._set_meta("progress", {**progress_records, item_id: {**progress_records.get(item_id, {}), **fields}})
            target.update(fields)
            self._progress_version += 1
            self._progress_changes.append((self._progress_version, item_id))
            return True

    def register_uploaded_file(
        self,
        saved_path: Path,
        title: str,
        folder_tag: str,
        last_position: int,
        total_units: int,
        progress: float,
        last_opened_at: int,
        bookmarks: list[dict],
        change_summary: str = "",
    ) -> dict:
        with self._lock:
            if EXT_TO_MEDIA_TYPE.get(saved_path.suffix.lower()) == "COMIC" and not ComicArchiveParser.is_valid(saved_path):
                raise ValueError("Comic archive has no readable image entries")
            item_id = self._stable_id(saved_path)
            records = dict(self._meta["progress"], **{item_id: {
                "title": title,
                "folderTag": folder_tag,
                "lastPosition": last_position,
                "totalUnits": total_units,
                "progress": progress,
                "lastOpenedAt": last_opened_at,
            }})
            old_progress, old_bookmarks = self._meta["progress"], self._meta["bookmarks"]
            self._meta["progress"] = records
            if bookmarks:
                self._meta["bookmarks"] = dict(old_bookmarks, **{item_id: bookmarks})
            try:
                root = next(root for root in self.scan_dirs if root in saved_path.parents)
                item = self._record_item(saved_path, root, saved_path.stat())
                self._save_meta()
            except Exception:
                self._meta.update(progress=old_progress, bookmarks=old_bookmarks)
                raise
            self._items_by_id[item_id] = item
            self._bump_library_version(change_summary)
            return item

    def disk_usage(self) -> tuple[int, int]:
        usage = shutil.disk_usage(self.primary_dir)
        return usage.free, usage.total

    def storage_location(self):
        with self._lock:
            free, total = self.disk_usage()
            return {"primaryDir": str(self.primary_dir), "extraDirs": [str(path) for path in self.scan_dirs[1:]],
                    "itemCount": len(self._items_by_id),
                    "totalBytes": sum(item["fileSizeBytes"] for item in self._items_by_id.values()),
                    "freeSpaceBytes": free, "totalSpaceBytes": total, "canPickFolder": sys.platform == "win32"}

    def enqueue_relocation(self, target, migrate):
        target = _storage_path(target)
        if type(migrate) is not bool:
            raise ValueError("migrateFiles 必须为布尔值")
        with self._lock:
            old = self.primary_dir
            if target.is_relative_to(old) or old.is_relative_to(target):
                raise ValueError("新位置必须与当前仓库分开，不能相同或互为子目录")
            if self._relocating or self._active_storage_writes or any(
                    task["status"] == "RUNNING" for task in self.tasks.list_tasks()):
                raise ApiError(409, "书库有任务正在运行，请完成后重试")
            if self.config_file in {root / name for root in (old, target) for name in (
                    self.meta_file.name, ".myreader_pc_tasks.json")}:
                raise ValueError("配置文件路径与书库内部文件冲突")
            try:
                target.mkdir(parents=True, exist_ok=True)
                with staged_path(target):
                    pass
            except OSError as exc:
                raise ApiError(400, f"无法写入目标文件夹：{exc}") from exc
            meta_path = target / self.meta_file.name
            if not safe_path(meta_path, target) or (meta_path.exists() and not meta_path.is_file()):
                raise ValueError("目标书库的元数据路径不可用")
            receipts = target / ".myreader_pc_tasks.json"
            if not safe_path(receipts, target) or (receipts.exists() and not receipts.is_file()):
                raise ValueError("目标书库的任务记录路径不可用")
            if migrate and (meta_path.exists() or (target / VAULT_NAME).exists()):
                raise ApiError(409, "目标位置已有 MyReader 元数据或保险箱，请选择其他文件夹")
            self._relocating = True
            try:
                task_id = self.tasks.enqueue("STORAGE_RELOCATE", "修改仓库位置", str(target),
                                             lambda reporter: self.relocate_storage(target, migrate, reporter),
                                             on_done=self._finish_relocation, persist_start=False)
            except Exception:
                self._relocating = False
                raise
        return {"ok": True, "taskId": task_id, "targetDir": str(target), "migrateFiles": migrate}

    def _finish_relocation(self):
        with self._lock:
            self._relocating = False

    def _migration_files(self, old, items):
        paths = [Path(item["_path"]) for item in items if Path(item["_path"]).is_relative_to(old)]
        vault = old / VAULT_NAME
        vault_dirs = []
        if vault.exists() or vault.is_symlink():
            if not safe_path(vault, old) or not vault.is_dir():
                raise ValueError("旧保险箱路径不可安全搬运")

            def fail(error):
                raise error

            for directory, dirs, files in os.walk(vault, onerror=fail):
                path = Path(directory)
                if any(not safe_path(path / name, old) for name in dirs):
                    raise ValueError("保险箱包含无法安全搬运的文件夹")
                vault_dirs.append(path.relative_to(old))
                paths.extend(path / name for name in files)
        records = []
        for source in paths:
            if not safe_path(source, old) or not stat.S_ISREG((info := source.stat()).st_mode):
                raise ValueError(f"无法安全搬运文件：{source}")
            records.append((source.relative_to(old), info))
        return records, vault_dirs

    @staticmethod
    def _same_file_stat(current, original):
        return (current.st_dev, current.st_ino, current.st_size, current.st_mtime_ns, current.st_ctime_ns) == (
            original.st_dev, original.st_ino, original.st_size, original.st_mtime_ns, original.st_ctime_ns)

    def _copy_migration_files(self, old, target, records, vault_dirs, reporter, rollback):
        total = sum(info.st_size for _, info in records)
        if shutil.disk_usage(target).free < total + 32 * 1024 * 1024:
            raise ValueError("目标磁盘空间不足，无法安全搬运")
        copied = 0
        for directory in dict.fromkeys([*vault_dirs, *(relative.parent for relative, _ in records)]):
            for part in reversed((directory, *directory.parents)):
                if part == Path("."):
                    continue
                path = target / part
                if not safe_path(path, target):
                    raise ValueError(f"目标文件夹路径不安全：{path}")
                if not path.is_dir():
                    path.mkdir(mode=0o700 if is_in_vault(path) else 0o777)
                    rollback.callback(path.rmdir)
        for relative, _ in records:
            destination = target / relative
            if not safe_path(destination, target) or destination.exists():
                raise ValueError(f"目标文件已存在或路径不安全：{destination}")
        for relative, info in records:
            reporter.check_cancelled()
            source, destination = old / relative, target / relative
            if not safe_path(source, old) or not safe_path(destination, target):
                raise ValueError(f"文件路径在搬运期间发生变化：{relative}")
            with source.open("rb") as stream, destination.open("xb") as output:
                rollback.callback(destination.unlink, missing_ok=True)
                remaining = info.st_size
                while remaining:
                    reporter.check_cancelled()
                    chunk = stream.read(min(remaining, CHUNK_SIZE))
                    if not chunk:
                        raise EOFError(f"文件在搬运期间发生变化：{source}")
                    output.write(chunk)
                    remaining -= len(chunk)
                    copied += len(chunk)
                    if copied % (128 * CHUNK_SIZE) < len(chunk):
                        reporter.update(copied / max(total, 1), f"已复制 {format_bytes(copied)} / {format_bytes(total)}")
                if not self._same_file_stat(os.fstat(stream.fileno()), info):
                    raise ValueError(f"文件在搬运期间发生变化：{source}")
            if destination.stat().st_size != info.st_size:
                raise OSError(f"目标文件大小校验失败：{destination}")
            os.utime(destination, ns=(info.st_atime_ns, info.st_mtime_ns))
            reporter.update(copied / max(total, 1), f"已复制 {format_bytes(copied)} / {format_bytes(total)}")

    def _migrated_meta(self, old, target, items):
        meta = dict(self._meta)
        ids = {}
        for path, item_id in meta["pathIds"].items():
            original = Path(path)
            if original.is_relative_to(old):
                original = target / original.relative_to(old)
            ids[os.path.normcase(str(original))] = item_id
        progress = dict(meta["progress"])
        for item in items:
            path = Path(item["_path"])
            if path.is_relative_to(old):
                item_id = item["id"]
                ids[os.path.normcase(str(target / path.relative_to(old)))] = item_id
                progress[item_id] = dict(progress.get(item_id, {}), folderTag=item["folderTag"])
        return dict(meta, pathIds=ids, progress=progress, deviceId=self.device_id)

    def relocate_storage(self, target, migrate, reporter):
        old = self.primary_dir
        meta_path = target / self.meta_file.name
        receipts = target / ".myreader_pc_tasks.json"
        with self._lock:
            if migrate:
                scanned, _ = self._collect_scan(self.scan_dirs, self._comic_checks)
                items = list(self._index_scanned(scanned, self._scan_fingerprints(scanned), {}).values())
            else:
                items = []
        records, vault_dirs = self._migration_files(old, items) if migrate else ([], [])
        with ExitStack() as rollback:
            if migrate:
                self._copy_migration_files(old, target, records, vault_dirs, reporter, rollback)
            reporter.check_cancelled()
            reporter.update(1, "正在切换仓库位置")
            if not safe_path(meta_path, target) or not safe_path(receipts, target) or receipts.is_dir():
                raise ValueError("目标仓库的内部文件路径不安全")
            with self.lan._lock, self._lock:
                if migrate and meta_path.exists():
                    raise ValueError("目标位置已出现 MyReader 元数据")
                extras = []
                for root in self.scan_dirs[1:]:
                    if migrate and root.is_relative_to(old):
                        root = target / root.relative_to(old)
                        if not root.is_dir():
                            continue
                    if root.is_relative_to(old) or old.is_relative_to(root) or root == target:
                        continue
                    extras.append(root)
                extras = list(dict.fromkeys(extras))
                meta = self._migrated_meta(old, target, items) if migrate else self._load_meta(target)
                if not meta_path.exists():
                    if not migrate:
                        meta.update({key: self._meta[key] for key in ("settings", "pairedPeers", "novelSources", "onlineReads")
                                     if key in self._meta})
                        meta["deviceId"] = self.device_id
                    atomic_json(meta_path, meta)
                    rollback.callback(meta_path.unlink, missing_ok=True)
                previous = (self.primary_dir, self.scan_dirs, self.meta_file, self._meta,
                            self._reserved_ids, self._comic_checks, self._scan_files)
                self.primary_dir, self.scan_dirs, self.meta_file, self._meta = target, [target, *extras], meta_path, meta
                try:
                    discovered = self._scan_items()
                    self.config_file.parent.mkdir(parents=True, exist_ok=True)
                    atomic_json(self.config_file, {"primaryDir": str(target), "extraDirs": [str(root) for root in extras]})
                except BaseException:
                    (self.primary_dir, self.scan_dirs, self.meta_file, self._meta,
                     self._reserved_ids, self._comic_checks, self._scan_files) = previous
                    raise
                self._items_by_id = discovered
                self.vault = PcVault(target)
                self.thumbnails = PcThumbnailManager(target / THUMB_DIR_NAME)
                self.tasks.relocate_receipts(receipts)
                removed_peers = self.lan.reload_saved_pairs(meta["pairedPeers"])
                self._progress_version += 1
                self._progress_changes.clear()
                self._bump_library_version()
                rollback.pop_all()
        for key in removed_peers:
            self.bridges.remove_peer(key)
        moved, moved_bytes = 0, 0
        if migrate:
            reporter.update(1, "正在清理原位置已校验的文件")
            folders = {old / relative for relative in vault_dirs}
            for relative, info in records:
                source, destination = old / relative, target / relative
                folders.update(parent for parent in source.parents if parent != old and parent.is_relative_to(old))
                try:
                    if (safe_path(source, old) and safe_path(destination, target)
                            and self._same_file_stat(source.stat(), info) and destination.stat().st_size == info.st_size):
                        source.unlink()
                        moved += 1
                        moved_bytes += info.st_size
                except OSError:
                    pass
            for directory in sorted(folders, key=lambda path: -len(path.parts)):
                if safe_path(directory, old):
                    with suppress(OSError):
                        directory.rmdir()
        message = f"已切换书库，搬运 {moved} 个文件（{format_bytes(moved_bytes)}）" if migrate else "已切换书库位置"
        if moved < len(records):
            message += f"，原位置保留了 {len(records) - moved} 个未能清理的文件"
        return {"resultMessage": message}

    def lan_device_info(self):
        with self._lock:
            free, total = self.disk_usage()
            return {"deviceId": self.device_id, "deviceName": self.device_name, "isPcHost": True,
                    "freeSpaceBytes": free, "totalSpaceBytes": total, "itemCount": len(self._items_by_id),
                    "libraryVersion": self._library_version, "progressVersion": self._progress_version}

    def start_peer_handshakes(self, port):
        def reconnect(host, peer_port):
            if not self._handshake_stop.is_set():
                with suppress(OSError, ValueError):
                    handshake_peer(host, peer_port, port, self)

        self.lan.set_reconnect_callback(reconnect)
        peers = self.lan.paired_keys()
        if not peers:
            return

        def connect_saved_peers():
            for host, peer_port in peers:
                if self._handshake_stop.is_set():
                    break
                reconnect(host, peer_port)

        self._handshake_thread = threading.Thread(target=connect_saved_peers, daemon=True,
                                                  name="MyReader startup handshakes")
        self._handshake_thread.start()

    def close(self):
        self._scan_stop.set()
        if self._scan_thread is not None:
            self._scan_thread.join()
        self._handshake_stop.set()
        self.bridges.close()
        if self._handshake_thread is not None:
            self._handshake_thread.join()
        self.lan.close()
        self.tasks.close()
        self.remote_previews.close()

    def item_path(self, item_id, *types):
        with self._lock:
            path = self._indexed_path(item_id)
            if path is None:
                raise ApiError(404, "File not found")
            if types and self._items_by_id[item_id]["mediaType"] not in types:
                raise ApiError(415, "Unsupported reader for this item")
            return path

    def thumbnail(self, item_id):
        with self._lock:
            path = self.item_path(item_id)
            media_type = self._items_by_id[item_id]["mediaType"]
            thumbnails = self.thumbnails
        return thumbnails.get_thumbnail(path, media_type)

    def reading_stats(self, session=None):
        with self._lock:
            records = self._meta["readingStats"]
            if session is not None:
                records = PcReadingStats.record(records, session)
                self._set_meta("readingStats", records)
            return PcReadingStats.summary(records)

    def latest_handoff(self):
        with self._lock:
            progress = self._meta["progress"]
            reads = (item for key, item in self._items_by_id.items() if "lastOpenedAt" in progress.get(key, {}))
            item = max(reads, key=lambda entry: entry["lastOpenedAt"], default=None)
            if item is None:
                return None
            fields = ("title", "mediaType", "fileSizeBytes", "lastPosition", "totalUnits", "progress", "lastOpenedAt", "folderTag")
            return {**{key: item[key] for key in fields}, "itemId": item["id"],
                    "deviceId": self.device_id, "deviceName": self.device_name}

    def lan_handoff(self):
        newest = self.lan.latest_handoff()
        if newest is not None:
            local = self.latest_handoff()
            if newest["item"]["lastOpenedAt"] > (local["lastOpenedAt"] if local else 0):
                return {"available": True, **newest}
        return {"available": False}

    def push_to_phone(self, host, port, item_ids, local_port):
        target = self.lan.phone_push_target(host, port)
        with self._lock:
            payloads = []
            for item_id in item_ids:
                self.item_path(item_id)
                payloads.append({"item": public_item(self._items_by_id[item_id]),
                                 "bookmarks": self.get_bookmarks(item_id)})
        family = socket.AF_INET6 if ":" in target[0] else socket.AF_INET
        with socket.socket(family, socket.SOCK_DGRAM) as route:
            route.connect(target)
            ip = route.getsockname()[0]
        if ":" in ip:
            ip = f"[{ip}]"
        sender = {"pcBaseUrl": f"http://{ip}:{local_port}", "pcDeviceId": self.device_id, "pcDeviceName": self.device_name}
        results = []
        for payload in payloads:
            result = {"itemId": payload["item"]["id"], "ok": False}
            try:
                self.lan.notify_phone_pull(target, sender | payload)
                result["ok"] = True
            except (OSError, HTTPException, ValueError, RecursionError) as exc:
                result["error"] = str(exc)[:200]
            results.append(result)
        return {"ok": all(result["ok"] for result in results), "results": results}

    def rename(self, item_id, title):
        title = safe_filename(title)
        with self._lock:
            path = self.item_path(item_id)
            if title.lower().endswith(path.suffix.lower()):
                title = safe_filename(title[:-len(path.suffix)])
            target = path.with_name(safe_filename(title + path.suffix))
            if not self._is_scan_path(target) or (target != path and target.exists()):
                raise ApiError(409, "A file with that name already exists or the path is unsafe")
            old_meta = self._meta
            ids = dict(old_meta["pathIds"])
            ids.pop(os.path.normcase(str(path)), None)
            ids[os.path.normcase(str(target))] = item_id
            progress = dict(old_meta["progress"])
            progress[item_id] = dict(progress.get(item_id, {}), title=title)
            renamed = str(path) != str(target)
            if renamed:
                path.rename(target)
            self._meta = dict(old_meta, pathIds=ids, progress=progress)
            try:
                self._save_meta()
            except Exception:
                self._meta = old_meta
                if renamed:
                    target.rename(path)
                raise
            self._reserved_ids = set(ids.values())
            item = self._items_by_id[item_id]
            item.update(title=title, _path=str(target))
            self._bump_library_version()
            return public_item(item)

    def list_folders(self):
        with self._lock:
            explicit = self._meta.get("folders", [])
            names = {*explicit, *(item["folderTag"] for item in self._items_by_id.values())}
            return sorted(names, key=str.casefold)

    def create_folder(self, name):
        name = safe_filename(name)
        with self._lock:
            folders = self._meta.get("folders", [])
            if name not in folders:
                self._set_meta("folders", [*folders, name])
                self._bump_library_version()
            return {"ok": True, "name": name, "folders": self.list_folders()}

    def assign_folder(self, item_id, folder_tag):
        return self.assign_folders([item_id], folder_tag)[0]

    def assign_folders(self, item_ids, folder_tag):
        if not isinstance(folder_tag, str):
            raise ValueError("Invalid folder tag")
        folder_tag = folder_tag.strip()
        if folder_tag:
            for component in folder_tag.split("/"):
                safe_filename(component)
        with self._lock:
            updated = {}
            progress = self._meta["progress"].copy()
            for item_id in item_ids:
                path = self.item_path(item_id)
                destination = folder_tag
                if not destination:
                    root = next(root for root in self.scan_dirs if root in path.parents)
                    destination = self._default_folder(path, root)
                updated[item_id] = destination
                progress[item_id] = dict(progress.get(item_id, {}), folderTag=destination)
            self._set_meta("progress", progress)
            items = []
            for item_id, destination in updated.items():
                item = self._items_by_id[item_id]
                item["folderTag"] = destination
                items.append(public_item(item))
            self._bump_library_version()
            return items

    def add_bookmark(self, item_id, data):
        label, excerpt, note = (data.get(key, "") for key in ("label", "excerpt", "note"))
        position = data.get("position")
        if not all(isinstance(value, str) for value in (label, excerpt, note)) or type(position) is not int or position < 0:
            raise ValueError("Bookmark position must be a non-negative integer and text fields must be strings")
        with self._lock:
            self.item_path(item_id)
            bookmark = {"id": uuid.uuid4().hex, "label": label, "position": position, "excerpt": excerpt,
                        "note": note, "createdAt": now_ms()}
            self._write_bookmarks(item_id, [*self.get_bookmarks(item_id), bookmark])
            return bookmark

    @staticmethod
    def _bookmark_id(item_id, bookmark, index):
        return bookmark.get("id") or "legacy_" + hashlib.sha1(f"{item_id}:{index}:{bookmark}".encode()).hexdigest()[:16]

    def get_desktop_bookmarks(self, item_id):
        return [dict(bookmark, id=self._bookmark_id(item_id, bookmark, i))
                for i, bookmark in enumerate(self.get_bookmarks(item_id))]

    def all_notes(self):
        with self._lock:
            notes = []
            for item_id, item in self._items_by_id.items():
                for bookmark in self.get_desktop_bookmarks(item_id):
                    notes.append({
                        "itemId": item_id, "itemTitle": item["title"], "mediaType": item["mediaType"],
                        "id": bookmark["id"], "label": bookmark.get("label", ""),
                        "position": bookmark.get("position", 0), "excerpt": bookmark.get("excerpt", ""),
                        "note": bookmark.get("note", ""), "createdAt": bookmark.get("createdAt", 0),
                    })
        notes.sort(key=lambda note: note["createdAt"] if type(note["createdAt"]) is int else 0, reverse=True)
        return notes

    def notes_markdown(self):
        def escape(value):
            return re.sub(r"([\\`*_{}\[\]#!|~])", r"\\\1", html.escape(str(value), quote=False))

        books = {}
        for note in self.all_notes():
            books.setdefault(note["itemId"], []).append(note)
        lines = ["# MyReader Notes", ""]
        for notes in books.values():
            title = " ".join(str(notes[0]["itemTitle"]).splitlines())
            lines += [f"## {escape(title)}", ""]
            for note in notes:
                label = " ".join(str(note["label"] or "Bookmark").splitlines())
                lines += [f"### {escape(label)}", "", f"Position {escape(note['position'])}", ""]
                for key, heading in (("excerpt", "Excerpt"), ("note", "Note")):
                    if note[key]:
                        lines += [f"**{heading}**", ""]
                        lines.extend(f"> {escape(part)}".rstrip() for part in str(note[key]).splitlines())
                        lines.append("")
        return "\n".join(lines) + "\n"

    def delete_bookmark(self, item_id, bookmark_id):
        with self._lock:
            self.item_path(item_id)
            bookmarks = self.get_desktop_bookmarks(item_id)
            remaining = [bookmark for bookmark in bookmarks if bookmark["id"] != bookmark_id]
            if len(remaining) == len(bookmarks):
                raise ApiError(404, "Bookmark not found")
            self._write_bookmarks(item_id, remaining)

    def _write_bookmarks(self, item_id, bookmarks):
        self._set_meta("bookmarks", dict(self._meta["bookmarks"], **{item_id: bookmarks}))
        self._items_by_id[item_id]["bookmarkCount"] = len(bookmarks)
        self._bump_library_version()

    def settings(self, update=None):
        with self._lock:
            if update is not None:
                if "hideCovers" in update and type(update["hideCovers"]) is not bool:
                    raise ValueError("hideCovers must be true or false")
                if "videoSpeed" in update and not self._valid_video_speed(update["videoSpeed"]):
                    raise ValueError("videoSpeed must be a number from 0.5 to 3.0")
                preferences = {key: value for key, value in update.items() if key not in self.NOVEL_SOURCES_SEED_KEYS}
                self._set_meta("settings", dict(self._meta["settings"], **preferences))
            settings = {key: value for key, value in self._meta["settings"].items() if key not in self.NOVEL_SOURCES_SEED_KEYS}
            settings["hideCovers"] = settings.get("hideCovers") is True
            if not self._valid_video_speed(settings.get("videoSpeed")):
                settings["videoSpeed"] = 1.0
            return settings

    @staticmethod
    def _valid_video_speed(speed):
        return type(speed) in (int, float) and 0.5 <= speed <= 3.0

    def online_reads(self):
        with self._lock:
            items = [item for item in self._meta["onlineReads"].values() if isinstance(item, dict)]
            return sorted(items, key=lambda item: (item.get("isFavorite") is True,
                          item.get("updatedAt", 0) if type(item.get("updatedAt")) is int else 0), reverse=True)

    def save_online_read(self, body):
        source_id, book_url = body.get("sourceId"), body.get("bookUrl")
        if not isinstance(source_id, str) or not source_id or len(source_id) > 160:
            raise ValueError("A valid sourceId is required")
        if (not isinstance(book_url, str) or len(book_url) > 8192
                or not re.match(r"^https?://[^/?#\s]+", book_url, re.I)):
            raise ValueError("A valid bookUrl is required")
        key = f"{source_id}|{book_url}"
        with self._lock:
            records = self._meta["onlineReads"]
            previous = records.get(key, {})
            source = next((source for source in self.novel_sources() if source["id"] == source_id), {})
            item = {"key": key, "sourceId": source_id, "bookUrl": book_url, "sourceName": source.get("name", ""),
                    "sourceType": source_type(source), "title": "", "author": "", "coverUrl": "", "isFavorite": False,
                    "lastChapterUrl": "", "lastChapterTitle": "", "lastChapterIndex": 0, "lastOffset": 0,
                    "totalChapters": 0, **previous}
            for field in ("sourceName", "title", "author", "coverUrl", "lastChapterUrl", "lastChapterTitle"):
                if field in body:
                    value = body[field]
                    if not isinstance(value, str) or len(value) > (8192 if field.endswith("Url") else 1000):
                        raise ValueError(f"Invalid {field}")
                    item[field] = value
            for field in ("lastChapterIndex", "totalChapters"):
                if field in body:
                    value = body[field]
                    if type(value) is not int or not 0 <= value <= 2000:
                        raise ValueError(f"Invalid {field}")
                    item[field] = value
            kind = body.get("sourceType", item["sourceType"])
            favorite = body.get("isFavorite", item["isFavorite"])
            if type(kind) is not int or kind not in (0, 2) or type(favorite) is not bool:
                raise ValueError("Invalid sourceType or isFavorite")
            offset = body.get("lastOffset", 0 if item["lastChapterUrl"] != previous.get("lastChapterUrl", "")
                              or kind != item["sourceType"] else item["lastOffset"])
            if ((kind == 0 and (type(offset) not in (int, float) or not 0 <= offset <= 1))
                    or (kind == 2 and (type(offset) is not int or offset < 0))):
                raise ValueError("Invalid lastOffset")
            item.update(sourceType=kind, isFavorite=favorite, lastOffset=offset, updatedAt=now_ms())
            self._set_meta("onlineReads", records | {key: item})
            return item

    def remove_online_read(self, key):
        if not key:
            raise ValueError("A reading-list key is required")
        with self._lock:
            if key not in self._meta["onlineReads"]:
                return False
            self._set_meta("onlineReads", {k: item for k, item in self._meta["onlineReads"].items() if k != key})
            return True

    def novel_sources(self):
        with self._lock:
            sources = self._meta.get("novelSources", [])
            return [{"sourceType": source_type(source), "usesJs": False, **source} for source in sources]

    def novel_source(self, source_id):
        with self._lock:
            sources = self._meta.get("novelSources")
            if sources is None:
                sources = self.novel_sources()
            source = next((source for source in sources if source["id"] == source_id), None)
            if source is None:
                raise ApiError(404, "Book source not found")
            return {"sourceType": source_type(source), "usesJs": False, **source}

    def restore_builtin_sources(self):
        with self._lock:
            sources = {source["id"]: source for source in self.novel_sources()}
            restored = 0
            for source in PcWebNovelScraper.default_sources():
                restored += sources.get(source["id"]) != source
                sources[source["id"]] = source
            result = list(sources.values())
            if restored:
                self._set_meta("novelSources", result)
            return {"ok": True, "restored": restored, "sources": result}

    def save_novel_source(self, body):
        if body.get("format") == "legado":
            raise ValueError("Use the Legado importer for Legado sources")
        source = PcWebNovelScraper.validate_source(body)
        with self._lock:
            sources = [item for item in self.novel_sources() if item["id"] != source["id"]]
            self._set_meta("novelSources", [*sources, source])
        return source

    def import_novel_sources(self, raw):
        incoming = parse_legado_sources(raw)
        if not incoming:
            raise ValueError("No supported Legado novel or comic sources were found")
        with self._lock:
            merged = {source_identity(source): source for source in self.novel_sources()}
            imported = 0
            for source in incoming:
                key = source_identity(source)
                existing = merged.get(key)
                if existing:
                    source = dict(source, id=existing["id"], enabled=existing.get("enabled", True))
                imported += source != existing
                merged[key] = source
            sources = list(merged.values())
            if imported:
                self._set_meta("novelSources", sources)
        return {"imported": imported, "novelCount": sum(source_type(source) == 0 for source in incoming),
                "comicCount": sum(source_type(source) == 2 for source in incoming),
                "jsScriptedCount": sum(source["usesJs"] for source in incoming), "sources": sources}

    def toggle_novel_source(self, source_id, enabled):
        if type(enabled) is not bool:
            raise ValueError("Enabled must be true or false")
        with self._lock:
            updated = dict(self.novel_source(source_id), enabled=enabled)
            self._set_meta("novelSources", [updated if source["id"] == source_id else source
                                          for source in self.novel_sources()])
        return updated

    def disable_novel_sources(self, source_ids):
        ids = set(source_ids)
        with self._lock:
            sources = self.novel_sources()
            updated = [dict(source, enabled=False) if source["id"] in ids else source for source in sources]
            if updated != sources:
                self._set_meta("novelSources", updated)
            return {"sources": updated}

    def clear_novel_sources(self, kind):
        with self._lock:
            sources = self.novel_sources()
            remaining = [] if kind is None else [source for source in sources if source_type(source) != kind]
            if remaining != sources:
                self._set_meta("novelSources", remaining)
            return {"clearedCount": len(sources) - len(remaining), "sources": remaining}

    def delete_novel_source(self, source_id):
        with self._lock:
            sources = self.novel_sources()
            remaining = [source for source in sources if source["id"] != source_id]
            if remaining == sources:
                raise ApiError(404, "Book source not found")
            self._set_meta("novelSources", remaining)

    def storage_report(self):
        with self._lock:
            items = [dict(item) for item in self._items_by_id.values()]
            roots, vault_dir = self.scan_dirs, self.vault.directory
        return PcStorageAnalyzer.analyze(items, roots, vault_dir)

    def clean_cache(self):
        with self._lock:
            return PcStorageAnalyzer.clean_cache(self.scan_dirs, [item["_path"] for item in self._items_by_id.values()])

    def publish_generated(self, temp, title, media_type, peer=None, bookmarks=(), *, file_extension=None, folder=None):
        extension = MEDIA_TO_EXT.get(media_type)
        if extension is None:
            raise ValueError("Unsupported media type")
        if not isinstance(title, str) or not title.strip():
            raise ValueError("A title is required")
        if file_extension and EXT_TO_MEDIA_TYPE.get(file_extension) == EXT_TO_MEDIA_TYPE[extension]:
            extension = file_extension
        base = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", title).strip(" .") or "Untitled"
        if base.lower().endswith(extension):
            base = base[:-len(extension)]
        base = base.encode("utf-8")[:225].decode("utf-8", errors="ignore").rstrip(" .")
        try:
            safe_filename(base)
        except ValueError:
            base = "_" + base
        peer = peer or {}
        progress = float(peer.get("progress", 0))
        if not math.isfinite(progress):
            raise ValueError("Invalid peer progress")
        metadata = {
            "title": title, "folder_tag": str(peer.get("folderTag") or ""),
            "last_position": int(peer.get("lastPosition", 0)), "total_units": int(peer.get("totalUnits", 0)),
            "progress": progress, "last_opened_at": int(peer.get("lastOpenedAt", now_ms())),
            "bookmarks": [dict(bookmark, id=uuid.uuid4().hex) for bookmark in bookmarks],
        }
        with self._lock:
            directory = self.primary_dir
            if folder:
                directory = directory / safe_filename(folder)
                if not self._is_scan_path(directory):
                    raise ValueError("Output folder is outside storage")
                directory.mkdir(exist_ok=True)
            dest = self._upload_destination(directory / safe_filename(base + extension), None)
            temp.replace(dest)
            try:
                published = self.register_uploaded_file(dest, **metadata)
            except Exception:
                dest.unlink(missing_ok=True)
                raise
            return public_item(published)

    def replace_generated(self, temp, item_id, expected_path, expected_stat):
        with self._lock:
            path = self.item_path(item_id, "PDF")
            if path != expected_path or path.stat() != expected_stat:
                raise ApiError(409, "The source PDF changed during compression")
            temp.replace(path)
            self._items_by_id[item_id]["fileSizeBytes"] = path.stat().st_size
            self._bump_library_version()


class PcVault:
    def __init__(self, root):
        self.root = root
        self.directory = root / VAULT_NAME
        self._lock = threading.RLock()

    def _path(self, name, create=False):
        path = self.directory / name
        if not safe_path(path, self.root):
            raise ApiError(409, "Vault storage path is unsafe")
        if create:
            self.directory.mkdir(mode=0o700, exist_ok=True)
        return path

    @staticmethod
    def _load(path, default):
        try:
            with path.open(encoding="utf-8") as stream:
                return json.load(stream)
        except FileNotFoundError:
            return default

    def config(self, patch=None):
        with self._lock:
            path = self._path("config.json", create=patch is not None)
            data = self._load(path, {})
            if patch is not None:
                self._validate_config(patch)
                data.update(patch)
                atomic_json(path, data)
            initialized = data.get("initialized", data.get("configured", bool(data)))
            return dict(data, initialized=initialized, configured=data.get("configured", initialized))

    @classmethod
    def _validate_config(cls, value):
        if isinstance(value, dict):
            for key, field in value.items():
                normalized = re.sub(r"[^a-z]", "", key.lower())
                if re.fullmatch(r"(?:real|decoy|master|encryption|raw|plaintext)?(?:pin|password|passphrase|key)"
                                r"(?:b64|base64|hex)?", normalized):
                    raise ValueError("Vault configuration accepts salts, verifiers and encrypted keys")
                cls._validate_config(field)
        elif isinstance(value, list):
            for field in value:
                cls._validate_config(field)

    def _items(self):
        return self._load(self._path("index.json"), {})

    def items(self, decoy):
        with self._lock:
            return sorted((item for item in self._items().values() if item["isDecoy"] == decoy),
                          key=lambda item: item["createdAt"], reverse=True)

    def upload(self, stream, size, metadata):
        item_id = uuid.uuid4().hex
        blob = self._path(item_id + ".blob", create=True)
        with staged_path(self.directory) as temp:
            with temp.open("wb") as output:
                copy_chunks(stream, output, size)
            with self._lock:
                items = self._items()
                item = dict(metadata, id=item_id, encryptedSize=size, encryptedSizeBytes=size,
                            hasThumb=False, createdAt=now_ms())
                items[item_id] = item
                temp.replace(blob)
                try:
                    atomic_json(self._path("index.json"), items)
                except Exception:
                    blob.unlink(missing_ok=True)
                    raise
                return item

    def thumbnail(self, item_id, stream, size):
        with self._lock:
            self._item(item_id)
        with staged_path(self.directory) as temp:
            with temp.open("wb") as output:
                copy_chunks(stream, output, size)
            with self._lock:
                items = self._items()
                item = self._item(item_id, items)
                path = self._path(item_id + ".thumb")
                if item["hasThumb"]:
                    temp.replace(path)
                else:
                    item["hasThumb"] = True
                    temp.replace(path)
                    try:
                        atomic_json(self._path("index.json"), items)
                    except Exception:
                        path.unlink(missing_ok=True)
                        raise
        return {"ok": True}

    def _item(self, item_id, items=None):
        if not re.fullmatch("[a-f0-9]{32}", item_id):
            raise ApiError(404, "Vault item not found")
        item = (self._items() if items is None else items).get(item_id)
        if item is None:
            raise ApiError(404, "Vault item not found")
        return item

    def open(self, item_id, kind):
        with self._lock:
            item = self._item(item_id)
            if kind == "thumb" and not item["hasThumb"]:
                raise ApiError(404, "Thumbnail not found")
            path = self._path(f"{item_id}.{kind}")
            return path, path.open("rb")

    def delete(self, item_id):
        with self._lock, ExitStack() as stack:
            items = self._items()
            self._item(item_id, items)
            moved = []
            try:
                for ext in ("blob", "thumb"):
                    path = self._path(f"{item_id}.{ext}")
                    if path.exists():
                        backup = stack.enter_context(staged_path(self.directory))
                        path.replace(backup)
                        moved.append((path, backup))
                del items[item_id]
                atomic_json(self._path("index.json"), items)
            except Exception:
                for path, backup in reversed(moved):
                    backup.replace(path)
                raise


def _local_ipv4_interfaces():
    if sys.platform == "win32":
        # GetIpAddrTable gives the actual interface masks, including campus /16 networks.
        get_table = ctypes.WinDLL("iphlpapi").GetIpAddrTable
        size = ctypes.c_uint32()
        if get_table(None, ctypes.byref(size), False) != 122:  # ERROR_INSUFFICIENT_BUFFER
            return {}
        table = ctypes.create_string_buffer(size.value)
        if get_table(table, ctypes.byref(size), False):
            return {}
        count = ctypes.c_uint32.from_buffer(table).value
        return {socket.inet_ntoa(address): socket.inet_ntoa(mask)
                for address, _, mask, _, _, _, flags in struct.iter_unpack("=4sI4sIIHH", table[4:4 + count * 24])
                if not flags & 0x8}  # MIB_IPADDR_DISCONNECTED
    if shutil.which("ip"):
        command = ["ip", "-o", "-4", "address", "show", "up"]
        pattern = r"\binet ([\d.]+)/(\d+)\b"
    elif shutil.which("ifconfig"):
        command = ["ifconfig", "-a"]
        pattern = r"\binet ([\d.]+) +netmask (0x[0-9a-f]+|[\d.]+)"
    else:
        return {}
    try:
        output = subprocess.check_output(command, text=True, errors="replace", stderr=subprocess.DEVNULL, timeout=1)
    except (OSError, subprocess.SubprocessError):
        return {}
    return {ip: str(ipaddress.IPv4Address(int(mask, 16))) if mask.startswith("0x") else mask
            for ip, mask in re.findall(pattern, output)}


def detect_local_ipv4s() -> list[str]:
    interfaces = _local_ipv4_interfaces()
    ips = set(interfaces)
    default_ip = None
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
            sock.connect(("8.8.8.8", 80))
            default_ip = sock.getsockname()[0]
            ips.add(default_ip)
    except OSError:
        pass
    try:
        ips.update(info[4][0] for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET))
    except OSError:
        pass
    addresses = [ipaddress.IPv4Address(ip) for ip in ips]
    addresses = [ip for ip in addresses if not (
        ip.is_unspecified or ip.is_multicast or ip.is_reserved or any(ip in net for net in EXCLUDED_IPV4_NETWORKS)
    )]
    return [str(ip) for ip in sorted(addresses, key=lambda ip: (
        not any(ip in net for net in LAN_IPV4_NETWORKS), str(ip) != default_ip, str(ip) not in interfaces, ip,
    ))]


def _lan_broadcasts(ips):
    masks = _local_ipv4_interfaces()
    destinations = {"255.255.255.255": None}
    for ip in ips:
        try:
            network = ipaddress.IPv4Network((ip, masks.get(ip, "24")), strict=False)
            if network.prefixlen < 31:
                destinations.setdefault(str(network.broadcast_address), ip)
        except ValueError:
            continue
    return destinations.items()


def handshake_peer(host, port, local_port, index):
    payload = dict(index.lan_device_info(), port=local_port,
                   candidateUrls=[f"http://{ip}:{local_port}" for ip in detect_local_ipv4s()])
    return index.lan.handshake_peer(host, port, local_port, payload)


def _windows_powershell(script, *, timeout, sta=False):
    encoded = base64.b64encode(script.encode("utf-16-le")).decode("ascii")
    executable = Path(os.environ.get("SystemRoot", r"C:\Windows")) / "System32/WindowsPowerShell/v1.0/powershell.exe"
    return subprocess.run([str(executable), "-NoProfile", "-NonInteractive", *(["-STA"] if sta else []),
                           "-EncodedCommand", encoded],
                          capture_output=True, encoding="utf-8", errors="replace", timeout=timeout,
                          creationflags=subprocess.CREATE_NO_WINDOW)


def _pick_storage_folder():
    if sys.platform != "win32":
        raise ApiError(501, "请直接输入本机文件夹路径")
    script = """
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
Add-Type -AssemblyName System.Windows.Forms
$owner = New-Object System.Windows.Forms.Form
$dialog = New-Object System.Windows.Forms.FolderBrowserDialog
try {
    $owner.TopMost = $true
    $owner.ShowInTaskbar = $false
    $owner.Opacity = 0
    $owner.Show()
    $dialog.Description = 'MyReader'
    $dialog.ShowNewFolderButton = $true
    if ($dialog.ShowDialog($owner) -eq [System.Windows.Forms.DialogResult]::OK) {
        [Console]::WriteLine($dialog.SelectedPath)
    }
} finally {
    $dialog.Dispose()
    $owner.Dispose()
}
"""
    try:
        result = _windows_powershell(script, timeout=120, sta=True)
    except subprocess.TimeoutExpired as exc:
        raise ApiError(504, "选择文件夹超时，请重试或直接输入路径") from exc
    if result.returncode:
        raise ApiError(500, "无法打开文件夹选择窗口，请直接输入路径")
    path = result.stdout.strip()
    return {"ok": True, "path": path, "cancelled": not path}


def _firewall_rules_script(port):
    return f"""
function Test-MyReaderRule($name, $protocol, $port) {{
    foreach ($rule in @(Get-NetFirewallRule -PolicyStore ActiveStore -DisplayName $name -ErrorAction SilentlyContinue)) {{
        if ($rule.Enabled -ne 'True' -or $rule.Direction -ne 'Inbound' -or $rule.Action -ne 'Allow' -or $rule.Profile -ne 'Any') {{ continue }}
        $filter = $rule | Get-NetFirewallPortFilter -ErrorAction SilentlyContinue
        if ($filter.Protocol -eq $protocol -and $filter.LocalPort -eq [string]$port) {{ return $true }}
    }}
    return $false
}}
$tcpName = 'MyReader Desktop Port {port}'
$udpName = 'MyReader Desktop Discovery {DISCOVERY_UDP_PORT}'
"""


def _firewall_status(port):
    if sys.platform != "win32":
        return {"supported": False}
    script = _firewall_rules_script(port) + f"""
[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
$profiles = @(Get-NetConnectionProfile -ErrorAction SilentlyContinue | ForEach-Object {{ [string]$_.NetworkCategory }} | Sort-Object -Unique)
@{{profiles=$profiles; tcpAllowed=(Test-MyReaderRule $tcpName TCP {port}); udpAllowed=(Test-MyReaderRule $udpName UDP {DISCOVERY_UDP_PORT})}} | ConvertTo-Json -Compress
"""
    try:
        result = _windows_powershell(script, timeout=6)
        if result.returncode == 0:
            return dict(json.loads(result.stdout), supported=True)
    except (OSError, subprocess.SubprocessError, ValueError):
        pass
    return {"supported": True}


def _fix_firewall(port):
    if sys.platform != "win32":
        return {"ok": False, "message": "一键放行防火墙端口仅适用于 Windows"}
    rules = _firewall_rules_script(port)
    test = f"(Test-MyReaderRule $tcpName TCP {port}) -and (Test-MyReaderRule $udpName UDP {DISCOVERY_UDP_PORT})"
    add_rules = rules + rf"""
if (-not (Test-MyReaderRule $tcpName TCP {port})) {{
    & "$env:SystemRoot\System32\netsh.exe" advfirewall firewall add rule "name=$tcpName" dir=in action=allow protocol=TCP localport={port} profile=any remoteip=localsubnet | Out-Null
    if ($LASTEXITCODE -ne 0) {{ exit 1 }}
}}
if (-not (Test-MyReaderRule $udpName UDP {DISCOVERY_UDP_PORT})) {{
    & "$env:SystemRoot\System32\netsh.exe" advfirewall firewall add rule "name=$udpName" dir=in action=allow protocol=UDP localport={DISCOVERY_UDP_PORT} profile=any remoteip=localsubnet | Out-Null
    if ($LASTEXITCODE -ne 0) {{ exit 1 }}
}}
if ({test}) {{ exit 0 }}
exit 1
"""
    encoded = base64.b64encode(add_rules.encode("utf-16-le")).decode("ascii")
    script = rules + f"""
if ({test}) {{ exit 0 }}
try {{
    $exe = (Get-Process -Id $PID).Path
    $identity = [Security.Principal.WindowsIdentity]::GetCurrent()
    $principal = New-Object Security.Principal.WindowsPrincipal($identity)
    $options = @{{FilePath=$exe; ArgumentList=@('-NoProfile', '-NonInteractive', '-EncodedCommand', '{encoded}'); WindowStyle='Hidden'; Wait=$true; PassThru=$true; ErrorAction='Stop'}}
    if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {{ $options.Verb = 'RunAs' }}
    $process = Start-Process @options
    exit $process.ExitCode
}} catch {{ exit 1 }}
"""
    try:
        if _windows_powershell(script, timeout=120).returncode == 0:
            return {"ok": True, "message": f"已放行本地子网入站 TCP {port} 和 UDP {DISCOVERY_UDP_PORT}"}
    except (OSError, subprocess.SubprocessError):
        pass
    return {"ok": False, "message": "防火墙规则未能全部启用，请确认 Windows 管理员授权与防火墙策略"}


def format_bytes(size: int) -> str:
    if size < 1024:
        return f"{size} B"
    for unit in ("KB", "MB", "GB", "TB"):
        size /= 1024.0
        if size < 1024.0:
            return f"{size:.1f} {unit}"
    return f"{size:.2f} PB"


def make_handler(index: PcLibraryIndex, port: int, *, static_dir=None):
    static_root = Path(static_dir).absolute() if static_dir is not None else STATIC_DIR

    class MyReaderPcHandler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt, *args):
            pass  # keep console clean

        def end_headers(self):
            self._response_started = True
            super().end_headers()

        def _send_json(self, code: int, obj):
            body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Connection", "close")
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(body)

        def _send_text(self, code: int, text: str, content_type="text/plain; charset=utf-8"):
            body = text.encode("utf-8")
            self._send_content_headers(code, content_type, len(body))
            if self.command != "HEAD":
                self.wfile.write(body)

        def _send_content_headers(self, code, content_type, size, *, cache=None, disposition=None):
            self.send_response(code)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(size))
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("X-Content-Type-Options", "nosniff")
            if cache is not None:
                self.send_header("Cache-Control", cache)
            if disposition is not None:
                self.send_header("Content-Disposition", disposition)
            self.send_header("Connection", "close")
            self.end_headers()

        def do_HEAD(self):
            self._request(self._handle_get, head_only=True)

        def do_GET(self):
            self._request(self._handle_get, head_only=False)

        def _request(self, handler, **kwargs):
            self._response_started = False
            try:
                self._dispatch_request(handler, **kwargs)
            except (OSError, HTTPException):
                if not self._response_started:
                    raise
                self.close_connection = True

        def _dispatch_request(self, handler, **kwargs):
            try:
                handler(**kwargs)
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
                self.close_connection = True
            except ApiError as exc:
                self._send_error_json(exc.status, str(exc))
            except PeerAddressForbidden as exc:
                self._send_error_json(403, str(exc))
            except (RemotePreviewTooLarge, WebDownloadTooLarge) as exc:
                self._send_error_json(413, str(exc))
            except (URLError, TimeoutError, HTTPException):
                self._send_error_json(502, "The remote host or request timed out or was unavailable")
            except (FileNotFoundError, KeyError, IndexError):
                self._send_error_json(404, "File or resource not found")
            except (ValueError, TypeError, OverflowError, EOFError, RecursionError, re.error,
                    BadZipFile, ET.ParseError, ExpatError) as exc:
                self._send_error_json(400, str(exc))
            except OSError:
                self._send_error_json(500, "The requested file operation could not be completed")

        def _send_error_json(self, status, message):
            if self._response_started:
                self.close_connection = True
            else:
                self._send_json(status, {"error": message})

        def _loopback_browser(self):
            hostname = urllib.parse.urlsplit("//" + self.headers.get("Host", "")).hostname
            if (not ipaddress.ip_address(self.client_address[0]).is_loopback
                    or hostname not in ("localhost", "127.0.0.1", "::1")
                    or self.headers.get("Sec-Fetch-Site", "").lower() == "cross-site"):
                raise ApiError(403, "请在本机 MyReader 桌面界面执行此操作")

        def _local_browser(self):
            origin = self.headers.get("Origin")
            host = self.headers.get("Host", "")
            if origin is not None and origin.lower() not in {f"http://{host.lower()}", f"https://{host.lower()}"}:
                raise ApiError(403, "Use the MyReader page on this host")
            if origin is not None or "Sec-Fetch-Site" in self.headers:
                hostname = urllib.parse.urlsplit("//" + host).hostname or ""
                if hostname not in {"localhost", socket.gethostname().lower(), socket.getfqdn().lower()}:
                    try:
                        ipaddress.ip_address(hostname)
                    except ValueError as exc:
                        raise ApiError(403, "Use a local address or the MyReader host name") from exc

        def _content_length(self, limit=None, *, required=True):
            value = self.headers.get("Content-Length")
            if value is None and required:
                raise ApiError(411, "Missing Content-Length")
            if self.headers.get("Transfer-Encoding"):
                raise ApiError(400, "Use Content-Length for request bodies")
            size = int(value or "0")
            if size < 0:
                raise ValueError("Invalid Content-Length")
            if limit is not None and size > limit:
                raise ApiError(413, "Request body exceeds the size limit")
            return size

        def _json_body(self, limit=2 * 1024 * 1024):
            size = self._content_length(limit, required=False)
            if not size:
                return {}
            body = self.rfile.read(size)
            if len(body) != size:
                raise EOFError("Incomplete JSON body")

            def invalid_number(value):
                raise ValueError(f"Invalid JSON number {value}")

            data = json.loads(body, parse_constant=invalid_number)
            if not isinstance(data, dict):
                raise ValueError("Request must be a JSON object")
            return data

        @staticmethod
        def _api_parts(parsed):
            if not parsed.path.startswith("/api/"):
                raise ApiError(404, "Not found")
            return tuple(urllib.parse.unquote(part) for part in parsed.path.split("/")[2:])

        def _handle_get(self, head_only: bool):
            parsed = urllib.parse.urlsplit(self.path)
            path = urllib.parse.unquote(parsed.path)

            if path == "/api/info":
                self._send_json(200, dict(index.lan_device_info(), port=port or self.server.server_port, version="3.0.0-pc"))
                return

            if path == "/api/catalog":
                self._send_json(200, index.catalog_dtos())
                return

            if path.startswith("/api/bookmarks/"):
                item_id = path[len("/api/bookmarks/"):]
                self._send_json(200, index.get_bookmarks(item_id))
                return

            if path.startswith("/api/file/"):
                item_id = path[len("/api/file/"):]
                opened = index.open_file(item_id)
                if opened is None:
                    self._send_text(404, "File not found")
                    return
                file_path, stream = opened
                with stream:
                    mime = "application/vnd.comicbook+zip" if file_path.suffix.lower() == ".cbz" else None
                    self._serve_file_range(file_path, stream, head_only=head_only, mime=mime)
                return

            if path in ("/", "/index.html"):
                if not self._serve_static("index.html", head_only, optional=True):
                    self._serve_dashboard()
                return
            if path.startswith("/static/"):
                self._serve_static(path.removeprefix("/static/"), head_only)
                return
            if path.startswith("/api/"):
                self._local_browser()
                self._get_desktop(self._api_parts(parsed), urllib.parse.parse_qs(parsed.query), head_only)
                return

            self._send_text(404, "Not Found")

        def do_DELETE(self):
            def delete():
                with index.storage_write():
                    self._handle_delete()
            self._request(delete)

        def _handle_delete(self):
            self._local_browser()
            parsed = urllib.parse.urlsplit(self.path)
            parts = self._api_parts(parsed)
            match parts:
                case ("file", item_id):
                    try:
                        if not index.delete_file(item_id):
                            raise ApiError(404, "File not found")
                    except OSError as exc:
                        raise ApiError(409, "File could not be deleted") from exc
                case ("bookmarks", item_id, bookmark_id):
                    index.delete_bookmark(item_id, bookmark_id)
                case ("vault", "item", item_id):
                    index.vault.delete(item_id)
                case ("novel", "sources", source_id):
                    index.delete_novel_source(source_id)
                case ("novel", "reading-list"):
                    key = urllib.parse.parse_qs(parsed.query).get("key", [None])[0]
                    self._send_json(200, {"ok": True, "removed": index.remove_online_read(key)})
                    return
                case ("lan", "peers"):
                    query = {key: values[0] for key, values in urllib.parse.parse_qs(parsed.query).items()}
                    removed = index.lan.remove_peer(query.get("host"), query.get("port"), device_id=query.get("deviceId"))
                    self._send_json(200, {"ok": True, "removed": removed})
                    return
                case _:
                    raise ApiError(404, "Not found")
            self._send_json(200, {"ok": True})

        def _serve_static(self, name, head_only, optional=False):
            components = name.split("/")
            if "\\" in name or any(not part or part.startswith(".") for part in components):
                raise ApiError(404, "Static file not found")
            file = static_root.joinpath(*components)
            if safe_path(file, static_root) and file.is_file():
                with file.open("rb") as stream:
                    self._serve_file_range(file, stream, head_only, STATIC_MIME.get(file.suffix.lower()))
                return True
            if optional:
                return False
            raise ApiError(404, "Static file not found")

        def _get_desktop(self, parts, query, head_only):
            query = {key: values[0] for key, values in query.items()}
            match parts:
                case ("library", "version") | ("version",):
                    result = index.library_version()
                case ("progress",):
                    result = index.progress_snapshot(int(query["since"]) if "since" in query else None)
                case ("library", "folders"):
                    result = {"folders": index.list_folders()}
                case ("reader", *reader):
                    result = self._get_reader(reader, query, head_only)
                    if result is None:
                        return
                case ("thumb", item_id):
                    thumb = index.thumbnail(item_id)
                    if thumb is None:
                        raise ApiError(404, "No cover found")
                    data, mime = thumb
                    self._send_content_headers(200, mime, len(data), cache="private, max-age=86400")
                    if not head_only:
                        self.wfile.write(data)
                    return
                case ("stats",):
                    result = index.reading_stats()
                case ("notes", "all"):
                    notes = index.all_notes()
                    result = {"notes": notes, "totalCount": len(notes)}
                case ("notes", "export.md"):
                    body = index.notes_markdown().encode("utf-8")
                    self._send_content_headers(200, "text/markdown; charset=utf-8", len(body), cache="no-store",
                                               disposition='attachment; filename="MyReader_Notes.md"')
                    if not head_only:
                        self.wfile.write(body)
                    return
                case ("vault", "config"):
                    result = index.vault.config()
                case ("vault", "items"):
                    decoy = query.get("decoy", "0")
                    if decoy not in ("0", "1"):
                        raise ValueError("Decoy must be 0 or 1")
                    result = {"items": index.vault.items(decoy == "1")}
                case ("vault", "blob" | "thumb" as kind, item_id):
                    path, stream = index.vault.open(item_id, kind)
                    with stream:
                        self._serve_file_range(path, stream, head_only, "application/octet-stream", opaque=True)
                    return
                case ("tasks",):
                    result = {"tasks": index.tasks.list_tasks()}
                case ("storage", "analyze"):
                    result = index.storage_report()
                case ("storage", "location"):
                    result = index.storage_location()
                case ("novel", "sources"):
                    result = {"sources": index.novel_sources()}
                case ("novel", "reading-list"):
                    result = {"items": index.online_reads()}
                case ("novel", "image-proxy"):
                    source = index.novel_source(query["sourceId"]) if query.get("sourceId") else {}
                    data, mime = fetch_online_image(query.get("url"), query.get("referer", ""),
                                                    user_agent=online_image_user_agent(source))
                    self._send_content_headers(200, mime, len(data), cache="private, max-age=300")
                    if not head_only:
                        self.wfile.write(data)
                    return
                case ("lan", "peers"):
                    result = {"peers": index.lan.list_peers()}
                case ("lan", "diagnostics"):
                    bound_port = port or self.server.server_port
                    ips = detect_local_ipv4s()
                    result = {"deviceId": index.device_id, "deviceName": index.device_name, "port": bound_port,
                              "localIps": ips, "localUrls": [f"http://{ip}:{bound_port}" for ip in ips],
                              "activeBridges": index.bridges.diagnostics(), "firewall": _firewall_status(bound_port),
                              "firewallHint": (f"如手机仍无法直连，点击一键放行 {bound_port} 端口，"
                                               "或直接从电脑连接手机自动启用反向桥接")}
                case ("lan", "proxy", *action):
                    result = self._get_lan_proxy(action, query, head_only)
                    if result is None:
                        return
                case ("lan", "peer-catalog"):
                    result = {"items": index.lan.fetch_peer_catalog(
                        query.get("host"), query.get("port", DEFAULT_HTTP_PORT), device_id=query.get("deviceId"))}
                case ("lan", "handoff"):
                    result = index.lan_handoff()
                case ("handoff", "latest"):
                    result = index.latest_handoff()
                case ("settings",):
                    result = index.settings()
                case _:
                    raise ApiError(404, "Not found")
            self._send_json(200, result)

        def _proxy_target(self, fields):
            if self.headers.get("Sec-Fetch-Site", "").lower() == "cross-site":
                raise ApiError(403, "Use the MyReader page to preview remote files")
            return index.lan.proxy_target(fields.get("host"), fields.get("port"), device_id=fields.get("deviceId"))

        @staticmethod
        def _proxy_item_id(fields):
            item_id = fields.get("itemId")
            if (not isinstance(item_id, str) or not item_id.strip() or len(item_id) > 1024
                    or re.search(r"[\x00-\x1f\x7f\\]", item_id)
                    or any(segment in (".", "..") for segment in item_id.split("/"))):
                raise ValueError("Invalid peer item ID")
            return item_id

        def _get_lan_proxy(self, action, query, head_only):
            target = self._proxy_target(query)
            item_id = self._proxy_item_id(query)
            encoded_id = urllib.parse.quote(item_id, safe="")
            match action:
                case ["file" | "thumb" as kind]:
                    try:
                        self._stream_peer(target, f"/api/{kind}/{encoded_id}", head_only)
                    except ApiError as exc:
                        if kind != "thumb" or exc.status != 404:
                            raise
                        self._stream_peer(target, f"/api/cover/{encoded_id}", head_only, android_cover=True)
                    return None
                case ["reader", *parts]:
                    match parts:
                        case ["docx" | "pptx" | "comic" as kind] | ["text" as kind, "chapters" | "search"]:
                            pass
                        case ["text" as kind, "chapter", page] | ["comic" as kind, "page", page]:
                            if int(page) < 0:
                                raise ApiError(404, "Page or chapter not found")
                        case ["pptx" as kind, "media", _, *_] | ["epub" as kind, "asset", _, *_]:
                            pass
                        case _:
                            raise ApiError(404, "Reader not found")
                    cache_kind = "text" if kind == "epub" else kind
                    with index.remote_previews.preview(target, "/api/file/" + encoded_id, cache_kind,
                                                       index.lan.open_peer) as path:
                        return self._get_reader((kind, item_id, *parts[1:]), query, head_only, preview_path=path)
                case _:
                    raise ApiError(404, "Proxy route not found")

        def _stream_peer(self, target, route, head_only, *, android_cover=False):
            raw_range = self.headers.get("Range")
            if raw_range is not None and re.search(r"[\r\n]", raw_range):
                raise ValueError("Invalid Range header")
            method = "GET" if android_cover else self.command
            with index.lan.open_peer(target, route, method=method, range_header=raw_range) as response:
                if response.status == 404:
                    raise ApiError(404, "Peer file or thumbnail not found")
                if response.status not in (200, 206, 416):
                    raise ApiError(502, f"Peer returned HTTP {response.status}")

                types = response.headers.get_all("Content-Type", ["application/octet-stream"])
                content_type = types[0]
                if len(types) != 1 or re.search(r"[\r\n]", content_type):
                    raise ApiError(502, "Invalid peer content type")
                mime = content_type.split(";", 1)[0].strip().lower()
                if android_cover and mime not in ("image/jpeg", "image/png", "image/gif", "image/webp"):
                    raise ApiError(404, "Peer thumbnail not found")
                self.send_response(response.status)
                self.send_header("Content-Type", content_type)
                for header in ("Content-Length", "Content-Range", "Accept-Ranges", "Content-Encoding"):
                    value = response.getheader(header)
                    if header == "Content-Length" and (response.chunked or not re.fullmatch(r"[0-9]+", value or "")):
                        continue
                    if value is not None and not re.search(r"[\r\n]", value):
                        self.send_header(header, value)
                self.send_header("Cache-Control", "no-store")
                self.send_header("X-Content-Type-Options", "nosniff")
                safe_media = (re.fullmatch(r"(?:video|audio|image)/[a-z0-9.+-]+", mime)
                              and mime != "image/svg+xml")
                if not safe_media and mime not in ("application/pdf", "application/octet-stream", "text/plain"):
                    self.send_header("Content-Disposition", "attachment")
                    self.send_header("Content-Security-Policy", "default-src 'none'; sandbox")
                self.send_header("Connection", "close")
                try:
                    self.end_headers()
                    if not head_only:
                        while chunk := response.read1(CHUNK_SIZE):
                            self.wfile.write(chunk)
                except (OSError, HTTPException):
                    self.close_connection = True

        def _get_reader(self, parts, query, head_only, *, preview_path=None):
            charset = query.get("charset", "auto")
            item_path = index.item_path if preview_path is None else lambda *_: preview_path
            match parts:
                case ("comic", item_id):
                    return ComicArchiveParser.list_pages(item_path(item_id, "COMIC"))
                case ("comic", item_id, "page", page_index):
                    cache = "private, max-age=3600" if preview_path is None else "no-store"
                    self._serve_comic_page(item_path(item_id, "COMIC"), int(page_index), head_only, cache=cache)
                    return None
                case ("text", item_id, "chapters"):
                    chapters = TextBookParser.chapters(item_path(item_id, "TEXT", "EPUB"), charset)
                    return dict(chapters, detectedCharset=chapters["charset"])
                case ("text", item_id, "chapter", chapter_index):
                    if preview_path is None:
                        asset_base = f"/api/reader/epub/{urllib.parse.quote(item_id, safe='')}/asset/"
                        asset_query = ""
                    else:
                        asset_base = "/api/lan/proxy/reader/epub/asset/"
                        peer_fields = {key: query[key] for key in ("host", "port", "deviceId") if key in query}
                        asset_query = "?" + urllib.parse.urlencode(dict(peer_fields, itemId=item_id))
                    return TextBookParser.chapter(
                        item_path(item_id, "TEXT", "EPUB"), int(chapter_index), charset,
                        asset_url=lambda name: asset_base + urllib.parse.quote(name, safe="/") + asset_query,
                    )
                case ("epub", item_id, "asset", *names) if names and all("/" not in part for part in names):
                    path = item_path(item_id, "EPUB")
                    if path.suffix.lower() != ".epub":
                        raise ApiError(404, "EPUB asset not found")
                    self._serve_epub_asset(path, "/".join(names), head_only)
                    return None
                case ("text", item_id, "search"):
                    hits = TextBookParser.search(item_path(item_id, "TEXT", "EPUB"), query.get("q", ""), charset)
                    return {"matches": hits}
                case ("pptx", item_id):
                    return PptxParser.parse(item_path(item_id, "PPT"))
                case ("pptx", item_id, "media", *names) if names:
                    media_name = "/".join(names)
                    self._serve_slide_media(item_path(item_id, "PPT"), media_name, head_only,
                                            no_store=preview_path is not None)
                    return None
                case ("docx", item_id):
                    docx = DocxParser.parse(item_path(item_id, "WORD"))
                    return dict(docx, readOnly=True) if preview_path is not None else docx
                case ("image", item_id, "exif"):
                    return ImageExifReader.read(index.item_path(item_id, "IMAGE"))
                case ("pdf", item_id, "info"):
                    return PcPdfToolkit.get_pdf_info(index.item_path(item_id, "PDF"))
                case _:
                    raise ApiError(404, "Reader not found")

        def _serve_comic_page(self, path, page_index, head_only, *, cache):
            started = False
            try:
                with ComicArchiveParser.open_page(path, page_index) as (page, size, mime):
                    self._send_content_headers(200, mime, size, cache=cache)
                    started = True
                    if not head_only:
                        copy_chunks(page, self.wfile, size)
            except (ValueError, BadZipFile, EOFError):
                if not started:
                    raise
                self.close_connection = True

        def _serve_epub_asset(self, path, name, head_only):
            with TextBookParser.open_epub_asset(path, name) as (stream, size, mime):
                self.send_response(200)
                self.send_header("Content-Type", mime)
                self.send_header("Content-Length", str(size))
                self.send_header("Cache-Control", "no-store")
                self.send_header("X-Content-Type-Options", "nosniff")
                self.send_header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; img-src data:; sandbox")
                self.send_header("Connection", "close")
                self.end_headers()
                if not head_only:
                    copy_chunks(stream, self.wfile, size)

        def _serve_slide_media(self, path, media_name, head_only, *, no_store):
            with PptxParser.open_media(path, media_name) as (data, size):
                mime = mimetypes.guess_type(media_name)[0] or "application/octet-stream"
                self.send_response(200)
                self.send_header("Content-Type", mime if mime.startswith("image/") else "application/octet-stream")
                self.send_header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; sandbox")
                self.send_header("X-Content-Type-Options", "nosniff")
                self.send_header("Content-Length", str(size))
                if no_store:
                    self.send_header("Cache-Control", "no-store")
                self.send_header("Connection", "close")
                self.end_headers()
                if not head_only:
                    try:
                        copy_chunks(data, self.wfile, size)
                    except (BadZipFile, EOFError):
                        self.close_connection = True

        def do_POST(self):
            self._request(self._handle_post)

        def _handle_post(self):
            self._local_browser()
            parsed = urllib.parse.urlsplit(self.path)
            parts = self._api_parts(parsed)
            if (parts in (("storage", "pick-folder"), ("storage", "relocate"), ("tasks", "clear"))
                    or (len(parts) == 3 and parts[0] == "tasks" and parts[2] == "cancel")):
                self._post_desktop(parts)
            else:
                with index.storage_write():
                    self._handle_storage_post(parsed, parts)

        def _handle_storage_post(self, parsed, parts):
            path = urllib.parse.unquote(parsed.path)
            if path == "/api/progress":
                length = self._content_length(required=False)
                if not 0 < length <= 512 * 1024:
                    raise ValueError("Invalid progress body length")
                self._send_json(200, {"updated": index.update_progress(self._json_body(512 * 1024))})
            elif path == "/api/upload":
                self._handle_streaming_upload()
            elif path == "/api/handshake":
                result = index.lan.accept_handshake(self.client_address[0], self._json_body(128 * 1024))
                self._send_json(200, result)
            else:
                self._post_desktop(parts)

        def _post_desktop(self, parts):
            match parts:
                case ("library", "rescan"):
                    items = index.rescan()
                    result = {"ok": True, "items": items, "count": len(items)}
                case ("library", "rename", item_id):
                    result = index.rename(item_id, self._json_body().get("title"))
                case ("library", "folder", item_id):
                    result = index.assign_folder(item_id, self._json_body().get("folderTag"))
                case ("library", "folder"):
                    body = self._json_body()
                    result = {"items": index.assign_folders(self._item_ids(body), body.get("folderTag"))}
                case ("library", "reveal", item_id):
                    path = index.item_path(item_id)
                    result = {"path": str(path)}
                    if self._json_body().get("open") is True:
                        if not ipaddress.ip_address(self.client_address[0]).is_loopback:
                            raise ApiError(403, "Open the file manager from the local desktop")
                        result["opened"] = reveal_file(path)
                case ("library", "folders"):
                    result = index.create_folder(self._json_body().get("name"))
                case ("bookmarks", item_id):
                    result = index.add_bookmark(item_id, self._json_body())
                case ("stats", "session"):
                    result = index.reading_stats(self._json_body())
                case ("reader", "docx", item_id):
                    paragraphs = self._json_body(16 * 1024 * 1024).get("paragraphs")
                    with index._lock:
                        path = index.item_path(item_id, "WORD")
                        DocxParser.save_paragraphs(path, paragraphs)
                        index._items_by_id[item_id]["fileSizeBytes"] = path.stat().st_size
                        index._bump_library_version()
                    result = {"ok": True}
                case ("vault", "config"):
                    result = index.vault.config(self._json_body())
                case ("vault", "upload"):
                    result = self._vault_upload()
                case ("vault", "thumb", item_id):
                    size = self._content_length(32 * 1024 * 1024)
                    result = index.vault.thumbnail(item_id, self.rfile, size)
                case ("tasks", "clear"):
                    result = {"ok": True, "clearedCount": index.tasks.clear_finished()}
                case ("tasks", task_id, "cancel"):
                    if not index.tasks.cancel(task_id):
                        raise ApiError(404, "Running task not found")
                    result = {"ok": True}
                case ("storage", "clean-cache"):
                    result = index.clean_cache()
                case ("storage", "pick-folder"):
                    self._loopback_browser()
                    result = _pick_storage_folder()
                case ("storage", "relocate"):
                    self._loopback_browser()
                    body = self._json_body()
                    result = index.enqueue_relocation(body.get("targetDir"), body.get("migrateFiles", True))
                case ("tools", "pdf-compress"):
                    result = self._enqueue_compress(self._json_body())
                case ("tools", "images-to-pdf"):
                    result = self._enqueue_images_to_pdf(self._json_body())
                case ("novel", *action):
                    result = self._post_novel(action)
                case ("lan", *action):
                    result = self._post_lan(action)
                case ("settings",):
                    result = index.settings(self._json_body())
                case _:
                    raise ApiError(404, "Not found")
            self._send_json(200, result)

        def _vault_upload(self):
            size = self._content_length()
            if size == 0:
                raise ValueError("Encrypted upload cannot be empty")
            file_name = safe_filename(urllib.parse.unquote(self.headers.get("X-File-Name", "")))
            title = urllib.parse.unquote(self.headers.get("X-Title", "")) or Path(file_name).stem
            media = self.headers.get("X-Media-Type", "").strip().upper()
            decoy = self.headers.get("X-Is-Decoy", "0")
            original = int(self.headers.get("X-Original-Size", str(size)))
            if media not in MEDIA_TO_EXT or decoy not in ("0", "1") or original < 0:
                raise ValueError("Invalid vault item metadata")
            return index.vault.upload(self.rfile, size, {
                "fileName": file_name, "title": title, "mediaType": media, "isDecoy": decoy == "1",
                "originalSize": original, "fileSizeBytes": original,
            })

        def _enqueue_compress(self, body):
            item_id = body.get("itemId")
            index.item_path(item_id, "PDF")
            preset = body.get("preset", "balanced")
            if preset not in PcPdfToolkit.PRESETS:
                raise ValueError("Unknown compression preset")
            scale, quality = PcPdfToolkit.PRESETS[preset]
            max_dim, jpeg_quality = int(body.get("maxDim", scale)), int(body.get("jpegQuality", quality))
            if not 1 <= max_dim <= 20000 or not 1 <= jpeg_quality <= 100:
                raise ValueError("Invalid maximum dimension or JPEG quality")
            grayscale = body.get("grayscale", preset == "grayscale_doc") is True
            replace = body.get("replaceOriginal", False) is True

            def run(reporter):
                source = index.item_path(item_id, "PDF")
                original = source.stat()
                directory = source.parent if replace else index.primary_dir
                with staged_path(directory) as output:
                    result = PcPdfToolkit.compress_pdf(source, output, preset, max_dim, jpeg_quality, grayscale, reporter)
                    reporter.check_cancelled()
                    if replace:
                        if result["savedBytes"]:
                            index.replace_generated(output, item_id, source, original)
                        result_id = item_id
                    else:
                        compressed = index.publish_generated(output, source.stem + " (compressed)", "PDF")
                        result_id = compressed["id"]
                return {"resultId": result_id, "resultMessage": f"Saved {format_bytes(result['savedBytes'])}"}

            return {"taskId": index.tasks.enqueue("PDF_COMPRESS", "Compress PDF", "", run)}

        def _enqueue_images_to_pdf(self, body):
            ids = body.get("itemIds")
            if not isinstance(ids, list) or not ids or any(not isinstance(key, str) for key in ids):
                raise ValueError("Select at least one image")
            for item_id in ids:
                index.item_path(item_id, "IMAGE")
            title = safe_filename(body.get("outputTitle", "Photo album"))
            if title.lower().endswith(".pdf"):
                title = safe_filename(title[:-4])
            quality = int(body.get("jpegQuality", 85))
            if not 1 <= quality <= 100:
                raise ValueError("JPEG quality must be between 1 and 100")

            def run(reporter):
                paths = (index.item_path(item_id, "IMAGE") for item_id in ids)
                with staged_path(index.primary_dir) as output:
                    result = PcPdfToolkit.build_images_to_pdf(paths, output, quality, reporter)
                    reporter.check_cancelled()
                    item = index.publish_generated(output, title, "PDF")
                return {"resultId": item["id"], "resultMessage": f"Created a {result['pageCount']}-page PDF"}

            return {"taskId": index.tasks.enqueue("PDF_STITCH", "Images to PDF", title, run)}

        def _post_novel(self, action):
            large = action in (["save-book"], ["import-legado"])
            body = self._json_body(32 * 1024 * 1024 if large else 2 * 1024 * 1024)
            match action:
                case ["sources"]:
                    return index.save_novel_source(body)
                case ["sources", "toggle"]:
                    return index.toggle_novel_source(body.get("id"), body.get("enabled"))
                case ["sources", "disable"]:
                    return index.disable_novel_sources(self._item_ids({"itemIds": body.get("sourceIds")}))
                case ["sources", "clear"]:
                    return index.clear_novel_sources(self._novel_source_type(body))
                case ["restore-builtins"]:
                    return index.restore_builtin_sources()
                case ["import-legado"]:
                    url, raw = body.get("url"), body.get("jsonText")
                    if url is not None and raw is None and isinstance(url, str):
                        raw = fetch_legado_json(url.strip())
                    elif url is not None or not isinstance(raw, str):
                        raise ValueError("Provide a Legado JSON URL or JSON text")
                    if isinstance(raw, str) and len(raw.encode("utf-8")) > LEGADO_DOWNLOAD_LIMIT:
                        raise ApiError(413, "Legado JSON exceeds 15 MB")
                    return index.import_novel_sources(raw)
                case ["search"]:
                    kind = self._novel_source_type(body)
                    sources = [index.novel_source(body["sourceId"])] if body.get("sourceId") else index.novel_sources()
                    sources = [source for source in sources if kind is None or source_type(source) == kind]
                    return {"results": PcWebNovelScraper.search(body.get("query", body.get("q")), sources)}
                case ["reading-list"]:
                    return index.save_online_read(body)
                case ["health-check"]:
                    ids, keyword = body.get("sourceIds"), body.get("keyword", "剑来")
                    if (not isinstance(ids, list) or not 1 <= len(ids) <= 24
                            or any(not isinstance(key, str) or not key for key in ids)):
                        raise ValueError("Provide between 1 and 24 source IDs")
                    if not isinstance(keyword, str) or not keyword.strip() or len(keyword) > 200:
                        raise ValueError("A diagnostic keyword is required")
                    sources = [index.novel_source(key) for key in dict.fromkeys(ids)]
                    return {"results": PcWebNovelScraper.health_check(keyword.strip(), sources)}
                case ["chapters"] | ["chapter-content"]:
                    source = index.novel_source(body.get("sourceId"))
                    if action == ["chapters"]:
                        lang = body.get("lang", "auto")
                        if lang not in ("auto", "zh", "zh-hk", "en", "ja"):
                            raise ValueError("Unsupported chapter language")
                        url = body.get("bookUrl", body.get("url"))
                        return (PcWebNovelScraper.fetch_book_details(url, source) if lang == "auto"
                                else PcWebNovelScraper.fetch_book_details(url, source, lang))
                    quality = body.get("quality", "data-saver")
                    if quality not in ("data-saver", "data"):
                        raise ValueError("Unsupported image quality")
                    url = body.get("chapterUrl", body.get("url"))
                    return (PcWebNovelScraper.chapter_payload(url, source) if quality == "data-saver"
                            else PcWebNovelScraper.chapter_payload(url, source, quality))
                case ["save-book"]:
                    return self._save_book(body)
                case ["save-comic"]:
                    return self._save_comic(body)
                case _:
                    raise ApiError(404, "Not found")

        @staticmethod
        def _novel_source_type(body):
            kind = body.get("sourceType")
            if kind is not None and (type(kind) is not int or kind not in (0, 2)):
                raise ValueError("Source type must be 0, 2, or null")
            return kind

        def _save_comic(self, body):
            source = index.novel_source(body.get("sourceId"))
            if source_type(source) != 2:
                raise ValueError("A comic source is required")
            title = body.get("title")
            if not isinstance(title, str) or not title.strip() or len(title) > 500:
                raise ValueError("A comic title of up to 500 characters is required")
            title = title.strip()
            chapters = body.get("chapters")
            if not isinstance(chapters, list) or not 1 <= len(chapters) <= 2000:
                raise ValueError("Provide between 1 and 2000 comic chapters")
            for chapter in chapters:
                if (not isinstance(chapter, dict) or not isinstance(chapter.get("title"), str)
                        or not chapter["title"].strip() or not isinstance(chapter.get("url"), str)
                        or urllib.parse.urlsplit(chapter["url"]).scheme not in ("http", "https")):
                    raise ValueError("Each comic chapter requires a title and an HTTP URL")

            def run(reporter):
                with staged_path(index.primary_dir) as output:
                    pages = download_comic_to_cbz(source, chapters, output, reporter)
                    reporter.check_cancelled()
                    item = index.publish_generated(output, title, "COMIC", {"totalUnits": pages}, folder="漫画订阅")
                return {"resultId": item["id"], "resultMessage": f"已打包 {pages} 页漫画"}

            return {"taskId": index.tasks.enqueue("COMIC_DOWNLOAD", "打包漫画", title, run)}

        def _save_book(self, body):
            title = body.get("title")
            if not isinstance(title, str) or not title.strip():
                raise ValueError("A book title is required")
            title = title.strip()
            chapters = body.get("chapters")
            if not isinstance(chapters, list) or not chapters or len(chapters) > 2000:
                raise ValueError("Provide between 1 and 2000 chapters")
            with staged_path(index.primary_dir) as temp:
                with temp.open("w", encoding="utf-8", newline="\n") as stream:
                    for i, chapter in enumerate(chapters, 1):
                        if not isinstance(chapter, dict) or not isinstance(chapter.get("content"), str):
                            raise ValueError("Each chapter requires text content")
                        heading = " ".join(str(chapter.get("title", "")).split())[:55]
                        if not TextBookParser.CHAPTER.fullmatch(heading):
                            heading = f"Chapter {i}" + (f" - {heading}" if heading else "")
                        stream.write(heading)
                        stream.write("\n\n")
                        stream.write(chapter["content"].strip())
                        stream.write("\n\n")
                return index.publish_generated(temp, title, "TEXT")

        def _post_lan(self, action):
            body = self._json_body()
            host, peer_port = body.get("host"), body.get("port", DEFAULT_HTTP_PORT)
            bound_port = port or self.server.server_port
            device_id = body.get("deviceId")
            if device_id and action in (["push-to-peer"], ["handshake-peer"], ["pull"], ["sync-progress"]):
                host, peer_port = index.lan.peer_address(host, peer_port, device_id)
            match action:
                case ["push-to-peer"]:
                    return index.push_to_phone(host, peer_port, self._item_ids(body), bound_port)
                case ["pull-item"]:
                    url = body.get("peerBaseUrl")
                    if not isinstance(url, str) or not url.strip():
                        raise ValueError("A peerBaseUrl is required")
                    parsed = urllib.parse.urlsplit(url.strip())
                    if (parsed.scheme != "http" or not parsed.hostname or parsed.username is not None
                            or parsed.path not in ("", "/") or parsed.query or parsed.fragment):
                        raise ValueError("Invalid LAN peer URL")
                    target = self._proxy_target({"host": parsed.hostname, "port": parsed.port if parsed.port is not None else 80})
                    return index.pull_item_from_peer(target, self._proxy_item_id(body), body)
                case ["peers", "add"]:
                    peer = index.lan.probe_peer(host, peer_port)
                    try:
                        return handshake_peer(host, peer_port, bound_port, index) or peer
                    except ValueError:
                        return peer  # The paired entry can be removed while the request is in flight.
                case ["handshake-peer"]:
                    peer = handshake_peer(host, peer_port, bound_port, index)
                    if peer is None:
                        raise ApiError(404, "Paired repository was removed")
                    return {"ok": True, "peer": peer}
                case ["fix-firewall"]:
                    hostname = urllib.parse.urlsplit("//" + self.headers.get("Host", "")).hostname
                    if (not ipaddress.ip_address(self.client_address[0]).is_loopback
                            or hostname not in ("localhost", "127.0.0.1", "::1")
                            or self.headers.get("Sec-Fetch-Site", "").lower() == "cross-site"):
                        raise ApiError(403, "请在本机 MyReader 桌面界面放行防火墙端口")
                    with index._firewall_lock:
                        return _fix_firewall(bound_port)
                case ["peers", "remove"]:
                    return {"ok": True, "removed": index.lan.remove_peer(host, peer_port, device_id=device_id)}
                case ["proxy", "progress"]:
                    target = self._proxy_target(body)
                    self._proxy_item_id(body)
                    fields = ("itemId", "lastPosition", "totalUnits", "progress", "lastOpenedAt",
                              "title", "mediaType", "fileSizeBytes")
                    return index.lan.push_progress(target, {key: body[key] for key in fields if key in body})
                case ["pull"]:
                    index.lan._peer_key(host, peer_port)
                    if "itemIds" in body:
                        ids = self._item_ids(body)

                        def run_batch(reporter):
                            return index.lan.pull_items(host, peer_port, ids, index, reporter)

                        task = index.tasks.enqueue("LAN_DOWNLOAD", "批量保存到电脑", f"{host} · {len(ids)} 项", run_batch)
                        return {"taskId": task}
                    item_id = body.get("itemId")
                    if not isinstance(item_id, str) or not item_id:
                        raise ValueError("Peer item ID is required")

                    def run(reporter):
                        return index.lan.pull_item(host, peer_port, item_id, index, reporter)

                    return {"taskId": index.tasks.enqueue("LAN_DOWNLOAD", "Download from peer", host, run)}
                case ["sync-progress"]:
                    result = index.lan.sync_progress(host, peer_port, index)
                    return dict(result, updated=result["updatedCount"])
                case _:
                    raise ApiError(404, "Not found")

        def _item_ids(self, body):
            ids = body.get("itemIds")
            if not isinstance(ids, list) or not ids:
                raise ValueError("Select at least one item")
            return list(dict.fromkeys(self._proxy_item_id({"itemId": item_id}) for item_id in ids))

        def _handle_streaming_upload(self):
            try:
                content_length = self._content_length()
                raw_name = urllib.parse.unquote_plus(self.headers.get("X-File-Name", ""))
                raw_folder = urllib.parse.unquote_plus(self.headers.get("X-Folder-Tag", "手机转存"))
                # Both separators and Windows special characters are unsafe on a cross-platform host.
                unsafe = r'[<>:"/\\|?*\x00-\x1f]'
                safe_name = re.sub(unsafe, "_", raw_name).strip(" .")
                safe_folder = re.sub(unsafe, "_", raw_folder).strip(" .") or "手机转存"
                if Path(safe_name).suffix.lower() not in EXT_TO_MEDIA_TYPE:
                    raise ValueError("Unsupported file type")
                safe_filename(safe_name)
                safe_filename(safe_folder)
                title_header = self.headers.get("X-Title")
                title = urllib.parse.unquote_plus(title_header) if title_header else Path(safe_name).stem
                progress = float(self.headers.get("X-Progress", "0.0"))
                if not math.isfinite(progress):
                    raise ValueError("Invalid progress")
                metadata = {
                    "title": title,
                    "folder_tag": safe_folder,
                    "last_position": int(self.headers.get("X-Last-Position", "0")),
                    "total_units": int(self.headers.get("X-Total-Units", "0")),
                    "progress": progress,
                    "last_opened_at": int(self.headers.get("X-Last-Opened-At", str(int(time.time() * 1000)))),
                    "bookmarks": [],
                    "change_summary": "" if self.headers.get("X-MyReader-Local-Import") == "1"
                    else f"收到手机转存：《{title}》",
                }
                bm_header = self.headers.get("X-Bookmarks-Json")
                if bm_header:
                    bookmarks = json.loads(urllib.parse.unquote_plus(bm_header))
                    if not isinstance(bookmarks, list) or any(not isinstance(bm, dict) for bm in bookmarks):
                        raise ValueError("Bookmarks must be an array of objects")
                    metadata["bookmarks"] = bookmarks
            except ValueError as exc:
                self._send_json(400, {"error": str(exc)})
                return

            target_dir = index.primary_dir / safe_folder
            if not safe_path(target_dir, index.primary_dir):
                raise ApiError(409, "Upload folder is linked to another directory")
            target_dir.mkdir(exist_ok=True)
            with staged_path(target_dir) as temp:
                with temp.open("wb") as output:
                    copy_chunks(self.rfile, output, content_length)
                registered = index.commit_upload(temp, target_dir / safe_name, content_length, **metadata)

            self._send_json(200, {
                "ok": True,
                "id": registered["id"],
                "savedBytes": content_length,
                "savedPath": registered["_path"],
            })

        def _serve_file_range(self, file_path: Path, stream, head_only: bool, mime=None, opaque=False):
            total_len = os.fstat(stream.fileno()).st_size
            mime = mime or mimetypes.guess_type(str(file_path))[0]
            start = 0
            end = total_len - 1
            range_hdr = self.headers.get("Range", "")
            partial = range_hdr.startswith("bytes=")
            if partial:
                spec = range_hdr[len("bytes="):].split(",", 1)[0].strip()
                match = re.fullmatch(r"([0-9]*)-([0-9]*)", spec)
                try:
                    if not match or not any(match.groups()):
                        raise ValueError("Invalid byte range")
                    first, last = match.groups()
                    if first:
                        start = int(first)
                        if last:
                            end = min(end, int(last))
                    else:
                        start = max(total_len - int(last), 0)
                    if start > end:
                        raise ValueError("Unsatisfiable byte range")
                except ValueError:
                    self.send_response(416)
                    self.send_header("Content-Range", f"bytes */{total_len}")
                    self.send_header("Content-Length", "0")
                    self.send_header("Connection", "close")
                    self.end_headers()
                    return

            content_len = end - start + 1
            self.send_response(206 if partial else 200)
            if partial:
                self.send_header("Content-Range", f"bytes {start}-{end}/{total_len}")
            self.send_header("Content-Type", mime or "application/octet-stream")
            self.send_header("Content-Length", str(content_len))
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("X-Content-Type-Options", "nosniff")
            if opaque:
                self.send_header("Cache-Control", "no-store")
                self.send_header("Content-Security-Policy", "default-src 'none'; sandbox")
            else:
                self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("Connection", "close")
            self.end_headers()

            if head_only:
                return
            stream.seek(start)
            left = content_len
            while left > 0:
                chunk = stream.read(min(CHUNK_SIZE, left))
                if not chunk:
                    break
                try:
                    self.wfile.write(chunk)
                except (BrokenPipeError, ConnectionResetError):
                    break
                left -= len(chunk)

        def _serve_dashboard(self):
            items = json.dumps(index.catalog_dtos(), ensure_ascii=True).replace("<", "\\u003c")
            free_b, total_b = index.disk_usage()
            ips = detect_local_ipv4s()
            bound_port = port or self.server.server_port
            ip_pills = " ".join(f"<code>http://{ip}:{bound_port}</code>" for ip in ips)
            extensions = ",".join(EXT_TO_MEDIA_TYPE)
            body = f"""<!doctype html><html lang='zh-CN'><head><meta charset='utf-8'>
            <meta name='viewport' content='width=device-width,initial-scale=1'>
            <title>MyReader 电脑存储 · {html.escape(index.device_name)}</title>
            <style>
              body{{font-family:system-ui,-apple-system,sans-serif;max-width:920px;margin:28px auto;padding:0 18px;background:#f6f1e7;color:#231f1b}}
              .hero,.card{{background:#fcf9f2;border:1px solid #e2d9c8;border-radius:14px;padding:16px;margin:12px 0}}
              .hero h1{{margin-top:0}} .hero p{{line-height:1.7}}
              .card,.toolbar,.actions{{display:flex;align-items:center;gap:10px;flex-wrap:wrap}}
              .card,.toolbar{{justify-content:space-between}} .card>div:first-child{{overflow-wrap:anywhere}}
              code{{background:#ece4d5;padding:3px 8px;border-radius:6px;overflow-wrap:anywhere}}
              .btn{{display:inline-block;background:#9c3426;color:#fff;text-decoration:none;border:1px solid transparent;
                   padding:8px 14px;border-radius:8px;font:inherit;cursor:pointer;white-space:nowrap}}
              .secondary{{background:transparent;color:#713124;border-color:#ba8a7d}}
              .drop{{border:2px dashed #b88c7d;text-align:center;border-radius:14px;padding:22px}}
              .drop.active{{background:#fff6ed;border-color:#9c3426}} progress{{width:100%}}
              button:disabled{{opacity:.55;cursor:wait}} #status{{min-height:1.4em}} small{{color:#5f5248}}
            </style></head><body>
            <header class='hero'>
              <h1>MyReader 电脑存储</h1>
              <p><strong>{html.escape(index.device_name)}</strong> · <code>{html.escape(str(index.primary_dir))}</code></p>
              <p>磁盘剩余 <strong id='space'>{format_bytes(free_b)} / {format_bytes(total_b)}</strong></p>
              <p>局域网地址 {ip_pills}</p>
            </header>
            <main>
              <section id='drop' class='drop'>
                <p>将文件拖到此处上传到书架</p>
                <button id='pick' type='button' class='btn'>选择文件</button>
                <input id='files' type='file' multiple accept='{extensions}' hidden>
                <progress id='progress' max='100' aria-label='上传进度' hidden></progress>
                <p id='status' role='status'></p>
              </section>
              <div class='toolbar'>
                <h2>书架 <small id='count'></small></h2>
                <button id='refresh' type='button' class='btn secondary'>刷新目录</button>
              </div>
              <div id='catalog'></div>
            </main>
            <script id='initial-catalog' type='application/json'>{items}</script>
            """ + r"""<script>
            const byId = (id) => document.getElementById(id);
            const catalog = byId('catalog');
            const drop = byId('drop');
            const pick = byId('pick');
            const picker = byId('files');
            const progress = byId('progress');
            const refresh = byId('refresh');
            const status = byId('status');

            function formatBytes(bytes) {
              const units = ['B', 'KB', 'MB', 'GB', 'TB', 'PB'];
              const unit = bytes > 0 ? Math.min(Math.floor(Math.log(bytes) / Math.log(1024)), 5) : 0;
              return (bytes / 1024 ** unit).toFixed(unit ? 1 : 0) + ' ' + units[unit];
            }

            function renderCatalog(items) {
              byId('count').textContent = items.length + ' 项';
              catalog.replaceChildren();
              if (!items.length) {
                catalog.textContent = '书架为空。请选择文件上传，或将文件放入存储目录后刷新。';
              }
              for (const item of items) {
                const row = document.createElement('article');
                row.className = 'card';
                const summary = document.createElement('div');
                const title = document.createElement('strong');
                title.textContent = item.title;
                const details = document.createElement('small');
                details.textContent = [
                  item.mediaType, item.folderTag, formatBytes(item.fileSizeBytes),
                  '进度 ' + Math.floor(item.progress * 100) + '%'
                ].join(' · ');
                summary.append(title, document.createElement('br'), details);
                const actions = document.createElement('div');
                actions.className = 'actions';
                const endpoint = '/api/file/' + encodeURIComponent(item.id);
                const view = document.createElement('a');
                view.className = 'btn secondary';
                view.href = endpoint;
                view.target = '_blank';
                view.rel = 'noopener';
                view.textContent = '预览 / 播放';
                const remove = document.createElement('button');
                remove.className = 'btn secondary';
                remove.type = 'button';
                remove.textContent = '删除';
                remove.addEventListener('click', async () => {
                  if (!window.confirm('永久删除「' + item.title + '」？')) return;
                  remove.disabled = true;
                  try {
                    const response = await fetch(endpoint, {method: 'DELETE'});
                    if (!response.ok) throw new Error('HTTP ' + response.status);
                    await refreshCatalog();
                    status.textContent = '已删除「' + item.title + '」';
                  } catch (error) {
                    status.textContent = '删除或刷新失败 · ' + error.message;
                  } finally {
                    remove.disabled = false;
                  }
                });
                actions.append(view, remove);
                row.append(summary, actions);
                catalog.append(row);
              }
            }

            async function refreshCatalog(rescan = false) {
              const [files, info] = await Promise.all([
                rescan ? fetch('/api/library/rescan', {method: 'POST'}) : fetch('/api/catalog', {cache: 'no-store'}),
                fetch('/api/info', {cache: 'no-store'})
              ]);
              if (!files.ok || !info.ok) throw new Error('无法读取目录或磁盘空间');
              const catalog = await files.json();
              renderCatalog(rescan ? catalog.items : catalog);
              const usage = await info.json();
              byId('space').textContent = formatBytes(usage.freeSpaceBytes) + ' / ' + formatBytes(usage.totalSpaceBytes);
            }

            function upload(file, onProgress) {
              return new Promise((resolve, reject) => {
                const request = new XMLHttpRequest();
                request.open('POST', '/api/upload');
                request.setRequestHeader('X-File-Name', encodeURIComponent(file.name));
                request.setRequestHeader('X-Folder-Tag', encodeURIComponent('浏览器上传'));
                request.upload.onprogress = (event) => onProgress(event.loaded);
                request.onload = () => {
                  if (request.status === 200) resolve();
                  else reject(new Error('HTTP ' + request.status));
                };
                request.onerror = () => reject(new Error('连接中断'));
                request.send(file);
              });
            }

            async function uploadFiles(files) {
              if (pick.disabled || !files.length) return;
              pick.disabled = true;
              progress.hidden = false;
              progress.value = 0;
              const totalBytes = files.reduce((total, file) => total + file.size, 0);
              let processedBytes = 0;
              let saved = 0;
              const failed = [];
              try {
                for (const [index, file] of files.entries()) {
                  status.textContent = '正在上传 ' + (index + 1) + '/' + files.length + ' · ' + file.name;
                  try {
                    await upload(file, (sent) => {
                      progress.value = totalBytes ? 100 * (processedBytes + sent) / totalBytes : 0;
                    });
                    saved++;
                  } catch (error) {
                    failed.push(file.name + ' (' + error.message + ')');
                  }
                  processedBytes += file.size;
                }
                await refreshCatalog();
              } catch (error) {
                failed.push(error.message);
              } finally {
                status.textContent = '已上传 ' + saved + '/' + files.length + ' 项' +
                  (failed.length ? ' · ' + failed.join('、') : '');
                picker.value = '';
                progress.hidden = true;
                pick.disabled = false;
              }
            }

            pick.addEventListener('click', () => picker.click());
            picker.addEventListener('change', () => uploadFiles(Array.from(picker.files)));
            for (const eventName of ['dragover', 'drop']) {
              window.addEventListener(eventName, (event) => {
                if (Array.from(event.dataTransfer.types).includes('Files')) event.preventDefault();
              });
            }
            drop.addEventListener('dragover', (event) => {
              event.preventDefault();
              if (!pick.disabled) drop.classList.add('active');
            });
            drop.addEventListener('dragleave', (event) => {
              if (!drop.contains(event.relatedTarget)) drop.classList.remove('active');
            });
            drop.addEventListener('drop', (event) => {
              event.preventDefault();
              drop.classList.remove('active');
              uploadFiles(Array.from(event.dataTransfer.files));
            });
            refresh.addEventListener('click', async () => {
              refresh.disabled = true;
              try {
                await refreshCatalog(true);
                status.textContent = '目录已刷新';
              } catch (error) {
                status.textContent = '刷新失败 · ' + error.message;
              } finally {
                refresh.disabled = false;
              }
            });
            renderCatalog(JSON.parse(byId('initial-catalog').textContent));
            </script></body></html>"""
            self._send_text(200, body, "text/html; charset=utf-8")

    return MyReaderPcHandler


def start_udp_beacon(index: PcLibraryIndex, port: int, stop_event: threading.Event):
    def loop():
        while not stop_event.is_set():
            payload = json.dumps({
                "app": "MyReaderLAN", "deviceName": index.device_name, "deviceId": index.device_id,
                "port": port, "itemCount": index.library_version()["itemCount"], "isPcHost": True,
            }, ensure_ascii=False).encode("utf-8")
            for destination, source in _lan_broadcasts(detect_local_ipv4s()):
                try:
                    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
                        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
                        if source:
                            sock.bind((source, 0))
                        sock.sendto(payload, (destination, DISCOVERY_UDP_PORT))
                except OSError:
                    pass
            stop_event.wait(2.2)

    t = threading.Thread(target=loop, daemon=True, name="MyReader beacon")
    t.start()
    return t


class EmbeddedServerHandle:
    def __init__(self, port, index=None, cleanup=None):
        self.port = port
        self.url = f"http://127.0.0.1:{port}"
        self.index = index  # An attached server owns its own index and lifecycle.
        self._cleanup = cleanup
        self._lock = threading.Lock()

    def stop(self):
        with self._lock:
            if self._cleanup is not None:
                self._cleanup.close()
                self._cleanup = None


def _is_myreader_server(port):
    connection = HTTPConnection("127.0.0.1", port, timeout=1)
    try:
        connection.request("GET", "/api/info")
        with connection.getresponse() as response:
            if response.status == 200:
                info = json.loads(response.read(65536))
                return isinstance(info, dict) and info.get("isPcHost") is True
    except (OSError, HTTPException, ValueError):
        pass
    finally:
        connection.close()
    return False


def start_embedded_server(storage_dirs=None, port=DEFAULT_HTTP_PORT, device_name=None, enable_beacon=True, *, config_file=None):
    """Start a LAN-capable HTTP server, or attach to a MyReader already on port."""
    dirs = configured_storage_dirs(storage_dirs, config_file)
    if device_name is None:
        device_name = f"PC · {socket.gethostname()}"

    try:
        server = EmbeddedHTTPServer(("0.0.0.0", port), None)
    except OSError as exc:
        # An exclusive Windows listener or reserved port can report WSAEACCES.
        if not port or (exc.errno != errno.EADDRINUSE and getattr(exc, "winerror", None) not in (10013, 10048)):
            raise
        if _is_myreader_server(port):
            return EmbeddedServerHandle(port)
        server = EmbeddedHTTPServer(("0.0.0.0", 0), None)

    with ExitStack() as cleanup:
        index_cleanup = cleanup.enter_context(ExitStack())
        cleanup.callback(server.server_close)
        bound_port = server.server_port
        index = PcLibraryIndex(dirs[0], dirs[1:], device_name, config_file=config_file)
        index_cleanup.callback(index.close)
        server.RequestHandlerClass = make_handler(index, bound_port)
        try:
            index.lan.start()
        except OSError as exc:
            print(f"UDP discovery listener unavailable: {exc}")

        if enable_beacon:
            stop_event = threading.Event()
            beacon = start_udp_beacon(index, bound_port, stop_event)
            index_cleanup.callback(beacon.join)
            index_cleanup.callback(stop_event.set)

        thread = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.1},
                                  daemon=True, name="MyReader HTTP server")
        thread.start()
        cleanup.callback(thread.join)
        cleanup.callback(server.shutdown)
        index.start_index_refresh()
        index.start_peer_handshakes(bound_port)
        return EmbeddedServerHandle(bound_port, index, cleanup.pop_all())


def reveal_file(path):
    if sys.platform == "win32":
        command = ["explorer.exe", f"/select,{path}"]
    elif sys.platform == "darwin":
        command = ["open", "-R", str(path)]
    else:
        command = ["xdg-open", str(path.parent)]
    try:
        subprocess.Popen(command, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        return True
    except OSError:
        return False


def launch_desktop_window(url, *, browser_profile=None, on_default_browser=None):
    candidates = [
        "msedge", "microsoft-edge", "microsoft-edge-stable", "chrome",
        "google-chrome", "google-chrome-stable", "chromium", "chromium-browser",
    ]
    if sys.platform == "win32":
        for variable in ("ProgramFiles(x86)", "ProgramFiles", "LOCALAPPDATA"):
            if directory := os.environ.get(variable):
                candidates.extend(str(Path(directory) / browser) for browser in (
                    "Microsoft/Edge/Application/msedge.exe", "Google/Chrome/Application/chrome.exe",
                ))
    elif sys.platform == "darwin":
        for directory in (Path("/Applications"), Path.home() / "Applications"):
            candidates.extend(str(directory / bundle) for bundle in (
                "Microsoft Edge.app/Contents/MacOS/Microsoft Edge",
                "Google Chrome.app/Contents/MacOS/Google Chrome",
            ))
    for candidate in candidates:
        executable = shutil.which(candidate)
        if executable:
            command = [executable, f"--app={url}", "--window-size=1380,880"]
            if browser_profile is not None:
                command.extend([f"--user-data-dir={browser_profile}", "--disable-background-mode",
                                "--no-first-run", "--no-default-browser-check"])
            try:
                process = subprocess.Popen(command, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            except OSError:
                continue
            if browser_profile is None or process.wait() == 0:
                return True
    opened = webbrowser.open(url)
    if opened and on_default_browser is not None:
        on_default_browser()
    return opened


def main():
    parser = argparse.ArgumentParser(description="MyReader PC Companion Storage & Live Streaming Server")
    parser.add_argument("--dir", action="append", default=[], help="Storage folder(s) to serve (can specify multiple)")
    parser.add_argument("--port", type=int, default=DEFAULT_HTTP_PORT, help=f"HTTP port (default {DEFAULT_HTTP_PORT})")
    parser.add_argument("--name", default=f"PC · {socket.gethostname()}", help="Display name shown on Android MyReader")
    parser.add_argument("--no-beacon", action="store_true", help="Disable UDP auto-discovery broadcast")
    parser.add_argument("--app", action="store_true", help="Open the desktop app window")
    args = parser.parse_args()

    dirs = configured_storage_dirs(args.dir)
    index = PcLibraryIndex(dirs[0], dirs[1:], args.name)

    server = ThreadingHTTPServer(("0.0.0.0", args.port), make_handler(index, args.port))
    bound_port = server.server_address[1]
    stop_event = threading.Event()
    try:
        index.lan.start()
    except OSError as exc:
        print(f"UDP discovery listener unavailable: {exc}")
    beacon = None
    if not args.no_beacon:
        beacon = start_udp_beacon(index, bound_port, stop_event)

    free_b, total_b = index.disk_usage()
    print("=" * 64)
    print(f"  MyReader PC Companion Storage Server ({args.name})")
    print(f"  Storage Root : {index.primary_dir}")
    print(f"  Free Space   : {format_bytes(free_b)} / {format_bytes(total_b)}")
    print(f"  Indexed Items: {len(index.catalog_dtos())}")
    for ip in detect_local_ipv4s():
        print(f"  LAN Address  : http://{ip}:{bound_port}")
    print("=" * 64)
    print("Press Ctrl+C to stop.")
    if args.app:
        threading.Thread(target=launch_desktop_window, args=(f"http://127.0.0.1:{bound_port}",),
                         daemon=True, name="MyReader app window").start()

    try:
        index.start_index_refresh()
        index.start_peer_handshakes(bound_port)
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nStopping MyReader PC Companion Server...")
    finally:
        stop_event.set()
        server.server_close()
        if beacon:
            beacon.join()
        index.close()


if __name__ == "__main__":
    main()
