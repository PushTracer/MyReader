"""Thumbnail extraction and generation across images, comics, EPUB, PDF, and video."""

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
    _COVER_ERRORS, _IMAGE_ARCHIVE_ERRORS, _IMAGE_LIMIT, _IMAGE_TYPES, Image, ImageOps, _attribute, _cache_key,
    _children, _descendants, _first, _image_type, _xml, _zip_target, facade_attr, run_subprocess,
    safe_path, staged_path,
)
from pc_companion.readers import ComicArchiveParser, TextBookParser, _image_member, _natural_key, _open_image_zip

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
                pending = self._pending[request_key] = facade_attr("pc_engines", "Future", Future)()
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
            limit = _IMAGE_LIMIT if facade_attr("pc_engines", "Image", Image) is not None else cls.RAW_IMAGE_LIMIT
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
        if sys.platform != "win32" or facade_attr("pc_engines", "Image", Image) is None:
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
                return facade_attr("pc_engines", "Image", Image).frombytes("RGB", (width, height), pixels.raw, "raw", "BGRX")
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
            result = run_subprocess(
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
        executable = facade_attr("pc_engines", "shutil", shutil).which("ffmpeg")
        if executable is None:
            return None
        for offset in ("00:00:01", "0"):
            try:
                result = run_subprocess([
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
        if facade_attr("pc_engines", "Image", Image) is None:
            return None
        try:
            with cls._PILLOW_OPEN_LOCK, warnings.catch_warnings():
                warnings.simplefilter("error", facade_attr("pc_engines", "Image", Image).DecompressionBombWarning)
                source = facade_attr("pc_engines", "Image", Image).open(io.BytesIO(data))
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
                    resampling = getattr(facade_attr("pc_engines", "Image", Image), "Resampling", facade_attr("pc_engines", "Image", Image)).LANCZOS
                    image = image.resize((width, height), resampling, reducing_gap=3.0)
                if has_alpha:
                    background = facade_attr("pc_engines", "Image", Image).new("RGB", image.size, "white")
                    background.paste(image, mask=image.getchannel("A"))
                    image = background
                output = io.BytesIO()
                image.save(output, "JPEG", quality=87)
                return output.getvalue()
        except (OSError, ValueError, facade_attr("pc_engines", "Image", Image).DecompressionBombError, facade_attr("pc_engines", "Image", Image).DecompressionBombWarning):
            return None

    @staticmethod
    def _epub_cover(path):
        with facade_attr("pc_engines", "_open_image_zip", _open_image_zip)(path) as archive:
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

