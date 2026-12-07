"""Reader, storage, and transfer engines for the MyReader PC Companion."""


import base64
import codecs
import copy
import html
import io
import ipaddress
import json
import math
import mmap
import os
import posixpath
import re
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
from concurrent.futures import ThreadPoolExecutor, wait
from contextlib import ExitStack, contextmanager
from datetime import datetime, timedelta
from decimal import Decimal
from functools import lru_cache
from hashlib import sha1
from html.parser import HTMLParser
from http.client import HTTPConnection, HTTPException, HTTPSConnection
from pathlib import Path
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


class ComicArchiveParser:
    @classmethod
    def _index(cls, path):
        return cls._cached(*_cache_key(Path(path).resolve()))

    @staticmethod
    @lru_cache(maxsize=32)
    def _cached(path, mtime, size, ctime):
        try:
            with _open_image_zip(path) as archive:
                entries = archive.infolist()
                if len(entries) > 20_000:
                    raise BadZipFile("Image archive has too many entries")
                names = [entry.filename for entry in entries
                         if _image_member(entry) and archive.getinfo(entry.filename) is entry]
                return tuple(sorted(names, key=_natural_key))
        except _IMAGE_ARCHIVE_ERRORS:
            return ()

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
        names = cls._index(path)
        if not 0 <= index < len(names):
            raise IndexError("Comic page not found")
        name = names[index]
        try:
            with _open_image_zip(path) as archive:
                entry = archive.getinfo(name)
                if not _image_member(entry):
                    raise IndexError("Comic page not found")
                with archive.open(entry) as page:
                    yield page, entry.file_size, _IMAGE_TYPES[posixpath.splitext(name)[1].lower()]
        except _IMAGE_ARCHIVE_ERRORS as exc:
            raise ValueError("Comic page could not be read") from exc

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
    _PDF_FILTER = re.compile(rb"/Filter\s*(?:/DCTDecode\b|\[\s*/DCTDecode\s*\])")
    _PDF_STREAM = re.compile(rb">>\s*stream(?:\r\n|\r|\n)")
    _PDF_STREAM_END = re.compile(rb"[\x00\t\n\f\r ]endstream\b")
    _PDF_LENGTH = re.compile(rb"/Length\s+(\d{1,12})\b(?!\s+\d+\s+R\b)")
    _PDF_WHITESPACE = b"\x00\t\n\f\r "

    def __init__(self, cache_dir):
        self.cache_dir = Path(cache_dir).absolute()
        self._locks = tuple(threading.Lock() for _ in range(16))
        self._cache_write_lock = threading.Lock()

    def get_thumbnail(self, path, media_type):
        path = Path(path).resolve()
        _, mtime, size, _ = _cache_key(path)
        key = sha1(os.fsencode(path) + f"\0{mtime}\0{size}".encode("ascii")).hexdigest()
        cache = self.cache_dir / f"{key}.jpg"
        with self._locks[int(key[0], 16)]:
            if safe_path(cache, self.cache_dir.parent):
                try:
                    with cache.open("rb") as stream:
                        data = stream.read(_IMAGE_LIMIT + 1)
                    if len(data) <= _IMAGE_LIMIT and (mime := _image_type(data)):
                        return data, mime
                except OSError:
                    pass

            with self._GENERATION_SLOTS:
                return self._generate_thumbnail(path, media_type, cache, mtime, size)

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
            if _cache_key(path)[1:3] == (mtime, size) and safe_path(cache, self.cache_dir.parent):
                try:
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
            self.parts.append(f"<{tag}>")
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
    @lru_cache(maxsize=12)
    def _cached(cls, path, mtime, size, ctime, charset):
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
        paragraphs, images, tables, elements = [], [], [], []
        for node in tree.iter():
            kind = _local(node.tag)
            if kind == "sp":
                body = next(_children(node, "txBody"), None)
                if body is None:
                    continue
                lines = [text for p in _children(body, "p") if (text := _drawing_text(p).strip())]
                if not lines:
                    continue
                placeholder = _first(node, "ph")
                is_title = placeholder is not None and placeholder.get("type") in ("title", "ctrTitle")
                if is_title and not title:
                    title = " ".join(lines)
                paragraphs.extend(lines)
                elements.append({"type": "text", "isTitle": is_title, "paragraphs": lines,
                                 "rect": cls._rect(node, width, height)})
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
            root = _xml(archive, cls.DOCUMENT)
        body = _first(root, "body")
        if body is None:
            raise ValueError("DOCX document body is missing")
        paragraphs = []
        for paragraph in _children(body, "p"):
            props = next(_children(paragraph, "pPr"), None)
            pstyle = _first(props, "pStyle") if props is not None else None
            style = _attribute(pstyle, "val") if pstyle is not None else ""
            heading = re.match(r"(?:[1-9]$|heading|title|subtitle|标题|標題)", style, re.I)
            outline = _first(props, "outlineLvl") if props is not None else None
            is_heading = bool(heading) or (
                outline is not None and re.fullmatch(r"[0-8]", _attribute(outline, "val")) is not None
            )
            paragraphs.append({"index": len(paragraphs), "text": cls._text(paragraph), "style": style,
                               "isHeading": is_heading, "bold": cls._format(paragraph, "b"),
                               "italic": cls._format(paragraph, "i")})
        tables = [[["\n".join(cls._text(p) for p in _children(cell, "p"))
                    for cell in _children(row, "tc")] for row in _children(table, "tr")]
                  for table in _children(body, "tbl")]
        return {"paragraphs": paragraphs, "tables": tables}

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
        with self.manager._lock:
            state = self.manager._tasks[self.task_id]
            state.update(progress=min(float(progress), 1) if math.isfinite(progress) and progress >= 0 else -1,
                         detail=str(detail))

    def is_cancelled(self):
        return self.cancelled.is_set()

    def check_cancelled(self):
        if self.is_cancelled():
            raise TaskCancelled("Cancelled")


