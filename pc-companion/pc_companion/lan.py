"""LAN peer discovery, authenticated pairing, handoff, pull transfer, and Windows firewall helpers."""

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
from pc_companion.bridge import LAN_IPV4_NETWORKS, PeerAddressForbidden
from pc_companion.common import CHUNK_SIZE, facade_attr
from pc_companion.vault import ApiError

DISCOVERY_UDP_PORT = 18924
EXCLUDED_IPV4_NETWORKS = tuple(ipaddress.IPv4Network(network) for network in (
    "127.0.0.0/8", "169.254.0.0/16", "198.18.0.0/15",
))

class PcLanPeerManager:
    MAX_JSON = 32 * 1024 * 1024
    HANDOFF_TIMEOUT = 1.5
    LEGACY_PROGRESS_TTL = 300
    LEGACY_PROGRESS_LIMIT = 128
    HANDSHAKE_NETWORKS = LAN_IPV4_NETWORKS + (ipaddress.IPv6Network("fc00::/7"),)
    LAN_NETWORKS = LAN_IPV4_NETWORKS + tuple(ipaddress.ip_network(network) for network in (
        "fc00::/7", "fe80::/10",
    ))
    CREDENTIAL_FIELDS = ("inboundToken", "outboundToken", "tokenHost")
    MIME_EXTENSIONS = {
        "image/jpeg": ".jpg", "image/png": ".png", "image/webp": ".webp", "image/gif": ".gif",
        "image/bmp": ".bmp", "image/heic": ".heic", "image/heif": ".heif",
        "video/mp4": ".mp4", "video/webm": ".webm", "video/quicktime": ".mov",
        "video/x-matroska": ".mkv", "video/x-msvideo": ".avi",
        "application/vnd.comicbook+zip": ".cbz", "application/zip": ".zip",
    }

    def __init__(self, device_id="", udp_port=18924, ttl=15, *, paired_peers=(), save_peers=None, bridges=None):
        self.device_id = device_id
        self.udp_port = udp_port
        self.ttl = ttl
        self._peers = {}
        self._paired = self._saved_pairs(paired_peers)
        self._paired_seen = {}
        self._legacy_progress = OrderedDict()
        self._save_peers = save_peers
        self._bridges = bridges
        self._lock = threading.RLock()
        self._handshake_lock = threading.Lock()
        self._pending_tokens = {}
        self._pairing_failures = OrderedDict()
        self._pairing_code = self._new_pairing_code()
        self._pairing_token = None
        self._pairing_expires = 0
        self._stop = threading.Event()
        self._thread = None
        self._handoff_workers = ThreadPoolExecutor(max_workers=8, thread_name_prefix="MyReader handoff")
        self._reconnect_workers = ThreadPoolExecutor(max_workers=2, thread_name_prefix="MyReader reconnect")
        self._reconnect = None

    def set_reconnect_callback(self, callback):
        self._reconnect = callback

    @staticmethod
    def _new_pairing_code():
        return f"{secrets.randbelow(1_000_000):06d}"

    @property
    def pairing_code(self):
        with self._lock:
            return self._pairing_code

    def rotate_pairing_code(self):
        with self._lock:
            previous = self._pairing_code
            while self._pairing_code == previous:
                self._pairing_code = self._new_pairing_code()
            self._pairing_token = None
            return self._pairing_code

    def issue_pairing_token(self):
        with self._lock:
            self._pairing_token = secrets.token_urlsafe(32)
            self._pairing_expires = time.monotonic() + 120
            return self._pairing_token

    def check_pairing_code(self, source, code):
        with self._lock:
            now = time.monotonic()
            if (self._pairing_token and now < self._pairing_expires
                    and self._valid_token(code) and hmac.compare_digest(code, self._pairing_token)):
                self._pairing_token = None
                self._pairing_failures.pop(source, None)
                return True
            failures, expires = self._pairing_failures.pop(source, (0, 0))
            if expires <= now:
                failures = 0
            if failures >= 5:
                self._pairing_failures[source] = (failures, expires)
                return False
            if isinstance(code, str) and re.fullmatch(r"[0-9]{6}", code) and hmac.compare_digest(code, self._pairing_code):
                return True
            self._pairing_failures[source] = (failures + 1, now + 30)
            if len(self._pairing_failures) > 4096:
                self._pairing_failures.popitem(last=False)
            return False

    @staticmethod
    def _valid_token(token):
        return isinstance(token, str) and re.fullmatch(r"[A-Za-z0-9._~+/=-]{1,512}", token) is not None

    def authenticated_peer(self, token, *, device_id=None):
        if not self._valid_token(token):
            return None
        with self._lock:
            if device_id is not None:
                records = (self._paired.get(self._device_key(device_id), {}),)
            else:
                records = self._paired.values()
            for record in records:
                if (issued := record.get("inboundToken")) and hmac.compare_digest(token, issued):
                    return dict(record)
        return None

    def _outbound_token(self, target):
        with self._lock:
            return next((record["outboundToken"] for record in self._paired.values()
                         if record.get("outboundToken") and (record.get("tokenHost"), record["port"]) == target), None)

    @staticmethod
    def _device_key(device_id):
        if isinstance(device_id, str) and 0 < len(device_id) <= 256 and not re.search(r"[\x00-\x1f\x7f]", device_id):
            return device_id.strip().casefold() or None
        return None

    @staticmethod
    def _address(record):
        return record["host"], record["port"]

    def _find_address(self, address, *, paired_only=False):
        groups = (self._paired,) if paired_only else (self._paired, self._peers)
        return next((key for records in groups for key, record in records.items() if self._address(record) == address),
                    address)

    def peer_address(self, host, port, device_id):
        if device_id is None or device_id == "":
            return self._peer_key(host, port)
        with self._lock:
            self._expire()
            key = self._device_key(device_id)
            record = self._paired.get(key) or self._peers.get(key)
            if record is not None:
                address = self._address(record)
                if not any(other != key and isinstance(other, str) and self._address(peer) == address
                           for other, peer in self._peers.items()):
                    return address
        raise PeerAddressForbidden("The identified repository is not available")

    def _saved_pairs(self, records):
        pairs = {}
        for record in records:
            try:
                address = self._peer_key(record["host"], record["port"])
                key = self._device_key(record.get("deviceId")) or address
                if key == self._device_key(self.device_id):
                    continue
                saved = dict(self._peer_record(*address, record), pairedAt=int(record["pairedAt"]))
                for field in ("inboundToken", "outboundToken"):
                    if self._valid_token(record.get(field)):
                        saved[field] = record[field]
                if record.get("tokenHost"):
                    saved["tokenHost"] = str(ipaddress.ip_address(record["tokenHost"]))
                if key in pairs:
                    saved["pairedAt"] = min(saved["pairedAt"], pairs[key]["pairedAt"])
                if (mode := record.get("linkMode", record.get("connectionMode"))) in ("direct", "bridge"):
                    saved.update(linkMode=mode, connectionMode=mode)
                pairs[key] = saved
            except (KeyError, TypeError, ValueError, OverflowError):
                continue
        return pairs

    def reload_saved_pairs(self, records):
        with self._lock:
            pairs = self._saved_pairs(records)
            removed = {key for key, record in self._paired.items() if key not in pairs
                       or self._address(record) != self._address(pairs[key])
                       or any(record.get(field) != pairs[key].get(field)
                              for field in ("linkMode", *self.CREDENTIAL_FIELDS))}
            self._paired = {key: self._paired[key] if self._paired.get(key) == pair else pair
                            for key, pair in pairs.items()}
            for key in removed:
                self._paired_seen.pop(key, None)
            return removed

    @staticmethod
    def _peer_key(host, port):
        if not isinstance(host, str):
            raise ValueError("Invalid peer host")
        host = host.strip().lower()
        if host.startswith("[") and host.endswith("]"):
            host = str(ipaddress.IPv6Address(host[1:-1]))
        if not re.fullmatch(r"[a-z0-9.:%_-]{1,253}", host):
            raise ValueError("Invalid peer host")
        if ":" in host:
            host = str(ipaddress.IPv6Address(host))
        if type(port) is not int and (not isinstance(port, str) or not re.fullmatch(r"[0-9]{1,5}", port)):
            raise ValueError("Invalid peer port")
        port = int(port)
        if not 1 <= port <= 65535:
            raise ValueError("Invalid peer port")
        return host, port

    @staticmethod
    def _endpoint(host, port):
        return f"http://[{host}]:{port}" if ":" in host else f"http://{host}:{port}"

    @classmethod
    def _is_lan_address(cls, address):
        return any(address in network for network in cls.LAN_NETWORKS)

    @classmethod
    def _lan_target(cls, host, port):
        try:
            address = ipaddress.ip_address(host)
        except ValueError:
            try:
                resolved = socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)
            except OSError as exc:
                raise URLError("Peer address could not be resolved") from exc
            for _, _, _, _, sockaddr in resolved:
                address = ipaddress.ip_address(sockaddr[0])
                if cls._is_lan_address(address):
                    scope = sockaddr[3] if len(sockaddr) == 4 else 0
                    numeric = f"{address}%{scope}" if scope and not address.scope_id else str(address)
                    return numeric, port
        else:
            if cls._is_lan_address(address):
                return str(address), port
        raise PeerAddressForbidden("Peer address must be on the local network")

    def proxy_target(self, host, port, *, device_id=None):
        address = self.peer_address(host, port, device_id)
        try:
            ipv4 = ipaddress.IPv4Address(address[0])
        except ValueError:
            with self._lock:
                self._expire()
                key = self._find_address(address)
                if key not in self._paired and key not in self._peers:
                    raise PeerAddressForbidden("Use a LAN IPv4 address or a known peer") from None
        else:
            if self._is_lan_address(ipv4):
                return address
        return self._lan_target(*address)

    @contextmanager
    def open_peer(self, target, route, *, method="GET", timeout=8, body=None, range_header=None,
                  authenticate=True, request_headers=None):
        headers = {"User-Agent": "MyReader-PC/2.0", "Accept-Encoding": "identity", "Connection": "close"}
        if request_headers:
            headers.update(request_headers)
        if authenticate and (token := self._outbound_token(target)):
            headers["Authorization"] = f"Bearer {token}"
        if body is not None:
            headers["Content-Type"] = "application/json"
        if range_header is not None:
            headers["Range"] = range_header
        # Connect to the validated numeric address without a proxy or redirect handler.
        connection = HTTPConnection(*target, timeout=timeout)
        try:
            try:
                connection.request(method, route, body, headers)
                response = connection.getresponse()
            except (OSError, HTTPException) as exc:
                raise URLError("Peer request failed") from exc
            with response:
                yield response
        finally:
            connection.close()

    def start(self):
        if self._thread and self._thread.is_alive():
            return
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            if hasattr(socket, "SO_REUSEPORT") and sys.platform != "linux":
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEPORT, 1)
            sock.bind(("", self.udp_port))
            self.udp_port = sock.getsockname()[1]
            listener = sock.dup()
        self._stop.clear()
        self._thread = threading.Thread(target=self._listen, args=(listener,), daemon=True, name="MyReader discovery")
        self._thread.start()

    def _listen(self, sock):
        with sock:
            sock.settimeout(0.5)
            while not self._stop.is_set():
                try:
                    data, addr = sock.recvfrom(8192)
                    packet = json.loads(data)
                    if not isinstance(packet, dict) or packet.get("app") != "MyReaderLAN":
                        continue
                    if self._is_discovery_address(addr[0]):
                        self._remember(addr[0], packet["port"], packet)
                except (OSError, TypeError, ValueError, KeyError, OverflowError, RecursionError):
                    continue

    @classmethod
    def _is_discovery_address(cls, host):
        address = ipaddress.ip_address(host)
        return any(address in network for network in cls.HANDSHAKE_NETWORKS)

    def close(self):
        self._stop.set()
        if self._thread:
            self._thread.join()
        self._handoff_workers.shutdown(wait=False, cancel_futures=True)
        self._reconnect_workers.shutdown(wait=True, cancel_futures=True)

    @classmethod
    def _peer_record(cls, host, port, info):
        device_id = info.get("deviceId")
        return {"host": host, "port": port, "deviceName": str(info.get("deviceName", host)),
                "deviceId": device_id.strip() if cls._device_key(device_id) else "",
                "isPcHost": bool(info.get("isPcHost", False)),
                "freeSpaceBytes": int(info.get("freeSpaceBytes", -1)),
                "totalSpaceBytes": int(info.get("totalSpaceBytes", -1)), "itemCount": int(info.get("itemCount", 0))}

    @staticmethod
    def _now():
        return int(time.time() * 1000)

    def _remember(self, host, port, info):
        address = self._peer_key(host, port)
        claimed = self._device_key(info.get("deviceId"))
        if claimed is not None and claimed == self._device_key(self.device_id):
            return
        with self._lock:
            self._expire()
            key = claimed or self._find_address(address)
            saved = self._paired.get(key)
            moved = saved is not None and self._address(saved) != address
            if moved and (saved.get("outboundToken") or saved.get("inboundToken")):
                return
            if not moved:
                previous = self._peers.get(key) or saved or self._peers.pop(address, {})
                if saved is None and claimed and address in self._paired:
                    # The existing address was manually paired with a legacy device.
                    saved, moved = self._paired[address], True
                else:
                    record = self._peer_record(*address, previous | info)
                    if not record["deviceId"]:
                        record["deviceId"] = previous.get("deviceId", "")
                    self._peers[key] = dict(record, lastSeenAt=self._now())
                    if saved is not None:
                        self._paired_seen[key] = self._now()
                    return

        # A beacon is unauthenticated. Verify the new endpoint is a matching MyReader peer
        # before sending it progress or switching the bridge, and keep the saved address on failure.
        if not self._is_discovery_address(address[0]):
            return
        try:
            verified = self._json_request(address, "/api/info", deadline=time.monotonic() + 1.5)
            self._validate_peer_info(verified)
            if self._device_key(verified.get("deviceId")) != claimed:
                return
        except (OSError, HTTPException, ValueError, TypeError, RecursionError):
            return
        with self._lock:
            if self._stop.is_set() or (self._paired.get(key) is not saved and self._paired.get(address) is not saved):
                return
            self._pair_verified(address, verified)
            if self._bridges and saved.get("linkMode") == "bridge":
                self._bridges.move(key, address)
            if self._reconnect:
                self._reconnect_workers.submit(self._reconnect, *address)

    def _expire(self):
        cutoff = (time.time() - self.ttl) * 1000
        expired = [key for key, peer in self._peers.items() if peer["lastSeenAt"] < cutoff]
        for key in expired:
            del self._peers[key]

    def _public_peer(self, key):
        saved = self._paired.get(key, {})
        discovered = self._peers.get(key, {})
        if saved and discovered and self._address(discovered) != self._address(saved):
            discovered = {}
        seen = max(discovered.get("lastSeenAt", 0), self._paired_seen.get(key, 0))
        bridge_active = bool(self._bridges and self._bridges.is_active(key))
        address = self._address(saved or discovered)
        public = {field: value for field, value in (saved | discovered).items()
                  if field not in self.CREDENTIAL_FIELDS}
        return dict(public, baseUrl=self._endpoint(*address), paired=bool(saved), manual=bool(saved),
                    lastSeenAt=seen or saved.get("pairedAt", 0), linkMode=saved.get("linkMode", "unknown"),
                    bridgeActive=bridge_active, online=bridge_active or bool(seen and seen >= self._now() - self.ttl * 1000))

    def list_peers(self):
        with self._lock:
            self._expire()
            peers = (self._public_peer(key) for key in self._paired.keys() | self._peers.keys())
            return sorted(peers, key=lambda peer: (-peer["lastSeenAt"], peer["host"], peer["port"]))

    def _json_request(self, target, route, payload=None, *, deadline=None, accepted_status=(200,), authenticate=True):
        body = json.dumps(payload, allow_nan=False).encode("utf-8") if payload is not None else None
        timeout = 8 if deadline is None else deadline - time.monotonic()
        if timeout <= 0:
            raise TimeoutError("Peer request timed out")
        with self.open_peer(target, route, method="GET" if body is None else "POST", timeout=timeout,
                            body=body, authenticate=authenticate) as response:
            if response.status not in accepted_status:
                raise HTTPError(route, response.status, f"Peer returned HTTP {response.status}", response.headers, None)
            try:
                data = bytearray()
                while len(data) <= self.MAX_JSON:
                    if deadline is not None and time.monotonic() >= deadline:
                        raise TimeoutError("Peer request timed out")
                    chunk = response.read1(min(CHUNK_SIZE, self.MAX_JSON + 1 - len(data)))
                    if not chunk:
                        break
                    data.extend(chunk)
            except (OSError, HTTPException) as exc:
                raise URLError("Peer response failed") from exc
            if len(data) > self.MAX_JSON:
                raise ValueError("Peer response is too large")
            return json.loads(data)

    def probe_peer(self, host, port):
        key = self._peer_key(host, port)
        info = self._json_request(self._lan_target(*key), "/api/info")
        self._validate_peer_info(info)
        return self._pair_verified(key, info)

    def _validate_peer_info(self, info):
        if not isinstance(info, dict) or not all(key in info for key in ("deviceName", "itemCount", "port")):
            raise ValueError("Host did not return MyReader device information")
        own_id = self._device_key(self.device_id)
        if own_id and self._device_key(info.get("deviceId")) == own_id:
            raise ValueError("This host is the current device")

    def _pair_verified(self, address, info, mode=None, credentials=None, *, public=True):
        with self._lock:
            self._expire()
            key = self._device_key(info.get("deviceId")) or self._find_address(address)
            previous = self._paired.get(key) or self._paired.get(address, {})
            if credentials is None:
                occupant = self._paired.get(self._find_address(address, paired_only=True), {})
                if ((previous.get("inboundToken") and self._address(previous) != address)
                        or (occupant.get("inboundToken") and self._device_key(occupant.get("deviceId")) != key)):
                    raise PeerAddressForbidden("Pair with the repository again to change its address")
            seen = self._now()
            discovery = self._peers.get(key) or self._peers.get(address, {})
            record = dict(self._peer_record(*address, discovery | previous | info),
                          pairedAt=previous.get("pairedAt", seen))
            if not record["deviceId"]:
                record["deviceId"] = previous.get("deviceId", "") or discovery.get("deviceId", "")
            mode = mode or previous.get("linkMode")
            if mode:
                record.update(linkMode=mode, connectionMode=mode)
            if self._device_key(previous.get("deviceId")) == key:
                record.update({field: previous[field] for field in self.CREDENTIAL_FIELDS if field in previous})
            if credentials is not None:
                record.update(credentials)
            records = {other: peer for other, peer in self._paired.items()
                       if other == key or self._address(peer) != address}
            records[key] = record
            removed = self._paired.keys() - records.keys()
            if records != self._paired:
                self._store_pairs(records)
            self._paired_seen[key] = seen
            for stale in removed:
                self._paired_seen.pop(stale, None)
                if self._bridges:
                    self._bridges.remove_peer(stale)
            for stale, peer in list(self._peers.items()):
                if stale != key and self._address(peer) == address:
                    del self._peers[stale]
            if discovery:
                self._peers[key] = dict(self._peer_record(*address, record), lastSeenAt=seen)
            if mode == "direct" and self._bridges:
                self._bridges.remove_peer(key)
            return self._public_peer(key) if public else dict(record)

    def accept_handshake(self, source, payload, *, existing_token=None):
        result = {"ok": True, "directReachable": False, "reachableUrl": None,
                  "bridgeSupported": False, "deviceId": self.device_id}
        device_id = self._device_key(payload.get("deviceId"))
        if not device_id or device_id == self._device_key(self.device_id):
            raise ValueError("A distinct peer deviceId is required")
        origin_key = self._peer_key(source, payload.get("port"))
        origin = self._endpoint(*origin_key)
        peer_token = payload.get("peerToken")
        if peer_token is not None and not self._valid_token(peer_token):
            raise ValueError("Invalid peerToken")
        candidates = payload.get("candidateUrls", [])
        if not isinstance(candidates, list):
            raise ValueError("candidateUrls must be an array")
        selected, peer_info = origin_key, payload
        seen = set()
        for url in (origin, *candidates[:16]):
            if not isinstance(url, str):
                continue
            try:
                parsed = urlsplit(url.strip())
                if (parsed.scheme != "http" or parsed.username is not None or parsed.path not in ("", "/")
                        or parsed.query or parsed.fragment):
                    continue
                address = ipaddress.ip_address(parsed.hostname or "")
                if not any(address in network for network in self.HANDSHAKE_NETWORKS):
                    continue
                key = self._peer_key(str(address), 80 if parsed.port is None else parsed.port)
            except ValueError:
                continue
            if key in seen:
                continue
            seen.add(key)
            try:
                info = self._json_request(key, "/api/info", deadline=time.monotonic() + 1.5, authenticate=False)
                self._validate_peer_info(info)
                verified_id = self._device_key(info.get("deviceId"))
                if verified_id != device_id:
                    continue
                self._peer_record(*key, info)
            except (OSError, HTTPException, ValueError, TypeError, OverflowError, RecursionError):
                continue
            selected, peer_info = key, payload | info | {"deviceId": payload["deviceId"]}
            result.update(directReachable=True, reachableUrl=self._endpoint(*key))
            break
        with self._lock:
            previous = self._paired.get(device_id, {})
            if existing_token and not self.authenticated_peer(existing_token, device_id=device_id):
                return None
            issued = (previous.get("inboundToken")
                      or self._pending_tokens.get(device_id)
                      or secrets.token_urlsafe(32))
            credentials = {"inboundToken": issued}
            if peer_token:
                credentials.update(outboundToken=peer_token, tokenHost=selected[0])
            elif previous.get("outboundToken") and self._address(previous) != selected:
                credentials["tokenHost"] = selected[0]
            self._pair_verified(selected, peer_info, "direct" if result["directReachable"] else None,
                                credentials=credentials, public=False)
        return dict(result, authToken=issued)

    def paired_keys(self):
        with self._lock:
            return [self._address(peer) for peer in self._paired.values()]

    def handshake_peer(self, host, port, local_port, payload, *, pairing_code=None, connect=False):
        address = self._peer_key(host, port)
        if pairing_code is not None and not self._valid_token(pairing_code):
            raise ValueError("Invalid pairing code or token")
        with self._handshake_lock:
            target = self._lan_target(*address)
            if connect:
                info = self._json_request(target, "/api/info", authenticate=False)
                self._validate_peer_info(info)
            else:
                with self._lock:
                    info = self._paired.get(self._find_address(address, paired_only=True))
                if info is None:
                    return None
            key = self._device_key(info.get("deviceId")) or address
            if info.get("authRequired") is True and key == address:
                raise ValueError("Peer did not identify itself")
            with self._lock:
                original = self._paired.get(key)
                issued = (original or {}).get("inboundToken") or secrets.token_urlsafe(32)
                self._pending_tokens[key] = issued
            request = dict(payload, peerToken=issued)
            if pairing_code is not None:
                request["pairingCode"] = pairing_code
            try:
                return self._finish_handshake(address, target, local_port, key, info, original, request)
            finally:
                with self._lock:
                    self._pending_tokens.pop(key, None)

    def _finish_handshake(self, address, target, local_port, key, info, original, request):
        response = {}
        try:
            response = self._json_request(target, "/api/handshake", request, deadline=time.monotonic() + 8)
        except (HTTPError, OSError, HTTPException, ValueError, RecursionError) as exc:
            if (isinstance(exc, HTTPError) and exc.code == 401) or info.get("authRequired") is True:
                raise
        with self._lock:
            if original is not None and key not in self._paired:
                return None
            mode, credentials = None, None
            if isinstance(response, dict) and response.get("ok") is True:
                returned_id = self._device_key(response.get("deviceId"))
                outbound = response.get("authToken")
                if outbound is not None:
                    if not self._valid_token(outbound) or returned_id != key:
                        raise ValueError("Peer returned invalid handshake credentials")
                    credentials = {"outboundToken": outbound, "inboundToken": request["peerToken"],
                                   "tokenHost": target[0]}
                if response.get("directReachable") is True:
                    mode = "direct"
                elif response.get("directReachable") is False and response.get("bridgeSupported") is True:
                    mode = "bridge"
            if credentials is None and info.get("authRequired") is True:
                raise ValueError("Peer did not return handshake credentials")
            current = self._paired.get(key, {})
            if credentials is None and current.get("outboundToken") and (current.get("tokenHost"), current["port"]) != target:
                raise PeerAddressForbidden("Pair with the repository again to change its address")
            record = self._pair_verified(address, info, mode, credentials=credentials, public=False)
            if self._bridges and record.get("linkMode") == "bridge":
                self._bridges.start(key, target, local_port, address, record.get("outboundToken"), record.get("inboundToken"))
            return self._public_peer(key)

    def remove_peer(self, host, port, *, device_id=None):
        with self._lock:
            key = (self._device_key(device_id) if device_id else
                   self._find_address(self._peer_key(host, port), paired_only=True))
            if key not in self._paired:
                return False
            updated = dict(self._paired)
            del updated[key]
            self._store_pairs(updated)
            self._paired_seen.pop(key, None)
            if self._bridges:
                self._bridges.remove_peer(key)
            return True

    def _store_pairs(self, records):
        if self._save_peers is not None:
            self._save_peers(list(records.values()))
        self._paired = records

    def fetch_peer_catalog(self, host, port, *, deadline=None, device_id=None):
        address = self.peer_address(host, port, device_id)
        catalog = self._read_catalog(self._lan_target(*address), deadline=deadline)
        self._mark_paired_seen(address)
        return catalog

    def _mark_paired_seen(self, address):
        with self._lock:
            key = self._find_address(address, paired_only=True)
            if key in self._paired:
                self._paired_seen[key] = self._now()

    def _read_catalog(self, target, *, deadline=None):
        catalog = self._json_request(target, "/api/catalog", deadline=deadline)
        if not isinstance(catalog, list) or any(not isinstance(item, dict) for item in catalog):
            raise ValueError("Invalid MyReader peer catalog")
        return catalog

    def paired_device(self, target):
        with self._lock:
            return next((key for key, peer in self._paired.items()
                         if peer.get("outboundToken") and (peer.get("tokenHost"), peer["port"]) == target), None)

    def authenticated_targets(self):
        with self._lock:
            return [((peer["tokenHost"], peer["port"]), key) for key, peer in self._paired.items()
                    if peer.get("outboundToken") and peer.get("tokenHost")]

    def push_progress(self, target, payload, *, deadline=None):
        metadata = ("title", "mediaType", "fileSizeBytes")
        key = target, payload["itemId"]
        with self._lock:
            cached = self._legacy_progress.get(key)
            if cached is not None and cached[1] > time.monotonic():
                payload = cached[0] | payload
                self._legacy_progress.move_to_end(key)
        options = {"deadline": deadline} if deadline is not None else {}
        result = self._json_request(target, "/api/progress", payload, **options)
        if not isinstance(result, dict) or result.get("updated") is not False or all(field in payload for field in metadata):
            return result

        # Older Android servers require catalog fields and report updated=false when they are missing.
        try:
            catalog = self._read_catalog(target, **options)
        except (URLError, ValueError, RecursionError):
            return result
        item = next((item for item in catalog if item.get("id") == payload["itemId"]), {})
        if not all(field in item for field in metadata):
            return result
        fields = {field: item[field] for field in metadata}
        if "contentFingerprint" in item:
            fields["contentFingerprint"] = item["contentFingerprint"]
        with self._lock:
            self._legacy_progress[key] = (fields, time.monotonic() + self.LEGACY_PROGRESS_TTL)
            self._legacy_progress.move_to_end(key)
            if len(self._legacy_progress) > self.LEGACY_PROGRESS_LIMIT:
                self._legacy_progress.popitem(last=False)
        return self._json_request(target, "/api/progress", fields | payload, **options)

    def _handoff_candidate(self, peer, deadline):
        try:
            target = self._lan_target(peer["host"], peer["port"])
            try:
                latest = self._json_request(target, "/api/handoff/latest", deadline=deadline)
            except HTTPError as exc:
                if exc.code == 204:
                    self._mark_paired_seen(self._peer_key(peer["host"], peer["port"]))
                    return None
                if exc.code not in (400, 404, 405, 501):
                    raise
                catalog = self.fetch_peer_catalog(peer["host"], peer["port"], deadline=deadline)
            else:
                self._mark_paired_seen(self._peer_key(peer["host"], peer["port"]))
                if isinstance(latest, dict):
                    if latest.get("available") is False:
                        return None
                    latest = latest.get("item", latest)
                if latest is None:
                    return None
                if not isinstance(latest, dict):
                    raise ValueError("Invalid handoff item")
                catalog = [dict(latest, id=latest.get("itemId") or latest.get("id"))]
            items = (item for item in catalog if type(item.get("lastOpenedAt")) is int
                     and isinstance(item.get("id"), str) and item["id"] not in ("", ".", ".."))
            return max(items, key=lambda item: item["lastOpenedAt"], default=None)
        except (OSError, HTTPException, ValueError, RecursionError):
            return None

    def latest_handoff(self):
        peers = self.list_peers()
        if not peers:
            return None
        deadline = time.monotonic() + self.HANDOFF_TIMEOUT
        futures = {self._handoff_workers.submit(self._handoff_candidate, peer, deadline): peer for peer in peers}
        completed, pending = wait(futures, timeout=max(0, deadline - time.monotonic()))
        for future in pending:
            future.cancel()
        newest = None
        for future in completed:
            if future.cancelled():
                continue
            item = future.result()
            if item is not None and (newest is None or item["lastOpenedAt"] > newest["item"]["lastOpenedAt"]):
                peer = futures[future]
                summary = {key: peer[key] for key in ("deviceName", "host", "port", "isPcHost")}
                if peer["deviceId"]:
                    summary["deviceId"] = peer["deviceId"]
                newest = {"peer": summary, "item": item,
                          "streamUrl": peer["baseUrl"] + "/api/file/" + quote(item["id"], safe="")}
        return newest

    def phone_push_target(self, host, port):
        key = self._peer_key(host, port)
        peer = next((peer for peer in self.list_peers() if (peer["host"], peer["port"]) == key), None)
        if not peer or not peer["online"] or peer["isPcHost"]:
            raise PeerAddressForbidden("Select a connected phone repository")
        return self._lan_target(*key)

    def notify_phone_pull(self, target, payload):
        result = self._json_request(target, "/api/lan/pull-from-pc", payload, accepted_status=(200, 202))
        if not isinstance(result, dict) or result.get("ok") is False:
            raise ValueError("Phone did not accept the transfer")

    def pull_items(self, host, port, ids, index, reporter):
        target = self._lan_target(*self._peer_key(host, port))
        catalog = {item.get("id"): item for item in self._read_catalog(target) if isinstance(item.get("id"), str)}
        failures = []
        count = len(ids)
        for i, item_id in enumerate(ids):
            reporter.check_cancelled()
            item = catalog.get(item_id)
            try:
                if item is None:
                    raise ValueError("对端文件已不存在")
                reporter.update(i / count, str(item.get("title") or item_id))
                self._pull_catalog_item(target, item_id, item, index, reporter, (i / count, (i + 1) / count))
            except (OSError, ValueError, EOFError, HTTPException) as exc:
                failures.append(f"{item.get('title', item_id) if item else item_id}（{exc}）")
        message = f"已保存 {count - len(failures)} / {count} 项"
        if failures:
            message += "。失败项：" + "、".join(failures[:3])
        if len(failures) == count:
            raise ValueError(message)
        return {"resultMessage": message}

    def pull_item(self, host, port, item_id, index, reporter=None):
        target = self._lan_target(*self._peer_key(host, port))
        item = next((item for item in self._read_catalog(target) if item.get("id") == item_id), None)
        if item is None:
            raise ValueError("Peer item not found")
        return self._pull_catalog_item(target, item_id, item, index, reporter, (0, 1))

    def _pull_catalog_item(self, target, item_id, item, index, reporter, progress_range):
        from pc_lan_sync import resume_download, valid_fingerprint

        route_id = quote(str(item_id), safe="")
        with index.transfer_part(target, item_id, item) as temp:
            bookmarks = self._json_request(target, "/api/bookmarks/" + route_id)
            if not isinstance(bookmarks, list) or any(not isinstance(mark, dict) for mark in bookmarks):
                raise ValueError("Invalid peer bookmarks")
            size = item.get("fileSizeBytes")
            if type(size) is not int or size < 0:
                raise ValueError("Invalid peer file size")
            def report(saved, total):
                reporter.check_cancelled()
                start, end = progress_range
                reporter.update(start + (end - start) * saved / total if total else -1,
                                f"{saved:,} bytes transferred")

            _, mime = resume_download(self.open_peer, target, "/api/file/" + route_id, temp, size,
                                      expected_fingerprint=valid_fingerprint(item.get("contentFingerprint")),
                                      report=report if reporter else None)
            extension = self.MIME_EXTENSIONS.get(mime)
            if reporter:
                reporter.check_cancelled()
            result = index.publish_generated(temp, item.get("title"), item.get("mediaType"), item, bookmarks,
                                             file_extension=extension)
        return {"resultId": result["id"], "resultMessage": f"Downloaded {result['title']}"}

    def sync_progress(self, host, port, index):
        target = self._lan_target(*self._peer_key(host, port))
        return index.sync_peer(target, device_id=self.paired_device(target))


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
    interfaces = facade_attr("myreader_pc_server", "_local_ipv4_interfaces", _local_ipv4_interfaces)()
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
    masks = facade_attr("myreader_pc_server", "_local_ipv4_interfaces", _local_ipv4_interfaces)()
    destinations = {"255.255.255.255": None}
    for ip in ips:
        try:
            network = ipaddress.IPv4Network((ip, masks.get(ip, "24")), strict=False)
            if network.prefixlen < 31:
                destinations.setdefault(str(network.broadcast_address), ip)
        except ValueError:
            continue
    return destinations.items()


def handshake_peer(host, port, local_port, index, *, pairing_code=None, connect=False):
    payload = dict(index.lan_device_info(), port=local_port,
                   candidateUrls=[f"http://{ip}:{local_port}" for ip in facade_attr("myreader_pc_server", "detect_local_ipv4s", detect_local_ipv4s)()])
    return index.lan.handshake_peer(host, port, local_port, payload, pairing_code=pairing_code, connect=connect)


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
        result = facade_attr("myreader_pc_server", "_windows_powershell", _windows_powershell)(script, timeout=120, sta=True)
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
        result = facade_attr("myreader_pc_server", "_windows_powershell", _windows_powershell)(script, timeout=6)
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
        if facade_attr("myreader_pc_server", "_windows_powershell", _windows_powershell)(script, timeout=120).returncode == 0:
            return {"ok": True, "message": f"已放行本地子网入站 TCP {port} 和 UDP {DISCOVERY_UDP_PORT}"}
    except (OSError, subprocess.SubprocessError):
        pass
    return {"ok": False, "message": "防火墙规则未能全部启用，请确认 Windows 管理员授权与防火墙策略"}

