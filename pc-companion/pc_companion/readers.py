"""Document, comic, office, EXIF, PDF, reading stats, and video transcode engines."""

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
    CHUNK_SIZE, XML_LIMIT, _COVER_ERRORS, _IMAGE_ARCHIVE_ERRORS, _IMAGE_LIMIT, _IMAGE_TYPES, _VOID_TAGS,
    Image, ExifTags, ImageOps, _attribute, _cache_key, _children, _descendants, _first, _image_type,
    _local, _member_bytes, _rel_id, _xml, _xml_bytes, _zip_target, copy_chunks, facade_attr,
    run_subprocess, safe_path, staged_path,
)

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
            res = run_subprocess([exe, "-tf", str(path)], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                 timeout=15, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
            if res.returncode != 0:
                return []
            raw_lines = res.stdout.decode("utf-8", errors="replace").splitlines()
            return [line.strip().replace("\\", "/") for line in raw_lines if _safe_comic_relname(line.strip().replace("\\", "/"))]
        if tool == "unrar":
            res = run_subprocess([exe, "lb", str(path)], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                 timeout=15, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
            if res.returncode != 0:
                return []
            raw_lines = res.stdout.decode("utf-8", errors="replace").splitlines()
            return [line.strip().replace("\\", "/") for line in raw_lines if _safe_comic_relname(line.strip().replace("\\", "/"))]
        res = run_subprocess([exe, "l", "-slt", str(path)], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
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
            tmp_dir = Path(tmp).resolve(strict=True)
            if tool in ("bsdtar", "tar"):
                cmd = [exe, "-xf", str(archive_path), "-C", str(tmp_dir), member_name]
            elif tool == "unrar":
                cmd = [exe, "x", "-o+", "-idq", str(archive_path), member_name, str(tmp_dir)]
            else:
                cmd = [exe, "x", "-y", f"-o{tmp_dir}", str(archive_path), member_name]
            res = run_subprocess(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=20,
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
        ended_at = facade_attr("pc_engines", "time", time).time()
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
        today = datetime.fromtimestamp(facade_attr("pc_engines", "time", time).time()).date()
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
            previous = offset = 0
            for match in needle.finditer(text):
                # JS and Android use UTF-16 code units, including for supplementary characters.
                offset += len(text[previous:match.start()].encode("utf-16-le", errors="surrogatepass")) // 2
                previous = match.start()
                snippet = text[max(0, match.start() - 45):match.end() + 65]
                hits.append({"chapterIndex": i, "chapterTitle": title, "charOffset": offset, "snippet": " ".join(snippet.split())})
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
                res = run_subprocess(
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
        res = run_subprocess(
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
        if facade_attr("pc_engines", "Image", Image) is not None:
            try:
                with facade_attr("pc_engines", "Image", Image).open(path) as img:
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
        if facade_attr("pc_engines", "Image", Image) is None:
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
        with facade_attr("pc_engines", "Image", Image).open(path) as img:
            converted = ImageOps.exif_transpose(img)
            if "A" in converted.getbands() or "transparency" in converted.info:
                rgba = converted.convert("RGBA")
                converted = facade_attr("pc_engines", "Image", Image).new("RGB", rgba.size, "white")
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
            with facade_attr("pc_engines", "Image", Image).open(io.BytesIO(data)) as image:
                if (image.format != "JPEG" or image.mode not in ("L", "RGB")
                        or image.size != (numeric[b"Width"], numeric[b"Height"])):
                    return None
                if grayscale:
                    image = image.convert("L")
                image.thumbnail((max_dim, max_dim), getattr(facade_attr("pc_engines", "Image", Image), "Resampling", facade_attr("pc_engines", "Image", Image)).LANCZOS)
                output = io.BytesIO()
                image.save(output, "JPEG", quality=quality, optimize=True, progressive=True)
                return output.getvalue(), image.width, image.height, image.mode
        except (OSError, ValueError, facade_attr("pc_engines", "Image", Image).DecompressionBombError):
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
                if 0 < size < 10_000_000_000 and facade_attr("pc_engines", "Image", Image):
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

