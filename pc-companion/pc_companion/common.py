"""Shared constants, path guards, staging, and XML/image helpers."""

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

try:
    from PIL import Image, ExifTags, ImageOps
except ImportError:
    Image = ExifTags = ImageOps = None


CHUNK_SIZE = 65536
XML_LIMIT = 16 * 1024 * 1024
VAULT_NAME = ".myreader_vault"
THUMB_DIR_NAME = ".myreader_thumbs"
_ACTIVE_FILES = set()
_STAGE_LOCK = threading.Lock()


def is_in_vault(path):
    return any(part.casefold() == VAULT_NAME for part in Path(path).parts)


def safe_path(path, root):
    """Accept a canonical descendant with no symlink or Windows reparse components."""
    try:
        path = Path(path)
        root = Path(root)
        relative = path.relative_to(root)
        if not relative.parts or ".." in relative.parts or root.resolve(strict=True) != root:
            return False
        current = root
        for name in ("", *relative.parts):
            current = current / name
            try:
                info = current.lstat()
            except FileNotFoundError:
                break
            if stat.S_ISLNK(info.st_mode) or getattr(info, "st_file_attributes", 0) & 0x400:
                return False
        return path.resolve() == path
    except (OSError, RuntimeError, ValueError):
        return False


@contextmanager
def staged_path(directory, prefix=".upload-"):
    """Reserve a staging name, including protection from concurrent cache cleanup."""
    with _STAGE_LOCK:
        fd, name = tempfile.mkstemp(prefix=prefix, suffix=".part", dir=directory)
        os.close(fd)
        path = Path(name)
        _ACTIVE_FILES.add(path)
    try:
        yield path
    finally:
        with _STAGE_LOCK:
            _ACTIVE_FILES.discard(path)
            path.unlink(missing_ok=True)


def atomic_json(path, value):
    with staged_path(path.parent) as temp:
        with temp.open("w", encoding="utf-8") as stream:
            json.dump(value, stream, ensure_ascii=False, indent=2, allow_nan=False)
        temp.replace(path)


def copy_chunks(source, target, size=None, reporter=None, *, progress_range=(0, 1)):
    copied = 0
    while size is None or copied < size:
        if reporter:
            reporter.check_cancelled()
        chunk = source.read(CHUNK_SIZE if size is None else min(CHUNK_SIZE, size - copied))
        if not chunk:
            if size is not None:
                raise EOFError("Transfer ended before the advertised size")
            break
        target.write(chunk)
        copied += len(chunk)
        if reporter:
            start, end = progress_range
            reporter.update(start + (end - start) * copied / size if size else -1, f"{copied:,} bytes transferred")
    return copied


def safe_filename(name):
    if not isinstance(name, str):
        raise ValueError("A file name is required")
    name = name.strip()
    if (
        not name or name.startswith(".") or name.endswith((".", " "))
        or len(name.encode("utf-8")) > 240 or re.search(r'[<>:"/\\|?*\x00-\x1f]', name)
        or re.fullmatch(r"CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³]",
                        name.split(".")[0].rstrip(), re.I)
    ):
        raise ValueError("Invalid file or folder name")
    return name


def _xml_bytes(archive, name):
    data = _member_bytes(archive, name, XML_LIMIT)
    if re.search(br"<!\s*(?:DOCTYPE|ENTITY)\b", data.replace(b"\0", b""), re.I):
        raise ValueError("XML document types and entity declarations are unsupported")
    return data


def _member_bytes(archive, name, limit):
    entry = archive.getinfo(name)
    if entry.file_size > limit:
        raise ValueError(f"Archive entry exceeds the size limit: {name}")
    return archive.read(entry)


def _xml(archive, name):
    return ET.fromstring(_xml_bytes(archive, name))


def _local(tag):
    return tag.rsplit("}", 1)[-1]


def _children(element, name):
    return (child for child in element if _local(child.tag) == name)


def _descendants(element, name):
    return (child for child in element.iter() if _local(child.tag) == name)


def _first(element, name):
    return next(_descendants(element, name), None)


def _attribute(element, name, default=""):
    return next((value for key, value in element.attrib.items() if _local(key) == name), default)


def _rel_id(element, name="id"):
    return next((v for k, v in element.attrib.items()
                 if k.startswith("{") and "/relationships}" in k and _local(k) == name), "")


def _zip_target(base, target):
    parsed = urlsplit(target)
    if parsed.scheme or parsed.netloc:
        return None
    ref = unquote(parsed.path)
    if not ref or "\\" in ref or "\0" in ref:
        return None
    name = posixpath.normpath(ref.lstrip("/") if ref.startswith("/") else posixpath.join(base, ref))
    return None if name in (".", "..") or name.startswith("../") else name


def _cache_key(path):
    path = Path(path)
    info = path.stat()
    return path, info.st_mtime_ns, info.st_size, info.st_ctime_ns


class _ImageZipSource(io.BufferedReader):
    reading_directory = True

    def read(self, size=-1):
        # ZipFile reads the whole central directory before exposing its entries.
        if self.reading_directory and size > 8 * 1024 * 1024:
            raise BadZipFile("Image archive directory exceeds the size limit")
        return super().read(size)


@contextmanager
def _open_image_zip(path):
    with _ImageZipSource(io.FileIO(path)) as source, ZipFile(source) as archive:
        source.reading_directory = False
        yield archive


_IMAGE_TYPES = {
    ".jpg": "image/jpeg", ".jpeg": "image/jpeg", ".png": "image/png", ".webp": "image/webp",
    ".gif": "image/gif", ".bmp": "image/bmp",
}
_IMAGE_LIMIT = 40 * 1024 * 1024
_IMAGE_ARCHIVE_ERRORS = (BadZipFile, EOFError, NotImplementedError, RuntimeError, UnicodeError, struct.error, zlib.error)
_COVER_ERRORS = (*_IMAGE_ARCHIVE_ERRORS, OSError, IndexError, KeyError, ValueError, ET.ParseError)
_VOID_TAGS = set("area base br col embed hr img input link meta param source track wbr".split())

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


def now_ms():
    return int(time.time() * 1000)


def _image_type(data):
    if data.startswith(b"\xff\xd8\xff"):
        return "image/jpeg"
    if data.startswith(b"\x89PNG\r\n\x1a\n"):
        return "image/png"
    if data.startswith((b"GIF87a", b"GIF89a")):
        return "image/gif"
    if data.startswith(b"BM"):
        return "image/bmp"
    if data.startswith(b"RIFF") and data[8:12] == b"WEBP":
        return "image/webp"
    if data[4:8] == b"ftyp":
        if data[8:12] in (b"heic", b"heix"):
            return "image/heic"
        if data[8:12] in (b"mif1", b"msf1"):
            return "image/heif"
    return None



def run_subprocess(*args, **kwargs):
    facade = sys.modules.get("pc_engines")
    runner = getattr(getattr(facade, "subprocess", None), "run", None) if facade is not None else None
    return (runner or subprocess.run)(*args, **kwargs)


class PeerAddressForbidden(PermissionError):
    pass


def facade_attr(module_name, attr, default):
    mod = sys.modules.get(module_name)
    return getattr(mod, attr, default) if mod is not None else default
