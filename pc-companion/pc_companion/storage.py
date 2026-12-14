"""Storage analyzer, cache cleanup, and SQLite metadata store facade."""

import atexit
import base64
import codecs
import copy
import ctypes
import errno
import hashlib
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
from pc_storage import DB_NAME, LEGACY_NAME, PcMetadataStore
from pc_companion.common import THUMB_DIR_NAME, VAULT_NAME, _ACTIVE_FILES, _STAGE_LOCK, is_in_vault, safe_path

def _walk_files(roots, include_vault=False):
    seen = set()
    for root in map(Path, roots):
        if root.resolve() != root or (not include_vault and is_in_vault(root)):
            continue
        for directory, dirs, files in os.walk(root):
            folder = Path(directory)
            dirs[:] = [name for name in dirs if (include_vault or name.casefold() != VAULT_NAME)
                       and safe_path(folder / name, root)]
            for name in files:
                path = folder / name
                if path not in seen and safe_path(path, root):
                    try:
                        info = path.lstat()
                        if stat.S_ISREG(info.st_mode):
                            seen.add(path)
                            yield path, info
                    except FileNotFoundError:
                        continue


class PcStorageAnalyzer:
    BUCKETS = (
        ("PDF", "PDF", "#ef4444"), ("VIDEO", "Video", "#8b5cf6"),
        ("TXT/EPUB", "TXT / EPUB", "#3b82f6"), ("IMAGE", "Images", "#22c55e"),
        ("DOCX/PPTX", "DOCX / PPTX", "#f59e0b"), ("VAULT", "Vault", "#ec4899"),
        ("CACHE/OTHER", "Cache / Other", "#64748b"),
    )
    MEDIA = {"PDF": "PDF", "VIDEO": "VIDEO", "TEXT": "TXT/EPUB", "TXT": "TXT/EPUB", "EPUB": "TXT/EPUB",
             "IMAGE": "IMAGE", "WORD": "DOCX/PPTX", "PPT": "DOCX/PPTX", "DOCX": "DOCX/PPTX", "PPTX": "DOCX/PPTX"}

    @staticmethod
    def _cache_candidate(path):
        return (THUMB_DIR_NAME in (part.casefold() for part in path.parent.parts)
                or path.name.startswith(".upload-") or path.suffix.lower() in (".part", ".tmp"))

    @classmethod
    def analyze(cls, items, storage_dirs, vault_dir, *, verify=False):
        roots = [Path(root).absolute() for root in storage_dirs]
        usage = shutil.disk_usage(roots[0])
        buckets = {key: {"key": key, "label": label, "bytes": 0, "count": 0, "color": color}
                   for key, label, color in cls.BUCKETS}

        def add(key, size):
            buckets[key]["bytes"] += size
            buckets[key]["count"] += 1

        indexed = set()
        sizes = defaultdict(list)
        largest = []
        for item in items:
            size = item.get("sizeBytes", item.get("fileSizeBytes", 0))
            media = item["mediaType"]
            summary = {key: item.get(key, "") for key in ("id", "title", "mediaType", "folderTag")}
            summary["sizeBytes"] = size
            largest.append(summary)
            if size > 0:
                sizes[(media, size)].append(summary)
            if path := item.get("_path", item.get("path")):
                indexed.add(Path(path).absolute())
            add(cls.MEDIA.get(media, "CACHE/OTHER"), size)

        reclaimable, count = 0, 0
        for path, info in _walk_files(roots):
            if path in indexed:
                continue
            add("CACHE/OTHER", info.st_size)
            with _STAGE_LOCK:
                active = path in _ACTIVE_FILES
            if cls._cache_candidate(path) and not active and info.st_nlink == 1:
                reclaimable += info.st_size
                count += 1
        if vault_dir is not None:
            vault = Path(vault_dir).absolute()
            if any(safe_path(vault, root) for root in roots):
                for _, info in _walk_files([vault], include_vault=True):
                    add("VAULT", info.st_size)
        # The cheap scan only returns equal-size candidates. Never offer removal on that basis.
        paths = {item["id"]: Path(item["_path"]) for item in items if item.get("_path")}
        duplicates = []
        for (media, size), group in sorted(sizes.items(), key=lambda entry: (-entry[0][1], entry[0][0])):
            if len(group) < 2:
                continue
            by_hash = defaultdict(list)
            if verify:
                seen = set()
                for summary in group:
                    file = paths.get(summary["id"])
                    try:
                        if not file or not any(safe_path(file, root) for root in roots):
                            continue
                        before = file.lstat()
                        if not stat.S_ISREG(before.st_mode) or before.st_size != size or before.st_nlink > 1:
                            continue
                        if getattr(before, "st_file_attributes", 0) & 0x400 or file.resolve() in seen:
                            continue
                        seen.add(file.resolve())
                        digest = hashlib.sha256()
                        with file.open("rb") as stream:
                            if not os.path.samestat(before, os.fstat(stream.fileno())):
                                continue
                            for chunk in iter(lambda: stream.read(256 * 1024), b""):
                                digest.update(chunk)
                        after = file.lstat()
                        if (os.path.samestat(before, after) and after.st_size == before.st_size
                                and after.st_mtime_ns == before.st_mtime_ns):
                            by_hash[digest.hexdigest()].append(summary)
                    except (OSError, RuntimeError):
                        continue
            else:
                by_hash[""] = group
            for digest, matches in by_hash.items():
                if len(matches) >= 2:
                    duplicates.append({"mediaType": media, "sizeBytes": size, "count": len(matches),
                                       "items": matches, "verified": bool(digest)})
        largest = sorted(largest, key=lambda item: -item["sizeBytes"])[:15]
        app_bytes = sum(bucket["bytes"] for bucket in buckets.values())
        return {"duplicatesVerified": verify, "freeBytes": usage.free, "totalBytes": usage.total, "deviceFreeBytes": usage.free,
                "deviceTotalBytes": usage.total, "appTotalBytes": app_bytes, "appUsedBytes": app_bytes,
                "buckets": list(buckets.values()), "duplicateGroups": duplicates, "duplicates": duplicates,
                "largestFiles": largest, "largestPublicItems": largest,
                "reclaimableBytes": reclaimable, "reclaimableCacheBytes": reclaimable, "orphanFileCount": count}

    @classmethod
    def clean_cache(cls, storage_dirs, indexed_paths=()):
        protected = {Path(path).absolute() for path in indexed_paths}
        freed, count = 0, 0
        for path, info in _walk_files([Path(root).absolute() for root in storage_dirs]):
            if path in protected or not cls._cache_candidate(path) or info.st_nlink != 1:
                continue
            with _STAGE_LOCK:
                try:
                    if path not in _ACTIVE_FILES and path.lstat() == info:
                        path.unlink()
                        freed += info.st_size
                        count += 1
                except OSError:
                    continue
        return {"freedBytes": freed, "deletedCount": count}

