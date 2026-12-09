"""Encrypted PC Privacy Vault storage and API error primitives."""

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
from pc_companion.common import (
    EXT_TO_MEDIA_TYPE, VAULT_NAME, atomic_json, copy_chunks, facade_attr, is_in_vault, now_ms, safe_path, staged_path,
)

class ApiError(Exception):
    def __init__(self, status, message):
        super().__init__(message)
        self.status = status


class RequestBody:
    def __init__(self, stream, size):
        self.stream = stream
        self.remaining = size

    def read(self, size=-1):
        data = self.stream.read(self.remaining if size < 0 else min(size, self.remaining))
        self.remaining -= len(data)
        return data


class PcVault:
    PREVIEW_TYPES = frozenset(("TEXT", "EPUB", "WORD", "PPT", "COMIC"))
    PREVIEW_CHUNK_LIMIT = 1024 * 1024

    def __init__(self, root):
        self.root = root
        self.directory = root / VAULT_NAME
        self._lock = threading.RLock()
        self._preview_lock = threading.RLock()
        self._previews = {}
        self._preview_generation = 0
        self._closed = False

    @staticmethod
    def encrypted_meta(value):
        if not isinstance(value, str) or not 40 <= len(value) <= 24576:
            raise ValueError("Invalid encrypted vault metadata")
        if len(base64.b64decode(value, validate=True)) < 29:
            raise ValueError("Invalid encrypted vault metadata")
        return {"title": "加密文件", "fileName": "", "encMeta": value}

    def migrate_meta(self, updates):
        if not isinstance(updates, list) or any(not isinstance(item, dict) for item in updates):
            raise ValueError("Expected a list of encrypted metadata updates")
        with self._lock:
            items = self._items()
            migrated = 0
            for update in updates:
                metadata = self.encrypted_meta(update.get("encMeta"))
                item = items.get(update.get("id"))
                if item is None or item.get("encMeta"):
                    continue
                for field in ("mediaType", "originalSize", "fileSizeBytes"):
                    item.pop(field, None)
                item.update(metadata)
                migrated += 1
            if migrated:
                atomic_json(self._path("index.json"), items)
        return {"ok": True, "migrated": migrated}

    def create_preview(self, stream, size, media, file_name, total):
        if media not in self.PREVIEW_TYPES or total < size:
            raise ValueError("Invalid preview metadata")
        suffix = Path(file_name).suffix.lower()
        if media == "TEXT" and suffix in (".log", ".json", ".csv"):
            suffix = ".txt"
        if EXT_TO_MEDIA_TYPE.get(suffix) != media:
            raise ValueError("File name does not match the preview media type")
        with self._preview_lock:
            generation = self._preview_generation
        directory = tempfile.TemporaryDirectory(prefix="myreader-vault-preview-")
        try:
            path = Path(directory.name) / ("preview" + suffix)
            with path.open("wb") as output:
                copy_chunks(stream, output, size)
            with self._preview_lock:
                if self._closed or generation != self._preview_generation:
                    raise ApiError(409, "Vault preview session was locked")
                session_id = secrets.token_urlsafe(24)
                self._previews[session_id] = (directory, path, media, total)
        except BaseException:
            directory.cleanup()
            raise
        return session_id

    def append_preview(self, session_id, offset, data):
        with self._preview_lock:
            _, path, _, total = self._previews[session_id]
            if offset < 0 or path.stat().st_size != offset or offset + len(data) > total:
                raise ApiError(409, "Invalid preview upload offset")
            with path.open("r+b") as output:
                output.seek(offset)
                try:
                    output.write(data)
                    output.flush()
                except OSError:
                    output.truncate(offset)
                    raise

    @contextmanager
    def preview(self, session_id):
        with self._preview_lock:
            _, path, media, total = self._previews[session_id]
            if path.stat().st_size != total:
                raise ApiError(409, "Vault preview upload is incomplete")
            yield path, media

    def delete_preview(self, session_id):
        with self._preview_lock:
            if (entry := self._previews.pop(session_id, None)) is not None:
                entry[0].cleanup()

    def clear_previews(self):
        with self._preview_lock:
            self._preview_generation += 1
            for session_id in tuple(self._previews):
                self.delete_preview(session_id)

    def close(self):
        with self._preview_lock:
            self._closed = True
            self.clear_previews()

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