class PcBackgroundTaskManager:
    def __init__(self, receipt_file=None):
        self._lock = threading.RLock()
        self._pool = ThreadPoolExecutor(max_workers=3, thread_name_prefix="MyReader")
        self._tasks = {}
        self._events = {}
        self._receipt_file = receipt_file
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

    def enqueue(self, kind, title, subtitle, runner, *, on_done=None, persist_start=True):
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
                self._pool.submit(self._run, task_id, event, runner, on_done)
            except Exception:
                self._tasks.pop(task_id)
                self._events.pop(task_id)
                raise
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
        finally:
            if on_done:
                on_done()
        with self._lock:
            self._tasks[task_id].update(fields, finishedAt=int(time.time() * 1000))
            self._events.pop(task_id, None)
            self._save()

    def list_tasks(self):
        with self._lock:
            return [dict(task) for task in reversed(self._tasks.values())]

    def relocate_receipts(self, path):
        with self._lock:
            self._receipt_file = path

    def cancel(self, task_id):
        with self._lock:
            event = self._events.get(task_id)
            if event:
                event.set()
            return event is not None

    def clear_finished(self):
        with self._lock:
            finished = [key for key, task in self._tasks.items() if task["status"] != "RUNNING"]
            for key in finished:
                del self._tasks[key]
            self._save()
            return len(finished)

    def close(self):
        with self._lock:
            for event in self._events.values():
                event.set()
        self._pool.shutdown(wait=True)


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


def _public_fetch(url, deadline, limit, *, method="GET", body=None, headers=None, reporter=None, connect_timeout=None):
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
            connection.request(method, target, body=body, headers=headers)
            sock.settimeout(_remaining_web_time(deadline))
            with connection.getresponse() as response:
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


def fetch_online_image(url, referer="", *, user_agent=None, timeout=12, reporter=None):
    if referer:
        _http_url(referer)
    host = _http_url(url)[1][1]
    if user_agent is None and (host == "uploads.mangadex.org" or host.endswith(".mangadex.network")):
        user_agent = _MANGADEX_USER_AGENT
    headers = {"accept": "image/*", "referer": referer, "user-agent": user_agent}
    _, payload, response_headers = _retry_public_get(
        url, time.monotonic() + timeout, LEGADO_DOWNLOAD_LIMIT, headers=headers, reporter=reporter)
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


def _without_scripts(value):
    value = re.sub(r"<js\s*>.*?(?:</js\s*>|\Z)", "", value, flags=re.I | re.S)
    return re.split(r"@js\s*:", value, maxsplit=1, flags=re.I)[0].strip()


