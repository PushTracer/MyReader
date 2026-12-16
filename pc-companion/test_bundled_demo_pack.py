import json
import os
from contextlib import closing
from http.client import HTTPConnection
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile

import myreader_pc_server
from myreader_pc_server import start_embedded_server
from pc_companion import demo_pack


class DemoPackTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory(prefix="myreader-demo-test-")
        self.addCleanup(temp.cleanup)
        self.base = Path(temp.name).resolve()
        local = patch.dict(os.environ, {"LOCALAPPDATA": str(self.base)})
        local.start()
        self.addCleanup(local.stop)
        self.root = self.base / "MyReaderPreview" / "Library"

    def start(self, preview, root=None):
        mode = patch.object(myreader_pc_server, "PREVIEW_BUILD", preview)
        mode.start()
        self.addCleanup(mode.stop)
        server = start_embedded_server([root or self.root], port=0, enable_beacon=False,
                                       local_only=True, config_file=self.base / "config.json")
        self.addCleanup(server.stop)
        self.server = server
        self.origin = f"http://127.0.0.1:{server.port}"

    def request(self, method, route, body=None, **headers):
        with closing(HTTPConnection("127.0.0.1", self.server.port, timeout=6)) as conn:
            conn.request(method, route, body, headers)
            with conn.getresponse() as resp:
                payload = resp.read()
                if resp.headers.get_content_type() == "application/json":
                    payload = json.loads(payload)
                return resp.status, payload

    def install(self, origin=True, body="{}"):
        return self.request("POST", "/api/preview/demo", body,
                            **({"Content-Type": "application/json", "Origin": self.origin} if origin else {}))

    def test_explicit_local_import_opens_all_categories_and_is_idempotent(self):
        self.start(True)
        self.assertTrue(self.request("GET","/api/info")[1]["previewDemoAvailable"])
        self.assertEqual(403, self.install(origin=False)[0])
        self.assertEqual(400, self.install(body='{"dir":"/elsewhere"}')[0])
        self.assertFalse((self.root / demo_pack.FOLDER).exists())
        self.assertEqual((200, {"added":5, "existing":0, "preserved":0,"folder":demo_pack.FOLDER}), self.install())
        items = {row["mediaType"]: row for row in self.server.index.catalog_dtos()}
        self.assertEqual({"PDF","VIDEO","TEXT","WORD","COMIC"}, set(items))
        self.assertTrue(all(row["folderTag"] == demo_pack.FOLDER for row in items.values()))
        pdf = items["PDF"]["id"]
        code, first = self.request("GET",f"/api/file/{pdf}",Range="bytes=0-31")
        self.assertEqual(206,code)
        self.assertTrue(first.startswith(b"%PDF"))
        video = items["VIDEO"]["id"]
        code, head = self.request("GET",f"/api/file/{video}",Range="bytes=0-47")
        self.assertEqual(206,code)
        self.assertIn(b"ftyp",head)
        c, docx = self.request("GET",f'/api/reader/docx/{items["WORD"]["id"]}')
        self.assertEqual(200,c)
        self.assertIn("木桩",json.dumps(docx,ensure_ascii=False))
        c, book = self.request("GET",f'/api/reader/text/{items["TEXT"]["id"]}/chapters')
        self.assertEqual(200,c)
        self.assertGreaterEqual(len(book["chapters"]),6)
        c, page0 = self.request("GET",f'/api/reader/comic/{items["COMIC"]["id"]}/page/0')
        self.assertEqual(200,c)
        self.assertTrue(page0.startswith(b"\xff\xd8"))
        self.server.index.update_progress(dict(itemId=pdf, lastOpenedAt=2000000000000, lastPosition=30,
                                               totalUnits=48, progress=.625))
        self.assertEqual((200, {"added":0,"existing":5,"preserved":0,"folder":demo_pack.FOLDER}), self.install())
        self.assertEqual(pdf,next(row for row in self.server.index.catalog_dtos() if row["mediaType"]=="PDF")["id"])
        self.assertEqual(30,next(row for row in self.server.index.catalog_dtos() if row["mediaType"]=="PDF")["lastPosition"])

    def test_preview_refuses_custom_root(self):
        other = self.base / "original"
        self.start(True, other)
        self.assertFalse(self.request("GET","/api/info")[1]["previewDemoAvailable"])
        self.assertEqual(400, self.install()[0])
        self.assertFalse((other / demo_pack.FOLDER).exists())

    def test_stable_distribution_rejects_import(self):
        self.start(False)
        self.assertNotIn("previewDemoAvailable",self.request("GET","/api/info")[1])
        self.assertEqual(404,self.install()[0])
        self.assertFalse((self.root / demo_pack.FOLDER).exists())

    def test_existing_named_file_is_not_replaced(self):
        self.start(True)
        rows = demo_pack.verify_pack()
        row = next(row for row in rows if row["name"].endswith(".txt"))
        folder = self.root / demo_pack.FOLDER
        folder.mkdir()
        same = folder / (row["title"] + ".txt")
        same.write_text("Should not be replaced.", encoding="utf-8")
        self.assertEqual((200, {"added":4,"existing":0,"preserved":1,"folder":demo_pack.FOLDER}), self.install())
        self.assertEqual("Should not be replaced.",same.read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()

