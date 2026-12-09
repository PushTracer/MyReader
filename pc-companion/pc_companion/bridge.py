"""Reverse streaming bridge and bounded remote preview LRU cache."""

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
from pc_companion.common import CHUNK_SIZE, PeerAddressForbidden, staged_path
from pc_companion.readers import _COMIC_ZIP_POOL

def _peer_endpoint(host, port):
    return f"http://[{host}]:{port}" if ":" in host else f"http://{host}:{port}"

LAN_IPV4_NETWORKS = tuple(ipaddress.IPv4Network(network) for network in (
    "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16",
))


class PcReverseBridge:
    POLL_TIMEOUT = 30
    RETRY_DELAYS = (2, 5, 10, 15)
    MAX_REQUEST_BODY = 12 * 1024 * 1024  # Same body limit as the Android proxy.
    MAX_POLL_BODY = MAX_REQUEST_BODY * 4 // 3 + 128 * 1024
    PULL_REQUEST_TIMEOUT = 120
    REQUEST_HEADERS = frozenset((
        "range", "content-type", "x-file-name", "x-title", "x-folder-tag", "x-progress",
        "x-last-position", "x-total-units", "x-last-opened-at", "x-bookmarks-json",
        "authorization", "x-myreader-token", "x-myreader-metadata", "content-range",
        "x-myreader-transfer-id", "x-content-fingerprint",
    ))

    def __init__(self, endpoint, target, local_port, peer_info, outbound_token=None, inbound_token=None):
        self.endpoint = endpoint
        self.target = target  # A validated numeric address, pinned for these workers.
        self.local_port = local_port
        self.peer_info = peer_info
        self.outbound_token = outbound_token
        self.inbound_token = inbound_token
        self._lock = threading.Lock()
        self._stop = threading.Event()
        self._sockets = set()
        self._connected = set()
        self._bulk = threading.BoundedSemaphore(2)
        self._streams = {}
        self._bytes_sent = 0
        self._workers = [threading.Thread(target=self._poll, args=(lane,), daemon=True,
                                         name=f"MyReader bridge {endpoint[0]}:{endpoint[1]} #{lane}")
                         for lane in range(1, 4)]

    def start(self):
        for worker in self._workers:
            worker.start()

    def stop(self):
        with self._lock:
            self._stop.set()
            for sock in self._sockets:
                try:
                    sock.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass
                # HTTPResponse may still hold a makefile reference on Windows.
                try:
                    socket.close(sock.detach())
                except OSError:
                    pass
        for worker in self._workers:
            if worker.ident is not None:
                worker.join()

    def connected(self):
        with self._lock:
            return bool(self._connected) and not self._stop.is_set()

    def stream_progress(self):
        with self._lock:
            return {"bytesSent": self._bytes_sent,
                    "streams": [{"bytesSent": sent, "totalBytes": total} for sent, total in self._streams.values()]}

    @contextmanager
    def _connection(self, target, *, timeout=None):
        family, kind, proto, _, address = socket.getaddrinfo(
            *target, type=socket.SOCK_STREAM, flags=socket.AI_NUMERICHOST,
        )[0]
        with self._lock:
            if self._stop.is_set():
                raise ConnectionAbortedError("Bridge stopped")
            sock = socket.socket(family, kind, proto)
            self._sockets.add(sock)
        connection = HTTPConnection(*target, timeout=self.POLL_TIMEOUT)
        connection.sock = sock
        connection.auto_open = False
        try:
            sock.settimeout(timeout if timeout is not None else self.POLL_TIMEOUT)
            sock.connect(address)
            yield connection
        finally:
            # Serialize close with stop() so it can safely invalidate the handle.
            with self._lock:
                connection.close()
                sock.close()
                self._sockets.remove(sock)

    def _poll(self, lane):
        failures = 0
        while not self._stop.is_set():
            try:
                payload = json.dumps(self.peer_info()).encode("utf-8")
                headers = {"Content-Type": "application/json", "Connection": "close"}
                if self.outbound_token:
                    headers["Authorization"] = f"Bearer {self.outbound_token}"
                with self._connection(self.target) as upstream:
                    upstream.request("POST", "/api/bridge/poll", payload, headers)
                    with upstream.getresponse() as response:
                        if response.status not in (200, 204):
                            raise OSError(f"Bridge poll returned HTTP {response.status}")
                        with self._lock:
                            self._connected.add(lane)
                        failures = 0
                        if response.status == 204:
                            continue
                        data = response.read(self.MAX_POLL_BODY + 1)
                        if len(data) > self.MAX_POLL_BODY:
                            raise ValueError("Bridge request is too large")
                        request = json.loads(data)
                self._forward(request)
            except (OSError, HTTPException, ValueError, TypeError, RecursionError):
                with self._lock:
                    self._connected.discard(lane)
                self._stop.wait(self.RETRY_DELAYS[failures])
                failures = min(failures + 1, len(self.RETRY_DELAYS) - 1)

    def _forward(self, request):
        if not isinstance(request, dict) or not isinstance(req_id := request.get("reqId"), str):
            raise ValueError("Missing bridge request ID")
        if not re.fullmatch(r"[a-zA-Z0-9_-]{1,128}", req_id):
            raise ValueError("Invalid bridge request ID")
        path = request.get("path")
        if (not isinstance(path, str) or not path.startswith("/api/")
                or re.search(r"[^!-~]|[#\\]", path)):
            self._respond(req_id, 403)
            return
        local_path = unquote(urlsplit(path).path)
        method = request.get("method")
        pull = method == "POST" and local_path == "/api/lan/pull-item"
        allowed = ((method == "GET" and (local_path in ("/api/info", "/api/catalog", "/api/handoff/latest")
                                         or re.fullmatch(r"/api/(?:bookmarks|metadata)/[^/]+", local_path)))
                   or (method in ("GET", "HEAD") and re.fullmatch(r"/api/(?:file|thumb)/.+", local_path))
                   or (method == "POST" and (local_path in ("/api/progress", "/api/upload", "/api/lan/pull-item", "/api/lan/library-state")
                                              or re.fullmatch(r"/api/metadata/[^/]+", local_path))))
        if not allowed or re.search(r"[\x00-\x1f\x7f\\]", local_path):
            self._respond(req_id, 403)
            return
        try:
            raw_headers = request.get("headers", {})
            if not isinstance(raw_headers, dict):
                raise ValueError("Invalid bridge headers")
            headers = {name.lower(): value for name, value in raw_headers.items()
                       if name.lower() in self.REQUEST_HEADERS and isinstance(value, str)
                       and not re.search(r"[^\x20-\x7e\x80-\xff]", value)}
            headers["X-MyReader-Bridge"] = "1"
            if self.inbound_token:
                headers.pop("x-myreader-token", None)
                headers["authorization"] = f"Bearer {self.inbound_token}"
            body = base64.b64decode(request.get("bodyBase64", ""), validate=True)
            if len(body) > self.MAX_REQUEST_BODY:
                raise ValueError("Bridge request body is too large")
            if pull:
                if len(body) > 2 * 1024 * 1024:
                    raise ValueError("Bridge pull metadata is too large")
                payload = json.loads(body)
                if not isinstance(payload, dict):
                    raise ValueError("Bridge pull requires a JSON object")
                payload["peerBaseUrl"] = _peer_endpoint(*self.target)
                body = json.dumps(payload, allow_nan=False).encode("utf-8")
        except (ValueError, TypeError):
            self._respond(req_id, 400)
            return

        with ExitStack() as stack:
            if pull or local_path == "/api/upload" or method == "GET" and local_path.startswith("/api/file/"):
                if not self._bulk.acquire(blocking=False):
                    self._respond(req_id, 503)
                    return
                stack.callback(self._bulk.release)
            try:
                target = ("127.0.0.1", self.local_port)
                local = stack.enter_context(self._connection(target, timeout=self.PULL_REQUEST_TIMEOUT)
                                            if pull else self._connection(target))
                local.request(method, path, body=body or None, headers=headers | {"Connection": "close"})
                response = stack.enter_context(local.getresponse())
            except (OSError, HTTPException):
                self._respond(req_id, 502)
                return
            self._respond(req_id, response.status, response, head_only=method == "HEAD")

    def _respond(self, req_id, status, response=None, *, head_only=False):
        headers = {"X-Bridge-Status": str(status), "X-Bridge-Content-Type": "application/octet-stream",
                   "Connection": "close"}
        if self.outbound_token:
            headers["Authorization"] = f"Bearer {self.outbound_token}"
        if response is not None:
            for name in ("Content-Type", "Content-Range", "Accept-Ranges"):
                value = response.getheader(name)
                if value:
                    headers[f"X-Bridge-{name}"] = value
        length = 0
        if response is not None and not head_only and status not in (204, 304):
            length = response.length
            if length is None:
                return self._respond(req_id, 502)
        with self._connection(self.target) as upstream:
            upstream.putrequest("POST", "/api/bridge/respond/" + req_id)
            for name, value in headers.items():
                upstream.putheader(name, value)
            upstream.putheader("Content-Length", str(length))
            upstream.endheaders()
            total = length
            if total:
                with self._lock:
                    self._streams[req_id] = (0, total)
            try:
                while length:
                    chunk = response.read(min(CHUNK_SIZE, length))
                    if not chunk:
                        raise OSError("Incomplete local bridge response")
                    upstream.send(chunk)
                    length -= len(chunk)
                    with self._lock:
                        self._bytes_sent += len(chunk)
                        self._streams[req_id] = (total - length, total)
            finally:
                if total:
                    with self._lock:
                        self._streams.pop(req_id, None)
            with upstream.getresponse() as ack:
                if ack.status not in (200, 204, 404):  # A reader can cancel before the response arrives.
                    raise OSError(f"Bridge response returned HTTP {ack.status}")


