"""SQLite metadata for the desktop library. Paths and DTOs keep their existing wire format."""

import hashlib
import json
import os
import sqlite3
import threading
from contextlib import contextmanager, suppress
from pathlib import Path

from pc_engines import PcReadingStats, safe_path, source_type


DB_NAME = ".myreader_pc_meta.sqlite3"
LEGACY_NAME = ".myreader_pc_meta.json"
ITEM_FIELDS = ("lastPosition", "totalUnits", "progress", "lastOpenedAt", "title", "folderTag")
SCHEMA = """
CREATE TABLE IF NOT EXISTS items (
    id TEXT PRIMARY KEY, path_norm TEXT UNIQUE, lastPosition INTEGER, totalUnits INTEGER,
    progress REAL, lastOpenedAt INTEGER, title TEXT, folderTag TEXT, extra TEXT
);
CREATE INDEX IF NOT EXISTS items_opened ON items(lastOpenedAt DESC) WHERE lastOpenedAt IS NOT NULL;
CREATE TABLE IF NOT EXISTS item_path_aliases (
    path_norm TEXT PRIMARY KEY, item_id TEXT NOT NULL REFERENCES items(id)
);
CREATE TABLE IF NOT EXISTS bookmarks (
    row_id INTEGER PRIMARY KEY, item_id TEXT NOT NULL REFERENCES items(id), created_at INTEGER, payload TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS bookmarks_item_created ON bookmarks(item_id, created_at);
CREATE TABLE IF NOT EXISTS desktop_notes (
    item_id TEXT NOT NULL REFERENCES items(id), id TEXT NOT NULL, payload TEXT NOT NULL, image BLOB,
    PRIMARY KEY (item_id, id)
);
CREATE TABLE IF NOT EXISTS novel_sources (
    id TEXT PRIMARY KEY, enabled INTEGER NOT NULL, source_type INTEGER NOT NULL, payload TEXT NOT NULL,
    sort_order INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS novel_sources_enabled_type ON novel_sources(enabled, source_type);
CREATE TABLE IF NOT EXISTS online_reads (key TEXT PRIMARY KEY, payload TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS paired_peers (key TEXT PRIMARY KEY, payload TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS lan_progress_outbox (
    device TEXT NOT NULL, item TEXT NOT NULL, payload TEXT NOT NULL,
    PRIMARY KEY (device, item)
);
CREATE TABLE IF NOT EXISTS lan_conflicts (
    id INTEGER PRIMARY KEY, payload TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS reading_stats (
    kind TEXT NOT NULL, key TEXT NOT NULL, seconds INTEGER NOT NULL DEFAULT 0,
    units INTEGER NOT NULL DEFAULT 0, sessions INTEGER NOT NULL DEFAULT 0, payload TEXT,
    PRIMARY KEY(kind, key)
);
CREATE TABLE IF NOT EXISTS settings (
    scope TEXT NOT NULL, key TEXT NOT NULL, payload TEXT NOT NULL, PRIMARY KEY(scope, key)
);
"""


