"""HTTP server bootstrap, UDP beacon, desktop window launcher, and CLI entrypoint."""

from __future__ import annotations

import argparse
import atexit
import base64
import codecs
import copy
import ctypes
import errno
import html
import hmac
import io
import ipaddress
import json
import math
import mmap
import os
import posixpath
import re
import secrets
import shutil
import socket
import ssl
import stat
import struct
import subprocess
import sys
import tempfile
import threading
import time
import unicodedata
import uuid
import warnings
import xml.etree.ElementTree as ET
import zlib
from collections import OrderedDict, defaultdict
from concurrent.futures import Future, ThreadPoolExecutor, wait
from contextlib import ExitStack, contextmanager, suppress
from datetime import datetime, timedelta
from decimal import Decimal
from functools import lru_cache
from hashlib import sha1
from html.parser import HTMLParser
from http.client import HTTPConnection, HTTPException, HTTPSConnection
from pathlib import Path
from queue import Empty, Queue
from urllib.error import HTTPError, URLError
from urllib.parse import quote, quote_plus, unquote, urljoin, urlsplit, urlunsplit
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener
from xml.dom import Node, minidom
from zipfile import ZIP_DEFLATED, ZIP_STORED, BadZipFile, ZipFile, is_zipfile
import webbrowser
from pc_http import EmbeddedHTTPServer
from pc_companion.common import EXT_TO_MEDIA_TYPE, MEDIA_TO_EXT, THUMB_DIR_NAME, facade_attr, is_in_vault
from pc_companion.lan import DISCOVERY_UDP_PORT, _lan_broadcasts, detect_local_ipv4s
from pc_companion.profile import PREVIEW_BUILD, preview_profile_dir

DEFAULT_HTTP_PORT = 18923
DEFAULT_STORAGE_DIR = Path.home() / "MyReaderStorage"
TRANSFER_FOLDER = "移动端转存"
STATIC_DIR = Path(getattr(sys, "_MEIPASS", Path(__file__).resolve().parent.parent)) / "static"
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
    ".cbz": "COMIC", ".cbr": "COMIC", ".cb7": "COMIC", ".zip": "COMIC",
    ".docx": "WORD",
    ".pptx": "PPT",
    ".mp4": "VIDEO", ".mkv": "VIDEO", ".webm": "VIDEO", ".mov": "VIDEO", ".avi": "VIDEO",
    ".mp3": "AUDIO", ".m4b": "AUDIO", ".m4a": "AUDIO", ".ogg": "AUDIO",
    ".wav": "AUDIO", ".flac": "AUDIO", ".aac": "AUDIO",
}

MEDIA_TO_EXT = {
    "PDF": ".pdf", "VIDEO": ".mp4", "AUDIO": ".mp3", "TEXT": ".txt", "TXT": ".txt", "EPUB": ".epub",
    "IMAGE": ".jpg", "WORD": ".docx", "DOCX": ".docx", "PPT": ".pptx", "PPTX": ".pptx",
    "COMIC": ".cbz",
}


def storage_config_path(override=None):
    if PREVIEW_BUILD and not override:
        return preview_profile_dir() / "config.json"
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
    return [preview_profile_dir() / "Library" if PREVIEW_BUILD else DEFAULT_STORAGE_DIR]


def format_bytes(size: int) -> str:
    if size < 1024:
        return f"{size} B"
    for unit in ("KB", "MB", "GB", "TB"):
        size /= 1024.0
        if size < 1024.0:
            return f"{size:.1f} {unit}"
    return f"{size:.2f} PB"



def _server_module():
    module = sys.modules.get("myreader_pc_server")
    if module is None:
        import myreader_pc_server as module
    return module


def _index_factory():
    return _server_module().PcLibraryIndex


def _handler_factory():
    return _server_module().make_handler


def start_udp_beacon(index: PcLibraryIndex, port: int, stop_event: threading.Event):
    def loop():
        while not stop_event.is_set():
            if index.sharing_paused.is_set():
                stop_event.wait(2.2)
                continue
            payload = json.dumps({
                "app": "MyReaderLAN", "deviceName": index.device_name, "deviceId": index.device_id,
                "port": port, "itemCount": index.library_version()["itemCount"], "isPcHost": True,
            }, ensure_ascii=False).encode("utf-8")
            for destination, source in _lan_broadcasts(facade_attr("myreader_pc_server", "detect_local_ipv4s", detect_local_ipv4s)()):
                try:
                    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
                        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
                        if source:
                            sock.bind((source, 0))
                        sock.sendto(payload, (destination, facade_attr("myreader_pc_server", "DISCOVERY_UDP_PORT", DISCOVERY_UDP_PORT)))
                except OSError:
                    pass
            stop_event.wait(2.2)

    t = threading.Thread(target=loop, daemon=True, name="MyReader beacon")
    t.start()
    return t


