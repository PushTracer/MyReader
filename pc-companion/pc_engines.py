"""Reader, storage, and transfer engines for the MyReader PC Companion."""


import atexit
import base64
import codecs
import copy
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
from pc_legado_runtime import run_script
from concurrent.futures import Future, ThreadPoolExecutor, wait
from contextlib import ExitStack, contextmanager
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


def _image_member(entry):
    name = entry.orig_filename
    return (
        name == entry.filename and not re.search(r'[\\:\x00-\x1f]', name)
        and all(part and not part.startswith(".") and part.casefold() != "__macosx" for part in name.split("/"))
        and 0 < entry.file_size <= _IMAGE_LIMIT and not entry.flag_bits & 1
        and entry.compress_size <= _IMAGE_LIMIT + 1024 * 1024
        and entry.compress_type in (ZIP_STORED, ZIP_DEFLATED)
        and not stat.S_ISLNK(entry.external_attr >> 16)
        and posixpath.splitext(name)[1].lower() in _IMAGE_TYPES
    )


def _natural_key(name):
    parts = re.split(r"([0-9]+)", name.casefold())
    numbers = [part.lstrip("0") for part in parts[1::2]]
    parts[1::2] = [(len(number), number) for number in numbers]
    return parts, name


class _ComicHandlePool:
    """Thread-safe bounded pool of open ZipFile handles keyed by file stat signature."""

    def __init__(self, maxsize=8):
        self.maxsize = max(1, int(maxsize))
        self._lock = threading.RLock()
        self._entries = OrderedDict()

    def acquire(self, key):
        with self._lock:
            entry = self._entries.get(key)
            if entry is not None:
                self._entries.move_to_end(key)
                return entry
            source = _ImageZipSource(io.FileIO(key[0]))
            try:
                archive = ZipFile(source)
                source.reading_directory = False
            except Exception:
                source.close()
                raise
            entry = (threading.RLock(), source, archive)
            self._entries[key] = entry
            evict = []
            while len(self._entries) > self.maxsize:
                _, victim = self._entries.popitem(last=False)
                evict.append(victim)
        for v_lock, v_src, v_arc in evict:
            with v_lock:
                try:
                    v_arc.close()
                finally:
                    v_src.close()
        return entry

    @contextmanager
    def open_archive(self, path):
        key = _cache_key(Path(path).resolve())
        entry_lock, _source, archive = self.acquire(key)
        with entry_lock:
            yield archive

    def invalidate(self, path):
        try:
            target = Path(path).resolve()
        except OSError:
            target = Path(path)
        with self._lock:
            victims = [(k, self._entries.pop(k)) for k in list(self._entries) if k[0] == target]
        for _k, (v_lock, v_src, v_arc) in victims:
            with v_lock:
                try:
                    v_arc.close()
                finally:
                    v_src.close()

    def close_for_root(self, root):
        try:
            root_path = Path(root).resolve()
        except OSError:
            root_path = Path(root)
        with self._lock:
            victims = [(k, self._entries.pop(k)) for k in list(self._entries) if k[0].is_relative_to(root_path)]
        for _k, (v_lock, v_src, v_arc) in victims:
            with v_lock:
                try:
                    v_arc.close()
                finally:
                    v_src.close()

    def stats(self):
        with self._lock:
            return {"size": len(self._entries), "maxsize": self.maxsize}

    def close_all(self):
        with self._lock:
            victims = list(self._entries.values())
            self._entries.clear()
        for v_lock, v_src, v_arc in victims:
            with v_lock:
                try:
                    v_arc.close()
                finally:
                    v_src.close()


_COMIC_ZIP_POOL = _ComicHandlePool(maxsize=8)
atexit.register(_COMIC_ZIP_POOL.close_all)


def _read_rar_vint(buf, pos):
    val = 0
    shift = 0
    while pos < len(buf) and shift < 64:
        b = buf[pos]
        pos += 1
        val |= (b & 0x7F) << shift
        if not (b & 0x80):
            return val, pos
        shift += 7
    raise ValueError("Invalid RAR vint")


def _parse_stored_rar4(data):
    """Parse uncompressed (method 0x30) entries from a RAR4 archive safely."""
    pos = 7
    entries = {}
    while pos + 7 <= len(data):
        head_crc, head_type, head_flags, head_size = struct.unpack_from("<HBHH", data, pos)
        if head_size < 7 or pos + head_size > len(data):
            break
        if head_type == 0x7B:  # ENDARC
            break
        if head_type == 0x74:  # FILE_HEAD
            if pos + 32 > len(data):
                break
            pack_size, unp_size = struct.unpack_from("<II", data, pos + 7)
            method = data[pos + 25]
            name_size = struct.unpack_from("<H", data, pos + 26)[0]
            cursor = pos + 32
            if head_flags & 0x0100:  # LHD_LARGE
                if cursor + 8 > pos + head_size:
                    break
                high_pack, high_unp = struct.unpack_from("<II", data, cursor)
                pack_size |= high_pack << 32
                unp_size |= high_unp << 32
                cursor += 8
            if cursor + name_size > pos + head_size:
                break
            raw_name = data[cursor:cursor + name_size]
            if head_flags & 0x0200:
                raw_name = raw_name.split(b"\x00", 1)[0]
            name = raw_name.decode("utf-8", errors="replace").replace("\\", "/")
            data_start = pos + head_size
            data_end = data_start + pack_size
            if data_end > len(data):
                break
            is_dir = bool(head_flags & 0xE0 == 0xE0)
            if not is_dir and method == 0x30 and not (head_flags & 0x04):
                if 0 < unp_size <= _IMAGE_LIMIT and pack_size == unp_size:
                    entries[name] = (data_start, unp_size)
            pos = data_end
            continue
        add_size = struct.unpack_from("<I", data, pos + 7)[0] if (head_flags & 0x8000) and pos + 11 <= len(data) else 0
        pos += head_size + add_size
    return entries


def _parse_stored_rar5(data):
    """Parse uncompressed (method 0) entries from a RAR5 archive safely."""
    pos = 8
    entries = {}
    while pos < len(data):
        if pos + 4 > len(data):
            break
        pos += 4  # CRC32
        head_size, pos = _read_rar_vint(data, pos)
        head_end = pos + head_size
        if head_size == 0 or head_end > len(data):
            break
        head_type, pos = _read_rar_vint(data, pos)
        head_flags, pos = _read_rar_vint(data, pos)
        if head_flags & 0x0001:  # extra area
            _, pos = _read_rar_vint(data, pos)
        data_size = 0
        if head_flags & 0x0002:  # data area
            data_size, pos = _read_rar_vint(data, pos)
        if head_type == 5:  # ENDARC
            break
        if head_type == 2:  # FILE
            file_flags, pos = _read_rar_vint(data, pos)
            unp_size, pos = _read_rar_vint(data, pos)
            _attrs, pos = _read_rar_vint(data, pos)
            if file_flags & 0x0002:  # mtime
                pos += 4
            if file_flags & 0x0004:  # crc32
                pos += 4
            comp_info, pos = _read_rar_vint(data, pos)
            _host_os, pos = _read_rar_vint(data, pos)
            name_len, pos = _read_rar_vint(data, pos)
            if pos + name_len > head_end:
                break
            name = data[pos:pos + name_len].decode("utf-8", errors="replace").replace("\\", "/")
            method = (comp_info >> 7) & 0x07
            is_dir = bool(file_flags & 0x0001)
            if not is_dir and method == 0 and 0 < unp_size <= _IMAGE_LIMIT and data_size == unp_size and head_end + data_size <= len(data):
                entries[name] = (head_end, unp_size)
        pos = head_end + data_size
    return entries


def _safe_comic_relname(name):
    if not name or re.search(r'[\\:\x00-\x1f]', name):
        return False
    parts = name.split("/")
    if any(not part or part in (".", "..") or part.startswith(".") or part.casefold() == "__macosx" for part in parts):
        return False
    return posixpath.splitext(name)[1].lower() in _IMAGE_TYPES