def encode(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"))


class PcMetadataStore:
    def __init__(self, root, *, migrate_legacy=True):
        self.root = root
        self.path = root / DB_NAME
        self._lock = threading.RLock()
        self._db = None
        with self._lock:
            try:
                self.reopen()
                self._db.executescript(SCHEMA)
                if migrate_legacy:
                    self._migrate_legacy()
            except BaseException:
                self.close()
                raise

    def reopen(self):
        with self._lock:
            if self._db is not None:
                return
            for path in self.files(self.root):
                if not safe_path(path, self.root):
                    raise OSError(f"Unsafe metadata path: {path}")
            db = sqlite3.connect(self.path, isolation_level=None, check_same_thread=False, timeout=5)
            try:
                db.execute("PRAGMA busy_timeout=5000")
                if db.execute("PRAGMA journal_mode=WAL").fetchone()[0].lower() != "wal":
                    raise OSError("SQLite could not enable WAL for this repository")
                db.execute("PRAGMA synchronous=NORMAL")
                db.execute("PRAGMA foreign_keys=ON")
            except BaseException:
                db.close()
                raise
            self._db = db

    @staticmethod
    def files(root):
        return tuple(root / (DB_NAME + suffix) for suffix in ("", "-wal", "-shm"))

    def close(self, *, checkpoint=False):
        with self._lock:
            if self._db is None:
                return
            if checkpoint:
                busy, _, _ = self._db.execute("PRAGMA wal_checkpoint(TRUNCATE)").fetchone()
                if busy:
                    raise OSError("Repository metadata is open in another connection")
            self._db.close()
            self._db = None

    def verify(self):
        if self.rows("PRAGMA integrity_check") != [("ok",)] or self.rows("PRAGMA foreign_key_check"):
            raise OSError("Repository metadata failed SQLite integrity checks")

    @contextmanager
    def transaction(self):
        with self._lock:
            self._db.execute("BEGIN IMMEDIATE")
            try:
                yield
                self._db.commit()
            except BaseException:
                self._db.rollback()
                raise

    def rows(self, sql, parameters=()):
        with self._lock:
            return self._db.execute(sql, parameters).fetchall()

    def execute(self, sql, parameters=()):
        with self._lock:
            return self._db.execute(sql, parameters).rowcount

    def _migrate_legacy(self):
        legacy = self.root / LEGACY_NAME
        if not safe_path(legacy, self.root) or not legacy.is_file():
            return
        with self.transaction():
            if not self.setting("legacyMigration", scope="internal"):
                raw = legacy.read_bytes()
                try:
                    data = json.loads(raw)
                except (ValueError, UnicodeError) as exc:
                    raise ValueError(f"Could not read legacy metadata: {legacy}") from exc
                if not isinstance(data, dict):
                    raise ValueError(f"Invalid legacy metadata: {legacy}")
                self._import_legacy(data)
                self.verify()
                self.set_settings({"legacyMigration": hashlib.sha256(raw).hexdigest()}, scope="internal")
        self._backup_legacy()

    def _backup_legacy(self):
        legacy = self.root / LEGACY_NAME
        backup = self.root / (LEGACY_NAME + ".bak")
        if not all(safe_path(path, self.root) for path in (legacy, backup)):
            return
        with suppress(OSError):
            if hashlib.sha256(legacy.read_bytes()).hexdigest() != self.setting("legacyMigration", scope="internal"):
                return
            if not backup.exists():
                legacy.rename(backup)
            elif backup.read_bytes() == legacy.read_bytes():
                legacy.unlink()

    def _import_legacy(self, data):
        def mapping(key):
            value = data.get(key)
            return value if isinstance(value, dict) else {}

        self.set_settings(mapping("settings"))
        self.set_settings({key: value for key, value in data.items() if key not in {
            "pathIds", "progress", "bookmarks", "novelSources", "onlineReads", "pairedPeers", "readingStats", "settings"
        }}, scope="library")
        for item_id, fields in mapping("progress").items():
            if isinstance(fields, dict):
                self.update_item(item_id, fields)
        for path, item_id in mapping("pathIds").items():
            if not isinstance(item_id, str) or not item_id:
                continue
            normalized = os.path.normcase(path)
            existing = self.rows("SELECT path_norm FROM items WHERE id=?", (item_id,))
            if existing and existing[0][0] not in (None, normalized):
                self.execute("INSERT OR REPLACE INTO item_path_aliases VALUES (?, ?)", (normalized, item_id))
            else:
                self.bind_path(item_id, normalized)
        for item_id, bookmarks in mapping("bookmarks").items():
            if isinstance(bookmarks, list):
                self.replace_bookmarks(item_id, bookmarks)
        if isinstance(data.get("novelSources"), list):
            self.replace_sources(data["novelSources"])
        reads = data.get("onlineReads")
        if isinstance(reads, list):
            reads = {item["key"]: item for item in reads if isinstance(item, dict) and isinstance(item.get("key"), str)}
        if isinstance(reads, dict):
            for key, item in reads.items():
                if isinstance(item, dict):
                    self.put_record("online_reads", key, item)
        if isinstance(data.get("pairedPeers"), list):
            self._write_peers(data["pairedPeers"])
        stats = mapping("readingStats")
        for day, bucket in stats.get("daily", {}).items():
            self.execute("INSERT INTO reading_stats VALUES ('daily', ?, ?, ?, ?, ?)",
                         (day, bucket.get("seconds", 0), bucket.get("units", 0), bucket.get("sessions", 0),
                          encode(bucket)))
        for media_type, seconds in stats.get("byMediaType", {}).items():
            self.execute("INSERT INTO reading_stats(kind, key, seconds) VALUES ('format', ?, ?)", (media_type, seconds))
        for index, session in enumerate(reversed(stats.get("recentSessions", [])), 1):
            self.execute("INSERT INTO reading_stats(kind, key, payload) VALUES ('session', ?, ?)",
                         (str(index), encode(session)))
        for key in stats.keys() - {"daily", "byMediaType", "recentSessions"}:
            self.execute("INSERT INTO reading_stats(kind, key, payload) VALUES ('legacy', ?, ?)", (key, encode(stats[key])))

    def queue_lan_progress(self, device_id, payload):
        raw = encode(payload)
        self.execute("INSERT INTO lan_progress_outbox VALUES (?, ?, ?) "
                     "ON CONFLICT(device, item) DO UPDATE SET payload=excluded.payload "
                     "WHERE json_extract(excluded.payload, '$.lastOpenedAt') >= "
                     "json_extract(lan_progress_outbox.payload, '$.lastOpenedAt')",
                     (device_id, payload["itemId"], raw))

    def pending_lan_progress(self, device_id, *, item_id=None):
        if item_id is not None:
            return self.rows("SELECT item, payload FROM lan_progress_outbox WHERE device=? AND item=?", (device_id, item_id))
        return self.rows("SELECT item, payload FROM lan_progress_outbox WHERE device=? "
                         "ORDER BY rowid LIMIT 32", (device_id,))

    def acknowledge_lan_progress(self, device_id, item_id, raw):
        self.execute("DELETE FROM lan_progress_outbox WHERE device=? AND item=? AND payload=?",
                     (device_id, item_id, raw))

    def forget_lan_progress(self, device_id):
        self.execute("DELETE FROM lan_progress_outbox WHERE device=?", (device_id,))

    def log_lan_conflict(self, event):
        if self.rows("SELECT payload FROM lan_conflicts ORDER BY id DESC LIMIT 1") != [(encode(event),)]:
            self.execute("INSERT INTO lan_conflicts(payload) VALUES (?)", (encode(event),))
            self.execute("DELETE FROM lan_conflicts WHERE id <= (SELECT MAX(id)-200 FROM lan_conflicts)")

    def lan_conflicts(self):
        return [json.loads(raw) for (raw,) in self.rows("SELECT payload FROM lan_conflicts ORDER BY id DESC")]

    def setting(self, key, default=None, *, scope="preferences"):
        rows = self.rows("SELECT payload FROM settings WHERE scope=? AND key=?", (scope, key))
        return json.loads(rows[0][0]) if rows else default

    def settings(self, *, scope="preferences"):
        return {key: json.loads(value) for key, value in self.rows("SELECT key, payload FROM settings WHERE scope=?", (scope,))}

    def set_settings(self, values, *, scope="preferences"):
        with self._lock:
            self._db.executemany("INSERT INTO settings VALUES (?, ?, ?) ON CONFLICT(scope, key) DO UPDATE SET payload=excluded.payload",
                                 ((scope, key, encode(value)) for key, value in values.items()))

    def path_ids(self):
        return dict(self.rows("SELECT path_norm, id FROM items WHERE path_norm IS NOT NULL UNION ALL "
                              "SELECT path_norm, item_id FROM item_path_aliases"))

    def bind_path(self, item_id, path):
        self.execute("UPDATE items SET path_norm=NULL WHERE path_norm=? AND id<>?", (path, item_id))
        self.execute("DELETE FROM item_path_aliases WHERE path_norm=?", (path,))
        self.execute("INSERT INTO items(id, path_norm) VALUES (?, ?) ON CONFLICT(id) DO UPDATE SET path_norm=excluded.path_norm",
                     (item_id, path))

    def remap_paths(self, old, target):
        moved = []
        for table, column in (("items", "id"), ("item_path_aliases", "item_id")):
            for path, item_id in self.rows(f"SELECT path_norm, {column} FROM {table} WHERE path_norm IS NOT NULL"):
                original = Path(path)
                if original.is_relative_to(old):
                    destination = os.path.normcase(str(target / original.relative_to(old)))
                    moved.append((table, path, destination, item_id))
        for table, path, _, _ in moved:
            if table == "items":
                self.execute("UPDATE items SET path_norm=NULL WHERE path_norm=?", (path,))
            else:
                self.execute("DELETE FROM item_path_aliases WHERE path_norm=?", (path,))
        for table, _, destination, item_id in moved:
            if table == "items":
                self.bind_path(item_id, destination)
            else:
                self.execute("INSERT OR REPLACE INTO item_path_aliases VALUES (?, ?)", (destination, item_id))

    def item_fields(self, item_id):
        rows = self.rows(f"SELECT {', '.join(ITEM_FIELDS)}, extra FROM items WHERE id=?", (item_id,))
        if not rows:
            return {}
        *values, extra = rows[0]
        return {**(json.loads(extra) if extra else {}),
                **{key: value for key, value in zip(ITEM_FIELDS, values) if value is not None}}

    def update_item(self, item_id, fields):
        updates = {key: value for key, value in fields.items() if key in ITEM_FIELDS and value is not None}
        extras = fields.keys() - updates.keys()
        if extras:
            current = self.item_fields(item_id)
            updates["extra"] = encode({**{key: value for key, value in current.items() if key not in ITEM_FIELDS or value is None},
                                       **{key: fields[key] for key in extras}})
        columns = ", ".join(updates)
        if columns:
            assignments = ", ".join(f"{key}=excluded.{key}" for key in updates)
            placeholders = ", ".join("?" for _ in updates)
            self.execute(f"INSERT INTO items(id, {columns}) VALUES (?, {placeholders}) "
                         f"ON CONFLICT(id) DO UPDATE SET {assignments}", (item_id, *updates.values()))

    def opened_ids(self):
        return [row[0] for row in self.rows("SELECT id FROM items WHERE lastOpenedAt IS NOT NULL ORDER BY lastOpenedAt DESC")]

    def clear_item_data(self, item_id):
        assignments = ", ".join(f"{field}=NULL" for field in (*ITEM_FIELDS, "extra"))
        self.execute(f"UPDATE items SET {assignments} WHERE id=?", (item_id,))
        self.execute("DELETE FROM bookmarks WHERE item_id=?", (item_id,))
        self.execute("DELETE FROM desktop_notes WHERE item_id=?", (item_id,))

    def add_note(self, item_id, note, image):
        self.execute("INSERT INTO desktop_notes VALUES (?, ?, ?, ?)", (item_id, note["id"], encode(note), image))

    def desktop_notes(self):
        grouped = {}
        for item_id, payload in self.rows("SELECT item_id, payload FROM desktop_notes"):
            grouped.setdefault(item_id, []).append(json.loads(payload))
        return grouped

    def note_image(self, item_id, note_id):
        rows = self.rows("SELECT image FROM desktop_notes WHERE item_id=? AND id=?", (item_id, note_id))
        return rows[0][0] if rows else None

    def delete_note(self, item_id, note_id):
        return bool(self.execute("DELETE FROM desktop_notes WHERE item_id=? AND id=?", (item_id, note_id)))

    def bookmarks(self, item_id):
        return [(row_id, json.loads(payload)) for row_id, payload in
                self.rows("SELECT row_id, payload FROM bookmarks WHERE item_id=? ORDER BY row_id", (item_id,))]

    def bookmark_count(self, item_id):
        return self.rows("SELECT count(*) FROM bookmarks WHERE item_id=?", (item_id,))[0][0]

    def add_bookmark(self, item_id, bookmark):
        self.execute("INSERT OR IGNORE INTO items(id) VALUES (?)", (item_id,))
        created = bookmark.get("createdAt") if isinstance(bookmark, dict) else None
        self.execute("INSERT INTO bookmarks(item_id, created_at, payload) VALUES (?, ?, ?)",
                     (item_id, created if type(created) is int and -(2**63) <= created < 2**63 else None, encode(bookmark)))

    def replace_bookmarks(self, item_id, bookmarks):
        self.execute("DELETE FROM bookmarks WHERE item_id=?", (item_id,))
        for bookmark in bookmarks:
            self.add_bookmark(item_id, bookmark)

    def delete_bookmarks(self, item_id, deleted_ids, retained_legacy):
        for row_id in deleted_ids:
            self.execute("DELETE FROM bookmarks WHERE row_id=? AND item_id=?", (row_id, item_id))
        for row_id, bookmark in retained_legacy:
            self.execute("UPDATE bookmarks SET payload=? WHERE row_id=? AND item_id=?", (encode(bookmark), row_id, item_id))

    def sources(self):
        return [json.loads(row[0]) for row in self.rows("SELECT payload FROM novel_sources ORDER BY sort_order, rowid")]

    def source(self, source_id):
        rows = self.rows("SELECT payload FROM novel_sources WHERE id=?", (source_id,))
        return json.loads(rows[0][0]) if rows else None

    def put_source(self, source, *, order=None, append=False):
        if order is None and not append:
            rows = self.rows("SELECT sort_order FROM novel_sources WHERE id=?", (source["id"],))
            order = rows[0][0] if rows else None
        if order is None:
            order = self.rows("SELECT coalesce(max(sort_order), -1) + 1 FROM novel_sources")[0][0]
        self.execute("INSERT INTO novel_sources VALUES (?, ?, ?, ?, ?) ON CONFLICT(id) DO UPDATE SET "
                     "enabled=excluded.enabled, source_type=excluded.source_type, payload=excluded.payload, sort_order=excluded.sort_order",
                     (source["id"], bool(source.get("enabled", True)), source_type(source), encode(source), order))

    def replace_sources(self, sources):
        existing = {source_id: (payload, order) for source_id, payload, order in
                    self.rows("SELECT id, payload, sort_order FROM novel_sources")}
        remaining = {}
        for order, source in enumerate(sources):
            if not isinstance(source, dict) or not isinstance(source.get("id"), str):
                raise ValueError("Invalid legacy novel source")
            source_id = source["id"]
            remaining[source_id] = source
            if existing.get(source_id) != (encode(source), order):
                self.put_source(source, order=order)
        for source_id in existing.keys() - remaining.keys():
            self.execute("DELETE FROM novel_sources WHERE id=?", (source_id,))

    def get_record(self, table, key):
        rows = self.rows(f"SELECT payload FROM {table} WHERE key=?", (key,))
        return json.loads(rows[0][0]) if rows else None

    def records(self, table):
        return {key: json.loads(payload) for key, payload in self.rows(f"SELECT key, payload FROM {table} ORDER BY rowid")}

    def put_record(self, table, key, value):
        self.execute(f"INSERT INTO {table} VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET payload=excluded.payload",
                     (key, encode(value)))

    def _write_peers(self, peers):
        existing = self.records("paired_peers")
        updated = {}
        for index, peer in enumerate(peers):
            device_id = peer.get("deviceId") if isinstance(peer, dict) else None
            key = device_id.strip().lower() if isinstance(device_id, str) and device_id.strip() else f"legacy:{index}"
            if key in updated:
                key = f"legacy:{index}"
            updated[key] = peer
            if existing.get(key) != peer:
                self.put_record("paired_peers", key, peer)
        for key in existing.keys() - updated.keys():
            self.execute("DELETE FROM paired_peers WHERE key=?", (key,))

    def save_peers(self, peers):
        with self.transaction():
            self._write_peers(peers)

    def stats(self):
        stats = {}
        daily, formats, sessions = {}, {}, []
        for kind, key, seconds, units, count, payload in self.rows(
                "SELECT * FROM reading_stats ORDER BY CAST(key AS INTEGER) DESC"):
            if kind == "daily":
                daily[key] = json.loads(payload) if payload is not None else {
                    "seconds": seconds, "units": units, "sessions": count}
            elif kind == "format":
                formats[key] = seconds
            elif kind == "session":
                sessions.append(json.loads(payload))
            else:
                stats[key] = json.loads(payload)
        return dict(stats, daily=daily, byMediaType=formats, recentSessions=sessions)

    def record_session(self, data):
        entry = PcReadingStats.record({}, data)
        day, bucket = next(iter(entry["daily"].items()))
        media_type, seconds = next(iter(entry["byMediaType"].items()))
        with self.transaction():
            self.execute("INSERT INTO reading_stats(kind, key, seconds, units, sessions) VALUES ('daily', ?, ?, ?, 1) "
                         "ON CONFLICT(kind,key) DO UPDATE SET seconds=seconds+excluded.seconds, units=units+excluded.units, "
                         "sessions=sessions+1, payload=NULL", (day, seconds, bucket["units"]))
            self.execute("INSERT INTO reading_stats(kind, key, seconds) VALUES ('format', ?, ?) "
                         "ON CONFLICT(kind,key) DO UPDATE SET seconds=seconds+excluded.seconds", (media_type, seconds))
            position = self.rows("SELECT coalesce(max(CAST(key AS INTEGER)), 0)+1 FROM reading_stats WHERE kind='session'")[0][0]
            self.execute("INSERT INTO reading_stats(kind, key, payload) VALUES ('session', ?, ?)",
                         (str(position), encode(entry["recentSessions"][0])))
            self.execute("DELETE FROM reading_stats WHERE kind='session' AND CAST(key AS INTEGER)<=?", (position - 40,))