class PcReverseBridgeManager:
    def __init__(self, peer_info):
        self._peer_info = peer_info
        self._peers = {}
        self._lock = threading.Lock()
        self._closed = False

    def start(self, key, target, local_port, endpoint, outbound_token=None, inbound_token=None):
        with self._lock:
            self._start(key, target, local_port, endpoint, outbound_token, inbound_token)

    def move(self, key, target):
        with self._lock:
            previous = self._peers.get(key)
            if previous:
                self._start(key, target, previous.local_port, target)

    def _start(self, key, target, local_port, endpoint, outbound_token=None, inbound_token=None):
        if self._closed:
            return
        previous = self._peers.get(key)
        if previous and (previous.target, previous.local_port, previous.endpoint,
                         previous.outbound_token, previous.inbound_token) == (
                             target, local_port, endpoint, outbound_token, inbound_token):
            return
        if previous:
            previous.stop()
        bridge = PcReverseBridge(endpoint, target, local_port, self._peer_info, outbound_token, inbound_token)
        self._peers[key] = bridge
        bridge.start()

    def remove_peer(self, key):
        with self._lock:
            bridge = self._peers.pop(key, None)
            if bridge:
                bridge.stop()

    def is_active(self, key):
        with self._lock:
            bridge = self._peers.get(key)
            return bool(bridge and bridge.connected())

    def diagnostics(self, *, progress=False):
        with self._lock:
            return [{"host": bridge.endpoint[0], "port": bridge.endpoint[1], "mode": "bridge",
                     "state": "connected" if bridge.connected() else "connecting",
                     **(bridge.stream_progress() if progress else {})}
                    for bridge in self._peers.values()]

    def close(self):
        with self._lock:
            self._closed = True
            for bridge in self._peers.values():
                bridge.stop()
            self._peers.clear()


