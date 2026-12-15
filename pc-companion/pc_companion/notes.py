"""Desktop notes, local evidence retrieval and portable Markdown export."""

import base64
import binascii
import hashlib
import html
import io
import json
import re
import tempfile
import time
import uuid
from collections import Counter
from zipfile import ZIP_DEFLATED, ZipFile

from pc_companion.common import is_in_vault


NOTE_TYPES = {"annotation": {"PDF"}, "clipping": {"EPUB", "TEXT"}, "screenshot": {"VIDEO"}}
JPEG_LIMIT = 1024 * 1024
NOTE_MANIFEST_NAME = "manifest.json"
NOTE_MANIFEST_LIMIT = 2 * 1024 * 1024
ARCHIVE_ENTRY = re.compile(r"(?:index\.md|books/book-[a-f0-9]{32}\.md|topics/topic-[a-f0-9]{32}\.md|"
                           r"(?:notes|assets)/note-[a-f0-9]{32}-[a-f0-9]{32}\.(?:md|jpg))")
DIGEST = re.compile(r"[a-f0-9]{64}")


def notes_export_scope(book, tag, search):
    if any(not isinstance(value, str) or len(value) > 1000 for value in (book, tag, search)):
        raise ValueError("Invalid notes export filters")
    filters = [book, tag.strip().casefold(), search.strip().casefold()]
    return hashlib.sha256(json.dumps(filters, ensure_ascii=False, separators=(",", ":")).encode("utf-8")).hexdigest()


def previous_notes_entries(manifest, scope):
    if (not isinstance(manifest, dict) or type(manifest.get("schema")) is not int or manifest["schema"] != 1
            or manifest.get("platform") != "windows" or manifest.get("scope") != scope):
        raise ValueError("请选择同一平台和筛选范围的上一份 manifest.json")
    entries = manifest.get("files")
    if not isinstance(entries, dict) or len(entries) > 10_000:
        raise ValueError("无效的笔记清单")
    if any(not ARCHIVE_ENTRY.fullmatch(name) or not isinstance(digest, str) or not DIGEST.fullmatch(digest)
           for name, digest in entries.items()):
        raise ValueError("无效的笔记清单条目")
    return entries


def _jpeg(value):
    if not isinstance(value, str) or len(value) > (JPEG_LIMIT + 2) // 3 * 4:
        raise ValueError("Screenshot exceeds 1 MiB")
    from PIL import Image

    try:
        data = base64.b64decode(value, validate=True)
        with Image.open(io.BytesIO(data), formats=["JPEG"]) as image:
            if not 0 < image.width <= 1280 or not 0 < image.height <= 1280:
                raise ValueError("Invalid screenshot dimensions")
            image.load()
    except (OSError, binascii.Error, Image.DecompressionBombError) as exc:
        raise ValueError("Invalid JPEG screenshot") from exc
    if len(data) > JPEG_LIMIT:
        raise ValueError("Screenshot exceeds 1 MiB")
    return data


def _tags(values):
    if not isinstance(values, list) or len(values) > 20:
        raise ValueError("Use up to 20 tags")
    tags = {}
    for tag in values:
        if not isinstance(tag, str) or not tag.strip() or len(tag) > 60 or any(ord(c) < 32 for c in tag):
            raise ValueError("Invalid note tag")
        tags.setdefault(tag.strip().casefold(), tag.strip())
    return list(tags.values())


def _terms(text):
    latin = re.findall(r"[^\W_\u3400-\u9fff]+", text.casefold())
    han = [term for run in re.findall(r"[\u3400-\u9fff]+", text) for term in (
        (run,) if len(run) == 1 else (run[i:i + 2] for i in range(len(run) - 1)))]
    return set(latin + han)


def _markdown(value):
    return re.sub(r"([\\\x60*_{}\[\]#!|~])", r"\\\1", html.escape(str(value), quote=False))


def _export_key(value):
    return hashlib.sha256(str(value).encode("utf-8")).hexdigest()[:32]


def _yaml(fields):
    # JSON quoted strings and flow arrays are valid YAML, including embedded line breaks.
    return ["---", *(f"{key}: {json.dumps(value, ensure_ascii=True)}" for key, value in fields.items()), "---", ""]