class EmbeddedServerHandle:
    def __init__(self, port, index=None, cleanup=None, *, enable_beacon=False, allow_lan=False):
        self.port = port
        self.url = f"http://127.0.0.1:{port}"
        self.index = index  # An attached server owns its own index and lifecycle.
        self._cleanup = cleanup
        self._lock = threading.Lock()
        self._enable_beacon = enable_beacon
        self.allow_lan = bool(allow_lan)

    def set_sharing_paused(self, paused):
        with self._lock:
            if self.index is None or self._cleanup is None:
                return
            if paused and not self.index.sharing_paused.is_set():
                self.index.sharing_paused.set()
                if self.index._dnssd is not None:
                    self.index._dnssd.close()
                    self.index._dnssd = None
            elif not paused and self.index.sharing_paused.is_set():
                self.index.sharing_paused.clear()
                if self._enable_beacon:
                    self.index.start_dns_sd(self.port)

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


def start_embedded_server(storage_dirs=None, port=DEFAULT_HTTP_PORT, device_name=None, enable_beacon=True,
                          *, config_file=None, index_factory=None, handler_factory=None, local_only=False):
    """Start a LAN-capable HTTP server, or attach to a MyReader already on port."""
    dirs = configured_storage_dirs(storage_dirs, config_file)
    if device_name is None:
        device_name = f"PC · {socket.gethostname()}"

    host = "127.0.0.1" if local_only else "0.0.0.0"
    isolated = local_only or PREVIEW_BUILD
    enable_beacon = enable_beacon and not local_only
    try:
        server = EmbeddedHTTPServer((host, port), None)
    except OSError as exc:
        # An exclusive Windows listener or reserved port can report WSAEACCES.
        if not port or (exc.errno != errno.EADDRINUSE and getattr(exc, "winerror", None) not in (10013, 10048)):
            raise
        if not isolated and _is_myreader_server(port):
            return EmbeddedServerHandle(port)
        server = EmbeddedHTTPServer((host, 0), None)

    with ExitStack() as cleanup:
        index_cleanup = cleanup.enter_context(ExitStack())
        cleanup.callback(server.server_close)
        bound_port = server.server_port
        index = (index_factory or _index_factory())(dirs[0], dirs[1:], device_name, config_file=config_file)
        index_cleanup.callback(index.close)
        server.RequestHandlerClass = (handler_factory or _handler_factory())(index, bound_port)
        if not local_only:
            try:
                index.lan.start()
            except OSError as exc:
                print(f"UDP discovery listener unavailable: {exc}")

        if enable_beacon:
            index.start_dns_sd(bound_port)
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
        if not local_only:
            index.start_peer_handshakes(bound_port)
            index.start_lan_sync()
        index.start_subscriptions()
        return EmbeddedServerHandle(bound_port, index, cleanup.pop_all(), enable_beacon=enable_beacon,
                                    allow_lan=not local_only)


def reveal_file(path):
    if sys.platform == "win32":
        command = ["explorer.exe", f"/select,{path}"]
    elif sys.platform == "darwin":
        command = ["open", "-R", str(path)]
    else:
        command = ["xdg-open", str(path.parent)]
    try:
        (getattr(sys.modules.get('myreader_pc_server'), 'subprocess', subprocess)).Popen(command, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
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
        executable = (getattr(sys.modules.get('myreader_pc_server'), 'shutil', shutil)).which(candidate)
        if executable:
            command = [executable, f"--app={url}", "--window-size=1380,880"]
            if browser_profile is not None:
                command.extend([f"--user-data-dir={browser_profile}", "--disable-background-mode",
                                "--no-first-run", "--no-default-browser-check"])
            try:
                process = (getattr(sys.modules.get('myreader_pc_server'), 'subprocess', subprocess)).Popen(command, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            except OSError:
                continue
            if browser_profile is None or process.wait() == 0:
                return True
    opened = (getattr(sys.modules.get('myreader_pc_server'), 'webbrowser', webbrowser)).open(url)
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
    index = _index_factory()(dirs[0], dirs[1:], args.name)

    server = EmbeddedHTTPServer(("0.0.0.0", args.port), _handler_factory()(index, args.port))
    bound_port = server.server_address[1]
    stop_event = threading.Event()
    try:
        index.lan.start()
    except OSError as exc:
        print(f"UDP discovery listener unavailable: {exc}")
    beacon = None
    if not args.no_beacon:
        index.start_dns_sd(bound_port)
        beacon = start_udp_beacon(index, bound_port, stop_event)

    free_b, total_b = index.disk_usage()
    print("=" * 64)
    print(f"  MyReader PC Companion Storage Server ({args.name})")
    print(f"  Storage Root : {index.primary_dir}")
    print(f"  Free Space   : {format_bytes(free_b)} / {format_bytes(total_b)}")
    print(f"  Indexed Items: {len(index.catalog_dtos())}")
    for ip in facade_attr("myreader_pc_server", "detect_local_ipv4s", detect_local_ipv4s)():
        print(f"  LAN Address  : http://{ip}:{bound_port}")
    print("=" * 64)
    print("Press Ctrl+C to stop.")
    if args.app:
        threading.Thread(target=launch_desktop_window, args=(f"http://127.0.0.1:{bound_port}",),
                         daemon=True, name="MyReader app window").start()

    try:
        index.start_index_refresh()
        index.start_peer_handshakes(bound_port)
        index.start_lan_sync()
        index.start_subscriptions()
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