class RemotePreviewTooLarge(ValueError):
    pass


class PcRemotePreviewCache:
    MAX_FILES = 4
    MAX_FILE_BYTES = 64 * 1024 * 1024
    MAX_AGE = 300
    DOWNLOAD_TIMEOUT = 30

    def __init__(self):
        self._condition = threading.Condition()
        self._entries = OrderedDict()
        self._users = {}
        self._temp = None
        self._closed = False

    @contextmanager
    def preview(self, target, item_route, kind, open_peer):
        key = target, item_route, kind
        with self._condition:
            while True:
                if self._closed:
                    raise URLError("The preview cache is closed")
                if key in self._entries:
                    entry = self._entries[key]
                    if entry is not None and (self._users[key] or time.monotonic() < entry[1]):
                        path = entry[0]
                        self._users[key] += 1
                        self._entries.move_to_end(key)
                        break
                    if self._users[key]:
                        self._condition.wait()
                        continue
                    self._evict(key)
                if len(self._entries) == self.MAX_FILES:
                    victim = next((candidate for candidate in self._entries if not self._users[candidate]), None)
                    if victim is None:
                        self._condition.wait()
                        continue
                    self._evict(victim)
                if self._temp is None:
                    self._temp = tempfile.TemporaryDirectory(prefix=f"myreader-remote-preview-{os.getpid()}-")
                self._entries[key] = None
                self._users[key] = 1
                path = None
                break

        try:
            if path is None:
                with open_peer(target, item_route) as response:
                    path = self._download(Path(self._temp.name), kind, response)
                with self._condition:
                    self._entries[key] = (path, time.monotonic() + self.MAX_AGE)
                    self._entries.move_to_end(key)
                    self._condition.notify_all()
            yield path
        finally:
            with self._condition:
                self._users[key] -= 1
                if self._entries[key] is None:
                    self._evict(key)
                self._condition.notify_all()

    def _evict(self, key):
        entry = self._entries[key]
        if entry is not None:
            _COMIC_ZIP_POOL.invalidate(entry[0])
            entry[0].unlink()
        del self._entries[key]
        del self._users[key]

    @classmethod
    def _download(cls, directory, kind, response):
        if response.status == 404:
            raise FileNotFoundError("Peer item not found")
        if response.status != 200 or response.getheader("Content-Encoding", "identity").lower() != "identity":
            raise URLError("Peer did not return a complete preview file")
        size = response.length
        if size is not None and size > cls.MAX_FILE_BYTES:
            raise RemotePreviewTooLarge("Remote preview exceeds the file size limit")
        deadline = time.monotonic() + cls.DOWNLOAD_TIMEOUT
        with staged_path(directory, prefix=".preview-") as temp:
            copied = 0
            with temp.open("wb") as output:
                while True:
                    if time.monotonic() >= deadline:
                        raise TimeoutError("Peer preview download timed out")
                    try:
                        chunk = response.read1(min(CHUNK_SIZE, cls.MAX_FILE_BYTES + 1 - copied))
                    except (OSError, HTTPException) as exc:
                        raise URLError("Peer preview download failed") from exc
                    if not chunk:
                        break
                    copied += len(chunk)
                    if copied > cls.MAX_FILE_BYTES:
                        raise RemotePreviewTooLarge("Remote preview exceeds the file size limit")
                    output.write(chunk)
            if size is not None and copied != size:
                raise URLError("Peer preview download was incomplete")
            suffix = ".epub" if kind == "text" and is_zipfile(temp) else {"text": ".txt", "comic": ".cbz"}.get(kind, "." + kind)
            return temp.replace(directory / (uuid.uuid4().hex + suffix))

    def close(self):
        with self._condition:
            self._closed = True
            self._condition.notify_all()
            self._condition.wait_for(lambda: not any(self._users.values()))
            if self._temp is not None:
                _COMIC_ZIP_POOL.close_for_root(self._temp.name)
                self._temp.cleanup()
                self._temp = None
            self._entries.clear()
            self._users.clear()