def _note_markdown(note, book, topics):
    label = note["label"] or "Note"
    lines = _yaml({
        "id": note["id"], "book_id": note["itemId"], "book": note["itemTitle"],
        "kind": note.get("kind", "bookmark"), "media_type": note["mediaType"], "position": note["position"],
        "position_unit": "milliseconds" if note["mediaType"] in ("VIDEO", "AUDIO") else "zero-based",
        "created_at_ms": note["createdAt"], "tags": note.get("tags", []),
    })
    lines += [f"# {_markdown(' '.join(label.splitlines()))}", "", f"[[books/{book}]]", ""]
    if note.get("tags"):
        lines += [" ".join(f"[[topics/{topics[tag.casefold()][0]}]]" for tag in note["tags"]), ""]
    for field in ("excerpt", "note"):
        if note[field]:
            lines += [*(f"> {_markdown(line)}" for line in str(note[field]).splitlines()), ""]
    if note.get("hasImage"):
        lines += [f"![Video screenshot](../assets/{note['_exportId']}.jpg)", ""]
    return "\n".join(lines)


class NotesMixin:
    def _public_note_item(self, item_id, *media_types):
        if not isinstance(item_id, str):
            raise ValueError("An item ID is required")
        path = self.item_path(item_id, *media_types)
        if is_in_vault(path) or path.is_relative_to(self.vault.directory):
            raise FileNotFoundError("Public library item required")
        return self._items_by_id[item_id]

    def add_desktop_note(self, item_id, body):
        kind, position = (body.get(field) for field in ("kind", "position"))
        if not isinstance(kind, str) or kind not in NOTE_TYPES or type(position) is not int or not 0 <= position < 2**53:
            raise ValueError("Invalid note type or position")
        fields = {field: body.get(field, "") for field in ("label", "excerpt", "note")}
        if any(not isinstance(value, str) or len(value) > 8000 for value in fields.values()):
            raise ValueError("Note fields must be text of up to 8000 characters")
        if kind == "clipping" and not fields["excerpt"].strip():
            raise ValueError("Select text to save a clipping")
        if kind == "annotation" and not (fields["excerpt"].strip() or fields["note"].strip()):
            raise ValueError("Select text or enter a PDF annotation")
        tags = _tags(body.get("tags", []))
        image = _jpeg(body.get("image")) if kind == "screenshot" else None
        with self._lock:
            item = self._public_note_item(item_id, *NOTE_TYPES[kind])
            note = {**fields, "id": uuid.uuid4().hex, "kind": kind, "position": position,
                    "tags": tags, "hasImage": image is not None, "createdAt": time.time_ns() // 1_000_000}
            self._store.add_note(item_id, note, image)
            return dict(note, itemId=item_id, itemTitle=item["title"], mediaType=item["mediaType"])

    def note_image(self, item_id, note_id):
        with self._lock:
            self._public_note_item(item_id, "VIDEO")
            image = self._store.note_image(item_id, note_id)
            if image is None:
                raise FileNotFoundError("Screenshot not found")
            return image

    def delete_desktop_note(self, item_id, note_id):
        with self._lock:
            self._public_note_item(item_id)
            if not self._store.delete_note(item_id, note_id):
                raise FileNotFoundError("Note not found")

    def all_notes(self, *, book="", tag="", text=""):
        with self._lock:
            additions = self._store.desktop_notes()
            notes = []
            for item_id, item in self._items_by_id.items():
                path = self._indexed_path(item_id)
                if path is None or is_in_vault(path) or path.is_relative_to(self.vault.directory):
                    continue
                if book and book != item_id:
                    continue
                identity = {"itemId": item_id, "itemTitle": item["title"], "mediaType": item["mediaType"]}
                for bookmark in self.get_desktop_bookmarks(item_id):
                    notes.append({**identity,
                                  **{key: str(bookmark.get(key) or "") for key in ("label", "excerpt", "note")},
                                  "id": bookmark["id"], "position": bookmark.get("position", 0),
                                  "createdAt": bookmark.get("createdAt", 0)})
                notes.extend({**note, **identity} for note in additions.get(item_id, ()))
        text, tag = text.strip().casefold(), tag.strip().casefold()
        return sorted(
            (note for note in notes if (not tag or any(t.casefold() == tag for t in note.get("tags", ()))) and
             (not text or any(text in str(field).casefold() for field in (
                 note["itemTitle"], note["label"], note["note"], note["excerpt"], *note.get("tags", ()))))),
            key=lambda note: note["createdAt"] if type(note["createdAt"]) is int else 0, reverse=True,
        )

    def notes_context(self, question, *, book="", tag="", text=""):
        terms = _terms(question)
        candidates = []
        for note in self.all_notes(book=book, tag=tag, text=text):
            # Bookmark labels can be generated by a reader. Require user-saved note or excerpt text.
            content = " ".join((note["excerpt"], note["note"])).strip()
            if not content:
                continue
            score = len(terms & _terms(content)) * 2 + len(terms & _terms(
                " ".join([note["itemTitle"], note["label"], *note.get("tags", ())])))
            if score:
                candidates.append((score, note))
        sources, evidence = [], []
        for number, (_, note) in enumerate(sorted(candidates, key=lambda row: row[0], reverse=True)[:8], 1):
            sources.append({"number": number, "kind": note.get("kind", "bookmark"), **{key: note[key] for key in (
                "id", "itemId", "itemTitle", "label", "position", "mediaType")}})
            evidence.append({"number": number, "book": note["itemTitle"][:250], "label": note["label"][:200],
                             "excerpt": note["excerpt"][:750], "note": note["note"][:750]})
        return sources, evidence

    def notes_archive(self, *, book="", tag="", text="", previous=None):
        scope = notes_export_scope(book, tag, text)
        old_entries = previous_notes_entries(previous, scope) if previous is not None else {}
        files = {}
        output = tempfile.TemporaryFile()
        try:
            with self._lock, ZipFile(output, "w", compression=ZIP_DEFLATED) as archive:
                def write(name, content):
                    data = content.encode("utf-8") if isinstance(content, str) else content
                    checksum = hashlib.sha256(data).hexdigest()
                    files[name] = checksum
                    if old_entries.get(name) != checksum:
                        archive.writestr(name, data)

                notes = self.all_notes(book=book, tag=tag, text=text)
                books, topics = {}, {}
                archive_index = ["# MyReader Notes", ""]
                for note in notes:
                    entry = f"note-{_export_key(note['itemId'])}-{_export_key(note['id'])}"
                    books.setdefault(note["itemId"], []).append(dict(note, _exportId=entry))
                    for label in note.get("tags", []):
                        key = label.casefold()
                        topic = topics.setdefault(key, (f"topic-{_export_key(key)}", label, []))
                        topic[2].append((entry, note["label"] or note["itemTitle"]))
                for book_id, group in books.items():
                    name = f"book-{_export_key(book_id)}"
                    title = group[0]["itemTitle"]
                    book_tags = sorted({t for note in group for t in note.get("tags", ())}, key=str.casefold)
                    archive_index.append(f"- [[books/{name}]] · {_markdown(' '.join(title.splitlines()))}")
                    lines = _yaml({"title": title, "id": group[0]["itemId"], "tags": book_tags})
                    lines += [f"# {_markdown(' '.join(title.splitlines()))}", ""]
                    for note in group:
                        entry = note["_exportId"]
                        lines.append(f"- [[notes/{entry}]]")
                        write(f"notes/{entry}.md", _note_markdown(note, name, topics))
                        if note.get("hasImage"):
                            write(f"assets/{entry}.jpg", self.note_image(note["itemId"], note["id"]))
                    write(f"books/{name}.md", "\n".join(lines) + "\n")
                if topics:
                    archive_index.extend(["", "## Topics", ""])
                for name, label, links in sorted(topics.values(), key=lambda topic: topic[1].casefold()):
                    archive_index.append(f"- [[topics/{name}]] — {_markdown(label)}")
                    topic_md = [f"# {_markdown(label)}", ""]
                    topic_md.extend(f"- [[notes/{entry}]] — {_markdown(' '.join(title.splitlines()))}"
                                    for entry, title in links)
                    write(f"topics/{name}.md", "\n".join(topic_md) + "\n")
                write("index.md", "\n".join(archive_index) + "\n")
                archive.writestr(NOTE_MANIFEST_NAME, json.dumps({
                    "schema": 1, "platform": "windows", "scope": scope, "files": files,
                    "removed": sorted(old_entries.keys() - files.keys()),
                }, ensure_ascii=False, sort_keys=True, separators=(",", ":")) + "\n")
            size = output.tell()
            output.seek(0)
            return output, size
        except BaseException:
            output.close()
            raise