def _legado_headers(value):
    if isinstance(value, str):
        try:
            value = json.loads(_without_scripts(value))
        except ValueError:
            return {}
    return _web_headers(value)


def online_image_user_agent(source):
    return _legado_headers(source.get("header")).get("user-agent")


def _split_legado_url(raw):
    return re.split(r',\s*(?=\{\s*["}])', raw, maxsplit=1)


def _legado_request(template, base, query=None, page=1):
    raw = _without_scripts(template)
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

    headers = _legado_headers(options.get("headers"))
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
    if value.startswith(("https://", "http://")) or (
        value.startswith("/") and (not value.startswith("//") or "." in urlsplit(value).netloc)
    ):
        return [value]
    return []


def _select_rule(context, value, *, nodes=False, default="text"):
    value = value.strip()
    if not value:
        return [context] if nodes else []
    if not isinstance(context, _RuleNode):
        return _json_path(context, value)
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


def _legado_rule(context, rule, deadline, *, nodes=False, default="text"):
    parts = _without_scripts(rule).split("##", 3)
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
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError("Source timed out")
        with _network_get(url, remaining, origin) as response:
            data = bytearray()
            read = getattr(response, "read1", response.read)
            while chunk := read(CHUNK_SIZE):
                data.extend(chunk)
                if len(data) > 4 * 1024 * 1024:
                    raise ValueError("Source page is too large")
                if time.monotonic() >= deadline:
                    raise TimeoutError("Source timed out")
            return response.geturl(), _decode_web_page(bytes(data), response.headers)

    @staticmethod
    def _matches(pattern, page, deadline, limit):
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError("Source timed out")
        data = json.dumps({"pattern": pattern, "text": page, "limit": limit}, ensure_ascii=False).encode("utf-8")
        # Keep editable regexes in a killable subprocess in both launch modes.
        if getattr(sys, "frozen", False):
            command = [sys.executable, "--internal-regex-worker"]
        else:
            command = [sys.executable, "-I", str(Path(__file__).with_name("pc_regex_worker.py"))]
        try:
            proc = subprocess.run(command, input=data, capture_output=True,
                                  check=True, timeout=remaining, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        except subprocess.TimeoutExpired as exc:
            raise TimeoutError("Source pattern timed out") from exc
        except subprocess.CalledProcessError as exc:
            raise ValueError("Source regex could not be applied") from exc
        return json.loads(proc.stdout)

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
        url, method, body, request_headers, charset = _legado_request(template, base, query)
        headers = _legado_headers(source.get("header"))
        origins = {_http_url(base)[1]}
        if source.get("searchUrl"):
            try:
                search_url = _legado_request(source["searchUrl"], base, "")[0]
                origins.add(_http_url(search_url)[1])
            except ValueError:
                pass
        if _http_url(url)[1] not in origins:
            headers = {key: value for key, value in headers.items() if key == "user-agent"}
        final, data, response_headers = _public_fetch(
            url, deadline, _WEB_PAGE_LIMIT, method=method, body=body, headers={**headers, **request_headers})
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
        static_catalog = not any(match[1] != "page" for match in _LEGADO_SEARCH_TOKEN.finditer(template))
        keyword = query.casefold()
        base, doc = cls._fetch_legado(template, source, deadline, query)
        rules = source["ruleSearch"]
        list_rule = rules.get("bookList", "")
        nodes = _legado_rule(doc, list_rule, deadline, nodes=True) if _without_scripts(list_rule) else []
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
        nodes = _legado_rule(doc, list_rule, deadline, nodes=True) if _without_scripts(list_rule) else []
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
            alternatives = _without_scripts(rule).split("||")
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


def download_comic_to_cbz(source, chapters, output, reporter):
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
                reporter.update((chapter_index - 1 + (page_index - 1) / len(images)) / len(chapters),
                                f"{chapter['title']} · {page_index}/{len(images)}")
                data, mime = fetch_online_image(url, result["referer"], user_agent=user_agent, reporter=reporter)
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
    ))

    def __init__(self, endpoint, target, local_port, peer_info):
        self.endpoint = endpoint
        self.target = target  # A validated numeric address, pinned for these workers.
        self.local_port = local_port
        self.peer_info = peer_info
        self._lock = threading.Lock()
        self._stop = threading.Event()
        self._sockets = set()
        self._connected = set()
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
                with self._connection(self.target) as upstream:
                    upstream.request("POST", "/api/bridge/poll", payload,
                                     {"Content-Type": "application/json", "Connection": "close"})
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
        if local_path.startswith(("/api/lan/", "/api/library/reveal/", "/api/storage/")) and not pull:
            self._respond(req_id, 403)
            return
        try:
            if method not in ("GET", "HEAD", "POST", "PUT", "DELETE", "PATCH", "OPTIONS"):
                raise ValueError("Unsupported bridge method")
            raw_headers = request.get("headers", {})
            if not isinstance(raw_headers, dict):
                raise ValueError("Invalid bridge headers")
            headers = {name.lower(): value for name, value in raw_headers.items()
                       if name.lower() in self.REQUEST_HEADERS and isinstance(value, str)
                       and not re.search(r"[^\x20-\x7e\x80-\xff]", value)}
            body = base64.b64decode(request.get("bodyBase64", ""), validate=True)
            if len(body) > self.MAX_REQUEST_BODY:
                raise ValueError("Bridge request body is too large")
            if pull:
                if len(body) > 2 * 1024 * 1024:
                    raise ValueError("Bridge pull metadata is too large")
                payload = json.loads(body)
                if not isinstance(payload, dict):
                    raise ValueError("Bridge pull requires a JSON object")
                base_url = payload.get("peerBaseUrl")
                if base_url is None or (isinstance(base_url, str) and not base_url.strip()):
                    payload["peerBaseUrl"] = PcLanPeerManager._endpoint(*self.target)
                body = json.dumps(payload, allow_nan=False).encode("utf-8")
        except (ValueError, TypeError):
            self._respond(req_id, 400)
            return

        with ExitStack() as stack:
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
            while length:
                chunk = response.read(min(CHUNK_SIZE, length))
                if not chunk:
                    raise OSError("Incomplete local bridge response")
                upstream.send(chunk)
                length -= len(chunk)
            with upstream.getresponse() as ack:
                if ack.status not in (200, 204, 404):  # A reader can cancel before the response arrives.
                    raise OSError(f"Bridge response returned HTTP {ack.status}")