class ComicArchiveParser:
    _EXTRACT_CACHE_MAX = 4

    @classmethod
    def _detect_format(cls, path):
        path = Path(path)
        if path.is_dir():
            return "dir"
        try:
            with path.open("rb") as f:
                head = f.read(16)
        except OSError:
            return "zip"
        if head.startswith(b"PK\x03\x04") or head.startswith(b"PK\x05\x06"):
            return "zip"
        if head.startswith(b"Rar!\x1a\x07\x01\x00"):
            return "rar5"
        if head.startswith(b"Rar!\x1a\x07\x00"):
            return "rar4"
        if head.startswith(b"7z\xbc\xaf\x27\x1c"):
            return "7z"
        return "zip"

    @classmethod
    def _cli_extractor(cls, fmt):
        if fmt == "7z":
            for tool in ("7z", "7za", "7zr", "bsdtar", "tar"):
                exe = shutil.which(tool)
                if exe:
                    return tool, exe
        elif fmt in ("rar4", "rar5"):
            for tool in ("7z", "7za", "unrar", "bsdtar", "tar"):
                exe = shutil.which(tool)
                if exe:
                    return tool, exe
        return None, None

    @classmethod
    def _index(cls, path):
        resolved = Path(path).resolve()
        if resolved.is_dir():
            names = []
            for root_dir, _dirs, files in os.walk(resolved):
                rel_base = Path(root_dir).relative_to(resolved).as_posix()
                for fname in files:
                    if fname.startswith("."):
                        continue
                    rel = fname if rel_base == "." else f"{rel_base}/{fname}"
                    fp = Path(root_dir) / fname
                    if _safe_comic_relname(rel) and safe_path(fp, resolved) and 0 < fp.stat().st_size <= _IMAGE_LIMIT:
                        names.append(rel)
            return tuple(sorted(names, key=_natural_key))
        return cls._cached(*_cache_key(resolved))

    @classmethod
    @lru_cache(maxsize=32)
    def _cached(cls, path, mtime, size, ctime):
        fmt = cls._detect_format(path)
        if fmt == "zip":
            try:
                with _COMIC_ZIP_POOL.open_archive(path) as archive:
                    entries = archive.infolist()
                    if len(entries) > 20_000:
                        raise BadZipFile("Image archive has too many entries")
                    names = tuple(sorted(
                        (entry.filename for entry in entries
                         if _image_member(entry) and archive.getinfo(entry.filename) is entry),
                        key=_natural_key,
                    ))
                    if not names:
                        _COMIC_ZIP_POOL.invalidate(path)
                    return names
            except _IMAGE_ARCHIVE_ERRORS:
                _COMIC_ZIP_POOL.invalidate(path)
                return ()
        if fmt in ("rar4", "rar5"):
            try:
                data = path.read_bytes()
                parsed = _parse_stored_rar5(data) if fmt == "rar5" else _parse_stored_rar4(data)
                names = [n for n in parsed if _safe_comic_relname(n)]
                if names:
                    return tuple(sorted(names, key=_natural_key))
            except OSError:
                return ()
        tool, exe = cls._cli_extractor(fmt)
        if exe:
            try:
                names = cls._cli_list_images(tool, exe, path)
                return tuple(sorted(names, key=_natural_key))
            except (OSError, subprocess.SubprocessError, ValueError):
                return ()
        return ()

    @staticmethod
    def _cli_list_images(tool, exe, path):
        if tool in ("bsdtar", "tar"):
            res = subprocess.run([exe, "-tf", str(path)], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                 timeout=15, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
            if res.returncode != 0:
                return []
            raw_lines = res.stdout.decode("utf-8", errors="replace").splitlines()
            return [line.strip().replace("\\", "/") for line in raw_lines if _safe_comic_relname(line.strip().replace("\\", "/"))]
        if tool == "unrar":
            res = subprocess.run([exe, "lb", str(path)], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                 timeout=15, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
            if res.returncode != 0:
                return []
            raw_lines = res.stdout.decode("utf-8", errors="replace").splitlines()
            return [line.strip().replace("\\", "/") for line in raw_lines if _safe_comic_relname(line.strip().replace("\\", "/"))]
        res = subprocess.run([exe, "l", "-slt", str(path)], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                             timeout=15, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        if res.returncode != 0:
            return []
        names = []
        cur_path = None
        cur_size = 0
        for line in res.stdout.decode("utf-8", errors="replace").splitlines():
            if not line.strip():
                if cur_path and _safe_comic_relname(cur_path) and 0 < cur_size <= _IMAGE_LIMIT:
                    names.append(cur_path)
                cur_path = None
                cur_size = 0
            elif line.startswith("Path = "):
                cur_path = line[7:].strip().replace("\\", "/")
            elif line.startswith("Size = "):
                try:
                    cur_size = int(line[7:].strip())
                except ValueError:
                    cur_size = 0
        if cur_path and _safe_comic_relname(cur_path) and 0 < cur_size <= _IMAGE_LIMIT:
            names.append(cur_path)
        return names

    @staticmethod
    def _cli_extract_page(tool, exe, archive_path, member_name):
        with tempfile.TemporaryDirectory(prefix="myreader-comic-") as tmp:
            tmp_dir = Path(tmp)
            if tool in ("bsdtar", "tar"):
                cmd = [exe, "-xf", str(archive_path), "-C", str(tmp_dir), member_name]
            elif tool == "unrar":
                cmd = [exe, "x", "-o+", "-idq", str(archive_path), member_name, str(tmp_dir)]
            else:
                cmd = [exe, "x", "-y", f"-o{tmp_dir}", str(archive_path), member_name]
            res = subprocess.run(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=20,
                                 creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
            if res.returncode != 0:
                raise ValueError("Comic page could not be extracted")
            target = tmp_dir / member_name
            if not target.is_file() or not safe_path(target, tmp_dir) or target.stat().st_size > _IMAGE_LIMIT:
                raise ValueError("Extracted comic page is invalid")
            return target.read_bytes()

    @classmethod
    def is_valid(cls, path):
        return bool(cls._index(path))

    @classmethod
    def list_pages(cls, path):
        names = cls._index(path)
        return {"pageCount": len(names), "pages": [{"index": i, "name": name} for i, name in enumerate(names)]}

    @classmethod
    @contextmanager
    def open_page(cls, path, index):
        resolved = Path(path).resolve()
        names = cls._index(resolved)
        if not 0 <= index < len(names):
            raise IndexError("Comic page not found")
        name = names[index]
        mime = _IMAGE_TYPES[posixpath.splitext(name)[1].lower()]
        if resolved.is_dir():
            target = resolved.joinpath(*name.split("/"))
            if not safe_path(target, resolved) or not target.is_file():
                raise IndexError("Comic page not found")
            size = target.stat().st_size
            with target.open("rb") as page:
                yield page, size, mime
            return
        fmt = cls._detect_format(resolved)
        if fmt == "zip":
            try:
                with _COMIC_ZIP_POOL.open_archive(resolved) as archive:
                    entry = archive.getinfo(name)
                    if not _image_member(entry):
                        raise IndexError("Comic page not found")
                    with archive.open(entry) as page:
                        yield page, entry.file_size, mime
                return
            except _IMAGE_ARCHIVE_ERRORS as exc:
                raise ValueError("Comic page could not be read") from exc
        if fmt in ("rar4", "rar5"):
            raw = resolved.read_bytes()
            parsed = _parse_stored_rar5(raw) if fmt == "rar5" else _parse_stored_rar4(raw)
            if name in parsed:
                offset, size = parsed[name]
                yield io.BytesIO(raw[offset:offset + size]), size, mime
                return
        tool, exe = cls._cli_extractor(fmt)
        if exe:
            data = cls._cli_extract_page(tool, exe, resolved, name)
            yield io.BytesIO(data), len(data), mime
            return
        raise ValueError("Unsupported comic archive format (.cbr/.cb7 requires 7z/unrar or stored entries)")

    @classmethod
    def read_page(cls, path, index):
        with cls.open_page(path, index) as (page, size, mime):
            data = page.read(size + 1)
            if len(data) != size:
                raise ValueError("Incomplete comic page")
            return data, mime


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


class PcThumbnailManager:
    WIDTH = 360
    COVER_MEDIA_TYPES = frozenset({"IMAGE", "COMIC", "EPUB", "PDF", "VIDEO"})
    RAW_IMAGE_LIMIT = 250 * 1024
    _PILLOW_OPEN_LOCK = threading.Lock()
    _GENERATION_SLOTS = threading.BoundedSemaphore(2)
    _PDF_FAILURE_LIMIT = 2048
    _PDF_FILTER = re.compile(rb"/Filter\s*(?:/DCTDecode\b|\[\s*/DCTDecode\s*\])")
    _PDF_STREAM = re.compile(rb">>\s*stream(?:\r\n|\r|\n)")
    _PDF_STREAM_END = re.compile(rb"[\x00\t\n\f\r ]endstream\b")
    _PDF_LENGTH = re.compile(rb"/Length\s+(\d{1,12})\b(?!\s+\d+\s+R\b)")
    _PDF_WHITESPACE = b"\x00\t\n\f\r "

    def __init__(self, cache_dir):
        self.cache_dir = Path(cache_dir).absolute()
        self._state_lock = threading.Lock()
        self._pending = {}
        self._failed_pdfs = OrderedDict()
        self._cache_write_lock = threading.Lock()

    def get_thumbnail(self, path, media_type):
        path = Path(path).resolve()
        _, mtime, size, _ = _cache_key(path)
        key = sha1(os.fsencode(path) + f"\0{mtime}\0{size}".encode("ascii")).hexdigest()
        cache = self.cache_dir / f"{key}.jpg"
        request_key = (key, media_type)
        with self._state_lock:
            pending = self._pending.get(request_key)
            owner = pending is None
            if owner:
                pending = self._pending[request_key] = Future()
        if not owner:
            return pending.result()

        try:
            result = self._load_or_generate(path, media_type, cache, mtime, size)
            pending.set_result(result)
            return result
        except BaseException as exc:
            pending.set_exception(exc)
            raise
        finally:
            with self._state_lock:
                del self._pending[request_key]

    def _load_or_generate(self, path, media_type, cache, mtime, size):
        if safe_path(cache, self.cache_dir.parent):
            try:
                with cache.open("rb") as stream:
                    data = stream.read(_IMAGE_LIMIT + 1)
                if len(data) <= _IMAGE_LIMIT and (mime := _image_type(data)):
                    return data, mime
            except OSError:
                pass

        pdf_version = (path, mtime, size) if media_type == "PDF" else None
        if pdf_version is not None:
            with self._state_lock:
                if pdf_version in self._failed_pdfs:
                    self._failed_pdfs.move_to_end(pdf_version)
                    return None

        # The common generation limit also caps PDF PowerShell children across all repositories.
        with self._GENERATION_SLOTS:
            result = self._generate_thumbnail(path, media_type, cache, mtime, size)
        if result is None and pdf_version is not None:
            with self._state_lock:
                self._failed_pdfs[pdf_version] = None
                if len(self._failed_pdfs) > self._PDF_FAILURE_LIMIT:
                    self._failed_pdfs.popitem(last=False)
        return result

    def _generate_thumbnail(self, path, media_type, cache, mtime, size):
        try:
            data = self._cover(path, media_type)
        except _COVER_ERRORS:
            return None
        if not data:
            return None
        jpeg = self._resize(data)
        if jpeg is not None:
            data, mime = jpeg, "image/jpeg"
        elif (media_type == "IMAGE" and len(data) > self.RAW_IMAGE_LIMIT) or not (mime := _image_type(data)):
            return None

        with self._cache_write_lock:
            try:
                if _cache_key(path)[1:3] == (mtime, size) and safe_path(cache, self.cache_dir.parent):
                    self.cache_dir.mkdir(exist_ok=True)
                    with staged_path(self.cache_dir, ".thumb-") as temp:
                        temp.write_bytes(data)
                        temp.replace(cache)
            except OSError:
                pass  # The generated cover can still be served when the cache is unavailable.
        return data, mime

    @classmethod
    def _cover(cls, path, media_type):
        if media_type == "IMAGE":
            limit = _IMAGE_LIMIT if Image is not None else cls.RAW_IMAGE_LIMIT
            with path.open("rb") as stream:
                data = stream.read(limit + 1)
            return data if len(data) <= limit else None
        if media_type == "COMIC":
            return ComicArchiveParser.read_page(path, 0)[0]
        if media_type == "EPUB":
            return cls._epub_cover(path)
        if media_type == "PDF":
            return cls._pdf_cover(path) or cls._windows_shell_thumbnail(path) or cls._windows_pdf_thumbnail(path)
        if media_type == "VIDEO":
            return cls._windows_shell_thumbnail(path) or cls._ffmpeg_video_thumbnail(path)
        if media_type in ("WORD", "PPT"):
            return cls._windows_shell_thumbnail(path, thumbnail_only=True)
        return None

    @staticmethod
    def _windows_shell_thumbnail(path, size=360, *, thumbnail_only=False):
        if sys.platform != "win32" or Image is None:
            return None

        import ctypes as ct
        from ctypes import wintypes as wt

        ole32, shell32, gdi32 = ct.windll.ole32, ct.windll.shell32, ct.windll.gdi32
        ole32.CoInitializeEx.argtypes = (ct.c_void_p, wt.DWORD)
        ole32.CoInitializeEx.restype = wt.LONG  # Read the raw HRESULT, including RPC_E_CHANGED_MODE.
        ole32.CoUninitialize.argtypes = ()
        ole32.CoUninitialize.restype = None
        shell32.SHCreateItemFromParsingName.argtypes = (wt.LPCWSTR, ct.c_void_p, ct.c_void_p, ct.POINTER(ct.c_void_p))
        shell32.SHCreateItemFromParsingName.restype = wt.LONG
        gdi32.DeleteObject.argtypes = (wt.HGDIOBJ,)
        gdi32.DeleteObject.restype = wt.BOOL

        initialized = ole32.CoInitializeEx(None, 2)  # COINIT_APARTMENTTHREADED
        if initialized < 0 and initialized & 0xFFFFFFFF != 0x80010106:  # RPC_E_CHANGED_MODE
            return None
        factory = ct.c_void_p()
        release = None
        try:
            iid = uuid.UUID("bcc18b79-ba16-442f-80c4-8a59c30c463b").bytes_le  # IShellItemImageFactory
            result = shell32.SHCreateItemFromParsingName(str(path), None, iid, ct.byref(factory))
            if not factory:
                return None
            vtable = ct.cast(factory, ct.POINTER(ct.POINTER(ct.c_void_p))).contents
            release = ct.WINFUNCTYPE(wt.ULONG, ct.c_void_p)(vtable[2])
            if result < 0:
                return None
            get_image = ct.WINFUNCTYPE(wt.LONG, ct.c_void_p, wt.SIZE, wt.DWORD,
                                       ct.POINTER(wt.HBITMAP))(vtable[3])

            def get_bitmap(flags):
                bitmap = wt.HBITMAP()
                try:
                    if get_image(factory, wt.SIZE(size, size), flags, ct.byref(bitmap)) >= 0 and bitmap:
                        return PcThumbnailManager._windows_bitmap_image(gdi32, bitmap, size)
                    return None
                finally:
                    if bitmap:
                        gdi32.DeleteObject(bitmap)

            image = get_bitmap(0x08)  # SIIGBF_THUMBNAILONLY
            if image is None and not thumbnail_only:
                image = get_bitmap(0x00)  # SIIGBF_RESIZETOFIT can also return a file icon.
                if image is not None:
                    file_icon = get_bitmap(0x04)  # SIIGBF_ICONONLY
                    if file_icon is not None and image == file_icon:
                        return None
            if image is not None:
                output = io.BytesIO()
                image.save(output, "JPEG", quality=90)
                return output.getvalue()
            return None
        except (OSError, ValueError):
            return None
        finally:
            try:
                if release is not None:
                    release(factory)
            finally:
                if initialized in (0, 1):  # S_OK or S_FALSE; balance only this call's COM reference.
                    ole32.CoUninitialize()

    @staticmethod
    def _windows_bitmap_image(gdi32, bitmap, size):
        import ctypes as ct
        from ctypes import wintypes as wt

        class Bitmap(ct.Structure):
            _fields_ = [("type", wt.LONG), ("width", wt.LONG), ("height", wt.LONG), ("stride", wt.LONG),
                        ("planes", wt.WORD), ("bits_per_pixel", wt.WORD), ("bits", ct.c_void_p)]

        class BitmapInfoHeader(ct.Structure):
            _fields_ = [("size", wt.DWORD), ("width", wt.LONG), ("height", wt.LONG), ("planes", wt.WORD),
                        ("bits_per_pixel", wt.WORD), ("compression", wt.DWORD), ("image_size", wt.DWORD),
                        ("x_resolution", wt.LONG), ("y_resolution", wt.LONG), ("colors_used", wt.DWORD),
                        ("colors_important", wt.DWORD)]

        gdi32.GetObjectW.argtypes = (wt.HGDIOBJ, ct.c_int, ct.c_void_p)
        gdi32.GetObjectW.restype = ct.c_int
        gdi32.CreateCompatibleDC.argtypes = (wt.HDC,)
        gdi32.CreateCompatibleDC.restype = wt.HDC
        gdi32.DeleteDC.argtypes = (wt.HDC,)
        gdi32.DeleteDC.restype = wt.BOOL
        gdi32.GetDIBits.argtypes = (wt.HDC, wt.HBITMAP, wt.UINT, wt.UINT, ct.c_void_p, ct.c_void_p, wt.UINT)
        gdi32.GetDIBits.restype = ct.c_int

        info = Bitmap()
        if not gdi32.GetObjectW(bitmap, ct.sizeof(info), ct.byref(info)):
            return None
        width, height = info.width, info.height
        if not (0 < width <= size and 0 < height <= size):
            return None
        dc = gdi32.CreateCompatibleDC(None)
        if not dc:
            return None
        try:
            header = BitmapInfoHeader(ct.sizeof(BitmapInfoHeader), width, -height, 1, 32)
            pixels = ct.create_string_buffer(width * height * 4)
            if gdi32.GetDIBits(dc, bitmap, 0, height, pixels, ct.byref(header), 0) == height:
                return Image.frombytes("RGB", (width, height), pixels.raw, "raw", "BGRX")
            return None
        finally:
            gdi32.DeleteDC(dc)

    @staticmethod
    def _windows_pdf_thumbnail(path):
        if sys.platform != "win32":
            return None

        # Windows.Data.Pdf can render page one when Explorer has no PDF thumbnail provider.
        executable = Path(os.environ.get("SystemRoot", r"C:\Windows")) / "System32/WindowsPowerShell/v1.0/powershell.exe"
        script = """
        $ErrorActionPreference = 'Stop'
        Add-Type -AssemblyName System.Runtime.WindowsRuntime
        $storageFile = [Windows.Storage.StorageFile,Windows.Storage,ContentType=WindowsRuntime]
        $pdfDocument = [Windows.Data.Pdf.PdfDocument,Windows.Data.Pdf,ContentType=WindowsRuntime]
        $stream = [Windows.Storage.Streams.InMemoryRandomAccessStream,Windows.Storage.Streams,ContentType=WindowsRuntime]::new()
        $options = [Windows.Data.Pdf.PdfPageRenderOptions,Windows.Data.Pdf,ContentType=WindowsRuntime]::new()
        $options.BitmapEncoderId = [Windows.Graphics.Imaging.BitmapEncoder,Windows.Graphics.Imaging,ContentType=WindowsRuntime]::JpegEncoderId
        $ops = [System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
            $_.Name -eq 'AsTask' -and $_.GetParameters().Length -eq 1
        }
        $asResult = $ops | Where-Object { $_.IsGenericMethod -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' }
        $asAction = $ops | Where-Object { -not $_.IsGenericMethod }
        function Wait-Result($operation, $type) {
            $task = $asResult.MakeGenericMethod($type).Invoke($null, @($operation))
            $task.GetAwaiter().GetResult()
        }
        $page = $null
        try {
            $file = Wait-Result ($storageFile::GetFileFromPathAsync($env:MYREADER_PDF_THUMB_PATH)) $storageFile
            $pdf = Wait-Result ($pdfDocument::LoadFromFileAsync($file)) $pdfDocument
            if (!$pdf.PageCount) { exit 1 }
            $page = $pdf.GetPage(0)
            if ($page.Size.Width -ge $page.Size.Height) { $options.DestinationWidth = 360 }
            else { $options.DestinationHeight = 360 }
            $task = $asAction.Invoke($null, @($page.RenderToStreamAsync($stream, $options)))
            [void]$task.GetAwaiter().GetResult()
            $inputStream = [System.IO.WindowsRuntimeStreamExtensions]::AsStreamForRead($stream.GetInputStreamAt(0))
            try { $inputStream.CopyTo([Console]::OpenStandardOutput()) }
            finally { $inputStream.Dispose() }
        } finally {
            if ($page) { $page.Dispose() }
            $stream.Dispose()
        }
        """
        command = base64.b64encode(script.encode("utf-16le")).decode("ascii")
        try:
            result = subprocess.run(
                [str(executable), "-NoProfile", "-NonInteractive", "-EncodedCommand", command],
                env={**os.environ, "MYREADER_PDF_THUMB_PATH": str(path)},
                stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=8,
                creationflags=subprocess.CREATE_NO_WINDOW,
            )
        except (OSError, subprocess.TimeoutExpired):
            return None
        return result.stdout if result.returncode == 0 and _image_type(result.stdout) == "image/jpeg" else None

    @classmethod
    def _ffmpeg_video_thumbnail(cls, path):
        executable = shutil.which("ffmpeg")
        if executable is None:
            return None
        for offset in ("00:00:01", "0"):
            try:
                result = subprocess.run([
                    executable, "-nostdin", "-loglevel", "error", "-ss", offset,
                    "-protocol_whitelist", "file,pipe", "-i", str(path), "-map", "0:V:0", "-frames:v", "1",
                    "-vf", f"scale={cls.WIDTH}:-1", "-f", "image2pipe", "-vcodec", "mjpeg", "pipe:1",
                ], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=8,
                    creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
            except (OSError, subprocess.TimeoutExpired):
                return None
            if result.returncode == 0 and _image_type(result.stdout) == "image/jpeg":
                return result.stdout
        return None

    @classmethod
    def _resize(cls, data):
        if Image is None:
            return None
        try:
            with cls._PILLOW_OPEN_LOCK, warnings.catch_warnings():
                warnings.simplefilter("error", Image.DecompressionBombWarning)
                source = Image.open(io.BytesIO(data))
            with source:
                if source.width * source.height > 40_000_000:
                    return None
                if source.format == "JPEG":
                    source.draft("RGB", (cls.WIDTH, cls.WIDTH))
                image = ImageOps.exif_transpose(source)
                has_alpha = "A" in image.getbands() or "transparency" in image.info
                mode = "RGBA" if has_alpha else "RGB"
                if image.mode != mode:
                    image = image.convert(mode)
                width = min(cls.WIDTH, image.width)
                height = max(1, round(image.height * width / image.width))
                if width != image.width:
                    resampling = getattr(Image, "Resampling", Image).LANCZOS
                    image = image.resize((width, height), resampling, reducing_gap=3.0)
                if has_alpha:
                    background = Image.new("RGB", image.size, "white")
                    background.paste(image, mask=image.getchannel("A"))
                    image = background
                output = io.BytesIO()
                image.save(output, "JPEG", quality=87)
                return output.getvalue()
        except (OSError, ValueError, Image.DecompressionBombError, Image.DecompressionBombWarning):
            return None

    @staticmethod
    def _epub_cover(path):
        with _open_image_zip(path) as archive:
            entries = [entry for entry in archive.infolist() if _image_member(entry)]
            images = {entry.filename: entry for entry in entries}
            preferred = []
            try:
                rootfile = _first(_xml(archive, "META-INF/container.xml"), "rootfile")
                opf_path = _zip_target("", rootfile.get("full-path", "")) if rootfile is not None else None
                if opf_path:
                    opf = _xml(archive, opf_path)
                    manifest = _first(opf, "manifest")
                    items = list(_children(manifest, "item")) if manifest is not None else []
                    cover_ids = {meta.get("content") for meta in _descendants(opf, "meta") if meta.get("name") == "cover"}
                    explicit = [item for item in items if "cover-image" in item.get("properties", "").split()]
                    explicit.extend(item for item in items if item.get("id") in cover_ids)
                    preferred.extend(_zip_target(posixpath.dirname(opf_path), item.get("href", "")) for item in explicit)
            except (KeyError, ValueError, ET.ParseError):
                pass
            preferred.extend(sorted((name for name in images if name.casefold().startswith("oebps/images/")),
                                    key=_natural_key))
            for name in dict.fromkeys(preferred):
                if entry := images.get(name):
                    try:
                        data = archive.read(entry)
                    except _IMAGE_ARCHIVE_ERRORS:
                        continue
                    if _image_type(data):
                        return data
        return None

    @classmethod
    def _pdf_cover(cls, path):
        with path.open("rb") as source:
            if not source.read(8).startswith(b"%PDF-"):
                return None
            with mmap.mmap(source.fileno(), 0, access=mmap.ACCESS_READ) as pdf:
                search = 0
                while (token := pdf.find(b"/DCTDecode", search)) != -1:
                    search = token + len(b"/DCTDecode")
                    filter_start = pdf.rfind(b"/Filter", max(0, token - 512), token)
                    if filter_start < 0:
                        continue
                    image_filter = cls._PDF_FILTER.match(pdf, filter_start, search + 512)
                    if image_filter is None or image_filter.end() < search:
                        continue
                    dictionary_start = pdf.rfind(b"<<", max(0, filter_start - 8192), filter_start)
                    stream = cls._PDF_STREAM.search(pdf, image_filter.end(), search + 8192)
                    if dictionary_start < 0 or stream is None or b"endobj" in pdf[dictionary_start:stream.start()]:
                        continue
                    start = stream.end()
                    if pdf[start:start + 2] != b"\xff\xd8":
                        continue
                    length = cls._PDF_LENGTH.search(pdf, dictionary_start, stream.start())
                    if length:
                        finish = start + int(length[1])
                        trailer = pdf[finish:finish + 32].lstrip(cls._PDF_WHITESPACE)
                        if finish > start + _IMAGE_LIMIT or not trailer.startswith(b"endstream"):
                            continue
                    else:
                        end = cls._PDF_STREAM_END.search(pdf, start, start + _IMAGE_LIMIT + 32)
                        if not end:
                            continue
                        finish = end.start()
                    while finish > start and pdf[finish - 1] in cls._PDF_WHITESPACE:
                        finish -= 1
                    if 4 <= finish - start <= _IMAGE_LIMIT and pdf[finish - 2:finish] == b"\xff\xd9":
                        return pdf[start:finish]
        return None


class PcReadingStats:
    @staticmethod
    def record(records, data):
        item_id, title, media_type = (data.get(key) for key in ("itemId", "title", "mediaType"))
        if not all(isinstance(value, str) and value.strip() for value in (item_id, title, media_type)):
            raise ValueError("Item ID, title and media type are required")
        seconds, units = data.get("seconds"), data.get("units")
        if any(type(value) not in (int, float) for value in (seconds, units)):
            raise ValueError("Session seconds and units must be numbers")
        seconds, units = max(0, min(43_200, int(seconds))), max(0, int(units))
        media_type = media_type.strip().upper()
        ended_at = time.time()
        day = datetime.fromtimestamp(ended_at).date().isoformat()
        daily = dict(records.get("daily", {}))
        bucket = daily.get(day, {})
        daily[day] = {"seconds": bucket.get("seconds", 0) + seconds, "units": bucket.get("units", 0) + units,
                      "sessions": bucket.get("sessions", 0) + 1}
        formats = dict(records.get("byMediaType", {}))
        formats[media_type] = formats.get(media_type, 0) + seconds
        session = {"itemId": item_id, "title": title, "mediaType": media_type, "seconds": seconds,
                   "units": units, "endedAt": int(ended_at * 1000)}
        recent = [session, *records.get("recentSessions", [])[:39]]
        return {"daily": daily, "byMediaType": formats, "recentSessions": recent}

    @staticmethod
    def summary(records):
        today = datetime.fromtimestamp(time.time()).date()
        daily = records.get("daily", {})

        def seconds_on(day):
            return daily.get(day.isoformat(), {}).get("seconds", 0)

        heatmap = []
        for offset in range(27, -1, -1):
            day = today - timedelta(days=offset)
            seconds = seconds_on(day)
            level = sum(seconds >= threshold for threshold in (1, 300, 900, 1800))
            heatmap.append({"date": day.isoformat(), "seconds": seconds, "level": level})
        streak, day = 0, today
        if not seconds_on(day):
            day -= timedelta(days=1)
        while seconds_on(day) > 0:
            streak += 1
            day -= timedelta(days=1)
        return {"totalSeconds": sum(bucket.get("seconds", 0) for bucket in daily.values()),
                "todaySeconds": heatmap[-1]["seconds"], "streakDays": streak,
                "totalSessions": sum(bucket.get("sessions", 0) for bucket in daily.values()),
                "heatmap28": heatmap, "last7Days": heatmap[-7:], "byMediaType": records.get("byMediaType", {}),
                "recentSessions": records.get("recentSessions", [])}


class _ReadableHtml(HTMLParser):
    BLOCKS = frozenset("address article aside blockquote div dd dl dt figcaption figure footer h1 h2 h3 h4 h5 h6 header hr li main ol p pre section table tr ul".split())
    SKIP = frozenset(("head", "script", "style", "template", "noscript", "svg"))

    def __init__(self, skip_classes=()):
        super().__init__(convert_charrefs=True)
        self.parts = []
        self.hidden = []
        self.skip_classes = frozenset(skip_classes)
        self.heading = None
        self.heading_parts = []
        self.title_parts = []
        self.in_title = False

    def handle_starttag(self, tag, attrs):
        tag = tag.rsplit(":", 1)[-1]
        if (tag in self.SKIP or (self.hidden and tag == self.hidden[-1])
                or (not self.hidden and tag not in _VOID_TAGS
                    and self.skip_classes.intersection((dict(attrs).get("class") or "").split()))):
            self.hidden.append(tag)
        if tag == "title":
            self.in_title = True
        if self.hidden:
            return
        if tag in self.BLOCKS or tag == "br":
            self.parts.append("\n" if tag == "br" else "\n\n")
        elif tag in ("td", "th"):
            self.parts.append(" ")
        if re.fullmatch(r"h[1-6]", tag) and not self.heading_parts:
            self.heading = tag

    def handle_endtag(self, tag):
        tag = tag.rsplit(":", 1)[-1]
        if tag == "title":
            self.in_title = False
        if self.hidden:
            if self.hidden[-1] == tag:
                self.hidden.pop()
            return
        if tag == self.heading:
            self.heading = None
        if tag in self.BLOCKS:
            self.parts.append("\n\n")

    def handle_data(self, data):
        if self.in_title and not any(tag in self.hidden for tag in ("script", "style")):
            self.title_parts.append(data)
        if not self.hidden:
            data = re.sub(r"\s+", " ", data)
            self.parts.append(data)
            if self.heading:
                self.heading_parts.append(data)

    @property
    def text(self):
        return re.sub(r"\n{3,}", "\n\n", re.sub(r" *\n *", "\n", "".join(self.parts))).strip()

    @property
    def title(self):
        return " ".join("".join(self.heading_parts or self.title_parts).split())


def _readable_html(markup, *, skip_classes=()):
    parsed = _ReadableHtml(skip_classes)
    parsed.feed(markup)
    parsed.close()
    return parsed


_EPUB_ASSET_TYPES = {**_IMAGE_TYPES, ".svg": "image/svg+xml"}


def _epub_asset_name(name):
    return (len(name) <= 4096 and not re.search(r"[\\:\x00-\x1f\x7f]", name)
            and all(part not in ("", ".", "..") for part in name.split("/"))
            and posixpath.splitext(name)[1].lower() in _EPUB_ASSET_TYPES)


def _epub_asset_entry(archive, name):
    if not _epub_asset_name(name):
        raise FileNotFoundError("Invalid EPUB image path")
    entry = archive.getinfo(name)
    if (entry.filename != entry.orig_filename or stat.S_ISLNK(entry.external_attr >> 16)
            or not 0 < entry.file_size <= _IMAGE_LIMIT or entry.compress_size > _IMAGE_LIMIT + 1024 * 1024
            or entry.flag_bits & 1 or entry.compress_type not in (ZIP_STORED, ZIP_DEFLATED)):
        raise FileNotFoundError("EPUB image is not a readable file")
    return entry


class _EpubChapterHtml(HTMLParser):
    TAGS = frozenset("p h1 h2 h3 h4 h5 h6 b strong i em u s sub sup blockquote hr br pre code div "
                     "figure figcaption ul ol li dl dt dd table thead tbody tr th td ruby rp rt".split())
    VOID = frozenset(("br", "hr"))
    OMIT = frozenset(("head", "script", "style", "template", "noscript", "iframe", "object", "audio", "video"))

    def __init__(self, archive, chapter, asset_url):
        super().__init__(convert_charrefs=True)
        self.archive = archive
        self.base = posixpath.dirname(chapter)
        self.asset_url = asset_url
        self.parts = []
        self.open_tags = []
        self.hidden = []

    def handle_starttag(self, tag, attrs):
        tag = tag.rsplit(":", 1)[-1]
        if tag in self.OMIT:
            self.hidden.append(tag)
        if self.hidden:
            return
        if tag in ("img", "image"):
            attrs = dict(attrs)
            ref = attrs.get("src") or attrs.get("xlink:href") or attrs.get("href")
            if ref:
                try:
                    name = _zip_target(self.base, ref.strip())
                    if name:
                        _epub_asset_entry(self.archive, name)
                        src = html.escape(self.asset_url(name), quote=True)
                        alt = html.escape(attrs.get("alt") or "", quote=True)
                        self.parts.append(f'<img src="{src}" alt="{alt}" loading="lazy" decoding="async">')
                except (KeyError, ValueError, FileNotFoundError):
                    pass
        elif tag in self.TAGS and len(self.open_tags) < 128:
            attr_str = ""
            if tag in ("td", "th") and attrs:
                for k, v in attrs:
                    if k in ("colspan", "rowspan") and v and v.isdigit() and 1 < int(v) <= 32:
                        attr_str += f' {k}="{int(v)}"'
            self.parts.append(f"<{tag}{attr_str}>")
            if tag not in self.VOID:
                self.open_tags.append(tag)

    def handle_endtag(self, tag):
        tag = tag.rsplit(":", 1)[-1]
        if self.hidden:
            if self.hidden[-1] == tag:
                self.hidden.pop()
            return
        if tag in self.open_tags:
            while self.open_tags:
                current = self.open_tags.pop()
                self.parts.append(f"</{current}>")
                if current == tag:
                    break

    def handle_data(self, data):
        if not self.hidden:
            self.parts.append(html.escape(data, quote=False))

    def cleaned_html(self):
        self.close()
        self.parts.extend(f"</{tag}>" for tag in reversed(self.open_tags))
        return "".join(self.parts).strip()


class TextBookParser:
    CHAPTER = re.compile(
        r"^[ \t\u3000]*[\[【(（]?(?:第[ \t]*[零〇一二三四五六七八九十百千万萬两兩壹贰貳叁參肆伍陆陸柒捌玖拾佰仟\d]+"
        r"[ \t]*[章回节節卷部篇集]|(?:序[章言]?|楔子|引子|尾声|尾聲|后记|後記)(?=$|[ \t\u3000:：】])|番外"
        r"|(?:chapter|part|book|volume|section)[ \t]+"
        r"(?:\d+|[IVXLCDM]+|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|"
        r"thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty)\b"
        r"|prologue\b|epilogue\b|preface\b)[^\n]{0,75}[ \t]*$",
        re.I | re.M,
    )
    _COMMON_HAN = frozenset(
        "的一是了我不人在有他这這个個们們中来來上大为為和国國地到以说說时時要就出会會可也你对對"
        "生能而子那得于於着著下自之年过過发發后後作里裡用道行所然家种種事成方多经經天去看学學"
        "法如都同现現当當没沒动動面起只加心前把还還什又从從知文力全其好小些新情想开開声聲见見"
        "长長两兩间間样樣问問已手话話明回因第章回故事这是這是世界小说小說你好简簡体體中文测试測試"
        "繁體閱讀阅读測試文字內容内容台臺灣湾龍龙風风雲云書书萬万無无時间間見门門"
    )

    @staticmethod
    def _score(text):
        score = 0
        for char in text:
            point = ord(char)
            if char == "\ufffd" or (unicodedata.category(char)[0] == "C" and char not in "\n\r\t"):
                score -= 12
            elif char in TextBookParser._COMMON_HAN:
                score += 4
            elif 0x4e00 <= point <= 0x9fff:
                score += 1
            elif char in "。！？、，：；「」『』《》…":
                score += 3
            elif char.isascii():
                score += 2
            elif unicodedata.category(char)[0] in "LMN":
                score += 0.5
        return score / max(1, len(text))

    @classmethod
    def detect_and_decode(cls, raw_bytes, manual_charset="auto"):
        """Return (decoded text, codec name). Honor a BOM or an explicit codec."""
        if not isinstance(manual_charset, str):
            raise ValueError("Invalid charset")
        charset = manual_charset.strip().lower()
        if charset and charset != "auto":
            try:
                codec = codecs.lookup(charset).name
                return raw_bytes.decode(codec, errors="replace").lstrip("\ufeff"), codec
            except (LookupError, UnicodeError) as exc:
                raise ValueError("Unsupported charset") from exc
        for bom, codec in ((codecs.BOM_UTF8, "utf-8"), (codecs.BOM_UTF16_LE, "utf-16-le"),
                           (codecs.BOM_UTF16_BE, "utf-16-be")):
            if raw_bytes.startswith(bom):
                return raw_bytes[len(bom):].decode(codec, errors="replace"), codec
        if not re.search(br"[\x00-\x08\x0b\x0e-\x1f\x7f]", raw_bytes):
            try:
                return raw_bytes.decode("utf-8"), "utf-8"
            except UnicodeDecodeError:
                pass
        candidates = []
        sample = raw_bytes[:65536]
        for codec in ("utf-8", "gb18030", "big5", "utf-16-le", "utf-16-be"):
            try:
                data = codecs.getincrementaldecoder(codec)().decode(sample, final=len(sample) == len(raw_bytes))
            except UnicodeDecodeError:
                continue
            score = cls._score(data[:16384])
            # UTF-16 without BOM needs positive evidence, especially for even-length DBCS.
            if codec.startswith("utf-16"):
                score -= 0.5 if b"\0" not in raw_bytes[:16384] else 0
            candidates.append((score, codec))
        for _, codec in sorted(candidates, key=lambda candidate: -candidate[0]):
            try:
                return raw_bytes.decode(codec), codec
            except UnicodeDecodeError:
                continue
        return raw_bytes.decode("utf-8", errors="replace"), "utf-8"

    @classmethod
    def parse(cls, path, charset="auto"):
        chapters, detected = cls._cached(*_cache_key(path), charset)
        return {"charset": detected, "chapters": [
            {"index": i, "title": title, "content": content, "text": content}
            for i, (title, content, _) in enumerate(chapters)
        ]}

    @classmethod
    def chapters(cls, path, charset="auto"):
        chapters, detected = cls._cached(*_cache_key(path), charset)
        return {"charset": detected, "chapters": [
            {"index": i, "title": title} for i, (title, _, _) in enumerate(chapters)
        ]}

    @classmethod
    def chapter(cls, path, index, charset="auto", *, asset_url=None):
        chapters, detected = cls._cached(*_cache_key(path), charset)
        if not 0 <= index < len(chapters):
            raise IndexError("Chapter not found")
        title, content, member = chapters[index]
        result = {"index": index, "title": title, "content": content, "text": content, "charset": detected}
        if member is not None and asset_url is not None:
            with _open_image_zip(path) as archive:
                markup, _ = cls.detect_and_decode(_member_bytes(archive, member, XML_LIMIT))
                parser = _EpubChapterHtml(archive, member, asset_url)
                parser.feed(markup)
                result["html"] = parser.cleaned_html()
        return result

    @staticmethod
    @contextmanager
    def open_epub_asset(path, name):
        with _open_image_zip(path) as archive:
            entry = _epub_asset_entry(archive, name)
            mime = _EPUB_ASSET_TYPES[posixpath.splitext(name)[1].lower()]
            if mime == "image/svg+xml":
                data = _xml_bytes(archive, name)
                root = ET.fromstring(data)
                if root.tag not in ("svg", "{http://www.w3.org/2000/svg}svg"):
                    raise FileNotFoundError("EPUB asset is not an SVG image")
                yield io.BytesIO(data), len(data), mime
                return
            with archive.open(entry) as stream:
                if _image_type(stream.peek(32)) != mime:
                    raise FileNotFoundError("EPUB asset image format does not match its name")
                yield stream, entry.file_size, mime

    @classmethod
    def _parse_uncached(cls, path, charset):
        if path.suffix.lower() == ".epub":
            return tuple(cls._epub(path)), "utf-8"
        text, detected = cls.detect_and_decode(path.read_bytes(), charset)
        text = text.replace("\r\n", "\n").replace("\r", "\n")
        headings = list(cls.CHAPTER.finditer(text))
        if headings:
            chapters = []
            if text[:headings[0].start()].strip():
                chapters.append(("Introduction", text[:headings[0].start()].strip(), None))
            for i, heading in enumerate(headings):
                end = headings[i + 1].start() if i + 1 < len(headings) else len(text)
                chapters.append((heading.group().strip(), text[heading.end():end].strip(), None))
            return tuple(chapters), detected
        chapters = []
        start = 0
        while start < len(text):
            # UTF-8 has at most four bytes per character. Take a bounded window.
            block = text[start:start + 12288].encode("utf-8")
            span = len(block[:12288].decode("utf-8", errors="ignore"))
            end = start + span
            if end < len(text):
                newline = text.rfind("\n", start + span // 2, end)
                if newline >= 0:
                    end = newline + 1
            chapters.append((f"Part {len(chapters) + 1}", text[start:end].strip(), None))
            start = end
        return tuple(chapters or [(path.stem, "", None)]), detected

    _CACHE_MAX_ENTRIES = 12
    _CACHE_MAX_BYTES = 48 * 1024 * 1024
    _CACHE_LOCK = threading.RLock()
    _CACHE_ENTRIES = OrderedDict()  # key -> (result, byte_cost)
    _CACHE_BYTES = 0
    _CACHE_HITS = 0
    _CACHE_MISSES = 0

    @classmethod
    def _estimate_cost(cls, result):
        chapters, _ = result
        return sum(len(title.encode("utf-8", "ignore")) + len(content.encode("utf-8", "ignore")) + 64
                   for title, content, _ in chapters)

    class _CachedAccessor:
        def __call__(self, path, mtime, size, ctime, charset):
            key = (path, mtime, size, ctime, charset)
            with TextBookParser._CACHE_LOCK:
                entry = TextBookParser._CACHE_ENTRIES.get(key)
                if entry is not None:
                    TextBookParser._CACHE_ENTRIES.move_to_end(key)
                    TextBookParser._CACHE_HITS += 1
                    return entry[0]
                TextBookParser._CACHE_MISSES += 1
            result = TextBookParser._parse_uncached(path, charset)
            cost = TextBookParser._estimate_cost(result)
            if cost <= TextBookParser._CACHE_MAX_BYTES:
                with TextBookParser._CACHE_LOCK:
                    if key not in TextBookParser._CACHE_ENTRIES:
                        while (TextBookParser._CACHE_ENTRIES and
                               (len(TextBookParser._CACHE_ENTRIES) >= TextBookParser._CACHE_MAX_ENTRIES or
                                TextBookParser._CACHE_BYTES + cost > TextBookParser._CACHE_MAX_BYTES)):
                            _, (_, evicted_cost) = TextBookParser._CACHE_ENTRIES.popitem(last=False)
                            TextBookParser._CACHE_BYTES = max(0, TextBookParser._CACHE_BYTES - evicted_cost)
                        TextBookParser._CACHE_ENTRIES[key] = (result, cost)
                        TextBookParser._CACHE_BYTES += cost
            return result

        @staticmethod
        def cache_clear():
            with TextBookParser._CACHE_LOCK:
                TextBookParser._CACHE_ENTRIES.clear()
                TextBookParser._CACHE_BYTES = 0
                TextBookParser._CACHE_HITS = 0
                TextBookParser._CACHE_MISSES = 0

        @staticmethod
        def cache_info():
            with TextBookParser._CACHE_LOCK:
                return {
                    "hits": TextBookParser._CACHE_HITS,
                    "misses": TextBookParser._CACHE_MISSES,
                    "currsize": len(TextBookParser._CACHE_ENTRIES),
                    "maxsize": TextBookParser._CACHE_MAX_ENTRIES,
                    "currbytes": TextBookParser._CACHE_BYTES,
                    "maxbytes": TextBookParser._CACHE_MAX_BYTES,
                }

    _cached = _CachedAccessor()

    @staticmethod
    def _epub(path):
        with _open_image_zip(path) as archive:
            container = _xml(archive, "META-INF/container.xml")
            rootfile = _first(container, "rootfile")
            opf_path = _zip_target("", rootfile.get("full-path", "")) if rootfile is not None else None
            if not opf_path:
                raise ValueError("EPUB package document is missing")
            opf = _xml(archive, opf_path)
            base = posixpath.dirname(opf_path)
            manifest = {entry.get("id"): entry for entry in _descendants(opf, "item")}
            spine = _first(opf, "spine")
            if spine is None:
                raise ValueError("EPUB spine is missing")
            titles = {}
            toc_items = sorted(manifest.values(), key=lambda item: "nav" not in item.get("properties", "").split())
            for item in toc_items:
                is_nav = "nav" in item.get("properties", "").split()
                is_ncx = item.get("media-type") == "application/x-dtbncx+xml" or item.get("id") == spine.get("toc")
                if not (is_nav or is_ncx):
                    continue
                toc = _zip_target(base, item.get("href", ""))
                if not toc:
                    continue
                try:
                    tree = _xml(archive, toc)
                except (KeyError, ET.ParseError):
                    continue
                toc_base = posixpath.dirname(toc)
                if is_nav:
                    nav = next((node for node in _descendants(tree, "nav")
                                if "toc" in _attribute(node, "type").split()
                                or node.get("role") == "doc-toc"), None)
                    if nav is None:
                        nav = _first(tree, "nav")
                    if nav is not None:
                        for link in _descendants(nav, "a"):
                            target = _zip_target(toc_base, link.get("href", ""))
                            titles.setdefault(target, " ".join("".join(link.itertext()).split()))
                else:
                    for point in _descendants(tree, "navPoint"):
                        node = next(_children(point, "content"), None)
                        label = next(_children(point, "navLabel"), None)
                        if node is not None and label is not None:
                            target = _zip_target(toc_base, node.get("src", ""))
                            titles.setdefault(target, " ".join("".join(label.itertext()).split()))
            chapters = []
            names = set(archive.namelist())
            for ref in _children(spine, "itemref"):
                item = manifest.get(ref.get("idref"))
                entry = _zip_target(base, item.get("href", "")) if item is not None else None
                if entry not in names:
                    continue
                markup = _member_bytes(archive, entry, XML_LIMIT)
                decoded, _ = TextBookParser.detect_and_decode(markup)
                page = _readable_html(decoded)
                chapters.append((titles.get(entry) or page.title or f"Chapter {len(chapters) + 1}", page.text, entry))
            return chapters

    @classmethod
    def search(cls, path, query, charset="auto", limit=60):
        if not isinstance(query, str):
            raise ValueError("Invalid search query")
        query = query.strip()
        if not query or limit <= 0:
            return []
        chapters, _ = cls._cached(*_cache_key(path), charset)
        needle = re.compile(re.escape(query), re.I)
        hits = []
        for i, (title, text, _) in enumerate(chapters):
            for match in needle.finditer(text):
                snippet = text[max(0, match.start() - 45):match.end() + 65]
                hits.append({"chapterIndex": i, "chapterTitle": title, "snippet": " ".join(snippet.split())})
                if len(hits) >= limit:
                    return hits
        return hits



def _relationships(archive, member):
    base, file = posixpath.split(member)
    try:
        xml = _xml(archive, posixpath.join(base, "_rels", file + ".rels"))
    except KeyError:
        return {}
    return {rel.get("Id"): _zip_target(base, rel.get("Target", ""))
            for rel in _descendants(xml, "Relationship")
            if rel.get("TargetMode", "").lower() != "external"}


def _drawing_text(paragraph):
    return "".join(node.text or "" if _local(node.tag) == "t" else "\n"
                   for node in paragraph.iter() if _local(node.tag) in ("t", "br"))


class PptxParser:
    @classmethod
    def parse(cls, path):
        return copy.deepcopy(cls._cached(*_cache_key(path)))

    @classmethod
    @lru_cache(maxsize=24)
    def _cached(cls, path, mtime, size, ctime):
        with ZipFile(path) as archive:
            names = set(archive.namelist())
            presentation = "ppt/presentation.xml"
            width, height = 12192000, 6858000
            ordered = []
            if presentation in names:
                tree = _xml(archive, presentation)
                dimensions = _first(tree, "sldSz")
                if dimensions is not None:
                    width = int(dimensions.get("cx", width))
                    height = int(dimensions.get("cy", height))
                    if width <= 0 or height <= 0:
                        raise ValueError("Invalid slide dimensions")
                rels = _relationships(archive, presentation)
                for slide in _descendants(tree, "sldId"):
                    name = rels.get(_rel_id(slide))
                    if name in names and name.startswith("ppt/slides/"):
                        ordered.append(name)
            if not ordered:
                numeric = [(int(match[1]), name) for name in names
                           if (match := re.fullmatch(r"ppt/slides/slide(\d+)\.xml", name))]
                ordered = [name for _, name in sorted(numeric)]
            slides = [cls._slide(archive, name, i, width, height, names)
                      for i, name in enumerate(ordered)]
            return {"aspectRatio": width / height, "slides": slides}

    @staticmethod
    def _rect(node, width, height):
        xfrm = _first(node, "xfrm")
        if xfrm is None:
            return None
        offset = next(_children(xfrm, "off"), None)
        extent = next(_children(xfrm, "ext"), None)
        if offset is None or extent is None:
            return None
        try:
            return {"left": int(offset.get("x", "0")) / width, "top": int(offset.get("y", "0")) / height,
                    "width": int(extent.get("cx", "0")) / width, "height": int(extent.get("cy", "0")) / height}
        except ValueError:
            return None

    @classmethod
    def _slide(cls, archive, member, index, width, height, names):
        tree = _xml(archive, member)
        rels = _relationships(archive, member)
        title = ""
        bg_color = None
        bg_el = _first(tree, "bg")
        if bg_el is not None:
            srgb = _first(bg_el, "srgbClr")
            if srgb is not None and re.fullmatch(r"[0-9A-Fa-f]{6}", srgb.get("val", "")):
                bg_color = "#" + srgb.get("val")
        paragraphs, images, tables, elements = [], [], [], []
        for node in tree.iter():
            kind = _local(node.tag)
            if kind == "sp":
                body = next(_children(node, "txBody"), None)
                if body is None:
                    continue
                lines = []
                styled_paras = []
                for p in _children(body, "p"):
                    text = _drawing_text(p).strip()
                    if not text:
                        continue
                    p_pr = next(_children(p, "pPr"), None)
                    algn = p_pr.get("algn", "") if p_pr is not None else ""
                    r_pr = _first(p, "rPr")
                    bold = bool(r_pr is not None and r_pr.get("b") in ("1", "true"))
                    sz = None
                    if r_pr is not None and (r_pr.get("sz") or "").isdigit():
                        sz = max(10, min(44, round(int(r_pr.get("sz")) / 100)))
                    clr_el = _first(r_pr, "srgbClr") if r_pr is not None else None
                    color = ("#" + clr_el.get("val")) if clr_el is not None and re.fullmatch(r"[0-9A-Fa-f]{6}", clr_el.get("val", "")) else None
                    lines.append(text)
                    styled_paras.append({"text": text, "align": algn, "bold": bold, "fontSize": sz, "color": color})
                if not lines:
                    continue
                placeholder = _first(node, "ph")
                is_title = placeholder is not None and placeholder.get("type") in ("title", "ctrTitle")
                if is_title and not title:
                    title = " ".join(lines)
                paragraphs.extend(lines)
                elements.append({"type": "text", "isTitle": is_title, "paragraphs": lines,
                                 "styledParagraphs": styled_paras, "rect": cls._rect(node, width, height)})
            elif kind == "pic":
                blip = _first(node, "blip")
                entry = rels.get(_rel_id(blip, "embed")) if blip is not None else None
                if entry in names and entry.startswith("ppt/media/"):
                    image = {"mediaName": entry.removeprefix("ppt/media/"), "rect": cls._rect(node, width, height)}
                    images.append(image)
                    elements.append({"type": "image", **image})
            elif kind == "graphicFrame":
                table = _first(node, "tbl")
                if table is not None:
                    rows = [["\n".join(_drawing_text(p) for p in _descendants(cell, "p")).strip()
                             for cell in _children(row, "tc")] for row in _children(table, "tr")]
                    tables.append(rows)
                    elements.append({"type": "table", "rows": rows, "rect": cls._rect(node, width, height)})
        notes = ""
        notes_member = next((entry for entry in rels.values()
                             if entry in names and entry.startswith("ppt/notesSlides/")), None)
        if notes_member:
            notes_tree = _xml(archive, notes_member)
            lines = []
            for shape in _descendants(notes_tree, "sp"):
                placeholder = _first(shape, "ph")
                if placeholder is None or placeholder.get("type") in ("body", "obj", None):
                    lines.extend(_drawing_text(p).strip() for p in _descendants(shape, "p"))
            if _first(notes_tree, "sp") is None:
                lines.extend(_drawing_text(p).strip() for p in _descendants(notes_tree, "p"))
            notes = "\n".join(filter(None, lines))
        return {"index": index, "title": title or (paragraphs[0] if paragraphs else f"Slide {index + 1}"),
                "backgroundColor": bg_color,
                "paragraphs": paragraphs, "texts": paragraphs, "text": "\n".join(paragraphs),
                "images": [image["mediaName"] for image in images],
                "tables": tables, "notes": notes, "speakerNotes": notes, "elements": elements}

    @staticmethod
    @contextmanager
    def open_media(path, media_name):
        name = media_name.removeprefix("ppt/media/")
        if not name or "\\" in name or "\0" in name or any(part in ("", ".", "..") for part in name.split("/")):
            raise ValueError("Invalid media name")
        with ZipFile(path) as archive:
            entry = archive.getinfo("ppt/media/" + name)
            if entry.file_size > 64 * 1024 * 1024:
                raise ValueError("Slide media exceeds the size limit")
            with archive.open(entry) as content:
                yield content, entry.file_size

    @classmethod
    def read_media(cls, path, media_name):
        with cls.open_media(path, media_name) as (content, _):
            return content.read()


class DocxParser:
    DOCUMENT = "word/document.xml"
    TEXT_NODES = {"t": None, "tab": "\t", "br": "\n", "cr": "\n"}

    @classmethod
    def _text(cls, element):
        namespace = element.tag.rpartition("}")[0]
        return "".join((node.text or "") if local == "t" else cls.TEXT_NODES[local]
                       for node in element.iter() if node.tag.rpartition("}")[0] == namespace
                       and (local := _local(node.tag)) in cls.TEXT_NODES)

    @staticmethod
    def _format(paragraph, tag):
        return any(_attribute(node, "val").lower() not in ("0", "false", "off")
                   for node in _descendants(paragraph, tag))

    @classmethod
    def parse(cls, path):
        with ZipFile(path) as archive:
            names = set(archive.namelist())
            root = _xml(archive, cls.DOCUMENT)
            rels = _relationships(archive, cls.DOCUMENT)
        body = _first(root, "body")
        if body is None:
            raise ValueError("DOCX document body is missing")
        paragraphs = []
        images = []
        blocks = []
        tables = []
        for child in body:
            local = _local(child.tag)
            if local == "p":
                props = next(_children(child, "pPr"), None)
                pstyle = _first(props, "pStyle") if props is not None else None
                style = _attribute(pstyle, "val") if pstyle is not None else ""
                heading = re.match(r"(?:[1-9]$|heading|title|subtitle|标题|標題)", style, re.I)
                outline = _first(props, "outlineLvl") if props is not None else None
                is_heading = bool(heading) or (
                    outline is not None and re.fullmatch(r"[0-8]", _attribute(outline, "val")) is not None
                )
                p_obj = {"index": len(paragraphs), "text": cls._text(child), "style": style,
                         "isHeading": is_heading, "bold": cls._format(child, "b"),
                         "italic": cls._format(child, "i")}
                paragraphs.append(p_obj)
                if p_obj["text"] or not any(_local(el.tag) in ("blip", "imagedata") for el in child.iter()):
                    blocks.append({"type": "paragraph", **p_obj})
                for el in child.iter():
                    tag = _local(el.tag)
                    rid = ""
                    if tag == "blip":
                        rid = _rel_id(el, "embed") or _attribute(el, "embed")
                    elif tag == "imagedata":
                        rid = _rel_id(el, "id") or _attribute(el, "id")
                    target = rels.get(rid) if rid else None
                    if target and target in names and target.startswith("word/media/"):
                        media_name = target.removeprefix("word/media/")
                        images.append(media_name)
                        blocks.append({"type": "image", "mediaName": media_name})
            elif local == "tbl":
                rows = [["\n".join(cls._text(p) for p in _children(cell, "p"))
                         for cell in _children(row, "tc")] for row in _children(child, "tr")]
                tables.append(rows)
                blocks.append({"type": "table", "rows": rows})
        return {"paragraphs": paragraphs, "tables": tables, "images": images, "blocks": blocks}

    @staticmethod
    @contextmanager
    def open_media(path, media_name):
        name = media_name.removeprefix("word/media/")
        if not name or "\\" in name or "\0" in name or any(part in ("", ".", "..") for part in name.split("/")):
            raise ValueError("Invalid media name")
        with ZipFile(path) as archive:
            entry = archive.getinfo("word/media/" + name)
            if entry.file_size > 32 * 1024 * 1024:
                raise ValueError("DOCX media exceeds the size limit")
            with archive.open(entry) as content:
                yield content, entry.file_size

    @classmethod
    def save_paragraphs(cls, path, new_paragraphs):
        path = Path(path)
        if not isinstance(new_paragraphs, list):
            raise ValueError("Paragraphs must be an array")
        edits = {}
        for i, entry in enumerate(new_paragraphs):
            index, value = (entry.get("index", i), entry.get("text")) if isinstance(entry, dict) else (i, entry)
            if type(index) is not int or index < 0 or index in edits or not isinstance(value, str):
                raise ValueError("Paragraph edits require a unique non-negative index and text")
            value = value.replace("\r\n", "\n").replace("\r", "\n")
            if re.search(r"[\x00-\x08\x0b\x0c\x0e-\x1f\ud800-\udfff\ufffe\uffff]", value):
                raise ValueError("Paragraph contains characters that XML cannot store")
            edits[index] = value
        original = _cache_key(path)
        with staged_path(path.parent) as temp:
            with ZipFile(path) as source:
                # DOM serialization retains lexical prefixes, including those named by mc:Ignorable.
                with minidom.parseString(_xml_bytes(source, cls.DOCUMENT)) as doc:
                    namespace = doc.documentElement.namespaceURI
                    body = next(iter(doc.getElementsByTagNameNS(namespace, "body")), None)
                    if body is None:
                        raise ValueError("DOCX document body is missing")
                    paragraphs = [node for node in body.childNodes if node.nodeType == Node.ELEMENT_NODE
                                  and node.namespaceURI == namespace and node.localName == "p"]
                    if any(i >= len(paragraphs) for i in edits):
                        raise ValueError("Paragraph index does not exist")
                    changed = False
                    for index, value in edits.items():
                        changed |= cls._edit_paragraph(doc, paragraphs[index], value)
                    if not changed:
                        return
                    document_xml = doc.toxml(encoding="utf-8")
                with ZipFile(temp, "w") as target:
                    target.comment = source.comment
                    for entry in source.infolist():
                        if entry.filename == cls.DOCUMENT:
                            target.writestr(copy.copy(entry), document_xml)
                        else:
                            with source.open(entry) as incoming, target.open(copy.copy(entry), "w") as outgoing:
                                copy_chunks(incoming, outgoing)
            if _cache_key(path) != original:
                raise OSError("DOCX changed while it was being edited")
            shutil.copymode(path, temp)
            temp.replace(path)

    @classmethod
    def _edit_paragraph(cls, doc, paragraph, value):
        ns = paragraph.namespaceURI
        prefix = f"{paragraph.prefix}:" if paragraph.prefix else ""
        nodes = [node for node in paragraph.getElementsByTagNameNS(ns, "*")
                 if node.localName in cls.TEXT_NODES and node.parentNode.localName == "r"]
        parts = ["".join(child.data for child in node.childNodes
                         if child.nodeType in (Node.TEXT_NODE, Node.CDATA_SECTION_NODE))
                 if node.localName == "t" else cls.TEXT_NODES[node.localName] for node in nodes]
        old = "".join(parts)
        if value == old:
            return False

        def write_part(parent, anchor, text):
            for part in re.split(r"([\t\n])", text):
                if not part:
                    continue
                tag = {"\t": "tab", "\n": "br"}.get(part, "t")
                node = doc.createElementNS(ns, prefix + tag)
                if tag == "t":
                    node.setAttributeNS("http://www.w3.org/XML/1998/namespace", "xml:space", "preserve")
                    node.appendChild(doc.createTextNode(part))
                parent.insertBefore(node, anchor)

        if not nodes:
            run = doc.createElementNS(ns, prefix + "r")
            paragraph.appendChild(run)
            write_part(run, None, value)
            return True

        # Keep unaffected runs and place replacement text between the unchanged prefix and suffix.
        begin = 0
        while begin < min(len(old), len(value)) and old[begin] == value[begin]:
            begin += 1
        end, new_end = len(old), len(value)
        while end > begin and new_end > begin and old[end - 1] == value[new_end - 1]:
            end -= 1
            new_end -= 1
        remaining = value[begin:new_end]
        start = 0
        for node, part in zip(nodes, parts):
            stop = start + len(part)
            insertion = begin == end and start <= begin <= stop
            if insertion or (stop > begin and start < end):
                left = max(0, begin - start)
                right = min(len(part), end - start)
                length = len(remaining) if stop >= end else right - left
                new_part = part[:left] + remaining[:length] + part[right:]
                remaining = remaining[length:]
                if new_part != part and node.localName == "t" and not re.search(r"[\t\n]", new_part):
                    while node.firstChild:
                        node.removeChild(node.firstChild)
                    if new_part:
                        node.appendChild(doc.createTextNode(new_part))
                    if new_part != new_part.strip():
                        node.setAttributeNS("http://www.w3.org/XML/1998/namespace", "xml:space", "preserve")
                elif new_part != part:
                    parent = node.parentNode
                    write_part(parent, node, new_part)
                    parent.removeChild(node)
                if insertion:
                    break
            start = stop
        return True


class PcVideoTranscoder:
    """Detect browser-incompatible containers/codecs and stream live ffmpeg remux/transcode."""

    COMPATIBLE_VIDEO_CODECS = frozenset({"h264", "avc1", "vp8", "vp9", "av1"})
    COMPATIBLE_AUDIO_CODECS = frozenset({"aac", "mp3", "opus", "vorbis", "mp4a"})
    INCOMPATIBLE_AUDIO_CODECS = frozenset({"ac3", "eac3", "dts", "dca", "truehd", "mlp", "flac", "wmapro", "wmav2", "wmav1"})
    INCOMPATIBLE_VIDEO_CODECS = frozenset({"hevc", "h265", "mpeg2video", "mpeg4", "msmpeg4v3", "msmpeg4v2", "wmv3", "vc1"})
    INCOMPATIBLE_CONTAINERS = frozenset({".mkv", ".avi"})

    @staticmethod
    def find_ffmpeg():
        return shutil.which("ffmpeg")

    @staticmethod
    def find_ffprobe():
        return shutil.which("ffprobe")

    @classmethod
    def decide_strategy(cls, path, video_codec="", audio_codec=""):
        suffix = Path(path).suffix.lower()
        v = (video_codec or "").strip().lower()
        a = (audio_codec or "").strip().lower()
        if v in cls.INCOMPATIBLE_VIDEO_CODECS or (v and v not in cls.COMPATIBLE_VIDEO_CODECS):
            return "transcode_video"
        if a in cls.INCOMPATIBLE_AUDIO_CODECS or a.startswith("pcm_") or (a and a not in cls.COMPATIBLE_AUDIO_CODECS):
            return "transcode_audio"
        if suffix in cls.INCOMPATIBLE_CONTAINERS:
            return "remux"
        return "direct"

    @classmethod
    def probe(cls, path):
        path = Path(path)
        ffmpeg_bin = cls.find_ffmpeg()
        ffprobe_bin = cls.find_ffprobe()
        suffix = path.suffix.lower()
        video_codec = ""
        audio_codec = ""
        duration = 0.0
        subtitle_tracks = []
        if ffprobe_bin and path.is_file():
            try:
                res = subprocess.run(
                    [ffprobe_bin, "-v", "quiet", "-print_format", "json", "-show_format", "-show_streams", str(path)],
                    stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=10,
                    creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
                )
                if res.returncode == 0:
                    payload = json.loads(res.stdout.decode("utf-8", errors="replace"))
                    fmt = payload.get("format") or {}
                    try:
                        duration = float(fmt.get("duration") or 0.0)
                    except (TypeError, ValueError):
                        duration = 0.0
                    for stream in payload.get("streams") or []:
                        kind = stream.get("codec_type")
                        codec = (stream.get("codec_name") or "").lower()
                        if kind == "video" and not video_codec:
                            video_codec = codec
                        elif kind == "audio" and not audio_codec:
                            audio_codec = codec
                        elif kind == "subtitle":
                            tags = stream.get("tags") or {}
                            subtitle_tracks.append({
                                "index": len(subtitle_tracks),
                                "streamIndex": int(stream.get("index", len(subtitle_tracks))),
                                "codec": codec,
                                "language": tags.get("language", ""),
                                "title": tags.get("title", ""),
                            })
            except (OSError, subprocess.SubprocessError, ValueError):
                pass
        strategy = cls.decide_strategy(path, video_codec, audio_codec)
        return {
            "container": suffix.lstrip("."),
            "videoCodec": video_codec,
            "audioCodec": audio_codec,
            "duration": duration,
            "subtitleTracks": subtitle_tracks,
            "ffmpegAvailable": bool(ffmpeg_bin),
            "needsTranscode": strategy != "direct",
            "strategy": strategy,
        }

    @classmethod
    def build_transcode_cmd(cls, ffmpeg_bin, path, strategy, start_sec=0.0):
        cmd = [str(ffmpeg_bin), "-nostdin", "-loglevel", "error"]
        if start_sec and start_sec > 0:
            cmd.extend(["-ss", f"{float(start_sec):.3f}"])
        cmd.extend(["-i", str(path)])
        if strategy == "remux":
            cmd.extend(["-map", "0:v:0?", "-map", "0:a:0?", "-c", "copy"])
        elif strategy == "transcode_audio":
            cmd.extend(["-map", "0:v:0?", "-map", "0:a:0?", "-c:v", "copy", "-c:a", "aac", "-b:a", "192k"])
        else:
            cmd.extend([
                "-map", "0:v:0?", "-map", "0:a:0?",
                "-c:v", "libx264", "-preset", "veryfast", "-crf", "22", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-b:a", "192k",
            ])
        cmd.extend(["-movflags", "frag_keyframe+empty_moov+default_base_moof", "-f", "mp4", "pipe:1"])
        return cmd

    @classmethod
    def extract_subtitle_vtt(cls, path, stream_index):
        ffmpeg_bin = cls.find_ffmpeg()
        if not ffmpeg_bin:
            raise ValueError("ffmpeg is unavailable for embedded subtitle extraction")
        idx = int(stream_index)
        if idx < 0:
            raise ValueError("Invalid subtitle stream index")
        res = subprocess.run(
            [str(ffmpeg_bin), "-nostdin", "-loglevel", "error", "-i", str(path),
             "-map", f"0:{idx}", "-f", "webvtt", "pipe:1"],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=20,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        if res.returncode != 0:
            raise ValueError("Failed to extract embedded subtitle track")
        return res.stdout.decode("utf-8", errors="replace")

    @staticmethod
    def ass_to_vtt(raw_text):
        """Convert .ass/.ssa dialogue events into clean WebVTT text."""
        def norm_ts(ts):
            m = re.match(r"^\s*(\d+):(\d{2}):(\d{2})[.:](\d{1,3})\s*$", ts or "")
            if not m:
                return None
            h, mm, ss, frac = m.groups()
            ms = frac.ljust(3, "0")[:3] if len(frac) != 2 else frac + "0"
            return f"{int(h):02d}:{mm}:{ss}.{ms}"

        lines = ["WEBVTT", ""]
        in_events = False
        fields = ["layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text"]
        for raw_line in str(raw_text or "").replace("\r\n", "\n").replace("\r", "\n").split("\n"):
            line = raw_line.strip()
            if not line:
                continue
            if line.startswith("[") and line.endswith("]"):
                in_events = line.lower() == "[events]"
                continue
            if not in_events:
                continue
            if line.lower().startswith("format:"):
                fields = [part.strip().lower() for part in line.split(":", 1)[1].split(",")]
                continue
            if line.lower().startswith("dialogue:"):
                payload = line.split(":", 1)[1].lstrip()
                parts = payload.split(",", max(0, len(fields) - 1))
                if len(parts) < len(fields):
                    continue
                row = dict(zip(fields, parts))
                start = norm_ts(row.get("start"))
                end = norm_ts(row.get("end"))
                text = row.get("text", "")
                if not start or not end:
                    continue
                text = re.sub(r"\{[^}]*\}", "", text)
                text = text.replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ").strip()
                if text:
                    lines.append(f"{start} --> {end}")
                    lines.append(text)
                    lines.append("")
        return "\n".join(lines)


def _jpeg_dimensions(stream):
    if stream.read(2) != b"\xff\xd8":
        raise ValueError("Invalid JPEG header")
    sof = {0xc0, 0xc1, 0xc2, 0xc3, 0xc5, 0xc6, 0xc7, 0xc9, 0xca, 0xcb, 0xcd, 0xce, 0xcf}
    while stream.read(1) == b"\xff":
        marker = stream.read(1)
        while marker == b"\xff":
            marker = stream.read(1)
        if not marker or marker in (b"\xd9", b"\xda"):
            break
        if marker[0] in (0x01, *range(0xd0, 0xd9)):
            continue
        raw = stream.read(2)
        if len(raw) != 2:
            break
        length = int.from_bytes(raw, "big")
        if length < 2:
            break
        if marker[0] in sof and length >= 8:
            raw = stream.read(6)
            if len(raw) == 6:
                precision, height, width, components = struct.unpack(">BHHB", raw)
                if width and height:
                    return width, height, components, precision
            break
        stream.seek(length - 2, os.SEEK_CUR)
    raise ValueError("JPEG dimensions are missing")


class ImageExifReader:
    @staticmethod
    def read(path):
        path = Path(path)
        result = {"fileSizeBytes": path.stat().st_size, "camera": "", "dateTaken": "", "exposure": ""}
        if Image is not None:
            try:
                with Image.open(path) as img:
                    result.update(width=img.width, height=img.height, format=img.format)
                    data = img.getexif()
                    tags = {ExifTags.TAGS.get(key, key): val for key, val in data.items()}
                    try:
                        tags.update({ExifTags.TAGS.get(key, key): val for key, val in data.get_ifd(34665).items()})
                    except (OSError, ValueError, TypeError):
                        pass
                    make, model = str(tags.get("Make", "")).strip(), str(tags.get("Model", "")).strip()
                    result["camera"] = model if make and model.casefold().startswith(make.casefold()) else " ".join(filter(None, (make, model)))
                    result["dateTaken"] = str(tags.get("DateTimeOriginal") or tags.get("DateTime") or "")
                    exposure = tags.get("ExposureTime")
                    if exposure:
                        if hasattr(exposure, "numerator") and hasattr(exposure, "denominator"):
                            result["exposure"] = f"{exposure.numerator}/{exposure.denominator} s"
                        elif isinstance(exposure, tuple) and len(exposure) == 2:
                            result["exposure"] = f"{exposure[0]}/{exposure[1]} s"
                        else:
                            result["exposure"] = f"{exposure} s"
                    return result
            except (OSError, ValueError, SyntaxError, TypeError):
                pass
        with path.open("rb") as stream:
            header = stream.read(24)
            if header.startswith(b"\x89PNG\r\n\x1a\n\0\0\0\rIHDR") and len(header) == 24:
                width, height = struct.unpack(">II", header[16:24])
                if not width or not height:
                    raise ValueError("Invalid PNG dimensions")
                return dict(result, width=width, height=height, format="PNG")
            stream.seek(0)
            width, height, _, _ = _jpeg_dimensions(stream)
            return dict(result, width=width, height=height, format="JPEG")

    parse = read



class TaskCancelled(Exception):
    pass


class _TaskReporter:
    def __init__(self, manager, task_id, cancelled):
        self.manager = manager
        self.task_id = task_id
        self.cancelled = cancelled

    def update(self, progress, detail=""):
        progress = min(float(progress), 1) if math.isfinite(progress) and progress >= 0 else -1
        detail = str(detail)
        with self.manager._lock:
            state = self.manager._tasks[self.task_id]
            if (state["progress"], state["detail"]) == (progress, detail):
                return
            state.update(progress=progress, detail=detail)
        self.manager._notify_change()

    def is_cancelled(self):
        return self.cancelled.is_set()

    def check_cancelled(self):
        if self.is_cancelled():
            raise TaskCancelled("Cancelled")


class PcBackgroundTaskManager:
    def __init__(self, receipt_file=None, *, on_change=None):
        self._lock = threading.RLock()
        self._pool = ThreadPoolExecutor(max_workers=3, thread_name_prefix="MyReader work")
        self._pools = {
            "network": ThreadPoolExecutor(max_workers=2, thread_name_prefix="MyReader network"),
            "subscriptions": ThreadPoolExecutor(max_workers=1, thread_name_prefix="MyReader subscriptions"),
            "storage": ThreadPoolExecutor(max_workers=1, thread_name_prefix="MyReader storage"),
        }
        self._tasks = {}
        self._events = {}
        self._receipt_file = receipt_file
        self._on_change = on_change
        if receipt_file and receipt_file.is_file():
            try:
                for task in json.loads(receipt_file.read_text(encoding="utf-8")):
                    if task["status"] == "RUNNING":
                        task.update(status="FAILED", detail="Interrupted by server shutdown",
                                    resultMessage="Interrupted by server shutdown", finishedAt=int(time.time() * 1000))
                    self._tasks[task["id"]] = task
            except (OSError, TypeError, ValueError, KeyError):
                self._tasks.clear()

    def _save(self):
        if self._receipt_file:
            atomic_json(self._receipt_file, list(self._tasks.values()))

    def _notify_change(self):
        if self._on_change is not None:
            self._on_change()

    def enqueue(self, kind, title, subtitle, runner, *, on_done=None, persist_start=True, lane=None):
        task_id = uuid.uuid4().hex
        event = threading.Event()
        with self._lock:
            self._tasks[task_id] = {
                "id": task_id, "kind": kind, "title": title, "subtitle": subtitle,
                "status": "RUNNING", "detail": "", "progress": 0, "createdAt": int(time.time() * 1000),
                "finishedAt": None, "resultId": None, "resultMessage": "",
            }
            self._events[task_id] = event
            try:
                if persist_start:
                    self._save()
                self._pools.get(lane, self._pool).submit(self._run, task_id, event, runner, on_done)
            except Exception:
                self._tasks.pop(task_id)
                self._events.pop(task_id)
                raise
        self._notify_change()
        return task_id

    def _run(self, task_id, event, runner, on_done):
        reporter = _TaskReporter(self, task_id, event)
        try:
            reporter.check_cancelled()
            result = runner(reporter)
            if isinstance(result, dict):
                result_id = result.get("resultId")
                message = result.get("resultMessage", "")
            elif isinstance(result, tuple) and len(result) == 2:
                result_id, message = result
            else:
                result_id, message = None, str(result) if result is not None else ""
            fields = {"status": "COMPLETED", "progress": 1, "resultId": result_id, "resultMessage": message}
        except TaskCancelled as exc:
            fields = {"status": "CANCELLED", "detail": str(exc), "resultMessage": str(exc)}
        except Exception as exc:
            message = str(exc) or type(exc).__name__
            fields = {"status": "FAILED", "detail": message, "resultMessage": message}
        if on_done:
            try:
                on_done()
            except Exception as exc:
                message = str(exc) or type(exc).__name__
                fields = {"status": "FAILED", "detail": message, "resultMessage": message}
        try:
            with self._lock:
                self._tasks[task_id].update(fields, finishedAt=int(time.time() * 1000))
                self._events.pop(task_id, None)
                self._save()
        finally:
            self._notify_change()

    def list_tasks(self):
        with self._lock:
            return [dict(task) for task in reversed(self._tasks.values())]

    def relocate_receipts(self, path):
        with self._lock:
            self._receipt_file = path

    def cancel(self, task_id):
        with self._lock:
            event = self._events.get(task_id)
            changed = event is not None and not event.is_set()
            if changed:
                event.set()
        if changed:
            self._notify_change()
        return event is not None

    def clear_finished(self):
        with self._lock:
            finished = [key for key, task in self._tasks.items() if task["status"] != "RUNNING"]
            for key in finished:
                del self._tasks[key]
            self._save()
        if finished:
            self._notify_change()
        return len(finished)

    def close(self):
        with self._lock:
            for event in self._events.values():
                event.set()
        self._pool.shutdown(wait=True)
        for pool in self._pools.values():
            pool.shutdown(wait=True)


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
    def analyze(cls, items, storage_dirs, vault_dir):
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
        duplicates = [
            {"mediaType": media, "sizeBytes": size, "count": len(group), "items": group}
            for (media, size), group in sorted(sizes.items(), key=lambda entry: (-entry[0][1], entry[0][0]))
            if len(group) >= 2
        ]
        largest = sorted(largest, key=lambda item: -item["sizeBytes"])[:15]
        app_bytes = sum(bucket["bytes"] for bucket in buckets.values())
        return {"freeBytes": usage.free, "totalBytes": usage.total, "deviceFreeBytes": usage.free,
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



class _ClassicPdf:
    """Read a single classic xref revision. Other PDF layouts use the copy fallback."""
    OBJECT_START = re.compile(rb"(\d+)\s+(\d+)\s+obj\b")
    STREAM_START = re.compile(rb"\s*(<<(?:(?!<<|>>).)*>>)\s*stream(?:\r\n|\r|\n)", re.S)
    INDEX_ENTRY = re.compile(rb"(\d{10})\s+(\d{5})\s+([nf])\s*")

    @staticmethod
    def _line(pdf):
        start = pdf.tell()
        end = pdf.find(b"\n", start, min(len(pdf), start + CHUNK_SIZE))
        if end < 0:
            raise ValueError("Malformed PDF xref line")
        pdf.seek(end + 1)
        return pdf[start:end + 1]

    def __init__(self, pdf):
        tail = pdf[max(0, len(pdf) - CHUNK_SIZE):]
        footer = re.search(rb"startxref\s+(\d+)\s+%%EOF\s*\Z", tail)
        if not footer:
            raise ValueError("Missing PDF xref")
        self.xref = int(footer[1])
        if not 0 < self.xref < len(pdf):
            raise ValueError("Invalid PDF xref offset")
        pdf.seek(self.xref)
        if self._line(pdf).strip() != b"xref":
            raise ValueError("Unsupported PDF xref layout")
        self.entries = {}
        while True:
            line = self._line(pdf).strip()
            if line.startswith(b"trailer"):
                # Trailer can start on this line or the next one.
                same_line = line[len(b"trailer"):].strip()
                if same_line:
                    rest = same_line + b"\n" + pdf[pdf.tell():min(len(pdf), pdf.tell() + CHUNK_SIZE)]
                else:
                    rest = pdf[pdf.tell():min(len(pdf), pdf.tell() + CHUNK_SIZE)]
                trailer = re.match(rb"\s*(<<.*?>>)\s*startxref\b", rest, re.S)
                if not trailer or re.search(rb"/(?:Prev|XRefStm|Encrypt)\b", trailer[1]):
                    raise ValueError("Unsupported PDF trailer")
                self.trailer = trailer[1]
                break
            match = re.fullmatch(rb"(\d+)\s+(\d+)", line)
            if not match:
                raise ValueError("Invalid PDF xref section")
            first, count = map(int, match.groups())
            if count > 1_000_000 - len(self.entries):
                raise ValueError("PDF has too many xref entries")
            for number in range(first, first + count):
                match = self.INDEX_ENTRY.fullmatch(self._line(pdf))
                if not match or number in self.entries:
                    raise ValueError("Invalid PDF xref entry")
                self.entries[number] = (int(match[1]), int(match[2]), match[3])
        self.objects = sorted((offset, number, generation)
                              for number, (offset, generation, kind) in self.entries.items() if kind == b"n")
        if not self.objects or len({offset for offset, _, _ in self.objects}) != len(self.objects):
            raise ValueError("Missing or overlapping PDF objects")
        for offset, number, generation in self.objects:
            if not 0 < offset < self.xref:
                raise ValueError("Invalid PDF object offset")
            match = self.OBJECT_START.match(pdf[offset:offset + 64])
            if not match or (int(match[1]), int(match[2])) != (number, generation):
                raise ValueError("PDF xref does not match its objects")

    def jpeg_stream(self, pdf, offset, end):
        header = pdf[offset:min(end, offset + 8192)]
        obj = self.OBJECT_START.match(header)
        match = self.STREAM_START.match(header, obj.end())
        if not match:
            return None
        dictionary = match[1]
        if (re.search(rb"[%()<>]", dictionary[2:-2])
                or not re.search(rb"/Subtype\s*/Image\b", dictionary)
                or not re.search(rb"/Filter\s*(?:/DCTDecode\b|\[\s*/DCTDecode\s*\])", dictionary)
                or not re.search(rb"/ColorSpace\s*/Device(?:RGB|Gray)\b", dictionary)
                or not re.search(rb"/BitsPerComponent\s+8\b", dictionary)
                or re.search(rb"/(?:Decode|DecodeParms|Mask|SMask|ImageMask|SMaskInData|Alternates)\b", dictionary)):
            return None
        numeric = {}
        for key in (b"Length", b"Width", b"Height"):
            field = re.search(rb"/" + key + rb"\s+(\d+)\b(?!\s+\d+\s+R\b)", dictionary)
            if not field:
                return None
            numeric[key] = int(field[1])
        start = offset + match.end()
        finish = start + numeric[b"Length"]
        if (finish > end or not 4 <= numeric[b"Length"] <= 64 * 1024 * 1024
                or pdf[start:start + 2] != b"\xff\xd8" or pdf[finish - 2:finish] != b"\xff\xd9"
                or not re.match(rb"\s*endstream\b", pdf[finish:min(end, finish + 32)])):
            return None
        return match, start, finish, numeric

    def write_xref(self, output, new_offsets):
        startxref = output.tell()
        output.write(b"xref\n")
        previous = -2
        runs = []
        for number in sorted(self.entries):
            if number != previous + 1:
                runs.append([])
            runs[-1].append(number)
            previous = number
        for run in runs:
            output.write(f"{run[0]} {len(run)}\n".encode("ascii"))
            for number in run:
                offset, generation, kind = self.entries[number]
                offset = new_offsets.get(number, offset)
                output.write(b"%010d %05d %s \n" % (offset, generation, kind))
        output.write(b"trailer\n" + self.trailer + b"\nstartxref\n%d\n%%%%EOF\n" % startxref)


class PcPdfToolkit:
    PRESETS = {"quality": (2200, 85), "balanced": (1600, 72), "small": (1200, 60),
               "strong": (1000, 55), "extreme": (900, 48), "high_quality": (2200, 84),
               "compact": (1200, 56), "grayscale_doc": (1500, 64)}

    @staticmethod
    def get_pdf_info(path):
        size = Path(path).stat().st_size
        count = 0
        if size:
            with Path(path).open("rb") as stream, mmap.mmap(stream.fileno(), 0, access=mmap.ACCESS_READ) as pdf:
                for match in re.finditer(rb"/Type\s*/Pages\b", pdf):
                    dictionary = pdf[max(0, match.start() - 4096):min(size, match.end() + 4096)]
                    at = min(4096, match.start())
                    start = dictionary.rfind(b"<<", 0, at)
                    end = dictionary.find(b">>", at)
                    if start >= 0 and end >= 0:
                        found = re.search(rb"/Count\s+(\d{1,10})\b(?!\s+\d+\s+R\b)", dictionary[start:end])
                        if found:
                            count = max(count, int(found[1]))
                if not count:
                    count = sum(1 for _ in re.finditer(rb"/Type\s*/Page\b", pdf))
        return {"pageCount": count, "fileSizeBytes": size, "hasImageCompression": True}

    @staticmethod
    def _prepared_jpeg(path, quality):
        if Image is None:
            file = Path(path).open("rb")
            try:
                width, height, components, precision = _jpeg_dimensions(file)
                if components not in (1, 3) or precision != 8:
                    raise ValueError("This JPEG requires Pillow")
                file.seek(-2, os.SEEK_END)
                if file.read(2) != b"\xff\xd9":
                    raise ValueError("Incomplete JPEG")
                file.seek(0)
                return file, width, height, components, Path(path).stat().st_size
            except Exception:
                file.close()
                raise
        with Image.open(path) as img:
            converted = ImageOps.exif_transpose(img)
            if "A" in converted.getbands() or "transparency" in converted.info:
                rgba = converted.convert("RGBA")
                converted = Image.new("RGB", rgba.size, "white")
                converted.paste(rgba, mask=rgba.getchannel("A"))
            elif converted.mode != "L":
                converted = converted.convert("RGB")
            output = tempfile.SpooledTemporaryFile(max_size=2 * 1024 * 1024)
            try:
                converted.save(output, "JPEG", quality=quality, optimize=True)
                length = output.tell()
                output.seek(0)
                return output, converted.width, converted.height, len(converted.getbands()), length
            except Exception:
                output.close()
                raise

    @classmethod
    def build_images_to_pdf(cls, image_paths, output_path, jpeg_quality=85, reporter=None):
        paths = list(image_paths)
        if not paths:
            raise ValueError("Select at least one image")
        if not 1 <= jpeg_quality <= 100:
            raise ValueError("JPEG quality must be between 1 and 100")
        output_path = Path(output_path)
        with staged_path(output_path.parent) as temp:
            with temp.open("wb") as output:
                output.write(b"%PDF-1.4\n%\xe2\xe3\xcf\xd3\n")
                offsets = [0]

                def begin(number):
                    offsets.append(output.tell())
                    output.write(b"%d 0 obj\n" % number)

                begin(1)
                output.write(b"<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")
                begin(2)
                kids = b" ".join(b"%d 0 R" % (3 + i * 3) for i in range(len(paths)))
                output.write(b"<< /Type /Pages /Count %d /Kids [%s] >>\nendobj\n" % (len(paths), kids))
                for i, path in enumerate(paths):
                    if reporter:
                        reporter.check_cancelled()
                        reporter.update(i / len(paths), f"Image {i + 1} of {len(paths)}")
                    image, width, height, components, length = cls._prepared_jpeg(path, jpeg_quality)
                    with image:
                        page = 3 + i * 3
                        color = b"DeviceGray" if components == 1 else b"DeviceRGB"
                        scale = min(1, 14400 / max(width, height))
                        pw, ph = f"{width * scale:.5f}".encode("ascii"), f"{height * scale:.5f}".encode("ascii")
                        begin(page)
                        output.write(b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 %s %s] "
                                     b"/Resources << /XObject << /Im0 %d 0 R >> >> /Contents %d 0 R >>\nendobj\n"
                                     % (pw, ph, page + 1, page + 2))
                        begin(page + 1)
                        output.write(b"<< /Type /XObject /Subtype /Image /Width %d /Height %d "
                                     b"/ColorSpace /%s /BitsPerComponent 8 /Filter /DCTDecode /Length %d >>\nstream\n"
                                     % (width, height, color, length))
                        copy_chunks(image, output, length)
                        output.write(b"\nendstream\nendobj\n")
                        begin(page + 2)
                        content = b"q\n%s 0 0 %s 0 0 cm\n/Im0 Do\nQ\n" % (pw, ph)
                        output.write(b"<< /Length %d >>\nstream\n%sendstream\nendobj\n" % (len(content), content))
                startxref = output.tell()
                output.write(b"xref\n0 %d\n0000000000 65535 f \n" % len(offsets))
                for offset in offsets[1:]:
                    output.write(b"%010d 00000 n \n" % offset)
                output.write(b"trailer\n<< /Size %d /Root 1 0 R >>\nstartxref\n%d\n%%%%EOF\n" % (len(offsets), startxref))
            if reporter:
                reporter.check_cancelled()
            temp.replace(output_path)
        return {"pageCount": len(paths), "fileSizeBytes": output_path.stat().st_size}

    @staticmethod
    def _compress_image(data, numeric, max_dim, quality, grayscale):
        try:
            with Image.open(io.BytesIO(data)) as image:
                if (image.format != "JPEG" or image.mode not in ("L", "RGB")
                        or image.size != (numeric[b"Width"], numeric[b"Height"])):
                    return None
                if grayscale:
                    image = image.convert("L")
                image.thumbnail((max_dim, max_dim), getattr(Image, "Resampling", Image).LANCZOS)
                output = io.BytesIO()
                image.save(output, "JPEG", quality=quality, optimize=True, progressive=True)
                return output.getvalue(), image.width, image.height, image.mode
        except (OSError, ValueError, Image.DecompressionBombError):
            return None

    @staticmethod
    def _copy_pdf_range(pdf, output, start, end, reporter):
        for offset in range(start, end, CHUNK_SIZE):
            if reporter:
                reporter.check_cancelled()
            output.write(pdf[offset:min(end, offset + CHUNK_SIZE)])

    @classmethod
    def _rewrite(cls, source, output, max_dim, quality, grayscale, reporter):
        with mmap.mmap(source.fileno(), 0, access=mmap.ACCESS_READ) as pdf:
            if re.search(rb"/(?:ByteRange|Linearized)\b", pdf):
                return 0
            try:
                doc = _ClassicPdf(pdf)
            except ValueError:
                return 0
            cls._copy_pdf_range(pdf, output, 0, doc.objects[0][0], reporter)
            offsets = {}
            changed = 0
            for i, (offset, number, _) in enumerate(doc.objects):
                if reporter:
                    reporter.check_cancelled()
                offsets[number] = output.tell()
                end = doc.objects[i + 1][0] if i + 1 < len(doc.objects) else doc.xref
                stream = doc.jpeg_stream(pdf, offset, end)
                if stream:
                    match, start, finish, numeric = stream
                    compressed = cls._compress_image(pdf[start:finish], numeric, max_dim, quality, grayscale)
                    if compressed and len(compressed[0]) < finish - start:
                        data, width, height, mode = compressed
                        dictionary = match[1]
                        for key, value in ((b"Length", len(data)), (b"Width", width), (b"Height", height)):
                            dictionary = re.sub(rb"(/" + key + rb"\s+)\d+\b",
                                                lambda field: field[1] + str(value).encode("ascii"), dictionary, count=1)
                        color = b"/DeviceGray" if mode == "L" else b"/DeviceRGB"
                        dictionary = re.sub(rb"(/ColorSpace\s*)/Device(?:RGB|Gray)\b",
                                            lambda field: field[1] + color, dictionary, count=1)
                        output.write(pdf[offset:offset + match.start(1)])
                        output.write(dictionary)
                        output.write(pdf[offset + match.end(1):start])
                        output.write(data)
                        offset = finish
                        changed += 1
                cls._copy_pdf_range(pdf, output, offset, end, reporter)
                if reporter and stream:
                    reporter.update(min(end / len(pdf), 0.99), f"Processed {changed} JPEG images")
            if changed:
                doc.write_xref(output, offsets)
            return changed

    @classmethod
    def compress_pdf(cls, input_path, output_path, preset="balanced", max_dim=1600, jpeg_quality=72,
                     grayscale=False, reporter=None):
        input_path, output_path = Path(input_path), Path(output_path)
        if not 1 <= max_dim <= 20000 or not 1 <= jpeg_quality <= 100:
            raise ValueError("Invalid maximum dimension or JPEG quality")
        if preset not in cls.PRESETS:
            raise ValueError("Unknown compression preset")
        if max_dim == 1600 and jpeg_quality == 72:
            max_dim, jpeg_quality = cls.PRESETS[preset]
        with staged_path(output_path.parent) as temp:
            with input_path.open("rb") as source, temp.open("wb") as output:
                size = os.fstat(source.fileno()).st_size
                changed = 0
                if 0 < size < 10_000_000_000 and Image:
                    try:
                        changed = cls._rewrite(source, output, max_dim, jpeg_quality, grayscale, reporter)
                    except (OverflowError, ValueError):
                        # A memory map may be unavailable on a 32-bit interpreter.
                        changed = 0
                if not changed or output.tell() >= size:
                    changed = 0
                    output.seek(0)
                    output.truncate()
                    source.seek(0)
                    copy_chunks(source, output, size, reporter)
                final_size = output.tell()
            if reporter:
                reporter.check_cancelled()
            shutil.copymode(input_path, temp)
            temp.replace(output_path)
        return {"originalBytes": size, "outputBytes": final_size, "savedBytes": size - final_size,
                "imagesRecompressed": changed}



def _http_url(url):
    if not isinstance(url, str) or len(url) > 8192 or re.search(r"[\x00-\x20\\]", url):
        raise ValueError("Invalid HTTP URL")
    parsed = urlsplit(url)
    if parsed.scheme not in ("http", "https") or not parsed.hostname or parsed.username or parsed.password:
        raise ValueError("An HTTP or HTTPS URL without credentials is required")
    port = parsed.port or (443 if parsed.scheme == "https" else 80)
    return parsed, (parsed.scheme, parsed.hostname.lower(), port)


class _RedirectPolicy(HTTPRedirectHandler):
    def __init__(self, origin=None):
        self.origin = origin

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if self.origin is None or _http_url(newurl)[1] != self.origin:
            raise ValueError("Redirect is outside the configured host")
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def _network_get(url, timeout, origin=None, body=None):
    request = Request(url, data=body, headers={
        "User-Agent": "MyReader-PC/2.0", "Accept-Encoding": "identity",
        **({"Content-Type": "application/json"} if body is not None else {}),
    })
    return build_opener(ProxyHandler({}), _RedirectPolicy(origin)).open(request, timeout=timeout)


LEGADO_DOWNLOAD_LIMIT = 15 * 1024 * 1024
_WEB_PAGE_LIMIT = 4 * 1024 * 1024
_WEB_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) MyReader-PC/2.0"
_MANGADEX_USER_AGENT = "MyReader/2.7 (desktop reader)"
_CHROME_USER_AGENT = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                      "(KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36")
_TLS_CONTEXT = None
_HTTP_REDIRECTS = {301, 302, 303, 307, 308}
_TUN_FAKE_IP = ipaddress.ip_network("198.18.0.0/15")
_PUBLIC_DNS_NAME = re.compile(r"(?=.{1,253}\Z)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+"
                              r"[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?")
_NONPUBLIC_DNS_SUFFIXES = (".local", ".lan", ".localhost", ".home.arpa", ".test", ".example", ".invalid", ".onion")
_HEADER_NAME = re.compile(r"[!#$%&'*+.^_`|~0-9A-Za-z-]+")
_RESERVED_HEADERS = {"host", "connection", "transfer-encoding", "content-length", "accept-encoding",
                     "proxy-authorization", "proxy-connection", "upgrade", "expect", "te", "trailer"}


class WebDownloadTooLarge(ValueError):
    pass


class _WebConnectTimeout(TimeoutError):
    pass


def _public_addresses(host, port):
    name = host.lower().removesuffix(".")
    if name == "localhost" or name.endswith(".localhost"):
        raise PeerAddressForbidden("Only public HTTP addresses are allowed")
    allow_fake_ip = (_PUBLIC_DNS_NAME.fullmatch(name)
                     and not name.endswith(_NONPUBLIC_DNS_SUFFIXES))
    addresses = list(dict.fromkeys(socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)))
    if not addresses:
        raise URLError("Host has no addresses")
    for family, _, _, _, endpoint in addresses:
        if family not in (socket.AF_INET, socket.AF_INET6):
            raise PeerAddressForbidden("Only public HTTP addresses are allowed")
        address = ipaddress.ip_address(endpoint[0])
        # A TUN resolver can assign public hostnames a benchmark-range IPv4 address.
        if family == socket.AF_INET and allow_fake_ip and address in _TUN_FAKE_IP:
            continue
        # Exclude transition mechanisms as well as non-unicast and non-public space.
        if address.version == 6:
            address = address.ipv4_mapped or address
        if (address in _TUN_FAKE_IP or not address.is_global or address.is_multicast
                or (address.version == 6 and (address.sixtofour or address.teredo
                                              or address in ipaddress.ip_network("64:ff9b::/96")))):
            raise PeerAddressForbidden("Only public HTTP addresses are allowed")
    return addresses


def _web_headers(headers):
    if not isinstance(headers, dict):
        return {}
    return {key.lower(): value for key, value in headers.items()
            if isinstance(key, str) and _HEADER_NAME.fullmatch(key) and key.lower() not in _RESERVED_HEADERS
            and isinstance(value, str) and value
            and all(32 <= ord(char) <= 255 and ord(char) != 127 for char in value)}


def _public_fetch(url, deadline, limit, *, method="GET", body=None, headers=None, reporter=None, connect_timeout=None, cookies=None):
    """Resolve and validate each hop, then connect to the checked socket address."""
    global _TLS_CONTEXT
    headers = {"user-agent": _WEB_USER_AGENT, "accept-encoding": "identity", **_web_headers(headers)}
    for _ in range(6):
        _remaining_web_time(deadline)
        if reporter:
            reporter.check_cancelled()
        parsed, origin = _http_url(url)
        scheme, host, port = origin
        try:
            addresses = _public_addresses(host, port)
        except OSError as exc:
            if isinstance(exc, (PeerAddressForbidden, URLError)):
                raise
            raise URLError(exc) from exc

        connect_deadline = deadline if connect_timeout is None else min(deadline, time.monotonic() + connect_timeout)

        def connect_checked(_address, _timeout, _source_address):
            last_error = None
            for family, kind, protocol, _, endpoint in addresses:
                sock = socket.socket(family, kind, protocol)
                try:
                    sock.settimeout(_remaining_web_time(connect_deadline))
                    sock.connect(endpoint)
                    return sock
                except OSError as exc:
                    sock.close()
                    last_error = exc
            raise last_error

        if scheme == "https":
            if _TLS_CONTEXT is None:
                _TLS_CONTEXT = ssl.create_default_context()
            connection = HTTPSConnection(host, port, timeout=_remaining_web_time(deadline), context=_TLS_CONTEXT)
        else:
            connection = HTTPConnection(host, port, timeout=_remaining_web_time(deadline))
        connection._create_connection = connect_checked
        target = urlunsplit(("", "", quote(parsed.path or "/", safe="/%:@!$&'()*+,;=~"),
                             quote(parsed.query, safe="/%?:@!$&'()*+,;=~[]"), ""))
        try:
            try:
                connection.connect()
            except TimeoutError as exc:
                raise _WebConnectTimeout(str(exc)) from exc
            sock = connection.sock
            sock.settimeout(_remaining_web_time(deadline))
            hop_headers = headers
            if cookies is not None and (cookie := cookies.header(url, origin)):
                hop_headers = {**headers, "cookie": cookie}
            connection.request(method, target, body=body, headers=hop_headers)
            sock.settimeout(_remaining_web_time(deadline))
            with connection.getresponse() as response:
                if cookies is not None:
                    cookies.receive(url, origin, response, response.headers)
                location = response.headers.get("Location")
                if response.status in _HTTP_REDIRECTS and location:
                    next_url = urljoin(url, location)
                    next_origin = _http_url(next_url)[1]
                    if response.status == 303 or (response.status in (301, 302) and method == "POST"):
                        method, body = "GET", None
                        headers.pop("content-type", None)
                    if next_origin != origin:
                        if body is not None:
                            raise ValueError("A POST body cannot be redirected to another origin")
                        headers = {key: value for key, value in headers.items()
                                   if key in {"user-agent", "accept-encoding", "accept", "referer"}}
                    url = next_url
                    continue
                if not 200 <= response.status < 300:
                    raise URLError(f"Remote HTTP status {response.status}")
                encoding = response.headers.get("Content-Encoding", "identity").strip().lower()
                if encoding not in ("identity", "gzip"):
                    raise ValueError("Unsupported remote content encoding")
                decoder = zlib.decompressobj(16 + zlib.MAX_WBITS) if encoding == "gzip" else None
                size = response.headers.get("Content-Length")
                if size and size.isdigit() and int(size) > limit:
                    raise WebDownloadTooLarge("Remote file exceeds the size limit")
                data = bytearray()
                received = 0
                while not response.isclosed():
                    if reporter:
                        reporter.check_cancelled()
                    sock.settimeout(_remaining_web_time(deadline))
                    chunk = response.read1(min(CHUNK_SIZE, limit + 1 - received))
                    if not chunk:
                        break
                    received += len(chunk)
                    try:
                        data.extend(decoder.decompress(chunk, limit + 1 - len(data)) if decoder else chunk)
                    except zlib.error as exc:
                        raise ValueError("Invalid gzip response") from exc
                    if received > limit or len(data) > limit:
                        raise WebDownloadTooLarge("Remote file exceeds the size limit")
                if size and size.isdigit() and received != int(size):
                    raise URLError("Incomplete remote response")
                if decoder and (not decoder.eof or decoder.unused_data):
                    raise ValueError("Invalid gzip response")
                return url, bytes(data), response.headers
        except (OSError, HTTPException) as exc:
            if isinstance(exc, URLError):
                raise
            raise URLError(exc) from exc
        finally:
            connection.close()
    raise ValueError("Too many HTTP redirects")


def _remaining_web_time(deadline):
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise TimeoutError("Source timed out")
    return remaining


def _retry_public_get(url, deadline, limit, **kwargs):
    try:
        return _public_fetch(url, deadline, limit, connect_timeout=min(4, _remaining_web_time(deadline) / 2), **kwargs)
    except OSError as exc:
        cause = exc.reason if isinstance(exc, URLError) else exc
        if (not isinstance(cause, (ssl.SSLError, ConnectionResetError, _WebConnectTimeout))
                or isinstance(cause, ssl.SSLCertVerificationError)):
            raise
    return _public_fetch(url, deadline, limit, **kwargs)


def _decode_web_page(data, headers, request_charset=None):
    # HTML treats legacy mainland Chinese charset labels as GBK. GB18030 also
    # preserves characters represented by four-byte sequences on these sites.
    match = re.search(br'<meta\b[^>]*charset\s*=\s*["\x27]?\s*([-\w]+)', data[:4096], re.I)
    fallback = None
    for charset in (headers.get_content_charset(), match[1].decode("ascii") if match else None, request_charset):
        if not charset:
            continue
        try:
            codec = codecs.lookup(charset).name
            codec = "gb18030" if codec in ("gb2312", "gbk") else codec
            fallback = fallback or codec
            return data.decode(codec).lstrip("\ufeff")
        except (LookupError, UnicodeError):
            continue
    return TextBookParser.detect_and_decode(data, fallback or "auto")[0]


def fetch_legado_json(url, timeout=12):
    _, payload, _ = _public_fetch(url, time.monotonic() + timeout, LEGADO_DOWNLOAD_LIMIT)
    return payload


def fetch_online_image(url, referer="", *, user_agent=None, timeout=12, reporter=None, cookies=None):
    if referer:
        _http_url(referer)
    host = _http_url(url)[1][1]
    if user_agent is None and (host == "uploads.mangadex.org" or host.endswith(".mangadex.network")):
        user_agent = _MANGADEX_USER_AGENT
    headers = {"accept": "image/*", "referer": referer, "user-agent": user_agent}
    _, payload, response_headers = _retry_public_get(
        url, time.monotonic() + timeout, LEGADO_DOWNLOAD_LIMIT, headers=headers, reporter=reporter,
        **({"cookies": cookies} if cookies is not None else {}))
    mime = _image_type(payload)
    if not mime or mime not in _IMAGE_TYPES.values():
        raise ValueError("The remote resource is not a supported raster image")
    declared = response_headers.get_content_type()
    if not declared.startswith("image/") and declared not in ("application/octet-stream", "binary/octet-stream", "text/plain"):
        # Some image servers omit Content-Type entirely.
        if response_headers.get("Content-Type"):
            raise ValueError("The remote resource does not declare an image")
    return payload, mime


_LEGADO_RULE_FIELDS = {
    "ruleSearch": ("bookList", "name", "author", "bookUrl", "coverUrl", "intro"),
    "ruleBookInfo": ("tocUrl", "coverUrl", "intro"),
    "ruleToc": ("chapterList", "chapterName", "chapterUrl", "nextTocUrl"),
    "ruleContent": ("content", "replaceRegex", "nextContentUrl"),
}
_LEGADO_JS = re.compile(r"@js\s*:|<js\s*>|\{\{(?!\s*(?:key|page)\s*\}\})", re.I)
_LEGADO_SEARCH_TOKEN = re.compile(r"\{\{\s*(key|page)\s*\}\}|\{(?:key|query)\}")
_NOVEL_NOISE_CLASSES = ("mw-editsection", "navbox", "toc", "noprint")


def source_type(source):
    return source.get("bookSourceType", source.get("sourceType", 0))


def source_identity(source):
    return source.get("bookSourceUrl", source["baseUrl"]), source.get("bookSourceName", source["name"])


def parse_legado_sources(raw_json_text):
    """Normalize supported Legado entries, with the last copy of each identity winning."""
    if isinstance(raw_json_text, str):
        raw_json_text = raw_json_text.removeprefix("\ufeff")
    data = json.loads(raw_json_text)
    return _normalize_legado_sources(data if isinstance(data, list) else [data])


def _normalize_legado_sources(entries):
    sources = {}
    for entry in entries:
        if not isinstance(entry, dict):
            continue
        name, url = entry.get("bookSourceName"), entry.get("bookSourceUrl")
        kind = entry.get("bookSourceType", 0)
        if not isinstance(name, str) or not name.strip() or not isinstance(url, str):
            continue
        if type(kind) is not int or kind not in (0, 2):
            continue
        name, url = name.strip(), url.strip()
        try:
            _http_url(url)
        except ValueError:
            continue
        rules = {}
        for field, keys in _LEGADO_RULE_FIELDS.items():
            raw_rule = entry.get(field)
            rules[field] = {key: raw_rule[key] for key in keys
                            if isinstance(raw_rule, dict) and isinstance(raw_rule.get(key), str)}
        header = entry.get("header")
        if isinstance(header, dict):
            header = {key: value for key, value in header.items() if isinstance(value, str)}
        elif not isinstance(header, str):
            header = ""
        search = entry.get("searchUrl")
        search = search.strip() if isinstance(search, str) else ""
        group = entry.get("bookSourceGroup")
        scripted = any(_LEGADO_JS.search(value) for value in (
            search, json.dumps(header, ensure_ascii=False), str(entry.get("jsLib") or ""),
            *(value for rule in rules.values() for value in rule.values()),
        )) or bool(entry.get("jsLib"))
        identity = (url, name)
        key = sha1(json.dumps(identity, ensure_ascii=False).encode("utf-8")).hexdigest()
        sources[identity] = {
            "id": "legado-" + key, "name": name, "baseUrl": url, "format": "legado",
            "bookSourceName": name, "bookSourceUrl": url,
            "bookSourceGroup": group.strip() if isinstance(group, str) else "",
            "bookSourceType": kind, "sourceType": kind, "enabled": entry.get("enabled") is not False,
            "header": header, "searchUrl": search, "usesJs": scripted, **rules,
        }
    return list(sources.values())


_SCRIPT_START = re.compile(r"@js\s*:|<js\s*>", re.I)
_SCRIPT_END = re.compile(r"</js\s*>", re.I)


def _script_parts(rule):
    match = _SCRIPT_START.search(rule)
    if not match:
        return rule.strip(), None
    if match[0].startswith("<"):
        end = _SCRIPT_END.search(rule, match.end())
        if not end or rule[end.end():].strip():
            raise ValueError("Expected one trailing Legado JS block")
        return rule[:match.start()].strip(), rule[match.end():end.start()]
    return rule[:match.start()].strip(), rule[match.end():]


def _without_scripts(value):
    value = re.sub(r"<js\s*>.*?(?:</js\s*>|\Z)", "", value, flags=re.I | re.S)
    return re.split(r"@js\s*:", value, maxsplit=1, flags=re.I)[0].strip()


def _legado_headers(value, *, deadline=None, base=""):
    if isinstance(value, str):
        value, script = _script_parts(value)
        if script is not None and deadline is not None:
            value = run_script(script, value, deadline=deadline, baseUrl=base)
        if not isinstance(value, str):
            return _web_headers(value)
        try:
            value = json.loads(value)
        except ValueError:
            return {}
    return _web_headers(value)


def online_image_user_agent(source):
    return _legado_headers(source.get("header")).get("user-agent")


def _split_legado_url(raw):
    return re.split(r',\s*(?=\{\s*["}])', raw, maxsplit=1)


def _legado_request(template, base, query=None, page=1, *, deadline=None):
    raw, script = _script_parts(template)
    if script is not None:
        raw = run_script(script, raw, deadline=deadline or time.monotonic() + 0.2,
                         baseUrl=base, key=query or "", page=page)
        if not isinstance(raw, str):
            raise ValueError("Legado URL script must return a string")
    if _LEGADO_JS.search(raw) or not raw:
        raise ValueError("This URL rule requires JavaScript")
    parts = _split_legado_url(raw)
    url = parts[0]
    options = json.loads(parts[1]) if len(parts) == 2 else {}
    if not isinstance(options, dict):
        raise ValueError("Legado request options must be an object")
    method = str(options.get("method", "GET")).upper()
    if method not in ("GET", "POST"):
        raise ValueError("Legado request method must be GET or POST")
    charset = str(options.get("charset") or "utf-8")
    try:
        charset = codecs.lookup(charset).name
    except LookupError as exc:
        raise ValueError("Unsupported Legado charset") from exc
    keyword = query or ""
    encoded = quote_plus(keyword, encoding=charset, errors="replace")

    def render(value, word):
        return _LEGADO_SEARCH_TOKEN.sub(lambda match: str(page) if match[1] == "page" else word, value)

    headers = _legado_headers(options.get("headers"), deadline=deadline, base=base)
    body = None
    if method == "POST":
        raw_body = options.get("body", "")
        if not isinstance(raw_body, (str, dict, list)):
            raise ValueError("Unsupported Legado POST body")
        if isinstance(raw_body, str) and not raw_body.lstrip().startswith(("{", "[")):
            body_text = render(raw_body, encoded)
            headers.setdefault("content-type", "application/x-www-form-urlencoded")
        else:
            body_text = raw_body if isinstance(raw_body, str) else json.dumps(raw_body, ensure_ascii=False)
            escaped = json.dumps(keyword, ensure_ascii=False)[1:-1]
            body_text = render(body_text, escaped)
            headers.setdefault("content-type", "application/json")
        body = body_text.encode(charset, errors="replace")
    resolved = urljoin(base, render(url.strip(), encoded))
    _http_url(resolved)
    return resolved, method, body, headers, charset if options.get("charset") else None


_VOID_TAGS = set("area base br col embed hr img input link meta param source track wbr".split())
_AUTO_CLOSE = {"li": {"li"}, "p": {"p"}, "tr": {"tr", "th", "td"}, "dt": {"dt", "dd"},
               "dd": {"dt", "dd"}, "td": {"td", "th"}, "th": {"td", "th"}, "option": {"option"}}


class _RuleNode:
    def __init__(self, tag="", attrs=(), parent=None):
        self.tag = tag
        self.attrs = dict(attrs)
        self.parent = parent
        self.parts = []
        self.position = 0
        self.child_count = 0
        self.order = 0

    def descendants(self):
        stack = [iter(self.parts)]
        while stack:
            part = next(stack[-1], None)
            if part is None:
                stack.pop()
            elif isinstance(part, _RuleNode):
                yield part
                stack.append(iter(part.parts))

    def markup(self, outer=False):
        stack = [self] if outer else list(reversed(self.parts))
        output = []
        while stack:
            part = stack.pop()
            if not isinstance(part, _RuleNode):
                output.append(part)
                continue
            attrs = "".join(f' {key}="{html.escape(value or "", quote=True)}"' for key, value in part.attrs.items())
            output.append(f"<{part.tag}{attrs}>")
            if part.tag not in _VOID_TAGS:
                stack.append(f"</{part.tag}>")
                stack.extend(reversed(part.parts))
        return "".join(output)


class _RuleHtml(HTMLParser):
    def __init__(self, page):
        super().__init__(convert_charrefs=True)
        self.root = _RuleNode()
        self.stack = [self.root]
        self.order = 0
        self.feed(page)
        self.close()

    def handle_starttag(self, tag, attrs):
        implied = _AUTO_CLOSE.get(tag, ())
        while self.stack[-1].tag in implied:
            self.stack.pop()
        parent = self.stack[-1]
        node = _RuleNode(tag, attrs, parent)
        parent.parts.append(node)
        parent.child_count += 1
        node.position = parent.child_count
        self.order += 1
        node.order = self.order
        if tag not in _VOID_TAGS and len(self.stack) < 128:
            self.stack.append(node)

    def handle_startendtag(self, tag, attrs):
        self.handle_starttag(tag, attrs)
        self.handle_endtag(tag)

    def handle_endtag(self, tag):
        for index in range(len(self.stack) - 1, 0, -1):
            if self.stack[index].tag == tag:
                del self.stack[index:]
                break

    def handle_data(self, data):
        self.stack[-1].parts.append(html.escape(data, quote=False))


_CSS_ATOM = re.compile(
    r"""(?P<name>[.#][\w-]+)|\[(?P<attr>[\w:-]+)(?:(?P<op>[~^$*|]?=)\s*["']?(?P<value>[^\]"']*)["']?)?\]"""
    r"""|:(?P<pseudo>first-child|last-child|nth-child\(\d+\))""")


def _css_atom(selector):
    tag = re.match(r"(?:[a-zA-Z][\w-]*|\*)", selector)
    pos = tag.end() if tag else 0
    name = tag[0].lower() if tag else ""
    predicates = []
    while pos < len(selector):
        token = _CSS_ATOM.match(selector, pos)
        if not token:
            raise ValueError("Unsupported CSS selector")
        predicates.append(token.groupdict())
        pos = token.end()
    if not name and not predicates:
        raise ValueError("Empty CSS selector")

    def matches(node):
        if name not in ("", "*", node.tag):
            return False
        for term in predicates:
            if term["name"]:
                kind, value = term["name"][0], term["name"][1:]
                if kind == "#" and node.attrs.get("id") != value:
                    return False
                if kind == "." and value not in (node.attrs.get("class") or "").split():
                    return False
            elif term["pseudo"]:
                pseudo = term["pseudo"]
                position = 1 if pseudo == "first-child" else node.parent.child_count if pseudo == "last-child" else int(pseudo[10:-1])
                if node.position != position:
                    return False
            else:
                attr, op, value = term["attr"].lower(), term["op"], (term["value"] or "").strip()
                if attr not in node.attrs:
                    return False
                actual = node.attrs[attr] or ""
                if op and not {
                    "=": actual == value, "~=": value in actual.split(), "^=": actual.startswith(value),
                    "$=": actual.endswith(value), "*=": value in actual,
                    "|=": actual == value or actual.startswith(value + "-"),
                }[op]:
                    return False
        return True
    return matches


def _css_steps(selector):
    # Preserve whitespace and combinators inside attribute selectors and pseudo arguments.
    tokens = re.findall(r"""(?:\[[^\]]*\]|\([^)]*\)|[^\s>\[\(])+|>""", selector)
    steps = []
    direct = False
    for token in tokens:
        if token == ">":
            direct = True
        else:
            steps.append((_css_atom(token), direct))
            direct = False
    if direct or not steps:
        raise ValueError("Invalid CSS selector")
    return steps


def _select_nodes(nodes, selector, include_self):
    indexed = re.fullmatch(r"(.+?)([.!])(-?\d+(?::-?\d+)*)", selector)
    if indexed:
        selector = indexed[1]
    kind, separator, key = selector.partition(".")
    if separator and kind in ("class", "id", "tag"):
        key = key.strip()
        if kind == "class":
            selector = "".join("." + name for name in key.split())
        elif kind == "id":
            selector = f'[id="{key}"]'
        else:
            selector = key
    selected = []
    for group in re.split(r",(?=(?:[^\[\]]|\[[^\]]*\])*\Z)", selector):
        current = nodes
        for index, (matches, direct) in enumerate(_css_steps(group.strip())):
            found = {}
            for node in current:
                if index == 0 and include_self and node.tag and matches(node):
                    found[node] = None
                candidates = (part for part in node.parts if isinstance(part, _RuleNode)) if direct else node.descendants()
                for candidate in candidates:
                    if matches(candidate):
                        found[candidate] = None
            current = list(found)
        selected.extend(current)
    selected = sorted(set(selected), key=lambda node: node.order)
    if indexed:
        positions = [int(number) for number in indexed[3].split(":")]
        positions = [position % len(selected) for position in positions if -len(selected) <= position < len(selected)]
        if indexed[2] == "!":
            excluded = set(positions)
            return [node for i, node in enumerate(selected) if i not in excluded]
        return [selected[i] for i in positions]
    return selected


_JSON_PATH_TOKEN = re.compile(r"""(\.\.)?\[\s*(\*|-?\d+|"[^"]*"|'[^']*')\s*\]|(\.\.|\.)?([^.[\]\s]+)""")


def _json_path(value, path):
    path = path.removeprefix("@json:").removeprefix("$")
    values = [value]
    pos = 0
    while pos < len(path):
        token = _JSON_PATH_TOKEN.match(path, pos)
        if not token:
            return []
        bracket = token[2]
        key = bracket if bracket is not None else token[4]
        recursive = (token[1] or token[3]) == ".."
        found = []
        stack = list(reversed(values))
        while stack:
            item = stack.pop()
            if isinstance(item, dict):
                field = key[1:-1] if bracket and key.startswith(('"', "'")) else key
                if key == "*":
                    found.extend(item.values())
                elif field in item:
                    found.append(item[field])
                if recursive:
                    stack.extend(reversed(list(item.values())))
            elif isinstance(item, list):
                if key == "*":
                    found.extend(item)
                elif bracket and re.fullmatch(r"-?\d+", key) and -len(item) <= int(key) < len(item):
                    found.append(item[int(key)])
                if recursive:
                    stack.extend(reversed(item))
        values = found
        pos = token.end()
    return [member for item in values for member in (item if isinstance(item, list) else [item]) if member is not None]


def _rule_document(page):
    try:
        return json.loads(page)
    except (ValueError, RecursionError):
        return _RuleHtml(page).root


def _literal_rule(value):
    if value.startswith(("https://", "http://")) or re.match(r"//[\w-]+(?:\.[\w-]+)+(?:[/:?#]|$)", value) or (
        value.startswith("/") and not value.startswith("//")
    ):
        return [value]
    return []


def _xpath_rule(context, expression, *, nodes, default):
    from lxml import etree

    if len(expression) > 2048:
        raise ValueError("Legado XPath exceeds 2048 characters")
    root = context
    while root.parent is not None:
        root = root.parent
    if not hasattr(root, "_xpath_elements"):
        document = etree.Element("document")
        elements, lookup = {root: document}, {document: root}
        stack = [root]
        while stack:
            parent = stack.pop()
            target = elements[parent]
            child = None
            for value in parent.parts:
                if isinstance(value, _RuleNode):
                    try:
                        child = etree.SubElement(target, value.tag, {
                            key: val or "" for key, val in value.attrs.items()
                            if re.fullmatch(r"[a-z_][\w.-]*", key, re.I)
                        })
                    except ValueError:
                        child = None
                        continue
                    elements[value] = child
                    lookup[child] = value
                    stack.append(value)
                elif child is None:
                    target.text = (target.text or "") + html.unescape(value)
                else:
                    child.tail = (child.tail or "") + html.unescape(value)
        root._xpath_elements = elements, lookup
    elements, lookup = root._xpath_elements
    # The synthetic document element wraps fragments that have no outer HTML tag.
    if expression.startswith("/") and not expression.startswith("//"):
        expression = "/document" + expression
    try:
        result = etree.XPath(expression, regexp=False, smart_strings=False)(elements.get(context, elements[root]))
    except etree.XPathError as exc:
        raise ValueError("Invalid Legado XPath") from exc
    values = result if isinstance(result, list) else [result]
    if nodes:
        return [lookup[value] for value in values if isinstance(value, etree._Element) and value in lookup]
    return [
        (_select_rule(lookup[value], default, default=default) or [""])[0]
        if isinstance(value, etree._Element) and value in lookup
        else str(value).lower() if isinstance(value, bool) else value
        for value in values if not isinstance(value, etree._Element) or value in lookup
    ]


def _select_rule(context, value, *, nodes=False, default="text"):
    value = value.strip()
    if not value:
        return [context] if nodes else []
    if not isinstance(context, _RuleNode):
        return _json_path(context, value)
    xpath = re.match(r"^@xpath:\s*", value, re.I)
    if xpath or (value.startswith(("//", ".//", "./")) and not _literal_rule(value)):
        return _xpath_rule(context, value[xpath.end():] if xpath else value, nodes=nodes, default=default)
    if not nodes and (literal := _literal_rule(value)):
        return literal
    value = re.sub(r"^@(?:css|html):\s*", "", value, flags=re.I)
    parts = re.split(r"(?<!^)@(?=(?:[^\[\]]|\[[^\]]*\])*\Z)", value.lstrip("@"))
    attribute = default
    if not nodes and (len(parts) > 1 or parts[0] in {
        "text", "textNodes", "ownText", "html", "outerHtml", "href", "src", "data-src", "data-original", "content",
    }):
        attribute = parts.pop()
    selected = [context]
    for index, part in enumerate(parts):
        selected = _select_nodes(selected, part.strip(), index == 0 and not nodes)
    if nodes:
        return selected
    if attribute == "html":
        return [node.markup() for node in selected]
    if attribute == "outerHtml":
        return [node.markup(outer=True) for node in selected]
    if attribute in ("textNodes", "ownText"):
        separator = "\n" if attribute == "textNodes" else " "
        return [separator.join(html.unescape(part).strip() for part in node.parts
                               if isinstance(part, str) and part.strip()) for node in selected]
    if attribute == "text":
        return [_readable_html(node.markup()).text for node in selected]
    return [node.attrs.get(attribute.lower(), "") for node in selected]


def _rule_string(value):
    if isinstance(value, _RuleNode):
        return _readable_html(value.markup()).text
    if isinstance(value, (str, int, float)):
        return str(value).strip()
    return ""


def _rule_replace(text, pattern, replacement, deadline, first=False):
    if not text or not pattern:
        return text
    if not re.search(r"[.\[\]{}()\\*+?|^$]", pattern) and not re.search(r"\\|\$\d", replacement):
        return text.replace(pattern, replacement, 1 if first else -1)
    if re.search(r"\\[1-9]|\(\?\([1-9]", pattern):
        raise ValueError("Numeric backreferences inside Legado replacement patterns are unsupported")
    leading = re.match(r"\(\?([aimsx]+)\)", pattern)
    flags = leading[1] if leading else ""
    if leading:
        pattern = pattern[leading.end():]
    scoped_flags = flags + ("-" + "".join(flag for flag in "is" if flag not in flags) if not {"i", "s"} <= set(flags) else "")
    # Capture the gaps so the existing isolated regex worker can return match positions.
    compiled = r"(?P<_myreader_gap>[\s\S]*?)(?:" + f"(?{scoped_flags}:{pattern})" + r"|(?P<_myreader_end>\Z))"
    matches = PcWebNovelScraper._matches(compiled, text, deadline, 1 if first else 20_001)
    if len(matches) > 20_000:
        raise ValueError("Too many Legado replacement matches")
    output, offset = [], 0
    for whole, groups, named in matches:
        if named["_myreader_end"] is not None:
            break

        def expand(match):
            number = int(match[1] or match[2])
            if number == 0:
                return whole[len(named["_myreader_gap"]):]
            return (groups[number] or "") if number < len(groups) - 1 else ""

        output.append(named["_myreader_gap"])
        output.append(re.sub(r"\$(\d+)|\\(\d+)", expand, replacement))
        offset += len(whole)
    output.append(text[offset:])
    return "".join(output)


def _script_input(context):
    if isinstance(context, _RuleNode):
        return context.markup(outer=bool(context.tag))
    return context


def _legado_rule(context, rule, deadline, *, nodes=False, default="text"):
    selector, script = _script_parts(rule)
    if script is not None:
        values = _legado_rule(context, selector, deadline, nodes=False, default=default) if selector else []
        result = (values[0] if len(values) == 1 else values) if selector else _script_input(context)
        output = run_script(script, result, deadline=deadline)
        items = output if isinstance(output, list) else [output]
        if nodes:
            return [(_rule_document(value) if isinstance(value, str) else value)
                    for value in items if isinstance(value, (str, dict, list))]
        return [text for value in items if (text := _rule_string(value))]
    parts = selector.split("##", 3)
    rule, pattern, replacement, first = (parts + ["", "", ""])[:4]
    if not rule and not nodes:
        return []
    for fallback in rule.split("||"):
        results = []
        for part in fallback.split("&&"):
            _remaining_web_time(deadline)
            try:
                values = _select_rule(context, part, nodes=nodes, default=default)
            except ValueError:
                continue
            if not nodes:
                values = [value for value in map(_rule_string, values) if value]
                if pattern:
                    values = [_rule_replace(value, pattern, replacement, deadline, first=bool(first)) for value in values]
                    values = [value for value in values if value]
            results.extend(values)
        if results:
            return results
    return []


_BUILTIN_HEADER = '{"User-Agent":"MyReader/2.6 (https://myreader.local; open-source reader)"}'
_CHROME_HEADER = json.dumps({"User-Agent": _CHROME_USER_AGENT})
_ZONGHENG_BOOK = "https://book.zongheng.com"
_MANGADEX_API = "https://api.mangadex.org"
_MANGADEX_SITE = "https://mangadex.org/"
_MANGADEX_LANGUAGES = {"zh": "简中", "zh-hk": "繁中", "en": "EN", "ja": "日文"}
_MANGADEX_ID = r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"
_ZONGHENG_VIP = "该章节为官网 VIP 付费章节，请前往官网订阅或选择免费试读章节。"
_JJWXC_NOISE = re.compile(r"\[\s*(?:添加书签|推荐给朋友|投诉)\s*\]|displayyrt\([^)\n]*\)\s*;?")
_WIKI_SEARCH_URL = "/w/index.php?search={{key}}&title=Special:%E6%90%9C%E7%B4%A2&fulltext=1"
_WIKI_SEARCH_RULE = {
    "bookList": "li.mw-search-result",
    "name": "div.mw-search-result-heading a@text",
    "bookUrl": "div.mw-search-result-heading a@href",
    "intro": "div.searchresult@text",
}
_PEPPERCARROT_SEARCH_RULE = {
    "bookList": "figure.thumbnail",
    "name": "figcaption a@text||figcaption@text||img@alt",
    "bookUrl": "a@href",
    "coverUrl": "img@src",
    "intro": "figcaption@text",
}
BUILTIN_LEGADO_SOURCES = (
    {
        "id": "builtin_novel_zongheng",
        "bookSourceName": "纵横中文网（正版玄幻/仙侠/都市网文）",
        "bookSourceUrl": _ZONGHENG_BOOK,
        "bookSourceGroup": "内置推荐 · 中文网文",
        "bookSourceType": 0,
        "header": _CHROME_HEADER,
    },
    {
        "id": "builtin_novel_sfacg",
        "bookSourceName": "SF轻小说（正版中文轻小说 / 异世界网文）",
        "bookSourceUrl": "https://book.sfacg.com",
        "bookSourceGroup": "内置推荐 · 轻小说网文",
        "bookSourceType": 0,
        "header": _CHROME_HEADER,
        "searchUrl": "https://s.sfacg.com/?Key={{key}}&S=1&SS=0",
        "ruleSearch": {
            "bookList": "ul[style*=100%]", "name": "a.orange_link2@text",
            "bookUrl": "a.orange_link2@href", "coverUrl": "img@src",
        },
        "ruleBookInfo": {"tocUrl": "a[href*=MainIndex]@href"},
        "ruleToc": {"chapterList": "div.catalog-list li a", "chapterName": "text", "chapterUrl": "href"},
        "ruleContent": {"content": "div#ChapterBody@html"},
    },
    {
        "id": "builtin_novel_jjwxc",
        "bookSourceName": "晋江文学城（正版中文原创网文 · 免费章节）",
        "bookSourceUrl": "https://www.jjwxc.net",
        "bookSourceGroup": "内置推荐 · 原创网文",
        "bookSourceType": 0,
        "header": _CHROME_HEADER,
        "searchUrl": '/search.php?kw={{key}}&t=1,{"charset":"gbk"}',
        "ruleSearch": {"bookList": "h3.title", "name": "a.track@text||a@text", "bookUrl": "a.track@href||a@href"},
        "ruleToc": {"chapterList": "a[itemprop=url]", "chapterName": "text", "chapterUrl": "href"},
        "ruleContent": {"content": "div.novelbody@html"},
    },
    {
        "id": "builtin_novel_wikisource_zh",
        "bookSourceName": "维基文库（中文古典名著）",
        "bookSourceUrl": "https://zh.wikisource.org",
        "bookSourceGroup": "内置推荐 · 中文名著",
        "bookSourceType": 0,
        "header": _BUILTIN_HEADER,
        "searchUrl": _WIKI_SEARCH_URL,
        "ruleSearch": dict(_WIKI_SEARCH_RULE),
        "ruleToc": {
            "chapterList": "div.mw-parser-output li a||div.mw-parser-output dd a||div.mw-parser-output p a",
            "chapterName": "text", "chapterUrl": "href",
        },
        "ruleContent": {"content": "div.mw-parser-output@html"},
    },
    {
        "id": "builtin_comic_mangadex",
        "bookSourceName": "MangaDex 日漫官方源（简繁中/日/英连载日漫）",
        "bookSourceUrl": _MANGADEX_API,
        "bookSourceGroup": "内置推荐 · 正版日漫 API",
        "bookSourceType": 2,
        "header": json.dumps({"User-Agent": _MANGADEX_USER_AGENT}),
    },
    {
        "id": "builtin_comic_peppercarrot_cn",
        "bookSourceName": "小辣椒与胡萝卜（Pepper&Carrot 全彩中文漫画）",
        "bookSourceUrl": "https://www.peppercarrot.com",
        "bookSourceGroup": "内置推荐 · 全彩中文漫画",
        "bookSourceType": 2,
        "header": _BUILTIN_HEADER,
        "searchUrl": "/cn/webcomics/index.html",
        "ruleSearch": dict(_PEPPERCARROT_SEARCH_RULE),
        "ruleToc": {"chapterList": "self", "chapterName": "本话全彩漫画", "chapterUrl": ""},
        "ruleContent": {"content": "div.webcomic-page img@src"},
    },
)


class _RegexWorker:
    def __init__(self):
        self._lock = threading.Lock()
        self.process = None

    def _start(self):
        # Keep editable regexes in a killable subprocess in both launch modes.
        command = ([sys.executable, "--internal-regex-worker-loop"] if getattr(sys, "frozen", False)
                   else [sys.executable, "-I", str(Path(__file__).with_name("pc_regex_worker.py")), "--loop"])
        process = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                   stderr=subprocess.DEVNULL,
                                   creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        requests, responses = Queue(), Queue()

        def exchange():
            try:
                with process.stdin, process.stdout:
                    while (data := requests.get()) is not None:
                        process.stdin.write(data)
                        process.stdin.flush()
                        line = process.stdout.readline(64 * 1024 * 1024)
                        if not line.endswith(b"\n"):
                            break
                        responses.put(json.loads(line))
            except (OSError, ValueError, RecursionError):
                pass
            finally:
                responses.put(None)

        thread = threading.Thread(target=exchange, daemon=True, name="MyReader regex I/O")
        self.process, self._requests, self._responses, self._thread = process, requests, responses, thread
        thread.start()

    def _stop(self):
        if self.process is not None:
            self._requests.put(None)
            self.process.kill()
            self.process.wait()
            self._thread.join()
            self.process = None

    def close(self):
        with self._lock:
            self._stop()

    def matches(self, pattern, page, deadline, limit):
        remaining = deadline - time.monotonic()
        if remaining <= 0 or not self._lock.acquire(timeout=remaining):
            raise TimeoutError("Source pattern timed out")
        try:
            request_id = uuid.uuid4().hex
            data = json.dumps({"id": request_id, "pattern": pattern, "text": page, "limit": limit}).encode("utf-8")
            if self.process is None:
                self._start()
            self._requests.put(data + b"\n")
            response = self._responses.get(timeout=max(0, deadline - time.monotonic()))
            if not isinstance(response, dict) or response.get("id") != request_id:
                self._stop()
                raise ValueError("Source regex could not be applied")
            if "error" in response:
                raise ValueError("Source regex could not be applied")
            return response["matches"]
        except Empty as exc:
            self._stop()
            raise TimeoutError("Source pattern timed out") from exc
        except OSError as exc:
            self._stop()
            raise ValueError("Source regex could not be applied") from exc
        finally:
            self._lock.release()


_REGEX_WORKER = _RegexWorker()
atexit.register(_REGEX_WORKER.close)


class PcWebNovelScraper:
    TIMEOUT = 8
    LINK_PATTERN = r'<a[^>]+href=["\x27](?P<url>[^"\x27]+)["\x27][^>]*>(?P<title>.*?)</a>'
    SOURCE_FIELDS = ("name", "baseUrl", "searchUrlTemplate", "resultPattern", "chapterPattern", "contentPattern")

    @classmethod
    def default_sources(cls):
        sources = _normalize_legado_sources(BUILTIN_LEGADO_SOURCES)
        return [dict(source, id=builtin["id"]) for source, builtin in zip(sources, BUILTIN_LEGADO_SOURCES, strict=True)]

    @classmethod
    def validate_source(cls, source):
        if not isinstance(source, dict):
            raise ValueError("Source must be an object")
        clean = {}
        for key in cls.SOURCE_FIELDS:
            field = source.get(key, "")
            if not isinstance(field, str) or len(field) > 3000:
                raise ValueError(f"Invalid source {key}")
            clean[key] = field.strip()
        if not clean["baseUrl"] and clean["searchUrlTemplate"]:
            _, origin = _http_url(cls._search_url(clean["searchUrlTemplate"], "test"))
            parsed = urlsplit(cls._search_url(clean["searchUrlTemplate"], "test"))
            clean["baseUrl"] = f"{origin[0]}://{parsed.netloc}"
        if not clean["name"] or not clean["baseUrl"]:
            raise ValueError("Source name and base URL are required")
        _http_url(clean["baseUrl"])
        if clean["searchUrlTemplate"]:
            template = cls._search_url(clean["searchUrlTemplate"], "test")
            cls._resolve(clean["baseUrl"], template, clean)
        for field in ("resultPattern", "chapterPattern", "contentPattern"):
            if clean[field]:
                re.compile(clean[field], re.I | re.S)
        key = source.get("id") or uuid.uuid4().hex
        if not isinstance(key, str) or not re.fullmatch(r"[a-zA-Z0-9_-]{1,80}", key):
            raise ValueError("Invalid source ID")
        clean.update(id=key, enabled=bool(source.get("enabled", True)))
        return clean

    @staticmethod
    def _resolve(base, href, source):
        url = urljoin(base, html.unescape(href.strip()))
        if _http_url(url)[1] != _http_url(source["baseUrl"])[1]:
            raise ValueError("URL is outside the configured source")
        return url

    @staticmethod
    def _search_url(template, query):
        encoded = quote_plus(query)
        return template.replace("{query}", encoded).replace("{keyword}", encoded).replace("%s", encoded)

    @staticmethod
    def _native_source(source):
        host = urlsplit(source.get("bookSourceUrl") or source.get("baseUrl") or "").hostname
        if source.get("id") == "builtin_novel_zongheng" or host in ("book.zongheng.com", "search.zongheng.com"):
            return "zongheng"
        if source.get("id") == "builtin_comic_mangadex" or host == "api.mangadex.org":
            return "mangadex"
        return ""

    @classmethod
    def _zongheng_search(cls, query, source, deadline):
        url = f"https://search.zongheng.com/search/book?keyword={quote_plus(query)}&pageNo=1&pageNum=20"
        base, data, _ = _public_fetch(url, deadline, _WEB_PAGE_LIMIT,
                                      headers={"User-Agent": _CHROME_USER_AGENT, "Accept": "application/json"})
        results = []
        data = json.loads(data).get("data") or {}
        for item in (data.get("datas") or {}).get("list") or []:
            book_id = item.get("bookId")
            title = _readable_html(item.get("name") or "").text
            if not re.fullmatch(r"[0-9]+", str(book_id)) or not title:
                continue
            cover = item.get("coverUrl") or ""
            if cover.startswith("/") and not cover.startswith("//"):
                cover = f"https://static.zongheng.com/upload{cover}"
            results.append(cls._search_result({
                "title": title, "url": f"{_ZONGHENG_BOOK}/showchapter/{book_id}.html",
                "coverUrl": cls._rule_url(base, cover), "author": item.get("authorName") or "",
                "summary": _readable_html(item.get("description") or "").text,
            }, source, base))
        return results

    @staticmethod
    def _zongheng_html(url, deadline, referer=_ZONGHENG_BOOK + "/"):
        base, data, headers = _public_fetch(url, deadline, _WEB_PAGE_LIMIT,
                                           headers={"User-Agent": _CHROME_USER_AGENT, "Referer": referer})
        return base, _RuleHtml(_decode_web_page(data, headers)).root

    @classmethod
    def _zongheng_details(cls, url, deadline):
        parsed, origin = _http_url(url)
        match = re.fullmatch(r"/showchapter/([0-9]+)\.html", parsed.path)
        if origin != ("https", "book.zongheng.com", 443) or not match:
            raise ValueError("Invalid Zongheng catalog URL")
        base, doc = cls._zongheng_html(url, deadline)
        chapters = {}
        for node in _select_nodes([doc], 'a[href*="/chapter/"]', False):
            chapter_url = cls._rule_url(base, node.attrs.get("href"))
            title = _readable_html(node.markup()).text
            if chapter_url and title:
                parsed, origin = _http_url(chapter_url)
                if origin == ("https", "book.zongheng.com", 443) and re.fullmatch(
                        rf"/chapter/{match[1]}/[0-9]+\.html", parsed.path):
                    chapters.setdefault(chapter_url, {"title": title, "url": chapter_url})
        return {"coverUrl": "", "intro": "", "referer": base, "chapters": list(chapters.values())[:2000]}

    @classmethod
    def _zongheng_payload(cls, url, deadline):
        parsed, origin = _http_url(url)
        chapter = re.fullmatch(r"/chapter/([0-9]+)/[0-9]+\.html", parsed.path)
        if origin != ("https", "book.zongheng.com", 443) or not chapter:
            raise ValueError("Invalid Zongheng chapter URL")
        referer = f"{_ZONGHENG_BOOK}/showchapter/{chapter[1]}.html"
        base, doc = cls._zongheng_html(url, deadline, referer)
        content = cls._field(doc, "div.content@html", deadline)
        content = _readable_html(content, skip_classes=_NOVEL_NOISE_CLASSES).text
        if _select_nodes([doc], ".reader-end.reader-order", False) or not content or re.search(
                r"(?:本章(?:节)?|该章(?:节)?|此章(?:节)?)(?:为|是)?\s*VIP|订阅本章|购买本章|请(?:先)?订阅|付费章节",
                content, re.I):
            content = _ZONGHENG_VIP
        elif _select_nodes([doc], ".reader-end.reader-app-download", False):
            content = "该章节需在纵横中文网官方客户端阅读，请前往官网查看。"
        return {"content": content, "images": [], "referer": base, "sourceType": 0}

    @staticmethod
    def _mangadex_json(path, deadline):
        _, data, _ = _retry_public_get(_MANGADEX_API + path, deadline, _WEB_PAGE_LIMIT, headers={
            "User-Agent": _MANGADEX_USER_AGENT, "Accept": "application/json",
        })
        return json.loads(data)

    @staticmethod
    def _mangadex_text(translations, languages, fallback=False):
        for language in languages:
            for values in translations:
                if value := values.get(language):
                    return value
        if fallback:
            return next((value for values in translations for value in values.values() if value), "")
        return ""

    @classmethod
    def _mangadex_search(cls, query, source, deadline):
        path = (f"/manga?title={quote_plus(query)}&limit=20&includes[]=cover_art"
                "&hasAvailableChapters=true&order[followedCount]=desc&contentRating[]=safe&contentRating[]=suggestive")
        results = []
        for item in cls._mangadex_json(path, deadline).get("data") or []:
            manga_id = item.get("id") or ""
            attrs = item.get("attributes") or {}
            titles = [attrs.get("title") or {}, *(attrs.get("altTitles") or [])]
            title = cls._mangadex_text(titles, ("zh", "zh-hk", "en", "ja-ro", "ja"), fallback=True)
            if not re.fullmatch(_MANGADEX_ID, manga_id) or not title:
                continue
            cover = next((rel["attributes"]["fileName"] for rel in item.get("relationships", [])
                          if rel.get("type") == "cover_art" and (rel.get("attributes") or {}).get("fileName")), "")
            description = cls._mangadex_text([attrs.get("description") or {}], ("zh", "zh-hk", "en"))
            results.append(cls._search_result({
                "title": title, "url": f"{_MANGADEX_API}/manga/{manga_id}", "intro": description,
                "coverUrl": f"https://uploads.mangadex.org/covers/{manga_id}/{quote(cover, safe='')}.256.jpg" if cover else "",
            }, source, _MANGADEX_SITE))
        return results

    @staticmethod
    def _mangadex_path(url, endpoint):
        parsed, origin = _http_url(url)
        match = re.fullmatch(rf"/{endpoint}/({_MANGADEX_ID})/?", parsed.path)
        if origin != ("https", "api.mangadex.org", 443) or not match:
            raise ValueError("Invalid MangaDex URL")
        return match[0].rstrip("/")

    @classmethod
    def _mangadex_chapters(cls, book_url, source, lang="auto", *, deadline=None):
        if lang != "auto" and lang not in _MANGADEX_LANGUAGES:
            raise ValueError("Unsupported MangaDex language")
        if deadline is None:
            deadline = time.monotonic() + cls.TIMEOUT
        path = cls._mangadex_path(book_url, "manga")
        languages = _MANGADEX_LANGUAGES if lang == "auto" else (lang,)
        feed = path + "/feed?limit=100&order[chapter]=asc&includeExternalUrl=0"
        feed += "".join(f"&translatedLanguage[]={language}" for language in languages)
        priority = {language: i for i, language in enumerate(languages)}
        entries = []
        for offset in range(0, 500, 100):
            response = cls._mangadex_json(f"{feed}&offset={offset}", deadline)
            page = response.get("data") or []
            entries.extend(page[:100])
            total = response.get("total")
            if not page or (type(total) is int and offset + 100 >= total) or (total is None and len(page) < 100):
                break
        chapters = {}
        for item in entries:
            chapter_id = item.get("id") or ""
            attrs = item.get("attributes") or {}
            language = attrs.get("translatedLanguage")
            if (not re.fullmatch(_MANGADEX_ID, chapter_id) or language not in priority
                    or (attrs.get("pages") or 0) <= 0 or attrs.get("externalUrl")):
                continue
            number = str(attrs["chapter"]).strip() if attrs.get("chapter") is not None else ""
            numeric = Decimal(number) if re.fullmatch(r"[0-9]+(?:\.[0-9]+)?", number) else None
            subtitle = (attrs.get("title") or "").strip()
            # Unnumbered extras can be distinct even within the same language.
            key = numeric if lang == "auto" and numeric is not None else chapter_id
            if key in chapters and chapters[key][0] <= priority[language]:
                continue
            title = f"[{_MANGADEX_LANGUAGES[language]}] " + (f"第 {number} 话" if number else "番外")
            if subtitle:
                title += f" · {subtitle}"
            chapters[key] = (priority[language], {"title": title, "url": f"{_MANGADEX_API}/at-home/server/{chapter_id}"}, numeric)
        order = sorted(chapters.values(), key=lambda entry: (entry[2] is None, entry[2] or 0))
        return [entry[1] for entry in order]

    @classmethod
    def _mangadex_payload(cls, url, deadline, quality="data-saver"):
        if quality not in ("data-saver", "data"):
            raise ValueError("Unsupported MangaDex image quality")
        data = cls._mangadex_json(cls._mangadex_path(url, "at-home/server"), deadline)
        base = data.get("baseUrl") or ""
        chapter = data.get("chapter") or {}
        digest = chapter.get("hash")
        saved = chapter.get("dataSaver") if quality == "data-saver" else None
        images = []
        if base and digest:
            _http_url(base)
            folder = "data-saver" if saved else "data"
            images = [f"{base.rstrip('/')}/{folder}/{quote(digest, safe='')}/{quote(name, safe='')}"
                      for name in (saved or chapter.get("data") or [])]
        return {"content": "", "images": images, "referer": _MANGADEX_SITE, "sourceType": 2}

    @classmethod
    def _fetch(cls, url, source, deadline):
        url = cls._resolve(source["baseUrl"], url, source)
        origin = _http_url(url)[1]
        scheme, host, port = origin
        referer = f"{scheme}://{host}" if port in (80, 443) else f"{scheme}://{host}:{port}"
        final_url, data, headers = _public_fetch(url, deadline, 4 * 1024 * 1024, headers={"Referer": referer})
        return final_url, _decode_web_page(data, headers)

    @staticmethod
    def _matches(pattern, page, deadline, limit):
        return _REGEX_WORKER.matches(pattern, page, deadline, limit)

    @classmethod
    def _links(cls, base, source, matches):
        links = []
        seen = set()
        for whole, groups, named in matches:
            url = named.get("url") or named.get("href") or named.get("bookUrl")
            title = named.get("title") or named.get("name")
            if not url and len(groups) >= 2:
                url, title = groups[:2]
                if title and re.match(r"(?:https?://|[/.#])", title) and not re.match(r"(?:https?://|[/.#])", url or ""):
                    url, title = title, url
            if not url or not title:
                continue
            try:
                url = cls._resolve(base, url, source)
            except ValueError:
                continue
            title = " ".join(_readable_html(title).text.split())
            if title and url not in seen:
                seen.add(url)
                links.append({"title": title, "url": url,
                              **{key: _readable_html(named[key]).text for key in ("author", "summary") if named.get(key)}})
        return links

    @classmethod
    def _search_source(cls, query, source, deadline):
        native = cls._native_source(source)
        if native == "zongheng":
            return cls._zongheng_search(query, source, deadline)
        if native == "mangadex":
            return cls._mangadex_search(query, source, deadline)
        if source.get("format") == "legado":
            return cls._search_legado(query, source, deadline)
        template, pattern = source.get("searchUrlTemplate"), source.get("resultPattern")
        if not template:
            return []
        url, page = cls._fetch(cls._search_url(template, query), source, deadline)
        links = cls._links(url, source, cls._matches(pattern or cls.LINK_PATTERN, page, deadline, 100))
        return [cls._search_result(link, source, url) for link in links]

    @staticmethod
    def _search_result(link, source, referer):
        return dict(link, bookUrl=link["url"], sourceId=source["id"], sourceName=source["name"],
                    sourceType=source_type(source), author=link.get("author", ""), coverUrl=link.get("coverUrl", ""),
                    intro=link.get("intro", link.get("summary", "")), referer=referer)

    @classmethod
    def _fetch_legado(cls, template, source, deadline, query=None):
        if not isinstance(template, str):
            raise ValueError("An HTTP URL is required")
        base = source["baseUrl"]
        url, method, body, request_headers, charset = _legado_request(template, base, query, deadline=deadline)
        headers = _legado_headers(source.get("header"), deadline=deadline, base=base)
        origins = {_http_url(base)[1]}
        search_template = source.get("searchUrl", "")
        if template == search_template and not _SCRIPT_START.search(search_template):
            origins.add(_http_url(url)[1])
        elif search_template and not _SCRIPT_START.search(search_template):
            try:
                search_url = _legado_request(search_template, base, "")[0]
                origins.add(_http_url(search_url)[1])
            except ValueError:
                pass
        if _http_url(url)[1] not in origins:
            headers = {key: value for key, value in headers.items() if key == "user-agent"}
            request_headers = {key: value for key, value in request_headers.items()
                               if key not in {"cookie", "authorization", "proxy-authorization"}}
        final, data, response_headers = _public_fetch(
            url, deadline, _WEB_PAGE_LIMIT, method=method, body=body, headers={**headers, **request_headers},
            **({"cookies": source["_cookies"]} if "_cookies" in source else {}))
        return final, _rule_document(_decode_web_page(data, response_headers, charset))

    @staticmethod
    def _rule_url(base, value, *, allow_options=False):
        if not isinstance(value, str) or not value.strip():
            return ""
        try:
            parts = _split_legado_url(value.strip()) if allow_options else [value.strip()]
            url = urljoin(base, html.unescape(parts[0]).replace(" ", "%20"))
            _http_url(url)
            return ",".join((url, *parts[1:]))
        except ValueError:
            return ""

    @staticmethod
    def _field(context, rule, deadline, default="text"):
        values = _legado_rule(context, rule or "", deadline, default=default)
        if default == "text" and rule and "&&" in _without_scripts(rule).split("##", 1)[0]:
            return "\n".join(values)
        return values[0] if values else ""

    @staticmethod
    def _heuristic_field(node, keys):
        if isinstance(node, dict):
            return next((node[key] for key in keys if isinstance(node.get(key), str) and node[key].strip()), "")
        return ""

    @staticmethod
    def _jjwxc_https(url):
        if url.startswith("http://www.jjwxc.net/"):
            return "https://" + url.removeprefix("http://")
        return url

    @classmethod
    def _search_legado(cls, query, source, deadline):
        template = source.get("searchUrl")
        if not template:
            return []
        static_catalog = not _SCRIPT_START.search(template) and not any(
            match[1] != "page" for match in _LEGADO_SEARCH_TOKEN.finditer(template))
        keyword = query.casefold()
        base, doc = cls._fetch_legado(template, source, deadline, query)
        rules = source["ruleSearch"]
        list_rule = rules.get("bookList", "")
        nodes = _legado_rule(doc, list_rule, deadline, nodes=True) if list_rule.strip() else []
        heuristic = not nodes
        if heuristic:
            if isinstance(doc, _RuleNode):
                nodes = _select_nodes([doc], ".bookbox,.book-item,.search-result,.item", False)
                nodes = nodes or _select_nodes([doc], "a[href]", False)
            else:
                for path in ("$.data.list[*]", "$.data.books[*]", "$.data[*]", "$.list[*]", "$.books[*]", "$"):
                    nodes = [node for node in _json_path(doc, path) if isinstance(node, dict)]
                    if nodes:
                        break
        links, fallback = [], []
        seen = set()
        for node in (nodes if static_catalog else nodes[:200]):
            title = cls._field(node, rules.get("name"), deadline)
            href = cls._field(node, rules.get("bookUrl"), deadline, "href")
            author = cls._field(node, rules.get("author"), deadline)
            cover = cls._field(node, rules.get("coverUrl"), deadline, "src")
            intro = cls._field(node, rules.get("intro"), deadline)
            if isinstance(node, _RuleNode):
                title = title or cls._field(node, "h2@text||h3@text||a@text", deadline)
                href = href or cls._field(node, "a@href", deadline)
                cover = cover or cls._field(node, "img@data-src||img@data-original||img@src", deadline)
            else:
                title = title or cls._heuristic_field(node, ("title", "name", "bookName", "novelName"))
                href = href or cls._heuristic_field(node, ("bookUrl", "url", "href", "link"))
                author = author or cls._heuristic_field(node, ("author", "writer"))
                cover = cover or cls._heuristic_field(node, ("coverUrl", "cover", "image", "pic"))
                intro = intro or cls._heuristic_field(node, ("intro", "summary", "description"))
            if not static_catalog and heuristic and isinstance(node, _RuleNode) and not rules.get("name"):
                if not any(word in f"{title} {author}".casefold() for word in keyword.split()):
                    continue
            url = cls._rule_url(base, href, allow_options=True)
            if source["id"] == "builtin_novel_jjwxc":
                url = cls._jjwxc_https(url)
            if title and url and url not in seen:
                seen.add(url)
                intro = _readable_html(intro).text
                results = links
                if static_catalog and keyword not in title.casefold() and keyword not in intro.casefold():
                    if len(fallback) == 30:
                        continue
                    results = fallback
                results.append(cls._search_result({
                    "title": title, "url": url, "author": author,
                    "coverUrl": cls._rule_url(base, cover), "intro": intro,
                }, source, base))
                if len(links) == (40 if static_catalog else 100):
                    break
        return links or fallback

    @classmethod
    def search(cls, query, sources):
        if not isinstance(query, str) or not query.strip():
            raise ValueError("A search query is required")
        enabled = [source for source in sources if source.get("enabled", True)]
        if not enabled:
            return []
        deadline = time.monotonic() + cls.TIMEOUT
        pool = ThreadPoolExecutor(max_workers=min(8, len(enabled)), thread_name_prefix="Novel search")
        try:
            futures = [pool.submit(cls._search_source, query.strip(), source, deadline) for source in enabled]
            completed, _ = wait(futures, timeout=max(0, deadline - time.monotonic()))
            hits = []
            for future in futures:
                if future in completed:
                    try:
                        hits.extend(future.result())
                    except (OSError, ValueError, UnicodeError, RecursionError, re.error):
                        continue
            return hits
        finally:
            pool.shutdown(wait=False, cancel_futures=True)

    @classmethod
    def health_check(cls, keyword, sources):
        results = []
        for offset in range(0, len(sources), 8):
            batch = sources[offset:offset + 8]
            started = time.monotonic()
            deadline = started + 8
            checks = [{"id": source["id"], "name": source["name"], "stage": "search"} for source in batch]
            pool = ThreadPoolExecutor(max_workers=len(batch), thread_name_prefix="Source health")
            try:
                futures = [pool.submit(cls._check_source, keyword, source, check, deadline)
                           for source, check in zip(batch, checks)]
                done, _ = wait(futures, timeout=max(0, deadline - time.monotonic()))
                for check, future in zip(checks, futures):
                    status, detail = future.result() if future in done else ("timeout", "Source timed out")
                    elapsed = check.get("elapsed", 8)
                    results.append({"id": check["id"], "name": check["name"], "stage": check["stage"],
                                    "status": status, "detail": detail, "latencyMs": round(elapsed * 1000)})
            finally:
                pool.shutdown(wait=False, cancel_futures=True)
        return results

    @classmethod
    def _check_source(cls, keyword, source, check, deadline):
        started = time.monotonic()
        try:
            books = cls._search_source(keyword, source, deadline)
            _remaining_web_time(deadline)
            if not books:
                return "empty", "No matching titles"
            check["stage"] = "toc"
            chapters = cls.fetch_book_details(books[0]["bookUrl"], source, deadline=deadline,
                                              direct_fallback=False)["chapters"]
            _remaining_web_time(deadline)
            if not chapters:
                return "empty", "No chapters"
            check["stage"] = "content"
            payload = cls.chapter_payload(chapters[0]["url"], source, deadline=deadline)
            _remaining_web_time(deadline)
            if not (payload.get("images") if source_type(source) == 2 else payload.get("content", "").strip()):
                return "empty", "No chapter content"
            return "ok", "First chapter available"
        except (OSError, HTTPException, ValueError, TypeError, KeyError, AttributeError, RecursionError, re.error) as exc:
            reason = getattr(exc, "reason", exc)
            if time.monotonic() >= deadline or isinstance(reason, TimeoutError):
                return "timeout", "Source timed out"
            return "error", str(exc)[:200] or type(exc).__name__
        finally:
            check["elapsed"] = min(8, time.monotonic() - started)

    @classmethod
    def fetch_chapters(cls, url, source, lang="auto", *, deadline=None):
        if source.get("format") == "legado" or cls._native_source(source):
            return cls.fetch_book_details(url, source, lang, deadline=deadline)["chapters"]
        if deadline is None:
            deadline = time.monotonic() + cls.TIMEOUT
        base, page = cls._fetch(url, source, deadline)
        pattern = source.get("chapterPattern")
        links = cls._links(base, source, cls._matches(pattern or cls.LINK_PATTERN, page, deadline, 2000))
        return links if links or pattern else [{"title": "正文 / 本话直读", "url": url}]

    chapters = fetch_chapters

    @classmethod
    def fetch_chapter_content(cls, url, source, *, deadline=None):
        if source.get("format") == "legado" or cls._native_source(source):
            return cls.chapter_payload(url, source, deadline=deadline)["content"]
        if deadline is None:
            deadline = time.monotonic() + cls.TIMEOUT
        _, page = cls._fetch(url, source, deadline)
        if pattern := source.get("contentPattern"):
            matches = cls._matches(pattern, page, deadline, 1)
            if not matches:
                raise ValueError("Chapter content pattern did not match")
            whole, groups, named = matches[0]
            page = named.get("content") or named.get("text") or next((part for part in groups if part is not None), whole)
        return _readable_html(page, skip_classes=_NOVEL_NOISE_CLASSES).text

    @classmethod
    def fetch_book_details(cls, url, source, lang="auto", *, deadline=None, direct_fallback=True):
        if deadline is None:
            deadline = time.monotonic() + cls.TIMEOUT
        native = cls._native_source(source)
        if native == "zongheng":
            return cls._zongheng_details(url, deadline)
        if native == "mangadex":
            return {"coverUrl": "", "intro": "", "referer": _MANGADEX_SITE,
                    "chapters": cls._mangadex_chapters(url, source, lang, deadline=deadline)}
        if source.get("format") != "legado":
            return {"chapters": cls.fetch_chapters(url, source, deadline=deadline)}
        if not isinstance(url, str) or not url.strip():
            raise ValueError("An HTTP URL is required")
        rules = source["ruleToc"]
        list_rule = rules.get("chapterList", "").strip()
        if list_rule.casefold() == "self":
            _legado_request(url, source["baseUrl"])
            title = rules.get("chapterName", "").strip() or ("本话全彩漫画" if source_type(source) == 2 else "全文直读")
            return {"coverUrl": "", "intro": "", "referer": url, "chapters": [{"title": title, "url": url}]}
        base, doc = cls._fetch_legado(url, source, deadline)
        jjwxc = source["id"] == "builtin_novel_jjwxc"
        info = source["ruleBookInfo"]
        result = {"coverUrl": cls._rule_url(base, cls._field(doc, info.get("coverUrl"), deadline, "src")),
                  "intro": _readable_html(cls._field(doc, info.get("intro"), deadline)).text,
                  "referer": base}
        toc = cls._rule_url(base, cls._field(doc, info.get("tocUrl"), deadline, "href"), allow_options=True)
        if toc and toc != base:
            base, doc = cls._fetch_legado(toc, source, deadline)
        chapters, seen = [], set()
        for page_url, page_doc in cls._legado_pages(toc or url, base, doc, rules.get("nextTocUrl"), source, deadline, 8):
            chapters.extend(cls._legado_chapters(page_url, page_doc, rules, source, deadline, seen, 2000 - len(chapters)))
            if len(chapters) >= 2000:
                break
        if list_rule.startswith("-"):
            chapters.reverse()
        if source["id"] in ("builtin_novel_wikisource_zh", "builtin_novel_wikibooks_zh"):
            site = _http_url(base)[1]
            subpage = unquote(urlsplit(base).path).rstrip("/") + "/"
            chapters = [chapter for chapter in chapters if _http_url(chapter["url"])[1] == site
                        and unquote(urlsplit(chapter["url"]).path).startswith(subpage)]
        if not chapters and not jjwxc and (direct_fallback or not list_rule):
            chapters = [{"title": "正文 / 本话直读", "url": url}]
        return dict(result, chapters=chapters)

    @classmethod
    def _legado_pages(cls, url, base, doc, next_rule, source, deadline, limit):
        def request_key(value):
            target, method, body, _, _ = _legado_request(value, source["baseUrl"])
            return urlsplit(target)._replace(fragment="").geturl(), method, body

        if not next_rule:
            yield base, doc
            return
        _, method, body = initial = request_key(url)
        seen = {initial}
        pending = []
        for count in range(limit):
            final = urlsplit(base)._replace(fragment="").geturl(), method, body
            seen.add(final)
            if doc is not None:
                yield base, doc
                if count + 1 == limit:
                    return
                for value in _legado_rule(doc, next_rule, deadline, default="href"):
                    next_url = cls._rule_url(base, value, allow_options=True)
                    if next_url:
                        pending.append((next_url, request_key(next_url)))
            pending = [(next_url, key) for next_url, key in pending if key not in seen]
            if not pending or count + 1 == limit:
                return
            _remaining_web_time(deadline)
            next_url, key = pending.pop(0)
            _, method, body = key
            base, doc = cls._fetch_legado(next_url, source, deadline)
            final = urlsplit(base)._replace(fragment="").geturl(), method, body
            if final in seen:
                doc = None
            seen.add(key)

    @classmethod
    def _legado_chapters(cls, base, doc, rules, source, deadline, seen, limit):
        jjwxc = source["id"] == "builtin_novel_jjwxc"
        list_rule = rules.get("chapterList", "").strip()
        list_rule = list_rule.removeprefix("-").removeprefix("+")
        nodes = _legado_rule(doc, list_rule, deadline, nodes=True) if list_rule.strip() else []
        if not nodes and not jjwxc:
            if isinstance(doc, _RuleNode):
                nodes = _select_nodes([doc], "#list a,#chapters a,.chapters a,.chapter-list a,.catalog a,dl dd a", False)
                if not nodes:
                    nodes = [node for node in _select_nodes([doc], "a[href]", False)
                             if TextBookParser.CHAPTER.fullmatch(cls._field(node, "text", deadline))
                             or re.search(r"(?i)(?:chapter|chapt|/chap/|/read/)", node.attrs.get("href") or "")]
            else:
                for path in ("$.data.chapters[*]", "$.data.list[*]", "$.chapters[*]", "$.list[*]", "$.data[*]", "$"):
                    nodes = [node for node in _json_path(doc, path) if isinstance(node, dict)]
                    if nodes:
                        break
        chapters = []
        for node in nodes:
            title = cls._field(node, rules.get("chapterName"), deadline)
            href = cls._field(node, rules.get("chapterUrl"), deadline, "href")
            if isinstance(node, _RuleNode):
                title = title or cls._field(node, "a@text||text", deadline)
                href = href or cls._field(node, "a@href||href", deadline)
                if source["id"] == "builtin_novel_sfacg":
                    title = node.attrs.get("title") or title
            else:
                title = title or cls._heuristic_field(node, ("title", "name", "chapterName"))
                href = href or cls._heuristic_field(node, ("chapterUrl", "url", "href", "link"))
            chapter_url = cls._rule_url(base, href, allow_options=True)
            if jjwxc:
                chapter_url = cls._jjwxc_https(chapter_url)
                if not chapter_url.startswith("https://www.jjwxc.net/onebook.php?") or "chapterid=" not in chapter_url:
                    continue
            if title and chapter_url and chapter_url not in seen:
                seen.add(chapter_url)
                chapters.append({"title": title, "url": chapter_url})
                if len(chapters) == limit:
                    break
        return chapters

    @classmethod
    def chapter_payload(cls, url, source, quality="data-saver", *, deadline=None):
        if deadline is None:
            deadline = time.monotonic() + cls.TIMEOUT
        native = cls._native_source(source)
        if native == "zongheng":
            return cls._zongheng_payload(url, deadline)
        if native == "mangadex":
            return cls._mangadex_payload(url, deadline, quality)
        kind = source_type(source)
        if source.get("format") != "legado":
            return {"content": cls.fetch_chapter_content(url, source, deadline=deadline),
                    "images": [], "referer": url, "sourceType": kind}
        base, doc = cls._fetch_legado(url, source, deadline)
        rules = source["ruleContent"]
        pages = cls._legado_pages(url, base, doc, rules.get("nextContentUrl"), source, deadline, 6)
        if kind == 2:
            images = list(dict.fromkeys(image for page_url, page_doc in pages
                                       for image in cls._comic_images(page_doc, rules.get("content", ""), page_url, deadline)))
            return {"content": "\n".join(images), "images": images, "referer": base, "sourceType": kind}
        parts = (cls._legado_text(page_doc, rules, source, deadline) for _, page_doc in pages)
        return {"content": "\n\n".join(part for part in parts if part), "images": [], "referer": base, "sourceType": kind}

    @staticmethod
    def _legado_text(doc, rules, source, deadline):
        rule = rules.get("content", "")
        jjwxc = source["id"] == "builtin_novel_jjwxc"
        values = _legado_rule(doc, "div.novelbody #paragraph_comment_content@html", deadline) if jjwxc else []
        if not values:
            values = _legado_rule(doc, rule, deadline)
            if jjwxc:
                values = values[:1]
        if not values and not jjwxc:
            fallback = ("#content@html||#booktxt@html||.chapter-content@html||article@html||main@html||body@html"
                        if isinstance(doc, _RuleNode) else "$.data.content||$.content||$.text")
            values = _legado_rule(doc, fallback, deadline)
        content = _readable_html("\n\n".join(values), skip_classes=_NOVEL_NOISE_CLASSES).text
        if jjwxc:
            content = re.sub(r"\n{3,}", "\n\n", _JJWXC_NOISE.sub("", content))
        if not content and isinstance(doc, _RuleNode) and not rule:
            content = _readable_html(doc.markup(), skip_classes=_NOVEL_NOISE_CLASSES).text
        if replace := _without_scripts(rules.get("replaceRegex", "")):
            parts = replace.removeprefix("##").split("##", 2)
            pattern, replacement, first = (parts + ["", ""])[:3]
            content = _rule_replace(content, pattern, replacement, deadline, first=bool(first))
        return content.strip()

    @classmethod
    def _comic_images(cls, doc, rule, base, deadline):
        def image_nodes(context):
            return ([context] if context.tag == "img" else []) + [node for node in context.descendants() if node.tag == "img"]

        def image_values(nodes, attrs=("data-src", "data-original", "src")):
            return [next((node.attrs[attr] for attr in attrs if node.attrs.get(attr)
                          and not node.attrs[attr].startswith("data:")), "") for node in nodes]

        if isinstance(doc, _RuleNode):
            alternatives = rule.split("||") if not _SCRIPT_START.search(rule) else []
            attrs = ("src", "data-src", "data-original")
            chains = [part.rsplit("@", 1) for part in alternatives]
            if len(chains) > 1 and all(len(chain) == 2 and chain[0] == chains[0][0] and chain[1] in attrs for chain in chains):
                selected = _legado_rule(doc, chains[0][0], deadline, nodes=True)
                values = image_values([node for root in selected for node in image_nodes(root)],
                                      [chain[1] for chain in chains])
            else:
                values = _legado_rule(doc, rule, deadline, default="outerHtml")
            links = []
            for value in values:
                if value.lstrip().startswith("<"):
                    links.extend(image_values(image_nodes(_RuleHtml(value).root)))
                else:
                    links.extend(value.splitlines())
            if not any(cls._rule_url(base, value) for value in links):
                scopes = _select_nodes([doc], "#chapter-content,#content,.chapter-content,.comic-content,.reading-content,article,main", False)
                links = image_values([node for root in (scopes or [doc]) for node in image_nodes(root)])
        else:
            links = _legado_rule(doc, rule, deadline)
            if not links:
                for path in (rule, "$.data.images[*]", "$.images[*]", "$.data.pages[*]", "$.pages[*]", "$"):
                    links = [value if isinstance(value, str) else cls._heuristic_field(value, ("url", "src", "image", "img"))
                             for value in _json_path(doc, path)] if path else []
                    if any(links):
                        break
            links = [url for value in links for url in value.splitlines()]
        return list(dict.fromkeys(url for value in links if (url := cls._rule_url(base, value))))[:2000]


def download_comic_to_cbz(source, chapters, output, reporter, *, progress_range=(0, 1)):
    """Write a staged CBZ in the supplied catalog order and return its page count."""
    extensions = {mime: extension for extension, mime in reversed(_IMAGE_TYPES.items())}
    user_agent = online_image_user_agent(source)
    page_count = 0
    with ZipFile(output, "w", compression=ZIP_STORED) as archive:
        for chapter_index, chapter in enumerate(chapters, 1):
            reporter.check_cancelled()
            result = PcWebNovelScraper.chapter_payload(chapter["url"], source)
            images = result["images"]
            if not images:
                raise ValueError(f"No comic images found for {chapter['title']}")
            if page_count + len(images) > 20_000:
                raise ValueError("Comic archive exceeds 20,000 pages")
            for page_index, url in enumerate(images, 1):
                completed = (chapter_index - 1 + (page_index - 1) / len(images)) / len(chapters)
                start, end = progress_range
                reporter.update(start + (end - start) * completed,
                                f"{chapter['title']} · {page_index}/{len(images)}")
                data, mime = fetch_online_image(url, result["referer"], user_agent=user_agent, reporter=reporter,
                                                **({"cookies": source["_cookies"]} if "_cookies" in source else {}))
                archive.writestr(f"{chapter_index:04d}/{page_index:04d}{extensions[mime]}", data)
                page_count += 1
    return page_count


class PeerAddressForbidden(PermissionError):
    pass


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
                payload["peerBaseUrl"] = PcLanPeerManager._endpoint(*self.target)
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
