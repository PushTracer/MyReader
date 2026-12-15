import base64
import hashlib
import importlib
import io
import json
import sys
import tempfile
import unittest
from http.server import BaseHTTPRequestHandler
from pathlib import Path
from unittest.mock import patch
from urllib.parse import urlencode
from zipfile import ZipFile

from PIL import Image

import myreader_pc_server
import pc_engines
from myreader_pc_server import PcLibraryIndex, ThreadingHTTPServer, make_handler


def _sample_jpeg_base64() -> str:
    buf = io.BytesIO()
    Image.new("RGB", (8, 8), color=(32, 128, 224)).save(buf, format="JPEG")
    return base64.b64encode(buf.getvalue()).decode("ascii")


class Stage6KnowledgeAndModulesTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.base = Path(temp.name).resolve()
        self.root = self.base / "library"
        self.extra = self.base / "extra"
        self.config_file = self.base / "config" / "config.json"
        self.env_patch = patch.dict("os.environ", {"MYREADER_CONFIG_FILE": str(self.config_file)})
        self.env_patch.start()
        self.addCleanup(self.env_patch.stop)
        self.index = PcLibraryIndex(self.root, [self.extra], "Stage6 PC", config_file=self.config_file)
        self.addCleanup(self.index.close)
        self.static = self.base / "static"
        self.port = self._start_server(make_handler(self.index, 0, static_dir=self.static))

    def _start_server(self, handler):
        server = ThreadingHTTPServer(("127.0.0.1", 0), handler)
        import threading
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        self.addCleanup(thread.join)
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        return server.server_port

    def _request(self, method, path, body=None, headers=None):
        import http.client
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        self.addCleanup(conn.close)
        req_headers = dict(headers or {})
        if body is not None and "Content-Type" not in req_headers:
            req_headers["Content-Type"] = "application/json"
        conn.request(method, path, body=body, headers=req_headers)
        resp = conn.getresponse()
        return resp.status, dict(resp.getheaders()), resp.read()

    def _json(self, method, path, payload=None, expected=200, headers=None):
        body = None if payload is None else json.dumps(payload).encode("utf-8")
        code, _, raw = self._request(method, path, body=body, headers=headers)
        self.assertEqual(expected, code, raw)
        return json.loads(raw)

    def test_modular_pc_companion_package_and_facade_compatibility(self):
        modules = (
            "common", "readers", "thumbnails", "tasks", "storage",
            "discovery", "bridge", "lan", "vault", "notes", "assistant", "server",
        )
        for name in modules:
            mod = importlib.import_module(f"pc_companion.{name}")
            self.assertIsNotNone(mod)
        for sym in ("ComicArchiveParser", "TextBookParser", "PcThumbnailManager",
                    "PcBackgroundTaskManager", "PcStorageAnalyzer", "PcWebNovelScraper",
                    "PcReverseBridgeManager", "PcLanPeerManager", "PcPdfToolkit"):
            self.assertTrue(hasattr(pc_engines, sym))
        for sym in ("PcLibraryIndex", "PcVault", "make_handler", "start_embedded_server",
                    "launch_desktop_window", "detect_local_ipv4s"):
            self.assertTrue(hasattr(myreader_pc_server, sym))

    def test_ai_assistant_settings_ssrf_guards_and_completions(self):
        received = []

        class MockOpenAIHandler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                length = int(self.headers.get("Content-Length", "0"))
                payload = json.loads(self.rfile.read(length))
                received.append((self.path, payload))
                last_user = payload["messages"][-1]["content"]
                reply = "本地模型回答：已引用 [1] 中的笔记依据。" if '"number": 1' in last_user else f"模型回复：{payload['model']}"
                resp = json.dumps({"choices": [{"message": {"content": reply}}]}).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(resp)))
                self.end_headers()
                self.wfile.write(resp)

        llm_port = self._start_server(MockOpenAIHandler)

        same_origin = {"Origin": f"http://127.0.0.1:{self.port}"}

        # Require same-origin desktop UI headers
        self._json("POST", "/api/assistant/settings",
                   {"baseUrl": f"http://127.0.0.1:{llm_port}/v1", "model": "qwen2.5:7b"}, expected=403)

        # Reject remote plain HTTP & private LAN non-loopback IP
        self._json("POST", "/api/assistant/settings",
                   {"baseUrl": "http://api.example.com/v1", "model": "gpt-4o-mini"}, expected=400, headers=same_origin)
        self._json("POST", "/api/assistant/settings",
                   {"baseUrl": "https://192.168.1.50/v1", "model": "local"}, expected=400, headers=same_origin)

        # Accept loopback Ollama/LM Studio without API key
        saved = self._json("POST", "/api/assistant/settings",
                           {"baseUrl": f"http://127.0.0.1:{llm_port}/v1", "model": "qwen2.5:7b"}, headers=same_origin)
        self.assertEqual({"baseUrl": f"http://127.0.0.1:{llm_port}/v1", "model": "qwen2.5:7b", "hasKey": False}, saved)
        self.assertEqual(saved, self._json("GET", "/api/assistant/settings", headers=same_origin))

        # Add a public book and a note, and a vault book
        (self.root / "Story.txt").write_text("第一章 黎明前的星空。", encoding="utf-8")
        (self.root / "Manual.pdf").write_bytes(b"%PDF-1.4\n%%EOF\n")
        self.index.rescan()
        items = {item["title"]: item["id"] for item in self.index.catalog_dtos()}
        story_id = items["Story"]

        self._json("POST", f"/api/notes/{story_id}", {
            "kind": "clipping",
            "position": 0,
            "label": "开篇",
            "excerpt": "黎明前的星空格外清澈。",
            "note": "环境描写很有画面感",
            "tags": ["科幻", "摘录"],
        })

        # Explicit send=True required
        self._json("POST", "/api/assistant/ask", {
            "operation": "definition", "itemId": story_id, "text": "黎明", "send": False,
        }, expected=400, headers=same_origin)

        # Reader operations: definition, translation, recap
        for op in ("definition", "translation", "recap"):
            ans = self._json("POST", "/api/assistant/ask", {
                "operation": op, "itemId": story_id, "text": "黎明前的星空", "send": True,
            }, headers=same_origin)
            self.assertIn("qwen2.5:7b", ans["answer"])

        # Cross-library Q&A previews exact local material, then sends only
        # the matching snapshot through an explicitly approved request.
        note_query = {"question": "黎明前的星空有什么描写？", "scope": {"tag": "科幻"}}
        before = len(received)
        preview = self._json("POST", "/api/assistant/preview", note_query, headers=same_origin)
        self.assertEqual(before, len(received))
        self.assertEqual(1, len(preview["notes"]))
        excluded = self._json("POST", "/api/assistant/preview", {
            **note_query, "scope": {"tag": "不相关"}
        }, headers=same_origin)
        self.assertEqual([], excluded["notes"])
        self._json("POST", "/api/assistant/ask", {
            "operation": "library-qa", **note_query, "scope": {}, "send": True, "evidenceDigest": excluded["digest"],
        }, expected=400, headers=same_origin)
        self.assertEqual(before, len(received))
        qa = self._json("POST", "/api/assistant/ask", {
            "operation": "library-qa", **note_query, "send": True, "evidenceDigest": preview["digest"],
        }, headers=same_origin)
        self.assertEqual(preview["notes"], json.loads(received[-1][1]["messages"][-1]["content"])["notes"])
        self.assertIn("[1]", qa["answer"])
        self.assertEqual(1, len(qa["sources"]))
        self.assertEqual(story_id, qa["sources"][0]["itemId"])
        self.assertEqual("TEXT", qa["sources"][0]["mediaType"])
        self.assertEqual("/v1/chat/completions", received[0][0])
        self._json("POST", f"/api/notes/{story_id}", {
            "kind": "clipping", "position": 1, "label": "新笔记",
            "excerpt": "黎明前的星空", "tags": ["科幻"],
        })
        self._json("POST", "/api/assistant/ask", {
            "operation": "library-qa", **note_query, "send": True, "evidenceDigest": preview["digest"],
        }, expected=400, headers=same_origin)
        self.assertEqual(before + 1, len(received))

        # Vault isolation: vault items cannot be sent to assistant
        vault_dir = self.root / ".myreader_vault"
        vault_dir.mkdir(exist_ok=True)
        vault_file = vault_dir / "secret.txt"
        vault_file.write_text("secret", encoding="utf-8")
        self.index._items_by_id["vault_fake"] = {
            "id": "vault_fake", "title": "Secret", "mediaType": "TEXT",
            "fileSizeBytes": 6, "_path": str(vault_file),
        }
        self._json("POST", "/api/assistant/ask", {
            "operation": "definition", "itemId": "vault_fake", "text": "secret", "send": True,
        }, expected=404, headers=same_origin)

    def test_unified_notes_workflow_and_obsidian_zip_export(self):
        (self.root / "Guide.pdf").write_bytes(b"%PDF-1.4\n%%EOF\n")
        (self.root / "Novel.txt").write_text("内容", encoding="utf-8")
        (self.root / "Clip.mp4").write_bytes(b"\x00\x00\x00\x18ftypmp42")
        self.index.rescan()
        items = {item["title"]: item["id"] for item in self.index.catalog_dtos()}

        pdf_note = self._json("POST", f"/api/notes/{items['Guide']}", {
            "kind": "annotation", "position": 4, "label": "第 5 页批注",
            "excerpt": "重点公式推导", "note": "需要复查", "tags": ["数学", "重点"],
        })
        txt_note = self._json("POST", f"/api/notes/{items['Novel']}", {
            "kind": "clipping", "position": 1, "label": "第二章",
            "excerpt": "山风拂过松林", "note": "意境不错", "tags": ["文学"],
        })
        vid_note = self._json("POST", f"/api/notes/{items['Clip']}", {
            "kind": "screenshot", "position": 12500, "label": "00:00:12",
            "excerpt": "", "note": "架构图关键帧", "tags": ["重点"],
            "image": _sample_jpeg_base64(),
        })
        self.assertTrue(vid_note["hasImage"])

        # Screenshot image retrieval
        code, headers, img_bytes = self._request("GET", f"/api/notes/{items['Clip']}/{vid_note['id']}/image")
        self.assertEqual(200, code)
        self.assertEqual("image/jpeg", headers["Content-Type"])
        self.assertTrue(img_bytes.startswith(b"\xff\xd8\xff"))

        # Filtering by tag and text
        all_resp = self._json("GET", "/api/notes/all")
        self.assertEqual(3, all_resp["totalCount"])
        tag_resp = self._json("GET", "/api/notes/all?" + urlencode({"tag": "重点"}))
        self.assertEqual({pdf_note["id"], vid_note["id"]}, {n["id"] for n in tag_resp["notes"]})
        text_resp = self._json("GET", "/api/notes/all?" + urlencode({"text": "松林"}))
        self.assertEqual([txt_note["id"]], [n["id"] for n in text_resp["notes"]])

        # Obsidian / Notion ZIP export with frontmatter, wikilinks & screenshot assets
        zcode, zheaders, zbytes = self._request("GET", "/api/notes/archive.zip?" + urlencode({"tag": "重点"}))
        self.assertEqual(200, zcode)
        self.assertEqual("application/zip", zheaders["Content-Type"])
        with ZipFile(io.BytesIO(zbytes)) as zf:
            names = set(zf.namelist())
            self.assertIn("index.md", names)
            book_mds = [n for n in names if n.startswith("books/") and n.endswith(".md")]
            note_mds = [n for n in names if n.startswith("notes/") and n.endswith(".md")]
            assets = [n for n in names if n.startswith("assets/") and n.endswith(".jpg")]
            self.assertEqual(2, len(book_mds))
            self.assertEqual(2, len(note_mds))
            self.assertEqual(1, len(assets))
            index_md = zf.read("index.md").decode("utf-8")
            self.assertIn("[[books/book-", index_md)
            combined_notes = "\n".join(zf.read(n).decode("utf-8") for n in note_mds)
            self.assertIn("---\n", combined_notes)
            self.assertIn("[[books/book-", combined_notes)
            self.assertIn("![Video screenshot](../assets/", combined_notes)
            original_notes = {name: zf.read(name) for name in note_mds}

        old_paths = {name for name in names if name.startswith(("books/", "notes/", "assets/"))}
        self._json("POST", f"/api/notes/{items['Novel']}", {
            "kind": "clipping", "position": 2, "label": "更新的笔记",
            "excerpt": "后加内容", "tags": ["重点"],
        })
        _, _, updated_zip = self._request("GET", "/api/notes/archive.zip")
        with ZipFile(io.BytesIO(updated_zip)) as updated:
            self.assertTrue(old_paths.issubset(updated.namelist()))
            for name, data in original_notes.items():
                self.assertEqual(data, updated.read(name))


        # Delete note
        del_code, _, _ = self._request("DELETE", f"/api/notes/{items['Novel']}/{txt_note['id']}")
        self.assertEqual(200, del_code)
        self.assertEqual(3, self._json("GET", "/api/notes/all")["totalCount"])


    def test_note_incremental_zip_does_not_repeat_unchanged_notes_or_delete(self):
        (self.root / "Atlas.txt").write_text("Public fixture", encoding="utf-8")
        item_id = self.index.rescan()[0]["id"]
        origin = {"Origin": f"http://127.0.0.1:{self.port}"}
        first = self._json("POST", f"/api/notes/{item_id}", {
            "kind": "clipping", "position": 0, "label": "First", "excerpt": "first excerpt", "tags": ["主题"],
        })
        keep = self._json("POST", f"/api/notes/{item_id}", {
            "kind": "clipping", "position": 1, "label": "Keep", "excerpt": "unchanged excerpt", "tags": ["主题"],
        })
        _, _, snapshot = self._request("GET", "/api/notes/archive.zip")
        with ZipFile(io.BytesIO(snapshot)) as zf:
            baseline = json.loads(zf.read("manifest.json"))
            keep_path = next(name for name in zf.namelist() if name.startswith("notes/") and keep["id"].encode() in zf.read(name))
            removed_path = next(name for name in zf.namelist() if name.startswith("notes/") and first["id"].encode() in zf.read(name))
            topic_path = next(name for name in zf.namelist() if name.startswith("topics/"))
            self.assertIn(b"[[notes/", zf.read(topic_path))
            self.assertEqual({name: hashlib.sha256(zf.read(name)).hexdigest()
                              for name in zf.namelist() if name != "manifest.json"}, baseline["files"])
        body = json.dumps({"previous": baseline}).encode()
        status, _, unchanged = self._request("POST", "/api/notes/incremental.zip", body, headers=origin)
        self.assertEqual(200, status)
        with ZipFile(io.BytesIO(unchanged)) as zf:
            self.assertEqual(["manifest.json"], zf.namelist())
        self._json("POST", "/api/notes/incremental.zip", {"previous": baseline}, expected=403)
        self._json("POST", "/api/notes/incremental.zip", {"previous": baseline, "tag": "其他"}, expected=400, headers=origin)
        invalid = dict(baseline, files={"../external.md": "a" * 64})
        self._json("POST", "/api/notes/incremental.zip", {"previous": invalid}, expected=400, headers=origin)
        self._request("DELETE", f"/api/notes/{item_id}/{first['id']}")
        status, _, result = self._request("POST", "/api/notes/incremental.zip", body, headers=origin)
        self.assertEqual(200, status)
        with ZipFile(io.BytesIO(result)) as zf:
            manifest = json.loads(zf.read("manifest.json"))
            self.assertIn(topic_path, zf.namelist())
            self.assertNotIn(keep_path, zf.namelist())
            self.assertNotIn(removed_path, zf.namelist())
            self.assertEqual([removed_path], manifest["removed"])
            self.assertIn(keep_path, manifest["files"])
        self.assertEqual([keep["id"]], [note["id"] for note in self._json("GET", "/api/notes/all")["notes"]])


if __name__ == "__main__":
    unittest.main()
