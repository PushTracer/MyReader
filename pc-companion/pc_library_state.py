"""Exchange public library state with the authenticated peer that owns it."""

import json
import re
import time
from urllib.parse import parse_qs, urlsplit

from pc_engines import parse_legado_sources, source_identity, source_type


def _shareable_url(value, *, optional=False):
    if value == "" and optional:
        return True
    if not isinstance(value, str) or not value or len(value) > 8192:
        return False
    try:
        parsed = urlsplit(value)
        return (
            parsed.scheme in ("http", "https")
            and bool(parsed.hostname)
            and parsed.username is None
            and parsed.password is None
            and not {"token", "access_token", "api_key", "password", "auth"}.intersection(
                key.lower() for key in parse_qs(parsed.query, keep_blank_values=True, max_num_fields=200)
            )
        )
    except ValueError:
        return False


def _export_sources(sources):
    result = []
    for source in sources:
        if source.get("format") != "legado" or source.get("header"):
            continue
        if not _shareable_url(source.get("bookSourceUrl")) or "," in source.get("searchUrl", ""):
            continue
        result.append({key: value for key, value in source.items() if key != "header"})
    return result[:500]


def _integer(value, maximum):
    return type(value) is int and 0 <= value <= maximum


def _stats_snapshot(value):
    if not isinstance(value, dict):
        return None
    daily, formats = value.get("daily", {}), value.get("byMediaType", {})
    if not isinstance(daily, dict) or not isinstance(formats, dict) or len(daily) > 4000 or len(formats) > 24:
        return None
    clean_daily, clean_formats = {}, {}
    for day, bucket in daily.items():
        if not re.fullmatch(r"[0-9]{4}-[0-9]{2}-[0-9]{2}", day) or not isinstance(bucket, dict):
            continue
        seconds, sessions = bucket.get("seconds", 0), bucket.get("sessions", 0)
        if _integer(seconds, 31_536_000) and _integer(sessions, 100_000):
            clean_daily[day] = {"date": day, "seconds": seconds, "sessions": sessions}
    for media, seconds in formats.items():
        if 1 <= len(media) <= 24 and _integer(seconds, 31_536_000_000):
            clean_formats[media] = seconds
    return {"daily": clean_daily, "byMediaType": clean_formats}


def combined_stats(local, peers):
    result = dict(local)
    daily = {day: dict(bucket) for day, bucket in local.get("daily", {}).items()}
    formats = dict(local.get("byMediaType", {}))
    for peer in peers.values():
        for day, bucket in peer["daily"].items():
            totals = daily.setdefault(day, {"seconds": 0, "sessions": 0, "units": 0})
            totals["seconds"] += bucket["seconds"]
            totals["sessions"] += bucket["sessions"]
        for media, seconds in peer["byMediaType"].items():
            formats[media] = formats.get(media, 0) + seconds
    return dict(result, daily=daily, byMediaType=formats)


def _merge_sources(store, incoming, revision_limit):
    existing = {source_identity(source): source for source in store.sources()}
    mapped = {}
    for raw in incoming:
        if not isinstance(raw, dict) or "header" in raw or not _shareable_url(raw.get("bookSourceUrl")):
            continue
        if not isinstance(raw.get("searchUrl", ""), str) or "," in raw.get("searchUrl", ""):
            continue
        stamp = raw.get("updatedAt", 0)
        if not _integer(stamp, revision_limit):
            continue
        parsed = parse_legado_sources(json.dumps(raw, ensure_ascii=False))
        if not parsed:
            continue
        source = parsed[0]
        identity = source_identity(source)
        old = existing.get(identity)
        if old:
            source["id"] = old["id"]
        if old is None or old.get("format") == "legado" and not old.get("header") and stamp > old.get("updatedAt", 0):
            source["updatedAt"] = stamp
            store.put_source(source, append=True)
            existing[identity] = source
        if isinstance(raw.get("id"), str):
            mapped[raw["id"]] = source["id"]
    return mapped


def _merge_online_reads(store, incoming, source_ids, revision_limit):
    existing = {row["bookUrl"]: row for row in store.records("online_reads").values() if "bookUrl" in row}
    for read in incoming:
        if not isinstance(read, dict):
            continue
        url, source_id, stamp = read.get("bookUrl"), read.get("sourceId"), read.get("updatedAt")
        if not _shareable_url(url) or not isinstance(source_id, str) or not 1 <= len(source_id) <= 160:
            continue
        if not _integer(stamp, revision_limit) or not _shareable_url(read.get("lastChapterUrl", ""), optional=True):
            continue
        kind = read.get("sourceType", 0)
        if type(kind) is not int or kind not in (0, 2) or type(read.get("isFavorite", False)) is not bool:
            continue
        chapter, total, offset = (read.get(field, 0) for field in ("lastChapterIndex", "totalChapters", "lastOffset"))
        if not (_integer(chapter, 100_000) and _integer(total, 100_000) and _integer(offset, 10_000_000)):
            continue
        previous = existing.get(url)
        if previous and previous.get("updatedAt", 0) >= stamp:
            continue
        source_id = previous["sourceId"] if previous else source_ids.get(source_id, source_id)
        key = f"{source_id}|{url}"
        clean = {"key": key, "sourceId": source_id, "bookUrl": url, "sourceType": kind, "updatedAt": stamp,
                 "isFavorite": read.get("isFavorite", False), "lastChapterIndex": chapter, "totalChapters": total}
        for field in ("title", "author", "sourceName", "coverUrl", "lastChapterUrl", "lastChapterTitle", "summary"):
            value = read.get(field, "")
            clean[field] = value[:8192 if field.endswith("Url") else 1000] if isinstance(value, str) else ""
        if kind == 2:
            clean["lastOffset"] = offset
        elif previous and previous.get("lastChapterUrl") == clean["lastChapterUrl"]:
            clean["lastOffset"] = previous.get("lastOffset", 0)
        else:
            clean["lastOffset"] = 0
        store.put_record("online_reads", key, clean)
        existing[url] = clean


def exchange_state(store, own_device, peer_device, incoming):
    if not isinstance(incoming, dict) or incoming.get("deviceId") != peer_device:
        raise ValueError("Sync state does not belong to the authenticated peer")
    sources, reads = incoming.get("sources", []), incoming.get("onlineReads", [])
    if not isinstance(sources, list) or len(sources) > 500 or not isinstance(reads, list) or len(reads) > 200:
        raise ValueError("Sync state is too large")
    peer_stats = _stats_snapshot(incoming.get("stats", {}))
    limit = time.time_ns() // 1_000_000 + 60_000
    with store.transaction():
        source_ids = _merge_sources(store, sources, limit)
        _merge_online_reads(store, reads, source_ids, limit)
        if peer_stats is not None and store.setting(peer_device, scope="lanPeerStats") != peer_stats:
            store.set_settings({peer_device: peer_stats}, scope="lanPeerStats")
    local_reads = sorted(store.records("online_reads").values(),
                         key=lambda read: (read.get("isFavorite", False), read.get("updatedAt", 0)), reverse=True)
    exported_reads = []
    for read in local_reads:
        if _shareable_url(read.get("bookUrl")) and _shareable_url(read.get("lastChapterUrl", ""), optional=True):
            exported_reads.append(dict(read, lastOffset=int(read.get("lastOffset", 0)) if source_type(read) == 2 else 0))
    return {
        "deviceId": own_device,
        "sources": _export_sources(store.sources()),
        "onlineReads": exported_reads[:200],
        "stats": _stats_snapshot(store.stats()) or {},
    }