class PcReverseBridgeManager:
    def __init__(self, peer_info):
        self._peer_info = peer_info
        self._peers = {}
        self._lock = threading.Lock()
        self._closed = False

    def start(self, key, target, local_port, endpoint):
        with self._lock:
            self._start(key, target, local_port, endpoint)

    def move(self, key, target):
        with self._lock:
            previous = self._peers.get(key)
            if previous:
                self._start(key, target, previous.local_port, target)

    def _start(self, key, target, local_port, endpoint):
        if self._closed:
            return
        previous = self._peers.get(key)
        if previous and (previous.target, previous.local_port, previous.endpoint) == (target, local_port, endpoint):
            return
        if previous:
            previous.stop()
        bridge = PcReverseBridge(endpoint, target, local_port, self._peer_info)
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

    def diagnostics(self):
        with self._lock:
            return [{"host": bridge.endpoint[0], "port": bridge.endpoint[1], "mode": "bridge",
                     "state": "connected" if bridge.connected() else "connecting"}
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
        "127.0.0.0/8", "169.254.0.0/16",
        "::1/128", "fc00::/7", "fe80::/10",
    ))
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
        self._stop = threading.Event()
        self._thread = None
        self._handoff_workers = ThreadPoolExecutor(max_workers=8, thread_name_prefix="MyReader handoff")
        self._reconnect_workers = ThreadPoolExecutor(max_workers=2, thread_name_prefix="MyReader reconnect")
        self._reconnect = None

    def set_reconnect_callback(self, callback):
        self._reconnect = callback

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
                       or record.get("linkMode") != pairs[key].get("linkMode")}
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

    @staticmethod
    @contextmanager
    def open_peer(target, route, *, method="GET", timeout=8, body=None, range_header=None):
        headers = {"User-Agent": "MyReader-PC/2.0", "Accept-Encoding": "identity", "Connection": "close"}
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
        return dict(saved | discovered, baseUrl=self._endpoint(*address), paired=bool(saved), manual=bool(saved),
                    lastSeenAt=seen or saved.get("pairedAt", 0), linkMode=saved.get("linkMode", "unknown"),
                    bridgeActive=bridge_active, online=bridge_active or bool(seen and seen >= self._now() - self.ttl * 1000))

    def list_peers(self):
        with self._lock:
            self._expire()
            peers = (self._public_peer(key) for key in self._paired.keys() | self._peers.keys())
            return sorted(peers, key=lambda peer: (-peer["lastSeenAt"], peer["host"], peer["port"]))

    def _json_request(self, target, route, payload=None, *, deadline=None, accepted_status=(200,)):
        body = json.dumps(payload, allow_nan=False).encode("utf-8") if payload is not None else None
        timeout = 8 if deadline is None else deadline - time.monotonic()
        if timeout <= 0:
            raise TimeoutError("Peer request timed out")
        with self.open_peer(target, route, method="GET" if body is None else "POST", timeout=timeout,
                            body=body) as response:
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

    def _pair_verified(self, address, info, mode=None):
        with self._lock:
            self._expire()
            key = self._device_key(info.get("deviceId")) or self._find_address(address)
            previous = self._paired.get(key) or self._paired.get(address, {})
            seen = self._now()
            discovery = self._peers.get(key) or self._peers.get(address, {})
            record = dict(self._peer_record(*address, discovery | previous | info),
                          pairedAt=previous.get("pairedAt", seen))
            if not record["deviceId"]:
                record["deviceId"] = previous.get("deviceId", "") or discovery.get("deviceId", "")
            mode = mode or previous.get("linkMode")
            if mode:
                record.update(linkMode=mode, connectionMode=mode)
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
            return self._public_peer(key)

    def accept_handshake(self, source, payload):
        result = {"ok": True, "directReachable": False, "bridgeSupported": False}
        device_id = self._device_key(payload.get("deviceId"))
        source_ip = ipaddress.ip_address(source)
        if (device_id and device_id == self._device_key(self.device_id)) or (not source_ip.is_loopback and not any(
                source_ip in network for network in self.HANDSHAKE_NETWORKS)):
            return result
        origin = self._endpoint(*self._peer_key(source, payload.get("port")))
        candidates = payload.get("candidateUrls", [])
        if not isinstance(candidates, list):
            raise ValueError("candidateUrls must be an array")
        seen = set()
        for url in (origin, *candidates):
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
                info = self._json_request(key, "/api/info", deadline=time.monotonic() + 1.5)
                self._validate_peer_info(info)
                verified_id = self._device_key(info.get("deviceId"))
                if device_id and verified_id and verified_id != device_id:
                    continue
                self._peer_record(*key, info)
            except (OSError, HTTPException, ValueError, TypeError, OverflowError, RecursionError):
                continue
            self._pair_verified(key, info, "direct")
            return dict(result, directReachable=True, reachableUrl=self._endpoint(*key))
        return result

    def paired_keys(self):
        with self._lock:
            return [self._address(peer) for peer in self._paired.values()]

    def handshake_peer(self, host, port, local_port, payload):
        address = self._peer_key(host, port)
        with self._lock:
            key = self._find_address(address, paired_only=True)
            original = self._paired.get(key)
        if original is None:
            raise ValueError("Connect to the repository before starting a handshake")
        mode = "unknown"
        target = None
        responded = False
        try:
            target = self._lan_target(*address)
            response = self._json_request(target, "/api/handshake", payload, deadline=time.monotonic() + 8)
            responded = True
            if isinstance(response, dict) and response.get("ok") is True:
                if response.get("directReachable") is True:
                    mode = "direct"
                elif response.get("directReachable") is False and response.get("bridgeSupported") is True:
                    mode = "bridge"
        except (OSError, HTTPException, ValueError, RecursionError):
            # A saved bridge can resume polling while the phone is temporarily offline.
            if target is not None and original.get("linkMode") == "bridge":
                mode = "bridge"
        with self._lock:
            if key not in self._paired:
                return None
            if self._paired[key] is original and responded:
                self._paired_seen[key] = self._now()
            if self._paired[key] is original and (mode != "unknown" or original.get("linkMode")):
                record = dict(original)
                if mode == "unknown":
                    record.pop("linkMode", None)
                    record.pop("connectionMode", None)
                else:
                    record.update(linkMode=mode, connectionMode=mode)
                if record != original:
                    self._store_pairs(self._paired | {key: record})
                if self._bridges:
                    if mode == "bridge":
                        self._bridges.start(key, target, local_port, address)
                    else:
                        self._bridges.remove_peer(key)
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

    def push_progress(self, target, payload):
        metadata = ("title", "mediaType", "fileSizeBytes")
        key = target, payload["itemId"]
        with self._lock:
            cached = self._legacy_progress.get(key)
            if cached is not None and cached[1] > time.monotonic():
                payload = cached[0] | payload
                self._legacy_progress.move_to_end(key)
        result = self._json_request(target, "/api/progress", payload)
        if not isinstance(result, dict) or result.get("updated") is not False or all(field in payload for field in metadata):
            return result

        # Older Android servers require catalog fields and report updated=false when they are missing.
        try:
            catalog = self._read_catalog(target)
        except (URLError, ValueError, RecursionError):
            return result
        item = next((item for item in catalog if item.get("id") == payload["itemId"]), {})
        if not all(field in item for field in metadata):
            return result
        fields = {field: item[field] for field in metadata}
        with self._lock:
            self._legacy_progress[key] = (fields, time.monotonic() + self.LEGACY_PROGRESS_TTL)
            self._legacy_progress.move_to_end(key)
            if len(self._legacy_progress) > self.LEGACY_PROGRESS_LIMIT:
                self._legacy_progress.popitem(last=False)
        return self._json_request(target, "/api/progress", fields | payload)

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
        route_id = quote(str(item_id), safe="")
        with staged_path(index.primary_dir) as temp:
            bookmarks = self._json_request(target, "/api/bookmarks/" + route_id)
            if not isinstance(bookmarks, list) or any(not isinstance(mark, dict) for mark in bookmarks):
                raise ValueError("Invalid peer bookmarks")
            size = item.get("fileSizeBytes")
            if type(size) is not int or size < 0:
                raise ValueError("Invalid peer file size")
            if reporter:
                reporter.check_cancelled()
            with self.open_peer(target, "/api/file/" + route_id) as response, temp.open("wb") as output:
                if response.status != 200:
                    raise URLError(f"Peer returned HTTP {response.status}")
                extension = self.MIME_EXTENSIONS.get(response.headers.get_content_type())
                observed = response.getheader("Content-Length")
                if observed is not None and int(observed) != size:
                    raise ValueError("Peer file size changed")
                copy_chunks(response, output, size, reporter, progress_range=progress_range)
                if observed is None and response.read(1):
                    raise ValueError("Peer sent more bytes than expected")
            if reporter:
                reporter.check_cancelled()
            result = index.publish_generated(temp, item.get("title"), item.get("mediaType"), item, bookmarks,
                                             file_extension=extension)
        return {"resultId": result["id"], "resultMessage": f"Downloaded {result['title']}"}

    def sync_progress(self, host, port, index):
        target = self._lan_target(*self._peer_key(host, port))
        remote = self._read_catalog(target)
        by_signature = defaultdict(list)
        for item in remote:
            by_signature[self._signature(item)].append(item)
        local = defaultdict(list)
        for item in index.rescan():
            local[self._signature(item)].append(item)
        pulled, pushed = 0, 0
        for signature, matches in local.items():
            peers = by_signature.get(signature, [])
            if len(matches) != 1 or len(peers) != 1:
                continue
            here, there = matches[0], peers[0]
            here_time, there_time = here["lastOpenedAt"], int(there.get("lastOpenedAt", 0))
            if there_time > here_time:
                pulled += bool(index.update_progress(dict(there, itemId=here["id"])))
            elif here_time > there_time:
                response = self._json_request(target, "/api/progress", dict(here, itemId=there["id"]))
                pushed += bool(response.get("updated"))
        return {"pulled": pulled, "pushed": pushed, "updatedCount": pulled + pushed}

    @staticmethod
    def _signature(item):
        return tuple(item.get(key) for key in ("title", "mediaType", "fileSizeBytes"))
