"""Common LAN item identity and resumable HTTP downloads."""

import hashlib
import json
import os
import re
from collections import defaultdict
from http.client import HTTPException
from urllib.error import URLError


FINGERPRINT_WINDOW = 65536
MEDIA_ALIASES = {"TXT": "TEXT", "DOCX": "WORD", "PPTX": "PPT", "CBZ": "COMIC"}


def content_fingerprint(path):
    with path.open("rb") as stream:
        size = os.fstat(stream.fileno()).st_size
        head = stream.read(FINGERPRINT_WINDOW)
        stream.seek(max(0, size - FINGERPRINT_WINDOW))
        tail = stream.read(FINGERPRINT_WINDOW)
        return hashlib.sha256(head + tail + size.to_bytes(8, "big")).hexdigest()


def valid_fingerprint(value):
    return value.lower() if isinstance(value, str) and re.fullmatch(r"[a-fA-F0-9]{64}", value) else None


def legacy_item_key(item):
    media = item.get("mediaType")
    title, size = item.get("title"), item.get("fileSizeBytes")
    if not isinstance(title, str) or not isinstance(media, str) or type(size) is not int:
        return None
    return title, MEDIA_ALIASES.get(media, media), size


def match_items(local, remote):
    """Match unique content first, with a legacy fallback when a fingerprint is absent."""
    def grouped(items, key):
        groups = defaultdict(list)
        for item in items:
            groups[key(item)].append(item)
        return groups

    def fingerprint(item):
        return valid_fingerprint(item.get("contentFingerprint"))

    local_prints, remote_prints = grouped(local, fingerprint), grouped(remote, fingerprint)
    paired_local, paired_remote = set(), set()
    for key in (local_prints.keys() & remote_prints.keys()) - {None}:
        if len(local_prints[key]) == len(remote_prints[key]) == 1:
            here, there = local_prints[key][0], remote_prints[key][0]
            paired_local.add(here["id"])
            paired_remote.add(there["id"])
            yield here, there
    local_names, remote_names = grouped(local, legacy_item_key), grouped(remote, legacy_item_key)
    for key in (local_names.keys() & remote_names.keys()) - {None}:
        if len(local_names[key]) == len(remote_names[key]) == 1:
            here, there = local_names[key][0], remote_names[key][0]
            if (here["id"] not in paired_local and there["id"] not in paired_remote
                    and not (fingerprint(here) and fingerprint(there))):
                yield here, there


METADATA_FIELDS = ("title", "folderTag", "author", "description", "tags", "bookmarks")


def normalized_metadata(data):
    fields = {}
    for key in ("title", "folderTag", "author", "description"):
        if key in data:
            value = data[key]
            if not isinstance(value, str) or len(value) > 8192:
                raise ValueError(f"Invalid {key}")
            fields[key] = value if key != "title" else value.strip()
    if not fields.get("title", "untitled"):
        raise ValueError("Title must not be empty")
    if "tags" in data:
        tags = data["tags"]
        if not isinstance(tags, list) or len(tags) > 128 or any(not isinstance(tag, str) or len(tag) > 256 for tag in tags):
            raise ValueError("Invalid tags")
        fields["tags"] = list(dict.fromkeys(tags))
    if "bookmarks" in data:
        bookmarks = data["bookmarks"]
        if not isinstance(bookmarks, list) or len(bookmarks) > 10000:
            raise ValueError("Bookmarks must be an array of objects")
        fields["bookmarks"] = [normalized_bookmark(bookmark) for bookmark in bookmarks]
    return fields


def normalized_bookmark(data):
    if not isinstance(data, dict):
        raise ValueError("Invalid bookmark")
    bookmark = {key: data.get(key, "") for key in ("label", "excerpt", "note")}
    if any(not isinstance(value, str) or len(value) > 65536 for value in bookmark.values()):
        raise ValueError("Invalid bookmark text")
    for key in ("position", "createdAt"):
        value = data.get(key, 0)
        if type(value) is not int or not 0 <= value < 2 ** 63:
            raise ValueError("Invalid bookmark position or timestamp")
        bookmark[key] = value
    bookmark["id"] = (data.get("id") if isinstance(data.get("id"), str) and 0 < len(data["id"]) <= 128
                      else "lan_" + hashlib.sha256(json.dumps(bookmark, sort_keys=True).encode()).hexdigest()[:32])
    return bookmark


def bookmark_key(mark):
    normal = normalized_bookmark({key: value for key, value in mark.items() if key != "id"})
    return normal["id"]


def same_bookmarks(here, there):
    return sorted(map(bookmark_key, here)) == sorted(map(bookmark_key, there))


def merge_bookmarks(current, incoming, deleted=()):
    seen = set(map(bookmark_key, current)) | set(deleted)
    result = list(current)
    for mark in incoming:
        key = bookmark_key(mark)
        if key not in seen:
            result.append(mark)
            seen.add(key)
    return result


def resume_download(open_peer, target, route, path, expected_size, *, expected_fingerprint=None,
                    report=None, mime=None):
    """Continue a partial download using the same entity size and, when present, fingerprint."""
    failures = 0
    resumable = False
    while True:
        offset = path.stat().st_size if path.exists() else 0
        if expected_size is not None and offset > expected_size:
            path.unlink()
            offset = 0
        try:
            options = {"range_header": f"bytes={offset}-"} if offset else {}
            with open_peer(target, route, timeout=30, **options) as response:
                resumable |= response.status == 206 or response.getheader("Accept-Ranges", "").lower() == "bytes"
                mime = response.headers.get_content_type()
                length = response.length
                if response.status == 206 and offset:
                    match = re.fullmatch(r"bytes (\d+)-(\d+)/(\d+)", response.getheader("Content-Range", ""))
                    if not match:
                        raise ValueError("Invalid peer Content-Range")
                    start, end, total = map(int, match.groups())
                    if (start != offset or end != total - 1 or total <= offset
                            or length not in (None, total - offset)
                            or expected_size not in (None, total)):
                        raise ValueError("Peer file range changed")
                elif response.status == 200:
                    offset = 0
                    if length is not None and expected_size not in (None, length):
                        raise ValueError("Peer file size changed")
                    total = expected_size if expected_size is not None else length
                elif response.status == 416 and offset and offset == expected_size:
                    total = offset
                else:
                    raise ValueError(f"Peer returned HTTP {response.status}")
                if response.status != 416:
                    with path.open("ab" if offset else "wb") as output:
                        while total is None or offset < total:
                            if report:
                                report(offset, total)
                            count = FINGERPRINT_WINDOW if total is None else min(FINGERPRINT_WINDOW, total - offset)
                            chunk = response.read1(count)
                            if not chunk:
                                break
                            output.write(chunk)
                            offset += len(chunk)
                    if total is not None and offset != total:
                        raise EOFError("Incomplete peer file")
                    if total is not None and length is None and response.read(1):
                        raise ValueError("Peer sent more bytes than expected")
            break
        except (EOFError, HTTPException, OSError, URLError):
            failures += 1
            if not resumable or failures >= 3 or not path.exists() or path.stat().st_size == 0:
                raise
    if expected_fingerprint and content_fingerprint(path) != expected_fingerprint:
        path.unlink(missing_ok=True)
        raise ValueError("Peer file fingerprint changed")
    if report:
        report(offset, offset)
    return offset, mime
