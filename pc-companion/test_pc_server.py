import base64
import gzip
import hashlib
import http.client
import importlib.util
import io
import ipaddress
import json
import os
import re
import socket
import sqlite3
import ssl
import struct
import sys
import tempfile
import threading
import time
import unittest
import zlib
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing, redirect_stdout, suppress
from datetime import datetime
from email.message import Message
from http.server import BaseHTTPRequestHandler
from pathlib import Path
from queue import Empty, Queue
from unittest.mock import patch
from urllib.error import URLError
from urllib.parse import parse_qs, quote, quote_plus, unquote, urlencode, urlsplit
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

import myreader_desktop
import myreader_pc_server
import pc_engines
from pc_desktop_native import DesktopInstance, ingest_paths
from pc_legado_runtime import run_script
import pc_lan_sync
import pc_library_state
import pc_remote_library
from myreader_pc_server import PcLibraryIndex, ThreadingHTTPServer, launch_desktop_window, make_handler, start_embedded_server
from pc_engines import (
    ComicArchiveParser, DocxParser, ImageExifReader, PcBackgroundTaskManager, PcLanPeerManager,
    PcPdfToolkit, PcStorageAnalyzer, PcWebNovelScraper, PptxParser, TextBookParser, staged_path,
    parse_legado_sources,
)
from pc_storage import DB_NAME, LEGACY_NAME, PcMetadataStore


def setUpModule():
    temp = tempfile.TemporaryDirectory(prefix="myreader-test-config-")
    unittest.addModuleCleanup(temp.cleanup)
    config = patch.dict(os.environ, {"MYREADER_CONFIG_FILE": str(Path(temp.name) / "config.json")})
    config.start()
    unittest.addModuleCleanup(config.stop)


def allow_loopback_lan():
    return patch.object(
        PcLanPeerManager,
        "LAN_NETWORKS",
        PcLanPeerManager.LAN_NETWORKS + (ipaddress.ip_network("127.0.0.0/8"),),
    )


class HttpTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.base = Path(temp.name).resolve()
        self.root = self.base / "library"
        self.extra = self.base / "extra"
        self.config_file = self.base / "config" / "config.json"
        self.index = PcLibraryIndex(self.root, [self.extra], "Test PC", config_file=self.config_file)
        self.addCleanup(self.index.close)
        self.static = self.base / "static"
        self.port = self.start_server(make_handler(self.index, 0, static_dir=self.static))

    def start_server(self, handler):
        server = ThreadingHTTPServer(("127.0.0.1", 0), handler)
        self.addCleanup(server.server_close)
        thread = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.01})
        thread.start()
        self.addCleanup(thread.join)
        self.addCleanup(server.shutdown)
        return server.server_address[1]

    def request(self, method, path, body=None, headers=None, *, timeout=5):
        connection = http.client.HTTPConnection("127.0.0.1", self.port, timeout=timeout)
        try:
            connection.request(method, path, body, headers or {})
            response = connection.getresponse()
            return response.status, response.headers, response.read()
        finally:
            connection.close()

    def json_request(self, method, path, body=None, headers=None, expected=200):
        code, _, content = self.request(method, path, body, headers)
        self.assertEqual(expected, code, content)
        return json.loads(content)

    def upload(self, name, data, **headers):
        request_headers = {"X-File-Name": quote_plus(name), "X-Folder-Tag": "Uploads"}
        request_headers.update(headers)
        return self.json_request("POST", "/api/upload", data, request_headers)

    def add_sample(self):
        content = bytes(range(256)) * 8
        sample = self.root / "sample.mp4"
        sample.write_bytes(content)
        self.index.rescan()
        item, = self.json_request("GET", "/api/catalog")
        return item, sample, content


class EmbeddedServerTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name).resolve()

    def start_server(self, **kwargs):
        handle = start_embedded_server(self.root / "library", **kwargs)
        self.addCleanup(handle.stop)
        return handle

    def get(self, port, path):
        with closing(http.client.HTTPConnection("127.0.0.1", port, timeout=2)) as connection:
            connection.request("GET", path)
            with connection.getresponse() as response:
                return response.status, response.read()

    def assert_server_stopped(self, port):
        with self.assertRaises(OSError):
            with socket.create_connection(("127.0.0.1", port), timeout=0.25):
                pass

    def test_static_dir_resolves_from_source_and_frozen_bundle(self):
        source = Path(myreader_pc_server.__file__)
        self.assertEqual(source.resolve().parent / "static", myreader_pc_server.STATIC_DIR)
        static = self.root / "static"
        static.mkdir()
        (static / "index.html").write_text("<h1>Frozen MyReader</h1>", encoding="utf-8")
        spec = importlib.util.spec_from_file_location("frozen_pc_server_fixture", source)
        frozen = importlib.util.module_from_spec(spec)
        with patch.object(sys, "_MEIPASS", str(self.root), create=True):
            spec.loader.exec_module(frozen)
        self.assertEqual(static, frozen.STATIC_DIR)
        handle = frozen.start_embedded_server(self.root / "library", port=0, enable_beacon=False)
        self.addCleanup(handle.stop)
        self.assertEqual((200, b"<h1>Frozen MyReader</h1>"), self.get(handle.port, "/"))

    def test_embedded_server_scans_and_stops_http_lan_and_beacon(self):
        library = self.root / "library"
        library.mkdir()
        (library / "Sample.txt").write_text("sample", encoding="utf-8")
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
            udp.bind(("127.0.0.1", 0))
            discovery_port = udp.getsockname()[1]
        workers_before = set(threading.enumerate())
        with patch.object(myreader_pc_server, "DISCOVERY_UDP_PORT", discovery_port), \
             patch.object(PcLibraryIndex, "close", autospec=True, side_effect=PcLibraryIndex.close) as close_index:
            handle = self.start_server(port=0, device_name="Embedded test")
            workers = {thread.name: thread for thread in set(threading.enumerate()) - workers_before}
            self.assertTrue({"MyReader HTTP server", "MyReader discovery", "MyReader beacon"} <= workers.keys())
            status, body = self.get(handle.port, "/api/info")
            self.assertEqual(200, status)
            info = json.loads(body)
            self.assertEqual((True, handle.port, "Embedded test", 1),
                             (info["isPcHost"], info["port"], info["deviceName"], info["itemCount"]))
            handle.stop()
            handle.stop()
            close_index.assert_called_once_with(handle.index)
        self.assertFalse(any(thread.is_alive() for thread in workers.values()))
        self.assert_server_stopped(handle.port)

    def test_embedded_server_falls_back_when_foreign_port_is_busy(self):
        class OtherHandler(BaseHTTPRequestHandler):
            def do_GET(self):
                self.send_error(404)

            def log_message(self, *args):
                pass

        other = ThreadingHTTPServer(("127.0.0.1", 0), OtherHandler)
        self.addCleanup(other.server_close)
        thread = threading.Thread(target=other.serve_forever, kwargs={"poll_interval": 0.01})
        thread.start()
        self.addCleanup(thread.join)
        self.addCleanup(other.shutdown)
        handle = self.start_server(port=other.server_port, enable_beacon=False)
        self.assertNotEqual(other.server_port, handle.port)
        self.assertEqual(handle.port, json.loads(self.get(handle.port, "/api/info")[1])["port"])
        self.assertEqual(404, self.get(other.server_port, "/api/info")[0])

    def test_embedded_server_stop_closes_incomplete_http_requests(self):
        accepted = threading.Event()
        accept = myreader_pc_server.EmbeddedHTTPServer.get_request

        def accept_request(server):
            result = accept(server)
            accepted.set()
            return result

        with patch.object(myreader_pc_server.EmbeddedHTTPServer, "get_request", accept_request):
            handle = self.start_server(port=0, enable_beacon=False)
            with socket.create_connection(("127.0.0.1", handle.port), timeout=2) as client:
                client.sendall(b"GET /api/info HTTP/1.1\r\n")
                self.assertTrue(accepted.wait(2))
                handle.stop()
                with suppress(ConnectionResetError):
                    self.assertEqual(b"", client.recv(1))

    def test_sse_broadcasts_changes_and_releases_stream_on_stop(self):
        with (patch.object(ThreadingHTTPServer, "MAX_WORKERS", 1),
              patch.object(ThreadingHTTPServer, "MAX_EVENT_STREAMS", 1),
              patch.object(ThreadingHTTPServer, "SSE_HEARTBEAT_SECONDS", 0.1)):
            handle = self.start_server(port=0, enable_beacon=False)
            origin = f"http://127.0.0.1:{handle.port}"
            headers = {"Origin": origin, "Sec-Fetch-Site": "same-origin"}
            with closing(http.client.HTTPConnection("127.0.0.1", handle.port, timeout=3)) as connection:
                connection.request("GET", "/api/events", headers=headers)
                with connection.getresponse() as response:
                    self.assertEqual((200, "text/event-stream"), (response.status, response.headers.get_content_type()))
                    self.assertEqual(b": connected\n", response.readline())
                    self.assertEqual(b"\n", response.readline())
                    self.assertEqual(b": heartbeat\n", response.readline())
                    self.assertEqual(b"\n", response.readline())
                    self.assertEqual(503, self.get(handle.port, "/api/events")[0])
                    self.assertEqual(200, self.get(handle.port, "/api/info")[0])

                    (handle.index.primary_dir / "Reading.txt").write_bytes(b"Reading")
                    item, = handle.index.rescan()
                    self.assertTrue(handle.index.update_progress({"itemId": item["id"], "lastPosition": 4,
                                    "totalUnits": 8, "progress": 0.5, "lastOpenedAt": item["lastOpenedAt"] + 100}))
                    handle.index.tasks.enqueue("TEST", "Refresh test", "", lambda reporter: None)
                    handle.index._save_paired_peers([{"host": "192.168.1.8", "port": 18923, "deviceId": "fixture"}])

                    versions = {}
                    expected = {"library", "progress", "tasks", "peers", "handoff"}
                    deadline = time.monotonic() + 3
                    while expected - versions.keys() and time.monotonic() < deadline:
                        line = response.readline()
                        if line.startswith(b"event: "):
                            topic = line.decode("ascii").split(": ", 1)[1].strip()
                            data = response.readline().removeprefix(b"data: ")
                            version = json.loads(data)["version"]
                            self.assertGreater(version, versions.get(topic, 0))
                            versions[topic] = version
                    self.assertEqual(expected, versions.keys())
                    handle.stop()
                    response.read()
                    self.assertTrue(response.isclosed())
            self.assert_server_stopped(handle.port)

    def test_sse_only_accepts_same_origin_loopback(self):
        handle = self.start_server(port=0, enable_beacon=False)

        def request(headers):
            with closing(http.client.HTTPConnection("127.0.0.1", handle.port, timeout=2)) as connection:
                connection.request("GET", "/api/events", headers=headers)
                with connection.getresponse() as response:
                    return response.status

        self.assertEqual(403, request({"Host": "192.168.1.8"}))
        self.assertEqual(403, request({"Origin": "https://example.com"}))
        self.assertEqual(403, request({"Sec-Fetch-Site": "cross-site"}))
        accept = myreader_pc_server.EmbeddedHTTPServer.get_request

        def receive_lan_request(server):
            client, (_, port) = accept(server)
            return client, ("192.168.1.8", port)

        with patch.object(myreader_pc_server.EmbeddedHTTPServer, "get_request", receive_lan_request):
            self.assertEqual(403, request({"Host": "localhost", "Origin": "http://localhost"}))

    def test_embedded_server_reuses_existing_myreader_without_owning_it(self):
        owner = self.start_server(port=0, enable_beacon=False)
        unused = self.root / "unused"
        attached = start_embedded_server([unused], port=owner.port)
        self.addCleanup(attached.stop)
        self.assertEqual((owner.port, owner.url), (attached.port, attached.url))
        self.assertIsNone(attached.index)
        self.assertFalse(unused.exists())
        attached.stop()
        self.assertEqual(200, self.get(owner.port, "/api/info")[0])

    def test_small_rejected_body_drain_respects_frame_cap_and_original_timeout(self):
        from pc_http import drain_small_rejected_body

        class SocketTimeoutProbe:
            timeout = 3

            def gettimeout(self):
                return self.timeout

            def settimeout(self, seconds):
                self.timeout = seconds

        data = io.BytesIO(b"helloPIPELINED")
        body = myreader_pc_server.RequestBody(data, 5)
        probe = SocketTimeoutProbe()
        drain_small_rejected_body(probe, body, max_bytes=4)
        self.assertEqual(0, data.tell())
        drain_small_rejected_body(probe, body, max_bytes=5)
        self.assertEqual(3, probe.timeout)
        self.assertEqual(0, body.remaining)
        self.assertEqual(b"PIPELINED", data.read())

    def test_local_only_server_never_attaches_to_existing_server_or_starts_lan(self):
        from pc_companion import server

        stable = self.start_server(port=0, enable_beacon=False)
        hosts = []
        listener = server.EmbeddedHTTPServer

        def capture(address, handler):
            hosts.append(address[0])
            return listener(address, handler)

        with (patch.object(server, "EmbeddedHTTPServer", side_effect=capture),
              patch.object(PcLibraryIndex, "start_lan_sync") as start_sync,
              patch.object(PcLibraryIndex, "start_peer_handshakes") as start_handshakes,
              patch.object(PcLibraryIndex, "start_dns_sd") as advertise):
            sandbox = self.root / "preview"
            preview = start_embedded_server([sandbox], port=stable.port, local_only=True,
                                            config_file=self.root / "preview.json")
            self.addCleanup(preview.stop)
            self.assertNotEqual(stable.port, preview.port)
            self.assertIsNotNone(preview.index)
            self.assertTrue(hosts and set(hosts) == {"127.0.0.1"})
            self.assertEqual(sandbox, preview.index.primary_dir)
            self.assertEqual(200, self.get(preview.port, "/api/info")[0])
            start_sync.assert_not_called()
            start_handshakes.assert_not_called()
            advertise.assert_not_called()

    def test_preview_defaults_do_not_read_stable_config_or_migrate_stable_webview(self):
        from pc_companion import server

        local = self.root / "LocalAppData"
        stable_config = self.root / "stable.json"
        stable_config.write_text(json.dumps({"primaryDir": str(self.root)}), encoding="utf-8")
        legacy = self.root / ".myreader_webview"
        legacy.mkdir()
        (legacy / "fixture").write_text("stable", encoding="utf-8")
        with (patch.dict(os.environ, LOCALAPPDATA=str(local), MYREADER_CONFIG_FILE=str(stable_config)),
              patch.object(server, "PREVIEW_BUILD", True),
              patch.object(myreader_desktop, "PREVIEW_BUILD", True),
              patch.object(myreader_desktop.sys, "platform", "win32")):
            expected = local / "MyReaderPreview"
            self.assertEqual(expected / "config.json", server.storage_config_path())
            self.assertEqual([expected / "Library"], server.configured_storage_dirs())
            self.assertEqual(expected / "WebView2", myreader_desktop.resolve_webview_data_dir(self.root))
            self.assertFalse(expected.exists())
            self.assertEqual(str(self.root), json.loads(stable_config.read_text("utf-8"))["primaryDir"])

    def test_desktop_smoke_test(self):
        with redirect_stdout(io.StringIO()) as output:
            self.assertEqual(0, myreader_desktop.run_smoke_test([self.root]))
        self.assertEqual("DESKTOP_EXE_SMOKE_OK\n", output.getvalue())
        self.assertFalse((self.root / ".myreader_webview").exists())

    def test_desktop_fallback_serves_until_the_browser_exits(self):
        webview_cache = self.root / "profile"

        def open_fallback(url, *, browser_profile, on_default_browser):
            self.assertEqual(webview_cache / "fallback-browser", browser_profile)
            self.assertTrue(callable(on_default_browser))
            opened_ports.append(int(url.rsplit(":", 1)[1]))
            self.assertEqual(200, self.get(opened_ports[0], "/api/info")[0])
            return True

        opened_ports = []
        with (patch.object(myreader_desktop, "resolve_webview_data_dir", return_value=webview_cache),
              patch.object(myreader_desktop, "_run_native_window", side_effect=RuntimeError("WebView2 unavailable")),
              patch.object(myreader_desktop, "launch_desktop_window", side_effect=open_fallback)):
            self.assertEqual(0, myreader_desktop.run_desktop([self.root], 0, None, False))
        self.assert_server_stopped(opened_ports[0])


    @unittest.skipUnless(sys.platform == "win32", "Windows instance lock")
    def test_desktop_second_instance_forwards_multiple_paths_and_releases_lock(self):
        profile = self.root / "native"
        first, second = DesktopInstance(profile), DesktopInstance(profile)
        self.addCleanup(first.close)
        self.addCleanup(second.close)
        self.assertTrue(first.claim())
        inbox = Queue()
        first.listen(inbox.put_nowait)
        self.assertFalse(second.claim())
        paths = [str(self.root / name) for name in ("a file.pdf", "another file.txt")]
        second.forward(paths)
        self.assertEqual(paths, inbox.get(timeout=2))
        delivery = first.thread
        first.close()
        self.assertFalse(delivery.is_alive())
        self.assertTrue(second.claim())


class PcServerTests(HttpTests):
    def test_catalog_returns_legacy_array_and_opt_in_filtered_pages(self):
        base = self.root / "Reference"
        nested = base / "Notes"
        sibling = self.root / "References"
        nested.mkdir(parents=True)
        sibling.mkdir()
        fixtures = {
            "Alpha.pdf": (base, 8), "Beta.pdf": (nested, 4), "Gamma.txt": (nested, 12),
            "Excluded.pdf": (sibling, 16), "Minutes.docx": (base, 2),
        }
        for name, (folder, length) in fixtures.items():
            (folder / name).write_bytes(b"x" * length)
        self.index.rescan()

        def load(**query):
            suffix = "?" + urlencode(query) if query else ""
            return self.json_request("GET", "/api/catalog" + suffix)

        def titles(items):
            return [item["title"] for item in items]

        self.assertIsInstance(load(), list)
        self.assertCountEqual(["Alpha", "Beta", "Gamma", "Excluded", "Minutes"], titles(load()))
        self.assertEqual(["Alpha", "Beta", "Gamma", "Minutes"], titles(load(folder="Reference", sort="title")))
        self.assertEqual(["Beta", "Gamma"], titles(load(folder="Reference/Notes", sort="title")))
        self.assertEqual(["Beta"], titles(load(q="bEtA", type="PDF", folder="Reference")))
        self.assertEqual(["Minutes"], titles(load(type="DOCX")))
        self.assertEqual(["Gamma"], titles(load(type="TXT")))
        self.assertEqual([], load(q="missing"))

        page = dict(limit=1, type="PDF", folder="Reference", sort="title")
        first = load(**page)
        self.assertEqual(["Alpha"], titles(first["items"]))
        self.assertEqual((2, 1, 1, True), (first["total"], first["page"], first["limit"], first["hasMore"]))
        self.assertIn("Reference", first["folders"])
        second = load(page=2, **page)
        self.assertEqual(["Beta"], titles(second["items"]))
        self.assertEqual((2, 2, 1, False), (second["total"], second["page"], second["limit"], second["hasMore"]))
        third = load(page=3, **page)
        self.assertEqual(([], 2, False), (third["items"], third["total"], third["hasMore"]))
        self.assertEqual(["Beta"], titles(load(paged=1, q="BETA", type="PDF", folder="Reference", sort="size")["items"]))
        self.assertEqual(500, load(limit=900)["limit"])

    def test_http11_reuses_connection_for_json_and_range_responses(self):
        item, _, data = self.add_sample()
        with closing(http.client.HTTPConnection("127.0.0.1", self.port, timeout=2)) as connection:
            connection.request("GET", "/api/catalog")
            with connection.getresponse() as response:
                self.assertEqual((200, 11, False), (response.status, response.version, response.will_close))
                self.assertEqual([item], json.load(response))
            original = connection.sock
            self.assertIsNotNone(original)

            connection.request("GET", f"/api/file/{item['id']}", headers={"Range": "bytes=3-12"})
            with connection.getresponse() as response:
                self.assertEqual((206, "10", False), (response.status, response.getheader("Content-Length"), response.will_close))
                self.assertEqual(data[3:13], response.read())
            self.assertIs(original, connection.sock)

            connection.request("GET", "/api/version")
            with connection.getresponse() as response:
                self.assertEqual(200, response.status)
                self.assertEqual(2, json.load(response)["libraryVersion"])
            self.assertIs(original, connection.sock)

    def test_local_video_range_connection_reset_closes_file_and_preserves_server(self):
        path = self.root / "Streaming.mp4"
        with path.open("wb") as video:
            video.write(b"x" * 16)
            video.truncate(16 * 1024 * 1024)
        item, = self.index.rescan()
        route = f"/api/file/{item['id']}"
        released = threading.Event()
        open_file = self.index.open_file

        class ObservedStream:
            def __init__(self, stream):
                self.stream = stream

            def __getattr__(self, name):
                return getattr(self.stream, name)

            def __enter__(self):
                self.stream.__enter__()
                return self

            def __exit__(self, *args):
                try:
                    return self.stream.__exit__(*args)
                finally:
                    released.set()

        def open_observed(item_id):
            path, stream = open_file(item_id)
            return path, ObservedStream(stream)

        with (patch.object(self.index, "open_file", side_effect=open_observed),
              patch.object(ThreadingHTTPServer, "handle_error") as server_error):
            with socket.create_connection(("127.0.0.1", self.port), timeout=3) as client:
                client.sendall(f"GET {route} HTTP/1.1\r\nHost: localhost\r\nRange: bytes=0-\r\n\r\n".encode())
                with client.makefile("rb") as stream:
                    self.assertIn(b" 206 ", stream.readline())
                    while (line := stream.readline()) not in (b"\r\n", b""):
                        pass
                    self.assertEqual(b"x", stream.read(1))
                client.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER,
                                  struct.pack("HH" if sys.platform == "win32" else "ii", 1, 0))
            self.assertTrue(released.wait(3), "File stream remained open after the client reset")
            status, _, body = self.request("GET", route, headers={"Range": "bytes=0-9"})
            self.assertEqual((206, b"x" * 10), (status, body))
            self.assertEqual([item], self.json_request("GET", "/api/catalog"))
            server_error.assert_not_called()

    def test_library_version_is_ram_only_and_tracks_upload_and_rescan(self):
        version_route = "/api/library/version"
        with patch.object(self.index, "rescan", side_effect=AssertionError("Version endpoint rescanned storage")), \
                patch.object(self.index, "disk_usage", side_effect=AssertionError("Version endpoint read disk usage")):
            initial = self.json_request("GET", version_route)
        self.assertEqual({"version": 1, "libraryVersion": 1, "progressVersion": initial["progressVersion"],
                          "itemCount": 0, "primaryDir": str(self.root), "lastEvent": ""}, initial)
        self.upload("new.mp4", b"upload", **{"X-Title": quote_plus("手机视频")})
        updated = self.json_request("GET", version_route)
        self.assertEqual({"version": 2, "libraryVersion": 2, "progressVersion": initial["progressVersion"],
                          "itemCount": 1, "primaryDir": str(self.root),
                          "lastEvent": "收到手机转存：《手机视频》"}, updated)
        self.assertEqual(2, self.json_request("GET", "/api/info")["libraryVersion"])
        self.json_request("GET", "/api/catalog")
        self.assertEqual(updated, self.json_request("GET", version_route))
        (self.root / "external.txt").write_text("new file", encoding="utf-8")
        self.assertEqual(updated, self.json_request("GET", version_route))
        refresh = self.json_request("POST", "/api/library/rescan")
        self.assertEqual(2, refresh["count"])
        self.assertEqual(refresh["items"], self.json_request("GET", "/api/catalog"))
        rescanned = self.json_request("GET", version_route)
        self.assertEqual((3, 2), (rescanned["version"], rescanned["itemCount"]))

    def test_info_identifies_pc_with_free_disk_space(self):
        info = self.json_request("GET", "/api/info")
        self.assertIs(info["isPcHost"], True)
        self.assertEqual(self.port, info["port"])
        self.assertGreater(info["freeSpaceBytes"], 0)
        self.assertGreaterEqual(info["totalSpaceBytes"], info["freeSpaceBytes"])

    def test_catalog_scans_configured_roots_and_supported_media(self):
        nested = self.extra / "Books"
        nested.mkdir()
        (nested / "Novel.txt").write_bytes(b"hello")
        (self.root / "Photo.JPG").write_bytes(b"photo")
        (self.root / "Ignored.bin").write_bytes(b"ignored")
        (self.root / ".Hidden.pdf").write_bytes(b"hidden")

        self.index.rescan()
        items = {item["title"]: item for item in self.json_request("GET", "/api/catalog")}
        self.assertEqual({"Novel", "Photo"}, set(items))
        self.assertEqual("TEXT", items["Novel"]["mediaType"])
        self.assertEqual("Books", items["Novel"]["folderTag"])
        self.assertEqual("IMAGE", items["Photo"]["mediaType"])
        self.assertEqual(5, items["Photo"]["fileSizeBytes"])
        self.assertNotIn("_path", items["Novel"])

    def test_file_returns_exact_ranges_and_rejects_invalid_range(self):
        item, _, content = self.add_sample()
        path = "/api/file/" + item["id"]
        for requested, start, end in [
            ("bytes=31-94", 31, 94),
            ("bytes=2000-", 2000, len(content) - 1),
            ("bytes=-12", len(content) - 12, len(content) - 1),
        ]:
            with self.subTest(requested=requested):
                code, headers, data = self.request("GET", path, headers={"Range": requested})
                self.assertEqual(206, code)
                self.assertEqual(f"bytes {start}-{end}/{len(content)}", headers["Content-Range"])
                self.assertEqual(end - start + 1, int(headers["Content-Length"]))
                self.assertEqual(content[start:end + 1], data)

        for requested in ("bytes=120-31", "bytes=bad", "bytes=-0", "bytes=2048-"):
            with self.subTest(requested=requested):
                code, headers, data = self.request("GET", path, headers={"Range": requested})
                self.assertEqual(416, code)
                self.assertEqual(f"bytes */{len(content)}", headers["Content-Range"])
                self.assertEqual(b"", data)

    def test_upload_streams_file_and_metadata_and_handles_duplicate_names(self):
        first_data = bytes(range(256)) * 800
        bookmarks = [{"label": "Chapter + 1", "position": 24, "note": "Bookmark"}]
        first = self.upload("Album + 1.pdf", first_data, **{
            "X-Title": quote_plus("Photo Album + 1"),
            "X-Last-Position": "24",
            "X-Total-Units": "96",
            "X-Progress": "0.25",
            "X-Last-Opened-At": "1700000000000",
            "X-Bookmarks-Json": quote_plus(json.dumps(bookmarks)),
        })
        second = self.upload("Album + 1.pdf", b"short")
        third = self.upload("Album + 1.pdf", b"another size")
        same_size = self.upload("Album + 1.pdf", b"other")

        first_path = Path(first["savedPath"])
        self.assertEqual("Album + 1.pdf", first_path.name)
        self.assertEqual("Album + 1_1.pdf", Path(second["savedPath"]).name)
        self.assertEqual("Album + 1_2.pdf", Path(third["savedPath"]).name)
        self.assertEqual(second["id"], same_size["id"])
        self.assertEqual(len(first_data), first["savedBytes"])
        self.assertEqual(first_data, first_path.read_bytes())
        self.assertEqual(b"other", Path(second["savedPath"]).read_bytes())

        items = {item["id"]: item for item in self.json_request("GET", "/api/catalog")}
        self.assertEqual({first["id"], second["id"], third["id"]}, set(items))
        uploaded = items[first["id"]]
        self.assertEqual("Photo Album + 1", uploaded["title"])
        self.assertEqual(24, uploaded["lastPosition"])
        self.assertEqual(96, uploaded["totalUnits"])
        self.assertEqual(0.25, uploaded["progress"])
        self.assertEqual(1700000000000, uploaded["lastOpenedAt"])
        self.assertEqual("Uploads", uploaded["folderTag"])
        self.assertEqual(1, uploaded["bookmarkCount"])
        self.assertEqual(bookmarks, self.json_request("GET", "/api/bookmarks/" + first["id"]))

    def test_concurrent_uploads_use_independent_staging_and_destinations(self):
        payloads = [b"A" * 100_000, b"B" * 150_000]
        with ThreadPoolExecutor(max_workers=2) as executor:
            uploads = list(executor.map(lambda data: self.upload("shared.mp4", data), payloads))
        self.assertEqual(2, len({upload["id"] for upload in uploads}))
        self.assertEqual(payloads, [Path(upload["savedPath"]).read_bytes() for upload in uploads])

    def test_incomplete_upload_preserves_existing_file(self):
        initial = self.upload("sample.pdf", b"original")
        connection = http.client.HTTPConnection("127.0.0.1", self.port, timeout=5)
        try:
            connection.request("POST", "/api/upload", b"partial", {
                "Content-Length": "8", "X-File-Name": "sample.pdf", "X-Folder-Tag": "Uploads",
            })
            connection.sock.shutdown(socket.SHUT_WR)
            response = connection.getresponse()
            self.assertEqual(400, response.status)
            response.read()
        finally:
            connection.close()
        self.assertEqual(b"original", Path(initial["savedPath"]).read_bytes())
        self.assertEqual([Path(initial["savedPath"])], list((self.root / "Uploads").iterdir()))

    def test_progress_update_ignores_older_timestamps_and_persists(self):
        item, _, _ = self.add_sample()
        timestamp = int(time.time() * 1000) + 10000
        update = {
            "itemId": item["id"],
            "lastPosition": 42,
            "totalUnits": 100,
            "progress": 0.42,
            "lastOpenedAt": timestamp,
        }
        path = "/api/progress"
        headers = {"Content-Type": "application/json"}
        self.assertEqual({"updated": True}, self.json_request("POST", path, json.dumps(update), headers))
        older = dict(update, lastPosition=10, progress=0.1, lastOpenedAt=timestamp - 1)
        self.assertEqual({"updated": False}, self.json_request("POST", path, json.dumps(older), headers))

        current, = self.json_request("GET", "/api/catalog")
        for field in ("lastPosition", "totalUnits", "progress", "lastOpenedAt"):
            self.assertEqual(update[field], current[field])
        reloaded = PcLibraryIndex(self.root, [self.extra], "Test PC")
        self.addCleanup(reloaded.close)
        self.assertEqual(0.42, reloaded.catalog_dtos()[0]["progress"])

    def test_delete_removes_file_and_metadata_and_rejects_unknown_ids(self):
        uploaded = self.upload("Reading.txt", b"book", **{
            "X-Bookmarks-Json": quote_plus(json.dumps([{"label": "Page", "position": 1}])),
        })
        path = "/api/file/" + uploaded["id"]
        self.assertEqual({"ok": True}, self.json_request("DELETE", path))
        self.assertFalse(Path(uploaded["savedPath"]).exists())
        self.assertEqual([], self.json_request("GET", "/api/catalog"))
        self.assertEqual([], self.json_request("GET", "/api/bookmarks/" + uploaded["id"]))
        self.assertEqual(404, self.request("GET", path)[0])
        self.assertEqual(404, self.request("DELETE", path)[0])
        self.assertEqual(404, self.request("DELETE", "/api/file/unknown")[0])
        self.assertEqual(404, self.request("DELETE", "/api/file/%2e%2e%2foutside.txt")[0])

    def test_changed_file_keeps_catalog_and_disk(self):
        item, path, _ = self.add_sample()
        path.write_bytes(b"replaced")
        self.assertEqual(409, self.request("DELETE", "/api/file/" + item["id"])[0])
        self.assertEqual(b"replaced", path.read_bytes())

    def test_content_verification_distinguishes_same_length_and_identical_files(self):
        for name, content in [("one.pdf", b"data"), ("two.pdf", b"else"), ("three.pdf", b"data")]:
            (self.root / name).write_bytes(content)
        self.index.rescan()
        result = self.json_request("GET", "/api/storage/analyze?verify=1")
        self.assertTrue(result["duplicatesVerified"])
        group, = result["duplicates"]
        self.assertTrue(group["verified"])
        self.assertEqual({"one", "three"}, {i["title"] for i in group["items"]})

    @unittest.skipUnless(sys.platform == "win32", "Windows Recycle Bin")
    def test_recycling_requires_actual_move_and_preserves_restored_bookmarks(self):
        item = self.upload("recover.txt", b"book", **{
            "X-Bookmarks-Json": quote_plus(json.dumps([{"label": "Page", "position": 1}]))})
        path = Path(item["savedPath"])
        route = "/api/file/" + item["id"] + "?recycle=1"
        with patch("send2trash.send2trash", return_value=None):
            self.assertEqual(409, self.request("DELETE", route)[0])
        self.assertTrue(path.exists())
        with patch("send2trash.send2trash", side_effect=lambda source: Path(source).unlink()):
            self.assertEqual(200, self.request("DELETE", route)[0])
        path.write_bytes(b"book")
        self.index.rescan()
        self.assertEqual(1, len(self.json_request("GET", "/api/bookmarks/" + item["id"])))

    def test_delete_refuses_indexed_path_redirected_outside_storage(self):
        nested = self.root / "nested"
        nested.mkdir()
        (nested / "sample.mp4").write_bytes(b"indexed content")
        self.index.rescan()
        item, = self.json_request("GET", "/api/catalog")
        outside_dir = self.base / "outside"
        outside_dir.mkdir()
        outside_file = outside_dir / "sample.mp4"
        outside_file.write_bytes(b"outside scan dirs")
        (nested / "sample.mp4").unlink()
        nested.rmdir()
        try:
            if os.name == "nt":
                from _winapi import CreateJunction

                CreateJunction(str(outside_dir), str(nested))
            else:
                nested.symlink_to(outside_dir, target_is_directory=True)
        except OSError as exc:
            self.skipTest(f"Directory links unavailable: {exc}")

        path = "/api/file/" + item["id"]
        self.assertEqual(404, self.request("DELETE", path)[0])
        self.assertEqual(404, self.request("GET", path)[0])
        self.assertEqual(b"outside scan dirs", outside_file.read_bytes())
        self.index.rescan()
        self.assertEqual([], self.json_request("GET", "/api/catalog"))

    def test_dashboard_serves_upload_refresh_and_deletion_controls(self):
        code, headers, content = self.request("GET", "/")
        self.assertEqual(200, code)
        self.assertIn("text/html", headers["Content-Type"])
        for marker in (b"id='refresh'", b"id='drop'", b"XMLHttpRequest", b"method: 'DELETE'"):
            self.assertIn(marker, content)



JPEG = base64.b64decode(
    "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIs"
    "IxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/wAALCAASACQBAREA/8QAFAABAAAAAAAAAAAAAAAAAAAAAP/EABQQAQAAAA"
    "AAAAAAAAAAAAAAAAD/2gAIAQEAAD8AAAAAA//Z"
)
WORD_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
DRAW_NS = "http://schemas.openxmlformats.org/drawingml/2006/main"
PPT_NS = "http://schemas.openxmlformats.org/presentationml/2006/main"
REL_NS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
MC_NS = "http://schemas.openxmlformats.org/markup-compatibility/2006"


def write_zip(path, members):
    with ZipFile(path, "w") as archive:
        archive.comment = b"archive comment"
        for name, content in members.items():
            archive.writestr(name, content)
    return path


def png_image(width, height, color=b"\xc0\x45\x80"):
    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))

    header = chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0))
    pixels = chunk(b"IDAT", zlib.compress((b"\0" + color * width) * height))
    return b"\x89PNG\r\n\x1a\n" + header + pixels + chunk(b"IEND", b"")


def write_epub(path, extra_members=None):
    members = {
        "mimetype": "application/epub+zip",
        "META-INF/container.xml": '<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container">'
                                  '<rootfiles><rootfile full-path="OPS/book.opf"/></rootfiles></container>',
        "OPS/book.opf": '<package xmlns="http://www.idpf.org/2007/opf"><manifest>'
                        '<item id="b" href="chap/two.xhtml"/><item id="a" href="chap/one%20page.xhtml"/>'
                        '<item id="nav" href="toc/nav.xhtml" properties="nav"/>'
                        '<item id="ncx" href="toc/book.ncx" media-type="application/x-dtbncx+xml"/>'
                        '</manifest><spine toc="ncx"><itemref idref="a"/><itemref idref="b"/></spine></package>',
        "OPS/toc/nav.xhtml": '<html xmlns:epub="http://www.idpf.org/2007/ops"><body>'
                             '<nav epub:type="landmarks"><a href="../chap/one%20page.xhtml">Wrong</a></nav>'
                             '<nav epub:type="toc"><a href="../chap/one%20page.xhtml#section">Nav &amp; One</a></nav>'
                             '</body></html>',
        "OPS/toc/book.ncx": '<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/"><navMap>'
                            '<navPoint><navLabel><text>NCX Two</text></navLabel>'
                            '<content src="../chap/two.xhtml"/></navPoint></navMap></ncx>',
        "OPS/chap/one page.xhtml": "<html><head><title>Book</title><style>x</style></head>"
                                   "<body><h1>Heading</h1><script>shouldDisappear</script>"
                                   "<p>First &amp; paragraph.</p><p>Second <em>line</em>.</p></body></html>",
        "OPS/chap/two.xhtml": "<body><p>Another chapter with a needle.</p></body>",
    }
    return write_zip(path, members | (extra_members or {}))


def write_pptx(path):
    title_shape = '<p:sp><p:nvSpPr><p:nvPr><p:ph type="title"/></p:nvPr></p:nvSpPr>' \
                  '<p:txBody><a:p><a:r><a:t>Second slide</a:t></a:r></a:p></p:txBody></p:sp>'
    content = '<p:sp><p:txBody><a:p><a:r><a:t>Body</a:t></a:r><a:br/><a:r><a:t>Text</a:t></a:r></a:p>' \
              '</p:txBody></p:sp><p:pic><p:blipFill><a:blip r:embed="img"/></p:blipFill></p:pic>' \
              '<p:pic><p:blipFill><a:blip r:embed="unsafe"/></p:blipFill></p:pic>' \
              '<p:graphicFrame><a:tbl><a:tr><a:tc><a:txBody><a:p><a:r><a:t>A1</a:t></a:r></a:p>' \
              '</a:txBody></a:tc><a:tc><a:txBody><a:p><a:r><a:t>B1</a:t></a:r></a:p></a:txBody></a:tc>' \
              '</a:tr></a:tbl></p:graphicFrame>'
    return write_zip(path, {
        "ppt/presentation.xml": f'<p:presentation xmlns:p="{PPT_NS}" xmlns:r="{REL_NS}"><p:sldSz cx="4" cy="3"/>'
                                '<p:sldIdLst><p:sldId id="256" r:id="two"/><p:sldId id="257" r:id="one"/>'
                                '</p:sldIdLst></p:presentation>',
        "ppt/_rels/presentation.xml.rels": '<Relationships><Relationship Id="one" Target="slides/slide1.xml"/>'
                                           '<Relationship Id="two" Target="slides/slide2.xml"/></Relationships>',
        "ppt/slides/slide1.xml": f'<p:sld xmlns:p="{PPT_NS}"/>',
        "ppt/slides/slide2.xml": f'<p:sld xmlns:p="{PPT_NS}" xmlns:a="{DRAW_NS}" xmlns:r="{REL_NS}">'
                                f'<p:cSld><p:spTree>{title_shape}{content}</p:spTree></p:cSld></p:sld>',
        "ppt/slides/_rels/slide2.xml.rels": '<Relationships>'
                                           '<Relationship Id="img" Target="../media/sub/pic.jpg"/>'
                                           '<Relationship Id="unsafe" Target="../../private.jpg"/>'
                                           '<Relationship Id="note" Target="../notesSlides/notesSlide11.xml"/>'
                                           '</Relationships>',
        "ppt/notesSlides/notesSlide11.xml": f'<p:notes xmlns:p="{PPT_NS}" xmlns:a="{DRAW_NS}">'
            '<p:sp><p:nvSpPr><p:nvPr><p:ph type="sldNum"/></p:nvPr></p:nvSpPr><p:txBody>'
            '<a:p><a:r><a:t>2</a:t></a:r></a:p></p:txBody></p:sp>'
            '<p:sp><p:nvSpPr><p:nvPr><p:ph type="body"/></p:nvPr></p:nvSpPr><p:txBody>'
            '<a:p><a:r><a:t>Speaker notes</a:t></a:r></a:p></p:txBody></p:sp></p:notes>',
        "ppt/media/sub/pic.jpg": JPEG,
        "private.jpg": b"outside ppt/media",
    })


def write_docx(path):
    return write_zip(path, {
        "word/document.xml": f'<x:document xmlns:x="{WORD_NS}" xmlns:mc="{MC_NS}" xmlns:custom="urn:custom"'
                             ' mc:Ignorable="custom"><x:body><!--keep me-->'
                             '<x:p><x:pPr><x:pStyle x:val="Heading1"/></x:pPr>'
                             '<x:r><x:rPr><x:b/></x:rPr><x:t>Heading</x:t></x:r>'
                             '<x:r><x:rPr><x:i/></x:rPr><x:t xml:space="preserve"> italic</x:t></x:r></x:p>'
                             '<x:p><x:r><x:t>Alpha</x:t><x:tab/><x:t>Beta</x:t><x:br/><x:t>Gamma</x:t></x:r></x:p>'
                             '<x:p><x:pPr><x:pStyle x:val="Normal"/></x:pPr></x:p>'
                             '<x:tbl><x:tr><x:tc><x:p><x:r><x:t>cell</x:t></x:r></x:p></x:tc></x:tr></x:tbl>'
                             '<x:sectPr/></x:body></x:document>',
        "word/styles.xml": b"<styles/>",
        "word/media/unknown.bin": bytes(range(256)) * 600,
    })


def wait_for(condition, timeout=5):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        result = condition()
        if result:
            return result
        time.sleep(0.01)
    raise AssertionError("Timed out waiting for test condition")


def library_files(*roots):
    return {path: (path.read_bytes(), path.stat().st_mtime_ns) if path.is_file() else None
            for root in roots for path in root.rglob("*") if path not in PcMetadataStore.files(root)}


def check_pdf_xref(test, payload, pages):
    footer = re.search(rb"startxref\n(\d+)\n%%EOF\n$", payload)
    test.assertIsNotNone(footer)
    offset = int(footer[1])
    test.assertEqual(b"xref\n", payload[offset:offset + 5])
    xref = payload[offset:].splitlines()
    test.assertEqual(f"0 {pages * 3 + 3}".encode(), xref[1])
    for i, line in enumerate(xref[3:pages * 3 + 5], 1):
        obj = int(line.split()[0])
        test.assertTrue(payload[obj:].startswith(f"{i} 0 obj\n".encode()))


class ReaderEngineTests(unittest.TestCase):
    def test_public_web_fake_ip_requires_public_domain_and_rejects_private_answers(self):
        port = 80

        def records(*addresses):
            return [(socket.AF_INET6 if ":" in address else socket.AF_INET, socket.SOCK_STREAM, 6, "",
                     (address, port)) for address in addresses]

        fake = records("198.18.0.1", "198.19.255.254")
        with patch.object(socket, "getaddrinfo", return_value=fake):
            self.assertEqual(fake, pc_engines._public_addresses("zh.wikisource.org", port))
            for host in ("198.18.0.1", "198.19.255.254", "localhost", "localhost.", "host.local", "host.lan",
                         "intranet", "host.home.arpa"):
                with self.subTest(host=host), self.assertRaises(pc_engines.PeerAddressForbidden):
                    pc_engines._public_addresses(host, port)

        blocked = ("198.18.0.1", "127.0.0.1", "10.0.0.1", "172.16.0.1", "192.168.1.1", "169.254.169.254",
                   "100.64.0.1", "224.0.0.1", "::1", "fc00::1", "fe80::1", "::ffff:127.0.0.1")
        for address in blocked:
            host = f"[{address}]" if ":" in address else address
            with self.subTest(url=host), patch.object(socket, "getaddrinfo", return_value=records(address)), \
                    self.assertRaises(pc_engines.PeerAddressForbidden):
                pc_engines.fetch_legado_json(f"http://{host}/")
        with patch.object(socket, "getaddrinfo", return_value=fake + records("192.168.1.1")), \
                self.assertRaises(pc_engines.PeerAddressForbidden):
            pc_engines.fetch_legado_json("http://public.example.org/")

    def test_zongheng_native_search_catalog_and_official_chapter(self):
        source = next(item for item in PcWebNovelScraper.default_sources() if item["id"] == "builtin_novel_zongheng")
        base = "https://book.zongheng.com"
        search = f"https://search.zongheng.com/search/book?keyword={quote_plus('剑来')}&pageNo=1&pageNum=20"
        catalog = base + "/showchapter/42.html"
        free, vip = (base + f"/chapter/42/{i}.html" for i in (1, 2))
        result = {"data": {"datas": {"list": [
            {"bookId": 42, "name": '<font color="RED">剑来</font>', "authorName": "作者",
             "description": "<p>故事简介</p>", "coverUrl": "/cover/a.jpg"},
        ]}}}
        pages = {
            search: json.dumps(result).encode(),
            catalog: (f'<a href="{free}">第一章 惊蛰</a><a href="{free}">重复</a>'
                      '<a href="/chapter/42/2.html">第二章</a><a href="/chapter/99/3.html">其他作品</a>').encode(),
            free: '<div class="content"><p>第一段。</p><script>noise()</script><p>第二段。</p></div>'.encode(),
            vip: ('<div class="content"><p>试读片段。</p></div>'
                  '<div class="reader-end reader-order">本章节为VIP章节，需要订阅才可以继续阅读。</div>').encode(),
        }
        headers = Message()
        headers["Content-Type"] = "text/html; charset=utf-8"

        def fetch(url, *_args, **kwargs):
            self.assertIn("Chrome/", kwargs["headers"]["User-Agent"])
            if url in (free, vip):
                self.assertEqual(catalog, kwargs["headers"]["Referer"])
            return url, pages[url], headers

        with patch.object(pc_engines, "_public_fetch", side_effect=fetch):
            hit, = PcWebNovelScraper.search("剑来", [source])
            self.assertEqual(("剑来", "作者", "故事简介", catalog, "https://static.zongheng.com/upload/cover/a.jpg"),
                             tuple(hit[key] for key in ("title", "author", "intro", "bookUrl", "coverUrl")))
            imported = dict(source, id="other", bookSourceUrl="https://search.zongheng.com")
            chapters = PcWebNovelScraper.chapters(hit["bookUrl"], imported)
            self.assertEqual([{"title": "第一章 惊蛰", "url": free}, {"title": "第二章", "url": vip}], chapters)
            self.assertEqual("第一段。\n\n第二段。", PcWebNovelScraper.chapter_payload(free, source)["content"])
            self.assertEqual("该章节为官网 VIP 付费章节，请前往官网订阅或选择免费试读章节。",
                             PcWebNovelScraper.chapter_payload(vip, source)["content"])

    def test_mangadex_native_search_language_priority_pages_and_retry(self):
        source = next(item for item in PcWebNovelScraper.default_sources() if item["id"] == "builtin_comic_mangadex")
        api = "https://api.mangadex.org"

        def fixture_id(number):
            return f"00000000-0000-0000-0000-{number:012d}"

        manga = f"{api}/manga/{fixture_id(1)}"
        search = (f"{api}/manga?title={quote_plus('一拳超人')}&limit=20&includes[]=cover_art"
                  "&hasAvailableChapters=true&order[followedCount]=desc&contentRating[]=safe&contentRating[]=suggestive")
        feed = (manga + "/feed?limit=100&order[chapter]=asc&includeExternalUrl=0"
                "&translatedLanguage[]=zh&translatedLanguage[]=zh-hk&translatedLanguage[]=en&translatedLanguage[]=ja&offset=0")
        at_home = api + "/at-home/server/"
        cdn = "https://node.mangadex.network"
        cover = f"https://uploads.mangadex.org/covers/{fixture_id(1)}/fixture.jpg.256.jpg"

        def chapter(i, number, language, **attrs):
            return {"id": fixture_id(i), "attributes": {
                "chapter": number, "translatedLanguage": language, "pages": 8, **attrs,
            }}

        responses = {
            search: {"data": [{"id": fixture_id(1), "attributes": {
                "title": {"en": "One Punch Man", "zh-hk": "一拳超人繁體"},
                "altTitles": [{"ja": "ワンパンマン"}, {"zh": "一拳超人"}],
                "description": {"zh-hk": "繁體簡介", "en": "Description"},
            }, "relationships": [{"type": "cover_art", "attributes": {"fileName": "fixture.jpg"}}]}]},
            feed: {"data": [chapter(10, "10", "ja"), chapter(2, "2", "en"), chapter(3, "2.0", "zh-hk"),
                            chapter(4, "2", "zh", title="决战"), chapter(5, "1", "zh", pages=0),
                            chapter(6, "3", "en", externalUrl="https://example.org/"), chapter(7, "2.5", "en")]},
            at_home + fixture_id(4): {"baseUrl": cdn, "chapter": {
                "hash": "abc", "dataSaver": ["2.jpg", "1.jpg"], "data": ["full.jpg"],
            }},
            at_home + fixture_id(7): {"baseUrl": cdn + "/", "chapter": {
                "hash": "xyz", "dataSaver": [], "data": ["full.jpg"],
            }},
        }
        images = [f"{cdn}/data-saver/abc/{name}.jpg" for name in (2, 1)]
        jpeg = b"\xff\xd8\xfffixture"
        calls = Counter()

        def fetch(url, *_args, **kwargs):
            calls[url] += 1
            headers = Message()
            if url == search and calls[url] == 1:
                raise URLError(ssl.SSLEOFError("TLS EOF"))
            if url in (images[0], cover):
                self.assertEqual("https://mangadex.org/", kwargs["headers"]["referer"])
                self.assertEqual("MyReader/2.7 (desktop reader)", kwargs["headers"]["user-agent"])
                if calls[url] == 1:
                    raise ConnectionResetError("Connection reset")
                headers["Content-Type"] = "image/jpeg"
                return url, jpeg, headers
            return url, json.dumps(responses[url]).encode(), headers

        with patch.object(pc_engines, "_public_fetch", side_effect=fetch):
            hit, = PcWebNovelScraper.search("一拳超人", [source])
            self.assertEqual(("一拳超人", "繁體簡介", cover, manga),
                             tuple(hit[key] for key in ("title", "intro", "coverUrl", "bookUrl")))
            chapters = PcWebNovelScraper.chapters(manga, dict(source, id="other"))
            self.assertEqual(["[简中] 第 2 话 · 决战", "[EN] 第 2.5 话", "[日文] 第 10 话"],
                             [entry["title"] for entry in chapters])
            self.assertEqual(at_home + fixture_id(4), chapters[0]["url"])
            self.assertEqual({"content": "", "images": images, "referer": "https://mangadex.org/", "sourceType": 2},
                             PcWebNovelScraper.chapter_payload(chapters[0]["url"], source))
            self.assertEqual([f"{cdn}/data/xyz/full.jpg"],
                             PcWebNovelScraper.chapter_payload(chapters[1]["url"], source)["images"])
            for url in (images[0], cover):
                self.assertEqual((jpeg, "image/jpeg"), pc_engines.fetch_online_image(url, hit["referer"]))
        self.assertEqual([2, 2, 2], [calls[url] for url in (search, images[0], cover)])

    def test_legado_parser_objects_types_scripts_and_duplicate_identity(self):
        base = {"bookSourceUrl": "https://library.example/", "bookSourceName": "故事",
                "bookSourceType": 0, "bookSourceGroup": " 小说 / 连载 ", "enabled": False,
                "header": '{"User-Agent":"Legado fixture"}', "searchUrl": "/search?q={{ key }}&page={{page}}",
                "ruleSearch": {"bookList": "$.data.list[*]", "name": "$.title"},
                "ruleBookInfo": {"tocUrl": "$.catalog", "coverUrl": "$.cover", "intro": "$.intro"},
                "ruleToc": {"chapterList": "$.chapters[*]", "chapterName": "$.name", "chapterUrl": "$.url"},
                "ruleContent": {"content": "$.content", "replaceRegex": "footer##"}}
        comic = dict(base, bookSourceName="漫画", bookSourceType=2, enabled=True,
                     ruleContent={"content": "$.images[*]<js>result</js>"})
        js = dict(comic, bookSourceUrl="https://other.example", searchUrl="@js:java.ajax('url')")
        data = [base, dict(base, bookSourceGroup="小说"), comic, js, dict(base, bookSourceType=3),
                dict(base, bookSourceUrl="file:///book.json"), None]
        novel, pictures, scripted = parse_legado_sources(json.dumps(data))
        self.assertEqual(("小说", False, 0, False), tuple(novel[key] for key in
                         ("bookSourceGroup", "enabled", "sourceType", "usesJs")))
        self.assertEqual((2, True, True), (pictures["bookSourceType"], pictures["enabled"], pictures["usesJs"]))
        self.assertTrue(scripted["usesJs"])
        self.assertEqual(pictures["id"], parse_legado_sources("\ufeff" + json.dumps(comic))[0]["id"])
        self.assertEqual(base["ruleBookInfo"], novel["ruleBookInfo"])
        self.assertEqual(base["ruleToc"], novel["ruleToc"])
        self.assertEqual(base["ruleContent"], novel["ruleContent"])
        self.assertEqual(base["header"], novel["header"])

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name).resolve()

    def test_text_detects_chinese_and_unicode_encodings(self):
        specimens = [
            ("utf-8", "第一章 开端\n这是一个故事。\n第二章 后来\n测试全文搜索。\n"),
            ("gb18030", "第一章 开端\n这是一个故事。\n第二章 后来\n测试全文搜索。\n"),
            ("big5", "第一章 開端\n繁體中文閱讀測試。\n第二章 後來\n這是臺灣的小說。\n"),
            ("utf-16-le", "Chapter 1\n一本中文小说。\nChapter 2\nAnother page."),
            ("utf-16-be", "Chapter 1\n一本中文小说。\nChapter 2\nAnother page."),
            ("utf-16-le", "你好世界"),
            ("utf-16-be", "你好世界"),
        ]
        for encoding, text in specimens:
            with self.subTest(encoding=encoding):
                raw = text.encode(encoding)
                self.assertEqual((text, encoding), TextBookParser.detect_and_decode(raw))
        self.assertEqual(("hello", "utf-8"), TextBookParser.detect_and_decode(b"\xef\xbb\xbfhello"))
        self.assertEqual(("你好", "utf-16-le"), TextBookParser.detect_and_decode(b"\xff\xfe" + "你好".encode("utf-16-le")))
        self.assertEqual(("測試", "big5"), TextBookParser.detect_and_decode("測試".encode("big5"), "big5"))
        with self.assertRaises(ValueError):
            TextBookParser.detect_and_decode(b"hello", "nonexistent")

    def test_text_index_search_cache_and_fallback_chunks(self):
        book = self.root / "Novel.txt"
        book.write_bytes("介绍\n第一章 开端\r\n读者 Needle。\r\n第二回 后来\r\n最后 Needle needle。".encode("gb18030"))
        toc = TextBookParser.chapters(book)
        self.assertEqual("gb18030", toc["charset"])
        self.assertEqual(["Introduction", "第一章 开端", "第二回 后来"], [entry["title"] for entry in toc["chapters"]])
        self.assertIn("最后", TextBookParser.chapter(book, 2)["content"])
        hits = TextBookParser.search(book, "Needle", limit=2)
        self.assertEqual([1, 2], [item["chapterIndex"] for item in hits])
        self.assertIn("最后", hits[1]["snippet"])
        with self.assertRaises(IndexError):
            TextBookParser.chapter(book, -1)
        with patch.object(TextBookParser, "detect_and_decode", side_effect=AssertionError("cache missed")):
            self.assertEqual(toc, TextBookParser.chapters(book))
        lines = [f"line {i:04d} " + "文字" * 22 for i in range(350)]
        book.write_text("\n".join(lines), encoding="utf-8")
        parsed = TextBookParser.parse(book)
        self.assertGreater(len(parsed["chapters"]), 1)
        self.assertEqual(lines, "\n".join(part["content"] for part in parsed["chapters"]).splitlines())
        self.assertTrue(all(len(part["content"].encode("utf-8")) <= 12288 for part in parsed["chapters"]))

    def test_epub_spine_order_nav_and_ncx_titles_and_clean_text(self):
        book = write_epub(self.root / "Book.epub")
        parsed = TextBookParser.parse(book)
        first, second = parsed["chapters"]
        self.assertEqual("Nav & One", first["title"])
        self.assertEqual("NCX Two", second["title"])
        self.assertEqual("Heading\n\nFirst & paragraph.\n\nSecond line.", first["text"])
        self.assertEqual(1, TextBookParser.search(book, "needle")[0]["chapterIndex"])

    def test_pptx_order_aspect_images_tables_and_notes(self):
        book = write_pptx(self.root / "Slides.pptx")
        parsed = PptxParser.parse(book)
        self.assertEqual(4 / 3, parsed["aspectRatio"])
        first, second = parsed["slides"]
        self.assertEqual("Second slide", first["title"])
        self.assertEqual("Slide 2", second["title"])
        self.assertIn("Body\nText", first["texts"])
        self.assertEqual([[["A1", "B1"]]], first["tables"])
        self.assertEqual("Speaker notes", first["speakerNotes"])
        self.assertEqual(["sub/pic.jpg"], first["images"])
        self.assertEqual("sub/pic.jpg", next(e["mediaName"] for e in first["elements"] if e["type"] == "image"))
        self.assertEqual(JPEG, PptxParser.read_media(book, "sub/pic.jpg"))
        for invalid in ("../../private.jpg", r"sub\pic.jpg", "/private.jpg", "sub//pic.jpg"):
            with self.subTest(media=invalid), self.assertRaises(ValueError):
                PptxParser.read_media(book, invalid)

    def test_docx_round_trip_preserves_runs_namespaces_and_zip_entries(self):
        book = write_docx(self.root / "Document.docx")
        original = DocxParser.parse(book)
        first, second, empty = original["paragraphs"]
        self.assertEqual({"index": 0, "text": "Heading italic", "style": "Heading1",
                          "isHeading": True, "bold": True, "italic": True}, first)
        self.assertEqual("Alpha\tBeta\nGamma", second["text"])
        self.assertEqual("", empty["text"])
        self.assertEqual([[["cell"]]], original["tables"])
        with ZipFile(book) as archive:
            others = {name: archive.read(name) for name in archive.namelist() if name != DocxParser.DOCUMENT}
        DocxParser.save_paragraphs(book, [{"index": 0, "text": "New heading italic"},
                                         {"index": 1, "text": "Alpha\tUpdated\nGamma"},
                                         {"index": 2, "text": "New line\nand\tspaces "}])
        updated = DocxParser.parse(book)
        self.assertEqual(["New heading italic", "Alpha\tUpdated\nGamma", "New line\nand\tspaces "],
                         [p["text"] for p in updated["paragraphs"]])
        self.assertTrue(updated["paragraphs"][0]["bold"] and updated["paragraphs"][0]["italic"])
        self.assertEqual(original["tables"], updated["tables"])
        with ZipFile(book) as archive:
            self.assertEqual(b"archive comment", archive.comment)
            for name, value in others.items():
                self.assertEqual(value, archive.read(name))
            xml = archive.read(DocxParser.DOCUMENT)
            for marker in (b'mc:Ignorable="custom"', b'xmlns:custom="urn:custom"', b'<!--keep me-->',
                           b'<x:sectPr/>', b'<x:rPr><x:i/></x:rPr>'):
                self.assertIn(marker, xml)
        before = book.read_bytes()
        with self.assertRaises(ValueError):
            DocxParser.save_paragraphs(book, [{"index": 30, "text": "Invalid"}])
        self.assertEqual(before, book.read_bytes())

    def test_document_type_declarations_are_rejected(self):
        path = write_zip(self.root / "bad.docx", {"word/document.xml": '<!DOCTYPE d [<!ENTITY x "Bad">]><d>&x;</d>'})
        with self.assertRaisesRegex(ValueError, "entity"):
            DocxParser.parse(path)

    def test_image_headers_and_jpeg_pdf_without_pillow(self):
        png = self.root / "photo.png"
        png.write_bytes(b"\x89PNG\r\n\x1a\n\0\0\0\rIHDR" + struct.pack(">II", 640, 480))
        jpg = self.root / "gray.jpg"
        jpg.write_bytes(JPEG)
        output = self.root / "album.pdf"
        copy = self.root / "copied.pdf"
        with patch.object(pc_engines, "Image", None):
            info = ImageExifReader.read(png)
            self.assertEqual((640, 480, "PNG"), (info["width"], info["height"], info["format"]))
            info = ImageExifReader.read(jpg)
            self.assertEqual((36, 18, "JPEG"), (info["width"], info["height"], info["format"]))
            self.assertEqual(len(JPEG), info["fileSizeBytes"])
            self.assertEqual(2, PcPdfToolkit.build_images_to_pdf([jpg, jpg], output)["pageCount"])
            self.assertEqual(0, PcPdfToolkit.compress_pdf(output, copy)["savedBytes"])
        pdf = output.read_bytes()
        self.assertEqual(pdf, copy.read_bytes())
        self.assertEqual(2, PcPdfToolkit.get_pdf_info(output)["pageCount"])
        self.assertEqual(2, pdf.count(JPEG))
        check_pdf_xref(self, pdf, 2)

    def test_pdf_compression_rewrites_xref_lengths_dimensions_and_colors(self):
        if pc_engines.Image is None:
            self.skipTest("Pillow is optional")
        image = self.root / "photo.png"
        noise = os.urandom(800 * 600 * 3)
        pc_engines.Image.frombytes("RGB", (800, 600), noise).save(image)
        original, compact = self.root / "original.pdf", self.root / "compact.pdf"
        tasks = PcBackgroundTaskManager()
        self.addCleanup(tasks.close)

        def build(reporter):
            PcPdfToolkit.build_images_to_pdf([image, image], original, 95, reporter)
            return {"resultId": "original"}

        def compress(reporter):
            result = PcPdfToolkit.compress_pdf(original, compact, "balanced", 200, 55, True, reporter)
            return {"resultId": "compact", "resultMessage": str(result["imagesRecompressed"])}

        for expected, job in (("original", build), ("compact", compress)):
            task_id = tasks.enqueue("PDF", expected, "", job)
            task = wait_for(lambda: next((task for task in tasks.list_tasks()
                                          if task["id"] == task_id and task["status"] != "RUNNING"), None))
            self.assertEqual(("COMPLETED", expected, 1), (task["status"], task["resultId"], task["progress"]), task)
        payload = compact.read_bytes()
        self.assertEqual("2", task["resultMessage"])
        self.assertLess(len(payload), original.stat().st_size // 4)
        self.assertEqual(2, PcPdfToolkit.get_pdf_info(compact)["pageCount"])
        check_pdf_xref(self, payload, 2)
        streams = list(re.finditer(rb"/Width 200 /Height 150 /ColorSpace /DeviceGray .*?/Length (\d+) >>\nstream\n", payload))
        self.assertEqual(2, len(streams))
        for stream in streams:
            end = stream.end() + int(stream[1])
            self.assertTrue(payload[end:].startswith(b"\nendstream"))
            with pc_engines.Image.open(io.BytesIO(payload[stream.end():end])) as decoded:
                decoded.load()
                self.assertEqual(((200, 150), "L"), (decoded.size, decoded.mode))

    def test_pdf_fallback_does_not_modify_unsupported_xref_or_existing_output_on_failure(self):
        source = self.root / "foreign.pdf"
        payload = b"%PDF-1.5\n1 0 obj\n<< /Type /XRef >>\nendobj\nstartxref\n9\n%%EOF"
        source.write_bytes(payload)
        output = self.root / "output.pdf"
        self.assertEqual(0, PcPdfToolkit.compress_pdf(source, output)["savedBytes"])
        self.assertEqual(payload, output.read_bytes())
        with self.assertRaises((ValueError, OSError)):
            PcPdfToolkit.build_images_to_pdf([source], output)
        self.assertEqual(payload, output.read_bytes())
        self.assertEqual([], list(self.root.glob(".upload-*")))

    def test_exif_camera_date_and_exposure(self):
        if pc_engines.Image is None:
            self.skipTest("Pillow is optional")
        file = self.root / "exif.jpg"
        image = pc_engines.Image.new("RGB", (25, 40))
        exif = image.getexif()
        exif[271], exif[272] = "Maker", "Maker Model"
        exif[306], exif[33434] = "2026:04:03 12:00:00", 0.25
        image.save(file, exif=exif)
        info = ImageExifReader.read(file)
        self.assertEqual((25, 40, "JPEG", "Maker Model", "2026:04:03 12:00:00"),
                         tuple(info[key] for key in ("width", "height", "format", "camera", "dateTaken")))
        self.assertTrue(info["exposure"].endswith(" s"))



class StorageAndTaskTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name).resolve()

    def test_subscription_and_transfer_tasks_run_while_workshop_pool_is_busy(self):
        tasks = PcBackgroundTaskManager()
        self.addCleanup(tasks.close)
        release = threading.Event()
        self.addCleanup(release.set)
        started = Queue()

        def occupy(reporter):
            started.put_nowait(True)
            release.wait(5)

        for _ in range(3):
            tasks.enqueue("PDF", "Workshop", "", occupy)
        for _ in range(3):
            started.get(timeout=1)
        markers = Queue()
        for lane in ("network", "subscriptions", "storage"):
            tasks.enqueue("TEST", lane, "", lambda _, lane=lane: markers.put_nowait(lane), lane=lane)
        self.assertEqual({"network", "subscriptions", "storage"}, {markers.get(timeout=1) for _ in range(3)})

    def test_workers_cancel_queued_and_running_tasks_and_persist_receipts(self):
        receipts = self.root / ".tasks.json"
        tasks = PcBackgroundTaskManager(receipts)
        self.addCleanup(tasks.close)
        started = threading.Event()
        release = threading.Event()
        self.addCleanup(release.set)

        def running(reporter):
            reporter.update(0.4, "working")
            started.set()
            while not release.wait(0.01):
                reporter.check_cancelled()
            return "done"

        ids = [tasks.enqueue("TEST", str(i), "subtitle", running) for i in range(3)]
        self.assertTrue(started.wait(2))
        queued = tasks.enqueue("TEST", "queued", "", lambda _: self.fail("Cancelled queued task started"))
        self.assertEqual(0, tasks.clear_finished())
        self.assertEqual(4, len(tasks.list_tasks()))
        self.assertTrue(tasks.cancel(queued))
        self.assertTrue(tasks.cancel(ids[0]))
        wait_for(lambda: next((task for task in tasks.list_tasks()
                               if task["id"] == queued and task["status"] == "CANCELLED"), None))
        self.assertEqual(2, tasks.clear_finished())
        self.assertEqual(2, len(tasks.list_tasks()))
        release.set()
        wait_for(lambda: all(task["status"] == "COMPLETED" for task in tasks.list_tasks()))

        def fail(_):
            raise ValueError("simulated failure")

        tasks.enqueue("TEST", "failure", "", fail)
        wait_for(lambda: any(task["status"] == "FAILED" for task in tasks.list_tasks()))
        reloaded = PcBackgroundTaskManager(receipts)
        self.addCleanup(reloaded.close)
        self.assertEqual(tasks.list_tasks(), reloaded.list_tasks())
        self.assertEqual("simulated failure", reloaded.list_tasks()[0]["resultMessage"])

    def test_storage_counts_duplicates_and_preserves_vault_active_and_indexed_files(self):
        vault = self.root / ".myreader_vault"
        vault.mkdir()
        (vault / "private.tmp").write_bytes(b"encrypted")
        (self.root / "cache.tmp").write_bytes(b"temp")
        (self.root / ".upload-old").write_bytes(b"temp")
        (self.root / "unfinished.part").write_bytes(b"x")
        protected = self.root / "indexed.tmp"
        protected.write_bytes(b"protected")
        items = []
        media = ("PDF", "PDF", "IMAGE", "TEXT", "EPUB", "WORD", "PPT", "VIDEO")
        for i, media_type in enumerate(media):
            path = self.root / f"fixture{i}"
            path.write_bytes(b"data")
            items.append({"id": str(i), "title": path.name, "mediaType": media_type, "sizeBytes": 4,
                          "folderTag": "Fixtures", "_path": str(path)})
        items[0]["_path"] = str(protected)
        with staged_path(self.root) as active:
            active.write_bytes(b"working")
            result = PcStorageAnalyzer.analyze(items, [self.root], vault)
            self.assertEqual(7, len(result["buckets"]))
            counts = {bucket["key"]: bucket["count"] for bucket in result["buckets"]}
            self.assertEqual((2, 2, 2, 1), tuple(counts[key] for key in ("PDF", "TXT/EPUB", "DOCX/PPTX", "VAULT")))
            group, = result["duplicates"]
            self.assertEqual(("PDF", 4, 2), (group["mediaType"], group["sizeBytes"], group["count"]))
            self.assertEqual(9, result["reclaimableBytes"])
            self.assertEqual(3, result["orphanFileCount"])
            self.assertEqual(8, len(result["largestFiles"]))
            cleaned = PcStorageAnalyzer.clean_cache([self.root], [protected])
            self.assertEqual({"freedBytes": 9, "deletedCount": 3}, cleaned)
            self.assertTrue(active.exists())
        self.assertEqual(b"encrypted", (vault / "private.tmp").read_bytes())
        self.assertTrue(protected.is_file())

    def test_udp_discovers_android_packet_excludes_self_and_expires(self):
        manager = PcLanPeerManager("same", udp_port=0, ttl=0.4)
        manager.start()
        self.addCleanup(manager.close)
        for ignored in ("127.0.0.1", "169.254.20.1", "198.18.0.1"):
            self.assertFalse(manager._is_discovery_address(ignored))
        with (patch.object(manager, "_is_discovery_address", return_value=True),
              socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock):
            for name, port, extra in (("Local", 1234, {"deviceId": "same"}), ("Android", 2345, {})):
                packet = json.dumps(dict(app="MyReaderLAN", deviceName=name, port=port, itemCount=2, **extra))
                sock.sendto(packet.encode(), ("127.0.0.1", manager.udp_port))
            peer, = wait_for(manager.list_peers)
        self.assertEqual(("Android", 2345, 2), (peer["deviceName"], peer["port"], peer["itemCount"]))
        self.assertGreater(peer["lastSeenAt"], 0)
        wait_for(lambda: not manager.list_peers())


class DesktopApiTests(HttpTests):
    def post(self, path, body=None, expected=200):
        return self.json_request("POST", path, None if body is None else json.dumps(body),
                                 {"Content-Type": "application/json"}, expected=expected)

    def catalog(self):
        return {item["title"]: item for item in self.json_request("GET", "/api/catalog")}

    def task_finished(self, task_id):
        tasks = self.json_request("GET", "/api/tasks")["tasks"]
        return next((task for task in tasks if task["id"] == task_id and task["status"] != "RUNNING"), None)

    def test_native_import_links_files_and_moves_folders_without_copying(self):
        external = self.base / "incoming"
        external.mkdir()
        book = external / "same.txt"
        book.write_text("sample", encoding="utf-8")
        types = myreader_pc_server.EXT_TO_MEDIA_TYPE
        added = ingest_paths(self.index, [str(book)], "add", types)
        self.assertEqual([], added["errors"])
        file, = added["items"]
        self.assertTrue(file["direct"])
        self.assertTrue(book.samefile(self.index.item_path(file["id"])))
        self.assertEqual(added, ingest_paths(self.index, [str(book)], "add", types))
        linked_folder = external / "linked"
        linked_folder.mkdir()
        (linked_folder / "volume.txt").write_text("linked", encoding="utf-8")
        linked = ingest_paths(self.index, [str(linked_folder)], "add", types)
        self.assertEqual([], linked["errors"])
        self.assertTrue((linked_folder / "volume.txt").samefile(self.root / "linked" / "volume.txt"))
        self.assertEqual(linked, ingest_paths(self.index, [str(linked_folder)], "add", types))
        album = external / "album"
        album.mkdir()
        (album / "chapter.txt").write_text("chapter", encoding="utf-8")
        inode = (album / "chapter.txt").stat().st_ino
        moved = ingest_paths(self.index, [str(album)], "move", types)
        self.assertEqual([], moved["errors"])
        self.assertFalse(album.exists())
        self.assertFalse(moved["items"][0]["direct"])
        self.assertEqual(inode, (self.root / "album" / "chapter.txt").stat().st_ino)
        self.assertEqual([file["id"]], [entry["id"] for entry in
                         self.json_request("GET", "/api/catalog?itemId=" + file["id"])])

    @unittest.skipUnless(sys.platform == "win32", "Windows Recycle Bin")
    def test_recycle_routes_to_windows_and_preserves_catalog_on_failure(self):
        item, path, _ = self.add_sample()
        route = "/api/file/" + item["id"] + "?recycle=1"
        with patch("send2trash.send2trash", side_effect=OSError("Recycle Bin unavailable")) as recycle:
            self.assertEqual(409, self.request("DELETE", route)[0])
            recycle.assert_called_once_with(str(path))
        self.assertEqual(item["id"], self.catalog()["sample"]["id"])
        with patch("send2trash.send2trash", side_effect=lambda source: Path(source).unlink()) as recycle:
            self.assertEqual(200, self.request("DELETE", route)[0])
            recycle.assert_called_once_with(str(path))
        self.assertNotIn("sample", self.catalog())

    def test_paused_sharing_blocks_bridge_requests_but_leaves_local_reader_running(self):
        self.index.sharing_paused.set()
        self.assertEqual(503, self.request("GET", "/api/catalog", headers={"X-MyReader-Bridge": "1"})[0])
        self.assertEqual(503, self.request("GET", "/api/info", headers={"Host": "192.168.1.4"})[0])
        self.assertEqual(200, self.request("GET", "/api/catalog")[0])
        self.index.sharing_paused.clear()
        self.assertEqual(200, self.request("GET", "/api/catalog", headers={"X-MyReader-Bridge": "1"})[0])

    def test_legado_xpath_js_and_origin_scoped_persistent_cookies(self):
        public = "http://example.com"
        observed = []

        class Site(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_GET(self):
                observed.append((self.headers.get("Host"), self.headers.get("Cookie")))
                if self.path.startswith("/q?"):
                    body = b'<main><article><a href="/book">sample</a></article></main>'
                    self.send_response(200)
                    self.send_header("Set-Cookie", "session=fixture; Path=/; HttpOnly")
                elif self.path == "/redirect":
                    body = b""
                    self.send_response(302)
                    self.send_header("Location", "http://example.net/elsewhere")
                else:
                    body = b'<p id="chapter">chapter text</p>'
                    self.send_response(200)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        site_port = self.start_server(Site)
        configured = {
            "bookSourceName": "XPath and script", "bookSourceUrl": public,
            "searchUrl": '@js: "/q?key=" + encodeURIComponent(key)',
            "ruleSearch": {"bookList": "@XPath://article", "name": ".//a/text()<js>result.toUpperCase()</js>",
                           "bookUrl": "@XPath:.//a/@href"},
            "ruleContent": {"content": "//p[@id='chapter']/text()@js: result.replace('text', 'content')"}
        }
        imported = self.post("/api/novel/import-legado", {"jsonText": json.dumps(configured)})
        source_id = next(item["id"] for item in imported["sources"] if item["name"] == configured["bookSourceName"])
        real_addresses = pc_engines._public_addresses

        def local_fixture(host, port):
            if host in ("example.com", "example.net"):
                return [(socket.AF_INET, socket.SOCK_STREAM, 0, "", ("127.0.0.1", site_port))]
            return real_addresses(host, port)

        with patch.object(pc_engines, "_public_addresses", side_effect=local_fixture):
            found, = self.post("/api/novel/search", {"query": "sample", "sourceId": source_id})["results"]
            self.assertEqual(("SAMPLE", public + "/book"), (found["title"], found["bookUrl"]))
            chapter = {"sourceId": source_id, "chapterUrl": public + "/redirect"}
            self.assertEqual("chapter content", self.post("/api/novel/chapter-content", chapter)["content"])
            self.assertEqual([("example.com", None), ("example.com", "session=fixture"), ("example.net", None)], observed)
            reopened = PcLibraryIndex(self.root, [self.extra], "Reopened", config_file=self.config_file)
            self.addCleanup(reopened.close)
            runtime = reopened._source_runtime(reopened.novel_source(source_id))
            cookies = runtime["_cookies"]
            self.assertEqual("session=fixture", cookies.header(public + "/book", ("http", "example.com", 80)))
            self.assertIsNone(cookies.header(public + "/book", ("http", "example.com", 81)))
            source = dict(runtime, id="unrelated-source")
            self.assertIsNone(reopened._source_runtime(source)["_cookies"].header(
                public + "/book", ("http", "example.com", 80)))

    def test_restricted_js_has_no_host_apis_and_enforces_time_and_output_limits(self):
        deadline = lambda: time.monotonic() + 2
        self.assertEqual(["undefined"] * 7, run_script(
            "[typeof fetch, typeof XMLHttpRequest, typeof require, typeof java, typeof std, typeof os, typeof readFile]",
            "", deadline=deadline()))
        self.assertEqual("abc", run_script("result += 'c';", "ab", deadline=deadline()))
        for script in ("for (;;) {}", "'x'.repeat(1024 * 1024 + 1)", "java.ajax('http://127.0.0.1/')"):
            with self.subTest(script=script), self.assertRaises(ValueError):
                run_script(script, "", deadline=deadline())
        with self.assertRaises(pc_engines.PeerAddressForbidden):
            url, _, _, _, _ = pc_engines._legado_request('@js: "http://127.0.0.1/x"', "https://example.com")
            pc_engines._public_fetch(url, deadline(), 1024)

    def test_novel_and_comic_subscription_cache_only_missing_chapters(self):
        routes = [("builtin_novel_wikisource_zh", "TEXT"), ("builtin_comic_mangadex", "COMIC")]
        for source_id, media in routes:
            with self.subTest(media=media):
                book_url = "https://example.com/subscription/" + media
                read = self.post("/api/novel/reading-list", {"sourceId": source_id, "bookUrl": book_url,
                                                           "title": media, "isFavorite": True})
                chapters = [{"title": "Chapter 1", "url": book_url + "/one"}]
                body = {"key": read["key"]}
                cached = []

                def fetch(url, source):
                    cached.append(url)
                    return {"content": "Chapter text"}

                def comic(source, parts, output, reporter, **_):
                    cached.extend(part["url"] for part in parts)
                    with ZipFile(output, "w") as archive:
                        archive.writestr("001.png", b"\x89PNG\r\n\x1a\n")
                    return 1

                def task(action):
                    task_id = self.post("/api/novel/subscriptions/" + action, body)["taskId"]
                    result = wait_for(lambda: self.task_finished(task_id))
                    self.assertEqual("COMPLETED", result["status"], result)

                with (patch.object(PcWebNovelScraper, "fetch_book_details", side_effect=lambda *_: {"chapters": chapters}),
                      patch.object(PcWebNovelScraper, "chapter_payload", side_effect=fetch),
                      patch.object(myreader_pc_server, "download_comic_to_cbz", side_effect=comic)):
                    task("check")
                    self.assertEqual([], cached)
                    record = next(item for item in self.index.online_reads() if item["key"] == read["key"])
                    self.assertEqual((1, 1), (record["availableChapters"], record["uncachedChapters"]))
                    task("cache")
                    chapters.append({"title": "Chapter 2", "url": book_url + "/two"})
                    task("check")
                    self.assertEqual(1, next(item for item in self.index.online_reads() if item["key"] == read["key"])["recentUpdates"])
                    task("cache")
                    self.assertEqual(0, next(item for item in self.index.online_reads() if item["key"] == read["key"])["recentUpdates"])
                    task("cache")
                self.assertEqual([chapter["url"] for chapter in chapters], cached)
                route = "/api/novel/offline?" + myreader_pc_server.urllib.parse.urlencode({"key": read["key"]})
                offline = self.json_request("GET", route)["items"]
                self.assertEqual([media + " - Chapter 1", media + " - Chapter 2"], [entry["title"] for entry in offline])
                self.assertFalse(any("_path" in entry for entry in offline))
                item = self.catalog()[media + " - Chapter 1"]
                self.assertEqual(media, item["mediaType"])


    def test_offline_preparation_reads_only_local_and_repairs_a_bounded_gap(self):
        book_url = "https://example.com/subscription/range"
        all_chapters = [{"title": f"Chapter {i + 1}", "url": f"{book_url}/{i}"} for i in range(25)]
        chapters = [all_chapters[i] for i in (11, 12, 14)]
        read = self.post("/api/novel/reading-list", {
            "sourceId": "builtin_novel_wikisource_zh", "bookUrl": book_url,
            "title": "Offline", "isFavorite": True, "lastChapterUrl": all_chapters[11]["url"],
            "lastChapterTitle": all_chapters[11]["title"], "lastChapterIndex": 11, "lastOffset": 0.6,
            "totalChapters": 25,
        })
        query = myreader_pc_server.urllib.parse.urlencode({"key": read["key"]})
        snapshot = "/api/novel/offline?" + query
        content = "/api/novel/offline-content?" + query + "&" + myreader_pc_server.urllib.parse.urlencode(
            {"chapter": all_chapters[11]["url"]})
        fetched = []

        def fetch(url, _source):
            fetched.append(url)
            return {"content": "Chapter text"}

        def run(action):
            task = self.post("/api/novel/subscriptions/" + action, {"key": read["key"]})["taskId"]
            result = wait_for(lambda: self.task_finished(task))
            self.assertEqual("COMPLETED", result["status"], result)

        with (patch.object(PcWebNovelScraper, "fetch_book_details", side_effect=lambda *_: {"chapters": chapters}),
              patch.object(PcWebNovelScraper, "chapter_payload", side_effect=fetch)):
            run("cache")
            chapters = all_chapters
            run("check")
            plan = self.json_request("GET", snapshot)["plan"]
            self.assertEqual((11, 12, 13, 9, 0.6), tuple(plan[k] for k in ("start", "through", "firstGap", "missing", "lastOffset")))
            self.assertEqual("Chapter text", self.json_request("GET", content)["content"])
            self.assertEqual(3, len(fetched))
            with patch.object(PcLibraryIndex, "OFFLINE_PREPARE_LIMIT", 1):
                budget_task = self.post("/api/novel/subscriptions/prepare", {"key": read["key"]})["taskId"]
                limited = wait_for(lambda: self.task_finished(budget_task))
                self.assertEqual("FAILED", limited["status"], limited)
                self.assertEqual(13, self.json_request("GET", snapshot)["plan"]["firstGap"])
                self.assertEqual("Chapter text", self.json_request("GET", content)["content"])
            fetched.pop()  # The oversized stage was retrieved but never published.
            run("prepare")
            run("prepare")
            self.assertEqual([all_chapters[i]["url"] for i in (11, 12, 14, 13, *range(15, 23))], fetched)
            self.assertEqual(22, self.json_request("GET", snapshot)["plan"]["through"])

        cached = self.index._subscription_state(read["key"])["cached"][all_chapters[11]["url"]]
        self.index.item_path(cached, "TEXT").write_text("incomplete", encoding="utf-8")
        self.json_request("GET", content, expected=404)
        plan = self.json_request("GET", snapshot)["plan"]
        self.assertEqual((10, 11, 1), (plan["through"], plan["firstGap"], plan["missing"]))
        self.assertEqual(0.6, next(item for item in self.index.online_reads() if item["key"] == read["key"])["lastOffset"])

    def test_online_history_keeps_previous_offset_and_never_sends_it_as_active_progress(self):
        base = "https://example.org/history"
        body = {"sourceId": "builtin_novel_wikisource_zh", "bookUrl": base, "title": "Example"}
        route = "/api/novel/reading-list"
        self.post(route, {**body, "lastChapterUrl": base + "/one", "lastChapterTitle": "One", "lastOffset": 0.1})
        self.post(route, {**body, "lastChapterUrl": base + "/one", "lastChapterTitle": "One", "lastOffset": 0.6})
        read = self.post(route, {**body, "lastChapterUrl": base + "/two", "lastChapterTitle": "Two", "lastOffset": 0.4})
        query = myreader_pc_server.urllib.parse.urlencode({"key": read["key"]})
        history = "/api/novel/reading-history?" + query
        first, = self.json_request("GET", history)["anchors"]
        self.assertEqual(("One", 0.6), (first["lastChapterTitle"], first["lastOffset"]))
        self.assertEqual(0.4, self.json_request("GET", route)["items"][0]["lastOffset"])
        self.assertNotIn("history", read)
        self.assertEqual(200, self.request("DELETE", route + "?" + query)[0])
        self.json_request("GET", history, expected=404)

    def test_sync_position_undo_does_not_overwrite_more_recent_reading(self):
        path = self.root / "LAN position fixture.txt"
        path.write_text("Synthetic text", encoding="utf-8")
        item, = self.index.rescan()
        now = myreader_pc_server.now_ms() + 100

        def position(value, stamp, peer=None):
            self.assertTrue(self.index.update_progress({
                "itemId": item["id"], "lastPosition": value, "totalUnits": 100,
                "progress": value / 100, "lastOpenedAt": now + stamp,
            }, peer=peer))

        position(25, 1)
        position(60, 2, peer="fixture-device")
        first, = self.json_request("GET", "/api/lan/conflicts")["restore"]
        self.assertEqual((0.25, 0.6, True), (first["before"], first["after"], first["canRestore"]))
        position(75, 3)
        self.post("/api/lan/restore-position", {"id": first["id"]}, expected=409)
        self.assertEqual(75, self.index._items_by_id[item["id"]]["lastPosition"])
        position(88, 4, peer="fixture-device")
        latest, = self.json_request("GET", "/api/lan/conflicts")["restore"]
        self.assertNotEqual(first["id"], latest["id"])
        self.assertTrue(self.post("/api/lan/restore-position", {"id": latest["id"]})["restored"])
        self.assertEqual(75, self.index._items_by_id[item["id"]]["lastPosition"])
        self.assertEqual([], self.json_request("GET", "/api/lan/conflicts")["restore"])
        self.assertEqual("Synthetic text", path.read_text("utf-8"))

    def test_hide_covers_setting_defaults_and_persists_across_restart(self):
        route = "/api/settings"
        self.assertIs(self.json_request("GET", route)["hideCovers"], False)
        self.assertIs(self.post(route, {"hideCovers": True})["hideCovers"], True)
        self.post(route, {"fontScale": 1.25})
        self.post(route, {"hideCovers": "false"}, expected=400)
        self.assertIs(self.json_request("GET", route)["hideCovers"], True)

        reloaded = PcLibraryIndex(self.root, [self.extra], "Reloaded PC")
        self.addCleanup(reloaded.close)
        self.port = self.start_server(make_handler(reloaded, 0, static_dir=self.static))
        self.assertEqual({"hideCovers": True, "fontScale": 1.25, "videoSpeed": 1.0}, self.json_request("GET", route))
        self.assertIs(self.post(route, {"hideCovers": False})["hideCovers"], False)
        self.assertIs(self.json_request("GET", route)["hideCovers"], False)

    def test_legacy_json_migrates_all_sections_to_wal_and_keeps_exact_backup(self):
        root = self.base / "legacy-metadata"
        root.mkdir()
        book = root / "book.txt"
        book.write_bytes(b"text")
        old_name = book.with_name("previous-name.txt")
        item_id = "legacy-item-id"
        marks = [{"id": "a", "position": 44, "label": "Chapter", "note": "Note", "createdAt": 10},
                 {"position": 45, "label": "Imported bookmark", "createdAt": 15}]
        source, = parse_legado_sources(json.dumps({"bookSourceName": "Legacy", "bookSourceUrl": "https://example.org",
                                                   "bookSourceType": 2, "enabled": False}))
        read = {"key": f"{source['id']}|https://example.org/book", "sourceId": source["id"],
                "title": "Followed", "isFavorite": True, "lastChapterIndex": 2, "updatedAt": 20}
        peers = [{"host": "192.168.0.7", "port": 18923, "deviceId": "phone", "deviceName": "Phone",
                  "pairedAt": 11, "connectionMode": "direct", "inboundToken": "retained-fixture-token"}]
        stats = {"daily": {"2026-12-07": {"seconds": 30, "units": 2, "sessions": 1}},
                 "byMediaType": {"TEXT": 30}, "recentSessions": [{"itemId": item_id, "seconds": 30, "units": 2}]}
        settings = {"novelSourcesSeeded": True, "novelSourcesSeededVersion": 2, "fontScale": 1.25,
                    "hideCovers": True, "preset": {"name": "Reader"}}
        progress = {"lastPosition": 44, "totalUnits": 100, "progress": 0.44, "lastOpenedAt": 1700000000000,
                    "title": "My book", "folderTag": "Reference", "otherField": "kept"}
        legacy = root / LEGACY_NAME
        payload = json.dumps({"deviceId": "legacy-device", "pathIds": {str(book): item_id, str(old_name): item_id},
                              "progress": {item_id: progress}, "bookmarks": {item_id: marks}, "novelSources": [source],
                              "onlineReads": {read["key"]: read}, "pairedPeers": peers, "readingStats": stats,
                              "settings": settings}).encode("utf-8")
        legacy.write_bytes(payload)
        with closing(sqlite3.connect(root / DB_NAME)):
            pass

        backup = root / f"{LEGACY_NAME}.bak"
        with closing(PcLibraryIndex(root, [], "Legacy PC", config_file=self.config_file)) as index:
            store = index._store
            for pragma, expected in (("journal_mode", "wal"), ("synchronous", 1),
                                     ("foreign_keys", 1), ("busy_timeout", 5000)):
                self.assertEqual([(expected,)], store.rows(f"PRAGMA {pragma}"))
            self.assertEqual(["item_id", "created_at"], [row[2] for row in store.rows("PRAGMA index_info(bookmarks_item_created)")])
            self.assertEqual(["enabled", "source_type"], [row[2] for row in store.rows("PRAGMA index_info(novel_sources_enabled_type)")])
            self.assertEqual("legacy-device", index.device_id)
            self.assertEqual({os.path.normcase(path): item_id for path in (str(book), str(old_name))}, store.path_ids())
            item, = index.catalog_dtos()
            self.assertEqual(item_id, item["id"])
            dto_progress = {key: value for key, value in progress.items() if key != "otherField"}
            self.assertEqual(dto_progress, {key: item[key] for key in dto_progress})
            self.assertEqual(progress, store.item_fields(item_id))
            self.assertEqual(marks, index.get_bookmarks(item_id))
            self.assertEqual([source], index.novel_sources())
            self.assertEqual([read], index.online_reads())
            self.assertEqual(peers, index._paired_peers())
            self.assertEqual(stats, store.stats())
            self.assertEqual(settings, store.settings())
            self.assertEqual(payload, backup.read_bytes())
            self.assertFalse(legacy.exists())
            self.assertTrue(index.update_progress({"itemId": item_id, "lastPosition": 51, "totalUnits": 100,
                                                  "progress": 0.51, "lastOpenedAt": progress["lastOpenedAt"] + 1}))
            index.delete_novel_source(source["id"])

        # A retry after the database committed but the legacy rename was interrupted must not reimport stale data.
        legacy.write_bytes(payload)
        with closing(PcLibraryIndex(root, [], "Reopened PC", config_file=self.config_file)) as reopened:
            self.assertEqual(51, reopened.catalog_dtos()[0]["lastPosition"])
            self.assertEqual([], reopened.novel_sources())
            self.assertEqual(marks, reopened.get_bookmarks(item_id))
        self.assertFalse(legacy.exists())
        self.assertEqual(payload, backup.read_bytes())

    def test_legacy_json_migration_rolls_back_before_backing_up_on_validation_failure(self):
        root = self.base / "failed-migration"
        root.mkdir()
        legacy = root / LEGACY_NAME
        payload = b'{"deviceId":"legacy-device","settings":{"fontScale":1.25}}'
        legacy.write_bytes(payload)
        with patch.object(PcMetadataStore, "verify", side_effect=OSError("integrity check failed")):
            with self.assertRaisesRegex(OSError, "integrity check failed"):
                PcMetadataStore(root)
        self.assertEqual(payload, legacy.read_bytes())
        self.assertFalse((root / f"{LEGACY_NAME}.bak").exists())
        with closing(sqlite3.connect(root / DB_NAME)) as database:
            self.assertEqual([], database.execute("SELECT * FROM settings").fetchall())
        with closing(PcMetadataStore(root)) as store:
            self.assertEqual("legacy-device", store.setting("deviceId", scope="library"))
            self.assertEqual(1.25, store.setting("fontScale"))

    def test_storage_relocation_moves_indexed_files_and_vault_and_restores_ids_on_restart(self):
        (self.root / "nested").mkdir()
        book = self.root / "nested" / "book.txt"
        book.write_bytes(b"book bytes")
        (self.extra / "separate.txt").write_bytes(b"extra content")
        (self.root / ".unrelated.txt").write_text("kept", encoding="utf-8")
        self.index.rescan()
        book_id = self.catalog()["book"]["id"]
        renamed = self.post(f"/api/library/rename/{book_id}", {"title": "renamed"})
        self.assertEqual(book_id, renamed["id"])
        self.post(f"/api/library/folder/{book_id}", {"folderTag": "收藏"})
        self.post("/api/progress", {"itemId": book_id, "progress": 0.5, "lastPosition": 25,
                                    "totalUnits": 50, "lastOpenedAt": myreader_pc_server.now_ms() + 1000})
        self.post(f"/api/bookmarks/{book_id}", {"label": "Bookmark", "position": 25})
        self.post("/api/stats/session", {"itemId": book_id, "title": "renamed", "mediaType": "TEXT", "seconds": 30, "units": 1})
        self.post("/api/settings", {"fontScale": 1.25})
        self.post("/api/library/folders", {"name": "空文件夹"})
        peers = [{"host": "192.168.0.20", "port": 18923, "deviceId": "phone", "deviceName": "Phone", "pairedAt": 1}]
        self.index._save_paired_peers(peers)
        source = self.post("/api/novel/sources", {"name": "Site", "baseUrl": "https://example.com",
                                                  "searchUrlTemplate": "https://example.com/?q={query}"})
        vault_data = {"initialized": True, "saltB64": "example", "keyVerifier": "example"}
        self.post("/api/vault/config", vault_data)
        vault_headers = {"X-File-Name": "private.pdf", "X-Media-Type": "PDF", "X-Original-Size": "4"}
        blob = self.json_request("POST", "/api/vault/upload", b"encrypted", vault_headers)
        before = self.catalog()
        stats = self.json_request("GET", "/api/stats")
        marks = self.json_request("GET", f"/api/bookmarks/{book_id}")
        location = self.json_request("GET", "/api/storage/location")
        self.assertEqual((str(self.root), [str(self.extra)], 2, len(b"book bytesextra content")),
                         (location["primaryDir"], location["extraDirs"], location["itemCount"], location["totalBytes"]))
        self.assertGreaterEqual(location["totalSpaceBytes"], location["freeSpaceBytes"])
        self.assertEqual(sys.platform == "win32", location["canPickFolder"])
        version = self.json_request("GET", "/api/library/version")["version"]
        target = self.base / "新仓库"
        result = self.post("/api/storage/relocate", {"targetDir": str(target), "migrateFiles": True})
        task = wait_for(lambda: self.task_finished(result["taskId"]))
        self.assertEqual("COMPLETED", task["status"], task)
        self.assertEqual(str(target), self.json_request("GET", "/api/storage/location")["primaryDir"])
        self.assertEqual(version + 1, self.json_request("GET", "/api/library/version")["version"])
        self.assertEqual(before, self.catalog())
        self.assertIn("空文件夹", self.json_request("GET", "/api/library/folders")["folders"])
        self.assertEqual(marks, self.json_request("GET", f"/api/bookmarks/{book_id}"))
        self.assertEqual(stats, self.json_request("GET", "/api/stats"))
        self.assertEqual(1.25, self.json_request("GET", "/api/settings")["fontScale"])
        self.assertEqual(b"book bytes", (target / "nested" / "renamed.txt").read_bytes())
        self.assertFalse((self.root / "nested").exists())
        self.assertTrue((self.root / ".unrelated.txt").exists())
        self.assertEqual(b"extra content", (self.extra / "separate.txt").read_bytes())
        self.assertFalse((self.root / ".myreader_vault").exists())
        self.assertEqual(b"encrypted", self.request("GET", f"/api/vault/blob/{blob['id']}")[2])
        vault_config = self.json_request("GET", "/api/vault/config")
        self.assertEqual(vault_data, {key: vault_config[key] for key in vault_data})
        self.assertEqual({"primaryDir": str(target), "extraDirs": [str(self.extra)]},
                         json.loads(self.config_file.read_text(encoding="utf-8")))
        self.assertEqual([target, self.extra], myreader_pc_server.configured_storage_dirs(config_file=self.config_file))
        self.assertEqual([self.root], myreader_pc_server.configured_storage_dirs([self.root], self.config_file))
        self.assertEqual(peers, self.index._paired_peers())
        self.assertTrue((target / DB_NAME).is_file())
        self.assertFalse(any(path.exists() for path in PcMetadataStore.files(self.root)))
        with closing(sqlite3.connect(target / DB_NAME)) as database:
            self.assertEqual([("ok",)], database.execute("PRAGMA integrity_check").fetchall())
            self.assertEqual((os.path.normcase(str(target / "nested" / "renamed.txt")), 25, 50, 0.5),
                             database.execute("SELECT path_norm, lastPosition, totalUnits, progress FROM items WHERE id=?",
                                              (book_id,)).fetchone())
        self.assertIn(source["id"], {entry["id"] for entry in self.index.novel_sources()})
        wait_for(lambda: (target / ".myreader_pc_tasks.json").is_file())
        with patch.dict(os.environ, {"MYREADER_CONFIG_FILE": str(self.config_file)}):
            restarted = start_embedded_server(port=0, enable_beacon=False)
            try:
                self.assertEqual(target, restarted.index.primary_dir)
                self.assertEqual(before, {entry["title"]: entry for entry in restarted.index.catalog_dtos()})
                self.assertEqual(self.index.device_id, restarted.index.device_id)
                self.assertEqual(marks, restarted.index.get_bookmarks(book_id))
            finally:
                restarted.stop()

    def test_storage_relocation_without_migration_leaves_old_files_and_carries_settings(self):
        item = self.upload("untouched.mp4", b"old file")
        self.post("/api/settings", {"fontScale": 1.2})
        self.post("/api/vault/config", {"initialized": True})
        peers = [{"host": "192.168.0.25", "port": 18923, "deviceName": "Phone", "pairedAt": 1}]
        self.index._save_paired_peers(peers)
        previous = {path.relative_to(self.root): path.read_bytes() for path in self.root.rglob("*")
                    if path.is_file() and path not in PcMetadataStore.files(self.root)}
        target = self.base / "new"
        target.mkdir()
        (target / "existing.txt").write_text("new file", encoding="utf-8")
        result = self.post("/api/storage/relocate", {"targetDir": str(target), "migrateFiles": False})
        task = wait_for(lambda: self.task_finished(result["taskId"]))
        self.assertEqual("COMPLETED", task["status"], task)
        self.assertEqual(previous, {path.relative_to(self.root): path.read_bytes()
                                    for path in self.root.rglob("*")
                                    if path.is_file() and path not in PcMetadataStore.files(self.root)})
        with closing(PcMetadataStore(self.root)) as old_store:
            self.assertEqual(1.2, old_store.setting("fontScale"))
            self.assertEqual(item["id"], old_store.path_ids()[os.path.normcase(item["savedPath"])])
        self.assertEqual({"existing"}, set(self.catalog()))
        self.assertEqual(1.2, self.json_request("GET", "/api/settings")["fontScale"])
        self.assertFalse(self.json_request("GET", "/api/vault/config")["initialized"])
        self.assertEqual([target, self.extra], myreader_pc_server.configured_storage_dirs(config_file=self.config_file))
        self.assertEqual("192.168.0.25", self.json_request("GET", "/api/lan/peers")["peers"][0]["host"])
        self.assertEqual(str(target), self.json_request("GET", "/api/library/version")["primaryDir"])

    def test_storage_relocation_validates_paths_and_is_loopback_only(self):
        path = "/api/storage/relocate"
        for target in ("", str(self.root), str(self.root / "nested"), str(self.base),
                       str(self.extra / ".myreader_vault" / "nested"), str(self.extra / ".myreader_thumbs")):
            with self.subTest(target=target):
                self.post(path, {"targetDir": target}, expected=400)
        target = self.base / "new"
        self.post(path, {"targetDir": str(target), "migrateFiles": "false"}, expected=400)
        self.json_request("POST", path, json.dumps({"targetDir": str(target)}), {"Host": "192.168.1.1"}, expected=403)
        self.json_request("POST", "/api/storage/pick-folder", headers={"Sec-Fetch-Site": "cross-site"}, expected=403)
        with patch.object(myreader_pc_server, "_pick_storage_folder", return_value={"ok": True, "path": str(target),
                                                                                   "cancelled": False}):
            self.assertEqual(str(target), self.post("/api/storage/pick-folder")["path"])
        self.assertFalse(target.exists())
        self.assertFalse(self.config_file.exists())

    def test_storage_move_refuses_existing_sqlite_legacy_metadata_or_vault(self):
        item, file, content = self.add_sample()
        target = self.base / "occupied"
        target.mkdir()
        with closing(PcMetadataStore(target)) as other:
            other.set_settings({"fontScale": 1.5})

        route = "/api/storage/relocate"
        move = {"targetDir": str(target), "migrateFiles": True}
        self.post(route, move, expected=409)
        with closing(PcMetadataStore(target)) as other:
            self.assertEqual(1.5, other.setting("fontScale"))
        (target / DB_NAME).unlink()
        with (target / LEGACY_NAME).open("w", encoding="utf-8") as legacy:
            json.dump({"deviceId": "other-library"}, legacy)
        self.post(route, move, expected=409)
        (target / LEGACY_NAME).unlink()
        (target / ".myreader_vault").mkdir()
        self.post(route, move, expected=409)

        self.assertFalse(self.config_file.exists())
        self.assertEqual(content, file.read_bytes())
        self.assertEqual([item], self.json_request("GET", "/api/catalog"))

    def test_storage_migration_rolls_back_on_config_failure_and_stays_readable_while_copying(self):
        item, source, content = self.add_sample()
        target = self.base / "new"
        ready, release = threading.Event(), threading.Event()
        original_copy = self.index._copy_migration_files
        original_json = myreader_pc_server.atomic_json

        def block_copy(*args):
            original_copy(*args)
            ready.set()
            if not release.wait(5):
                raise TimeoutError("Test did not release the migration")

        def fail_config(path, value):
            if path == self.config_file:
                raise OSError("Config write failed")
            original_json(path, value)

        before = self.json_request("GET", "/api/library/version")
        with patch.object(self.index, "_copy_migration_files", side_effect=block_copy), \
                patch.object(myreader_pc_server, "atomic_json", side_effect=fail_config):
            result = self.post("/api/storage/relocate", {"targetDir": str(target)})
            try:
                self.assertTrue(ready.wait(5))
                self.assertEqual(before, self.json_request("GET", "/api/library/version"))
                self.assertEqual([item], self.json_request("GET", "/api/catalog"))
                self.json_request("POST", "/api/upload", b"blocked", {"X-File-Name": "blocked.txt"}, expected=409)
            finally:
                release.set()
            task = wait_for(lambda: self.task_finished(result["taskId"]))
        self.assertEqual(("FAILED", "Config write failed"), (task["status"], task["resultMessage"]))
        self.assertEqual(content, source.read_bytes())
        self.assertEqual([], list(target.iterdir()))
        self.assertFalse(self.config_file.exists())
        self.assertEqual(before, self.json_request("GET", "/api/library/version"))
        retry = self.post("/api/storage/relocate", {"targetDir": str(target)})
        self.assertEqual("COMPLETED", wait_for(lambda: self.task_finished(retry["taskId"]))["status"])

    def test_novel_sources_seed_once_and_restore_deleted_or_disabled_builtins(self):
        source_list = "/api/novel/sources"
        initial = self.json_request("GET", source_list)["sources"]
        self.assertEqual(Counter({0: 4, 2: 2}), Counter(source["sourceType"] for source in initial))
        self.assertTrue(all(source["format"] == "legado" and source["enabled"] and not source["usesJs"]
                            for source in initial))
        self.assertIs(self.index._store.setting("novelSourcesSeeded"), True)
        self.assertEqual(2, self.index._store.setting("novelSourcesSeededVersion"))
        custom_export = {"bookSourceName": "Custom", "bookSourceUrl": "https://example.org", "enabled": False}
        imported = self.post("/api/novel/import-legado", {"jsonText": json.dumps(custom_export)})
        custom, = [source for source in imported["sources"] if source["name"] == "Custom"]
        deleted, disabled = initial[0]["id"], initial[-1]["id"]
        self.json_request("DELETE", f"{source_list}/{deleted}")
        self.post(f"{source_list}/toggle", {"id": disabled, "enabled": False})
        with closing(PcLibraryIndex(self.root, [], "Test PC", config_file=self.config_file)) as reopened:
            sources = {source["id"]: source for source in reopened.novel_sources()}
            self.assertNotIn(deleted, sources)
            self.assertFalse(sources[disabled]["enabled"])

        restored = self.post("/api/novel/restore-builtins")
        self.assertEqual((True, 2), (restored["ok"], restored["restored"]))
        self.assertEqual({source["id"]: source for source in [*initial, custom]},
                         {source["id"]: source for source in restored["sources"]})
        self.assertEqual(restored["sources"], self.json_request("GET", source_list)["sources"])
        self.assertEqual(0, self.post("/api/novel/restore-builtins")["restored"])

        legacy = self.base / "legacy"
        legacy.mkdir()
        meta = legacy / ".myreader_pc_meta.json"
        meta.write_text(json.dumps({"novelSources": [custom], "settings": {"skin": "paper_light"}}), encoding="utf-8")
        with closing(PcLibraryIndex(legacy, [], "Legacy PC", config_file=self.config_file)) as upgraded:
            self.assertEqual([custom, *initial], upgraded.novel_sources())
            self.assertEqual({"skin": "paper_light", "hideCovers": False, "videoSpeed": 1.0}, upgraded.settings())
            self.assertIs(upgraded._store.setting("novelSourcesSeeded"), True)
        self.assertFalse(meta.exists())
        self.assertTrue(meta.with_suffix(".json.bak").is_file())

    def test_v1_novel_source_seed_upgrade_preserves_existing_sources_and_preferences(self):
        current = {source["id"]: source for source in PcWebNovelScraper.default_sources()}
        additions = {"builtin_novel_zongheng", "builtin_novel_sfacg", "builtin_novel_jjwxc", "builtin_comic_mangadex"}
        wiki = dict(current["builtin_novel_wikisource_zh"], enabled=False)
        imported = parse_legado_sources(json.dumps([
            {"bookSourceName": "Imported novel", "bookSourceUrl": "https://example.org", "enabled": False},
            {"bookSourceName": "Imported comic", "bookSourceUrl": "https://example.net", "bookSourceType": 2},
        ]))
        for marker, settings in (("legacy flag", {"novelSourcesSeeded": True}),
                                 ("version number", {"novelSourcesSeededVersion": 1})):
            with self.subTest(marker=marker):
                library = self.base / marker
                library.mkdir()
                meta = library / ".myreader_pc_meta.json"
                existing = [wiki, *imported]
                meta.write_text(json.dumps({"novelSources": existing, "settings": {**settings, "skin": "paper_light"}}),
                                encoding="utf-8")
                with closing(PcLibraryIndex(library, [], "Upgrade PC", config_file=self.config_file)) as upgraded:
                    self.assertEqual({**{source["id"]: source for source in existing},
                                      **{key: current[key] for key in additions}},
                                     {source["id"]: source for source in upgraded.novel_sources()})
                    self.assertEqual({"skin": "paper_light", "hideCovers": False, "videoSpeed": 1.0},
                                     upgraded.settings({"novelSourcesSeededVersion": 1}))
                    self.assertEqual(2, upgraded._store.setting("novelSourcesSeededVersion"))
                    self.assertEqual(2, upgraded.restore_builtin_sources()["restored"])
                    self.assertEqual(set(current) | {source["id"] for source in imported},
                                     {source["id"] for source in upgraded.novel_sources()})
                    upgraded.delete_novel_source("builtin_comic_mangadex")
                with closing(PcLibraryIndex(library, [], "Reopened PC", config_file=self.config_file)) as reopened:
                    self.assertNotIn("builtin_comic_mangadex", {source["id"] for source in reopened.novel_sources()})

    def legado_fixture(self, routes):
        observed = []
        fixture_host = "legado.test"

        class SourceSite(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *_):
                pass

            def do_GET(self):
                body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
                observed.append((self.command, self.path, body, self.headers))
                status, headers, payload = routes.get(self.path, (404, {}, b""))
                self.send_response(status)
                if "Content-Length" not in headers:
                    self.send_header("Content-Length", str(len(payload)))
                for key, value in headers.items():
                    self.send_header(key, value)
                self.end_headers()
                self.wfile.write(payload)

            do_POST = do_GET

        port = self.start_server(SourceSite)
        original = pc_engines._public_addresses

        def addresses(host, target_port):
            if (host, target_port) == (fixture_host, port):
                return socket.getaddrinfo("127.0.0.1", port, type=socket.SOCK_STREAM)
            return original(host, target_port)

        mock = patch.object(pc_engines, "_public_addresses", side_effect=addresses)
        mock.start()
        self.addCleanup(mock.stop)
        return f"http://{fixture_host}:{port}", observed

    def test_legado_gb18030_html_header_meta_and_gzip(self):
        prose = "正文包含四字节汉字𠀀。"
        body = f"<div id='content'><p>{prose}</p></div>"
        declarations = {
            "/gb18030": ("text/html; charset=gb18030", ""),
            "/gbk": ("text/html; charset=GBK", ""),
            "/gb2312": ("text/html", "<meta charset='gb2312'>"),
            "/http-equiv": ("text/html", '<meta http-equiv="Content-Type" content="text/html; charset=gb18030">'),
        }
        routes = {path: (200, {"Content-Type": content_type, "Content-Encoding": "gzip"},
                         gzip.compress((meta + body).encode("gb18030")))
                  for path, (content_type, meta) in declarations.items()}
        base, _ = self.legado_fixture(routes)
        source, = parse_legado_sources(json.dumps({
            "bookSourceName": "Legacy Chinese source", "bookSourceUrl": base,
            "ruleContent": {"content": "#content@html"},
        }))
        for path in declarations:
            with self.subTest(path=path):
                self.assertEqual(prose, PcWebNovelScraper.chapter_payload(base + path, source)["content"])

    def test_discovery_respects_local_proxy_only_for_builtin_https_sites(self):
        from pc_companion import discovery
        site = ("https", "zh.wikisource.org", 443)
        with patch.object(discovery, "getproxies", return_value={"https": "http://127.0.0.1:8000"}), \
             patch.object(discovery, "proxy_bypass", return_value=False):
            self.assertEqual(("127.0.0.1", 8000), discovery._builtin_proxy(site))
            self.assertIsNone(discovery._builtin_proxy(("https", "zh.wikisource.org.example", 443)))
            self.assertIsNone(discovery._builtin_proxy(("https", "zh.wikisource.org", 444)))
            self.assertIsNone(discovery._builtin_proxy(("http", "zh.wikisource.org", 80)))
            with patch.object(discovery, "proxy_bypass", return_value=True):
                self.assertIsNone(discovery._builtin_proxy(site))
            with patch.object(discovery, "getproxies", return_value={"https": "http://outside.example:8000"}):
                self.assertIsNone(discovery._builtin_proxy(site))

    def test_wikisource_classics_search_catalog_text_and_save(self):
        source = {"sourceId": "builtin_novel_wikisource_zh"}
        self.assertEqual("5.5.0-pc", self.json_request("GET", "/api/info")["version"])
        with patch.object(pc_engines, "_public_fetch") as fetch:
            for simplified, traditional, page in (
                ("水浒传", "水滸傳", "水滸傳_(120回本)"), ("红楼梦", "紅樓夢", "紅樓夢"),
                ("三国演义", "三國演義", "三國演義"), ("西游记", "西遊記", "西遊記"),
            ):
                for query in (simplified, traditional):
                    book, = self.post("/api/novel/search", dict(source, query=query))["results"]
                    self.assertEqual("https://zh.wikisource.org/wiki/" + page, unquote(book["bookUrl"]))
            fetch.assert_not_called()
            url = book["bookUrl"]
            catalog = f'''<div class="mw-parser-output"><ul>
                <li><a href="{url}/序">序</a></li>
                <li><a href="{url}/第002回">第二回</a></li>
                <li><a href="/wiki/西遊記/第001回">第一回</a>　靈根育孕源流出</li>
                <li><a href="{url}/第001回#top">重复</a></li>
                <li><a href="/wiki/別書/第003回">别书</a></li>
                <li><a href="https://example.org/wiki/西遊記/第004回">外链</a></li></ul></div>'''
            fetch.return_value = url, catalog.encode(), Message()
            chapters = self.post("/api/novel/chapters", book)["chapters"]
            self.assertEqual(["第一回 靈根育孕源流出", "第二回"], [c["title"] for c in chapters])
            text = '<div class="mw-parser-output"><div id="headerContainer">导航</div><p>正文</p></div>'
            fetch.return_value = chapters[0]["url"], text.encode(), Message()
            payload = self.post("/api/novel/chapter-content", dict(source, chapterUrl=chapters[0]["url"]))
            self.assertEqual("正文", payload["content"])
            self.post("/api/novel/save-book", dict(book, chapters=[dict(chapters[0], **payload)]))
            self.assertIn("正文", (self.root / "西游记.txt").read_text("utf-8"))
            for invalid in (" ", "该章节为官网 VIP 付费章节，请前往官网订阅或选择免费试读章节。"):
                self.post("/api/novel/save-book", {"title": "拒绝", "chapters": [{"content": invalid}]}, expected=400)
            self.assertFalse((self.root / "拒绝.txt").exists())

    def test_builtin_sfacg_text_catalog_and_jjwxc_saved_http_chapter(self):
        sf = {"sourceId": "builtin_novel_sfacg", "bookUrl": "https://book.sfacg.com/Novel/1"}
        page = ('<div class="catalog-list"><ul><li><a href="/cover">封面&amp;彩插&amp;版权信息</a></li>'
                '<li><a href="/start">序章</a></li></ul></div>')
        with patch.object(pc_engines, "_public_fetch", return_value=(sf["bookUrl"], page.encode(), Message())):
            chapter, = self.post("/api/novel/chapters", sf)["chapters"]
            self.assertEqual("序章", chapter["title"])
        url = "http://www.jjwxc.net/onebook.php?novelid=1&chapterid=1"
        text = ('<meta charset="gb18030"><div class="novelbody">菜单'
                '<div id="paragraph_comment_content">第一段<br>第二段</div></div>')
        secure = url.replace("http:", "https:")
        with patch.object(pc_engines, "_public_fetch", return_value=(secure, text.encode("gb18030"), Message())) as fetch:
            payload = self.post("/api/novel/chapter-content", {"sourceId": "builtin_novel_jjwxc", "chapterUrl": url})
            self.assertEqual(secure, fetch.call_args.args[0])
            self.assertEqual("第一段\n第二段", payload["content"])

    def test_wikisource_throttle_and_retry_hint(self):
        from pc_companion.discovery import _WikiThrottle, WebRateLimited
        throttle = _WikiThrottle()
        throttle.wait(time.monotonic() + 8)
        with self.assertRaises(WebRateLimited):
            throttle.wait(time.monotonic() + 0.1)
        with self.assertRaisesRegex(WebRateLimited, "429"):
            throttle.pause("120")
        with self.assertRaisesRegex(WebRateLimited, "秒后重试"):
            throttle.wait(time.monotonic() + 8)
        with patch.object(pc_engines, "_public_fetch", side_effect=WebRateLimited("请稍后重试")):
            error = self.post("/api/novel/search", {"sourceId": "builtin_novel_wikisource_zh",
                                                    "query": "普通检索"}, expected=429)
            self.assertIn("稍后重试", error["error"])

    def test_pepper_series_full_catalog_episode_proxy_and_cbz(self):
        source = {"sourceId": "builtin_comic_peppercarrot_cn"}
        base = "https://www.peppercarrot.com"
        catalog = base + "/cn/webcomics/peppercarrot.html"
        first = base + "/cn/webcomic/ep01_Test.html"
        image = base + "/page.png"
        figures = "".join(f'<figure class="thumbnail translated"><a href="/cn/webcomic/ep{i:02}_Test.html">'
                          f'<img src="/cover{i}.jpg"></a><figcaption><a>第{i}集</a></figcaption></figure>'
                          for i in range(39, 0, -1))
        page = '<img src="/logo.png"><div class="webcomic-page"><img data-src="//www.peppercarrot.com/page.png"></div>'
        routes = {catalog: figures.encode(), first: page.encode(), image: png_image(2, 3)}

        def fetch(url, *_args, **kwargs):
            if url == image:
                self.assertEqual(first, kwargs["headers"]["referer"])
            return url, routes[url], Message()

        with patch.object(pc_engines, "_public_fetch", side_effect=fetch) as requests:
            self.assertEqual([], self.post("/api/novel/search", dict(source, query="无关作品"))["results"])
            book, = self.post("/api/novel/search", dict(source, query="小辣椒与胡萝卜"))["results"]
            self.assertEqual(catalog, book["bookUrl"])
            chapters = self.post("/api/novel/chapters", book)["chapters"]
            self.assertEqual([f"第{i}集" for i in range(1, 40)], [c["title"] for c in chapters])
            self.assertEqual(1, requests.call_count)
            episode, = self.post("/api/novel/search", dict(source, query="第1集"))["results"]
            self.assertEqual(first, self.post("/api/novel/chapters", episode)["chapters"][0]["url"])
            payload = self.post("/api/novel/chapter-content", dict(source, chapterUrl=chapters[0]["url"]))
            self.assertEqual([image], payload["images"])
            query = urlencode(dict(source, url=image, referer=payload["referer"]))
            self.assertEqual(routes[image], self.request("GET", "/api/novel/image-proxy?" + query)[2])
            task = self.post("/api/novel/save-comic", dict(book, chapters=chapters[:1]))["taskId"]
            self.assertEqual("COMPLETED", wait_for(lambda: self.task_finished(task))["status"])
            path = self.root / "漫画订阅" / "小辣椒与胡萝卜.cbz"
            self.assertEqual(routes[image], ComicArchiveParser.read_page(path, 0)[0])
            routes[first] = b'<img src="/logo.png">'
            self.post("/api/novel/chapter-content", dict(source, chapterUrl=first), expected=400)

    def test_legado_static_catalog_self_and_single_episode_fallback(self):
        items = [
            f'<li><a href="/item-{i}">Episode {i}</a><p>{"Hidden needle" if i == 240 else ""}</p></li>'
            for i in range(245)
        ]
        items.extend(f'<li><a href="/match-{i}">Needle {i}</a></li>' for i in range(45))
        routes = {
            "/archive": (200, {"Content-Type": "text/html; charset=utf-8"}, "".join(items).encode()),
            "/empty-toc": (200, {"Content-Type": "text/html"}, b"<article>Single episode</article>"),
            "/prose": (200, {"Content-Type": "text/html"}, b'<div class="mw-parser-output"><p>First'
                       b'<span class="mw-editsection">[edit]</span></p><div class="navbox"><div>Menu</div>'
                       b'Navigation</div><p>Second</p><div class="toc">Contents</div>'
                       b'<div class="noprint">Controls</div><script>noise()</script><style>noise{}</style></div>'),
        }
        base, observed = self.legado_fixture(routes)
        rules = {"bookList": "li", "name": "a@text", "bookUrl": "a@href", "intro": "p@text"}
        entry = {"bookSourceName": "Catalog", "bookSourceUrl": base, "bookSourceType": 2, "searchUrl": "/archive",
                 "ruleSearch": rules, "ruleToc": {"chapterList": "sELF", "chapterName": "Full episode", "chapterUrl": ""}}
        comic, = parse_legado_sources(json.dumps(entry))
        matches = PcWebNovelScraper.search("nEeDlE", [comic])
        self.assertEqual(40, len(matches))
        self.assertEqual([base + "/item-240", base + "/match-0"], [hit["bookUrl"] for hit in matches[:2]])
        self.assertEqual([f"Episode {i}" for i in range(30)],
                         [hit["title"] for hit in PcWebNovelScraper.search("absent", [comic])])
        episode = matches[0]["bookUrl"]
        self.assertEqual([{"title": "Full episode", "url": episode}], PcWebNovelScraper.chapters(episode, comic))
        self.assertEqual(["/archive", "/archive"], [row[1] for row in observed])
        self.assertEqual([{"title": "本话全彩漫画", "url": episode}],
                         PcWebNovelScraper.chapters(episode, dict(comic, ruleToc={"chapterList": "self"})))
        novel = dict(comic, bookSourceType=0, ruleToc={"chapterList": "self"},
                     ruleContent={"content": "div.mw-parser-output@html"})
        self.assertEqual([{"title": "全文直读", "url": episode}], PcWebNovelScraper.chapters(episode, novel))
        single = base + "/empty-toc"
        self.assertEqual([{"title": "正文 / 本话直读", "url": single}],
                         PcWebNovelScraper.chapters(single, dict(comic, ruleToc={})))
        self.assertEqual("First\n\nSecond", PcWebNovelScraper.chapter_payload(base + "/prose", novel)["content"])

        routes["/archive?q=select+me"] = routes["/archive"]
        templated = dict(comic, searchUrl="/archive?q={key}")
        self.assertEqual("Episode 0", PcWebNovelScraper.search("select me", [templated])[0]["title"])
        self.assertEqual("/archive?q=select+me", observed[-1][1])

    def test_legado_import_post_jsonpath_catalog_and_css_rules(self):
        def document(body, mime="application/json", encoding="utf-8"):
            encoded = body if isinstance(body, str) else json.dumps(body, ensure_ascii=False)
            return 200, {"Content-Type": mime}, encoded.encode(encoding)

        routes = {
            "/post?page=1": document({"data": {"list": [{"title": "故事", "author": "作者",
                "href": "/book", "cover": "cover.png", "intro": "<p>简介</p>"}]}}, encoding="gbk"),
            "/book": document({"catalog": "/toc", "cover": "/book.png", "description": "新版简介"}),
            "/toc": document({"data": {"chapters": [{"name": "第一章", "url": "/text"}]}}),
            "/text": document({"data": {"content": "<p>正文 123</p><p>广告结束</p>"}}),
            "/css?q=The+Book": document(
                '<main><div class="group"><div class="entry"><a href="/css-book">Prefix The Book</a>'
                '<img data-original="art.png"><p class="author">Lin</p><p class="label">Work</p></div>'
                '</div><div class="group"><div class="entry"><a href="/wrong">Wrong</a></div></div></main>',
                "text/html"),
            "/css-book": document('<div id="chapters"><ul><li><a href="/part-1">Part 1</a></li>'
                                  '<li><a href="/part-2">Part 2</a></li></ul></div>', "text/html"),
        }
        base, observed = self.legado_fixture(routes)
        novel = {"bookSourceName": "JSON", "bookSourceUrl": base, "bookSourceType": 0,
                 "header": {"X-Source": "test"},
                 "searchUrl": '/post?page={{ page }},{"method":"POST","body":"q={{key}}&p={{page}}",'
                              '"charset":"gbk","headers":{"X-Request":"post"}}',
                 "ruleSearch": {"bookList": "$.data.list[*]", "name": "$.title", "bookUrl": "$.href",
                                "author": "$.author", "coverUrl": "$.cover", "intro": "$.intro"},
                 "ruleBookInfo": {"tocUrl": "$.catalog", "coverUrl": "$.cover", "intro": "$.description"},
                 "ruleToc": {"chapterList": "$.data.chapters[*]", "chapterName": "$.name", "chapterUrl": "$.url"},
                 "ruleContent": {"content": r"$.data.content##(\d+)##[$1]", "replaceRegex": "广告结束##"}}
        html_source = {"bookSourceName": "HTML", "bookSourceUrl": base, "bookSourceType": 2,
                       "searchUrl": "/css?q={query}",
                       "ruleSearch": {"bookList": "class.group.0@div.entry",
                                      "name": "tag.a@text##^Prefix\\s+##", "bookUrl": "tag.a@href",
                                      "coverUrl": "img@src||img@data-original",
                                      "author": "p.author@text", "intro": ".label@text&&.author@text"},
                       "ruleToc": {"chapterList": "-#chapters > ul > li@tag.a",
                                   "chapterName": "text", "chapterUrl": "href"}}
        routes["/sources.json"] = document([novel, html_source])
        imported = self.post("/api/novel/import-legado", {"url": base + "/sources.json"})
        self.assertEqual((2, 1, 1, 0), tuple(imported[key] for key in
                         ("imported", "novelCount", "comicCount", "jsScriptedCount")))
        sources = {source["name"]: source for source in imported["sources"]}
        novel_id, comic_id = sources["JSON"]["id"], sources["HTML"]["id"]
        novel_hit, = self.post("/api/novel/search", {"query": "故事", "sourceType": 0, "sourceId": novel_id})["results"]
        self.assertEqual(("故事", "作者", base + "/cover.png", "简介", 0, "JSON"),
                         tuple(novel_hit[key] for key in ("title", "author", "coverUrl", "intro", "sourceType", "sourceName")))
        method, path, payload, headers = next(item for item in observed if item[0] == "POST")
        self.assertEqual(("POST", "/post?page=1", f"q={quote_plus('故事', encoding='gbk')}&p=1".encode(),
                          "test", "post"), (method, path, payload, headers["X-Source"], headers["X-Request"]))
        details = self.post("/api/novel/chapters", {"bookUrl": novel_hit["url"], "sourceId": novel_id})
        self.assertEqual((base + "/book.png", "新版简介"), (details["coverUrl"], details["intro"]))
        chapter, = details["chapters"]
        self.assertEqual({"title": "第一章", "url": base + "/text"}, chapter)
        response = self.post("/api/novel/chapter-content", {"chapterUrl": chapter["url"], "sourceId": novel_id})
        self.assertEqual({"content": "正文 [123]", "images": [], "referer": base + "/text", "sourceType": 0}, response)
        comic_hit, = self.post("/api/novel/search", {"query": "The Book", "sourceType": 2, "sourceId": comic_id})["results"]
        self.assertEqual(("The Book", "Lin", base + "/art.png", 2, comic_id),
                         tuple(comic_hit[key] for key in ("title", "author", "coverUrl", "sourceType", "sourceId")))
        self.assertIn("Work", comic_hit["intro"])
        self.assertIn("Lin", comic_hit["intro"])
        chapters = self.post("/api/novel/chapters", {"bookUrl": comic_hit["url"], "sourceId": comic_id})["chapters"]
        self.assertEqual(["Part 2", "Part 1"], [chapter["title"] for chapter in chapters])
        self.assertFalse(self.post("/api/novel/sources/toggle", {"id": comic_id, "enabled": False})["enabled"])
        self.assertEqual([], self.post("/api/novel/search", {"query": "The Book", "sourceId": comic_id})["results"])
        reimport = self.post("/api/novel/import-legado", {"jsonText": json.dumps(html_source)})
        self.assertEqual(0, reimport["imported"])
        self.assertFalse(next(source["enabled"] for source in reimport["sources"] if source["id"] == comic_id))
        cleared = self.post("/api/novel/sources/clear", {"sourceType": 2})
        self.assertEqual(3, cleared["clearedCount"])
        self.assertIn(novel_id, [source["id"] for source in cleared["sources"]])
        self.post("/api/novel/sources/clear", {"sourceType": True}, expected=400)

    def test_legado_comic_proxy_background_cbz_and_rollback(self):
        first, second, third = (png_image(width, 2) for width in (2, 3, 4))
        routes = {
            "/chapter-1": (200, {"Content-Type": "text/html"}, b'<main id="pages"><img data-src="/page-2">'
                           b'<img data-original="/page-10"><img src="data:image/png,none"></main>'),
            "/chapter-2": (200, {"Content-Type": "application/json"}, b'{"images":["/page-1"]}'),
            "/bad-chapter": (200, {"Content-Type": "application/json"}, b'{"images":["/text"]}'),
            "/page-2": (200, {"Content-Type": "image/png"}, first),
            "/page-10": (200, {"Content-Type": "image/png"}, second),
            "/page-1": (200, {"Content-Type": "image/png"}, third),
            "/text": (200, {"Content-Type": "text/html"}, b"<p>not an image</p>"),
            "/large": (200, {"Content-Type": "image/png", "Content-Length": str(16 * 1024 * 1024)}, b""),
            "/redirect": (302, {"Location": "http://127.0.0.1/secret"}, b""),
        }
        base, observed = self.legado_fixture(routes)
        comic = {"bookSourceName": "Pages", "bookSourceUrl": base, "bookSourceType": 2,
                 "header": {"User-Agent": "Legado image fixture"},
                 "ruleContent": {"content": "$.images[*]||img@src||img@data-original||img@data-src"}}
        result = self.post("/api/novel/import-legado", {"jsonText": json.dumps(comic)})
        source_id = next(source["id"] for source in result["sources"] if source["name"] == "Pages")
        parts = [{"title": "Chapter 2", "url": base + "/chapter-1"}, {"title": "Chapter 10", "url": base + "/chapter-2"}]
        info = self.post("/api/novel/chapter-content", {"sourceId": source_id, "chapterUrl": parts[1]["url"]})
        self.assertEqual(([base + "/page-1"], parts[1]["url"], 2), (info["images"], info["referer"], info["sourceType"]))
        # Apply attribute alternatives per image to keep DOM order on mixed lazy-loading pages.
        html_comic = dict(comic, bookSourceName="Mixed page attrs", ruleContent={
            "content": "#pages@img@src||#pages@img@data-original||#pages@img@data-src"})
        imported = self.post("/api/novel/import-legado", {"jsonText": json.dumps(html_comic)})
        html_id = next(source["id"] for source in imported["sources"] if source["name"] == html_comic["bookSourceName"])
        info = self.post("/api/novel/chapter-content", {"sourceId": html_id, "chapterUrl": parts[0]["url"]})
        self.assertEqual([base + "/page-2", base + "/page-10"], info["images"])

        def proxy(url):
            return "/api/novel/image-proxy?" + urlencode({"url": url, "referer": parts[0]["url"], "sourceId": html_id})

        status, headers, payload = self.request("GET", proxy(base + "/page-2"))
        self.assertEqual((200, "image/png", first), (status, headers["Content-Type"], payload))
        self.assertEqual((200, b""), self.request("HEAD", proxy(base + "/page-2"))[::2])
        self.assertEqual(400, self.request("GET", proxy(base + "/text"))[0])
        self.assertEqual(413, self.request("GET", proxy(base + "/large"))[0])
        self.assertEqual(403, self.request("GET", proxy(base + "/redirect"))[0])
        for address in ("127.0.0.1", "10.0.0.1", "169.254.169.254", "[::1]", "[::ffff:127.0.0.1]", "198.18.0.1"):
            self.assertEqual(403, self.request("GET", proxy(f"http://{address}/image"))[0], address)
        getaddrinfo = socket.getaddrinfo

        def mixed_addresses(host, *args, **kwargs):
            if host == "mixed.test":
                return [(socket.AF_INET, socket.SOCK_STREAM, 6, "", (address, 80))
                        for address in ("93.184.215.14", "192.168.0.1")]
            return getaddrinfo(host, *args, **kwargs)

        with patch.object(socket, "getaddrinfo", side_effect=mixed_addresses):
            self.assertEqual(403, self.request("GET", proxy("http://mixed.test/image"))[0])
        params = {"sourceId": html_id, "title": "Sample comic", "chapters": parts}
        task_id = self.post("/api/novel/save-comic", params)["taskId"]
        task = wait_for(lambda: self.task_finished(task_id))
        self.assertEqual(("COMIC_DOWNLOAD", "COMPLETED"), (task["kind"], task["status"]), task)
        path = self.root / "漫画订阅" / "Sample comic.cbz"
        self.assertEqual(3, ComicArchiveParser.list_pages(path)["pageCount"])
        self.assertEqual([first, second, third], [ComicArchiveParser.read_page(path, i)[0] for i in range(3)])
        self.assertEqual(task["resultId"], self.catalog()["Sample comic"]["id"])
        self.assertEqual(3, self.json_request("GET", f"/api/reader/comic/{task['resultId']}")["pageCount"])
        for _, path_name, _, sent_headers in observed:
            if path_name == "/page-2":
                self.assertEqual(parts[0]["url"], sent_headers["Referer"])
                self.assertEqual("Legado image fixture", sent_headers["User-Agent"])
        failed = self.post("/api/novel/save-comic", dict(params, title="Invalid",
            chapters=[parts[0], {"title": "Broken", "url": base + "/bad-chapter"}]))["taskId"]
        self.assertEqual("FAILED", wait_for(lambda: self.task_finished(failed))["status"])
        self.assertFalse((path.parent / "Invalid.cbz").exists())
        self.assertEqual([], list(self.root.glob(".upload-*.part")))

    def test_static_index_mime_head_and_path_checks(self):
        self.static.mkdir()
        document = b"<!doctype html><title>test static</title>"
        (self.static / "index.html").write_bytes(document)
        self.assertEqual(document, self.request("GET", "/")[2])
        for extension, mime in (("html", "text/html"), ("css", "text/css"), ("js", "text/javascript"),
                                ("svg", "image/svg+xml"), ("png", "image/png"), ("woff2", "font/woff2")):
            (self.static / f"fixture.{extension}").write_bytes(b"asset")
            url = f"/static/fixture.{extension}"
            status, headers, content = self.request("GET", url)
            self.assertEqual((200, b"asset"), (status, content))
            self.assertTrue(headers["Content-Type"].startswith(mime))
            self.assertEqual((200, b""), self.request("HEAD", url)[::2])
        outside = self.base / "sibling.js"
        outside.write_bytes(b"secret")
        for bad_path in ("%2e%2e/sibling.js", "..%5csibling.js", "/sibling.js"):
            self.assertEqual(404, self.request("GET", "/static/" + bad_path)[0])
        linked = self.static / "linked"
        try:
            if os.name == "nt":
                from _winapi import CreateJunction

                CreateJunction(str(self.base), str(linked))
            else:
                linked.symlink_to(self.base, target_is_directory=True)
        except OSError:
            return
        try:
            self.assertEqual(404, self.request("GET", "/static/linked/sibling.js")[0])
        finally:
            linked.rmdir() if os.name == "nt" else linked.unlink()

    def test_rename_folders_bookmarks_reveal_and_settings_survive_reload(self):
        video, path, content = self.add_sample()
        item_id = video["id"]
        bookmarks = f"/api/bookmarks/{item_id}"
        saved = self.post(bookmarks, {"label": "A scene", "position": 3, "excerpt": "Opening"})
        self.assertEqual("Opening", saved["excerpt"])
        self.assertTrue(saved["id"])
        self.assertEqual([saved], self.json_request("GET", bookmarks))
        self.post("/api/library/folders", {"name": "Series"})
        self.post("/api/library/folders", {"name": "Empty folder"})
        self.assertEqual("Series", self.post(f"/api/library/folder/{item_id}", {"folderTag": "Series"})["folderTag"])
        rename = f"/api/library/rename/{item_id}"
        self.post(rename, {"title": r"..\outside"}, expected=400)
        other = self.root / "exists.mp4"
        other.write_bytes(b"untouched")
        self.post(rename, {"title": "exists"}, expected=409)
        moved = self.post(rename, {"title": "Renamed.mp4"})
        self.assertEqual((item_id, "Renamed"), (moved["id"], moved["title"]))
        new_path = self.root / "Renamed.mp4"
        self.assertFalse(path.exists())
        self.assertEqual(content, new_path.read_bytes())
        self.assertEqual(str(new_path), self.post(f"/api/library/reveal/{item_id}")["path"])
        with patch("myreader_pc_server.reveal_file", return_value=True) as reveal:
            self.assertTrue(self.post(f"/api/library/reveal/{item_id}", {"open": True})["opened"])
            reveal.assert_called_once_with(new_path)
        path.write_bytes(b"new file at old path")
        self.assertEqual(3, self.post("/api/library/rescan")["count"])
        self.assertNotEqual(item_id, self.catalog()["sample"]["id"])
        self.post("/api/settings", {"skin": "night", "video": {"rate": 1.25}})
        self.post("/api/settings", {"skin": "paper"})
        settings = {"skin": "paper", "video": {"rate": 1.25}, "hideCovers": False, "videoSpeed": 1.0}
        self.assertEqual(settings, self.json_request("GET", "/api/settings"))
        reloaded = PcLibraryIndex(self.root, [self.extra], "Test PC")
        self.addCleanup(reloaded.close)
        self.assertEqual(settings, reloaded.settings())
        self.assertIn("Empty folder", self.json_request("GET", "/api/library/folders")["folders"])
        self.assertEqual([saved], reloaded.get_bookmarks(item_id))
        self.assertEqual(new_path, reloaded.item_path(item_id))
        self.json_request("DELETE", f"{bookmarks}/{saved['id']}")
        self.assertEqual([], self.json_request("GET", bookmarks))
        self.assertEqual(0, self.catalog()["Renamed"]["bookmarkCount"])
        self.assertEqual(404, self.request("DELETE", f"{bookmarks}/{saved['id']}")[0])

    def test_text_pptx_docx_image_and_pdf_reader_routes(self):
        (self.root / "Book.txt").write_text("Chapter 1 Opening\nA needle\nChapter 2 Ending\nAnother needle", encoding="utf-8")
        write_epub(self.root / "EPUB.epub")
        write_pptx(self.root / "Slides.pptx")
        word = write_docx(self.root / "Document.docx")
        (self.root / "Image.jpg").write_bytes(JPEG)
        self.index.rescan()
        items = self.catalog()

        def route(kind, title, suffix=""):
            return f"/api/reader/{kind}/{items[title]['id']}{suffix}"

        toc = self.json_request("GET", route("text", "Book", "/chapters?charset=auto"))
        self.assertEqual("utf-8", toc["detectedCharset"])
        self.assertEqual(["Chapter 1 Opening", "Chapter 2 Ending"], [c["title"] for c in toc["chapters"]])
        self.assertEqual("Another needle", self.json_request("GET", route("text", "Book", "/chapter/1"))["content"])
        self.assertEqual([0, 1], [hit["chapterIndex"] for hit in
                                  self.json_request("GET", route("text", "Book", "/search?q=needle"))["matches"]])
        self.assertEqual(404, self.request("GET", route("text", "Book", "/chapter/20"))[0])
        self.assertEqual(415, self.request("GET", route("text", "Document", "/chapters"))[0])
        self.assertEqual("NCX Two", self.json_request("GET", route("text", "EPUB", "/chapter/1"))["title"])
        ppt = self.json_request("GET", route("pptx", "Slides"))
        self.assertEqual("Speaker notes", ppt["slides"][0]["speakerNotes"])
        name, = ppt["slides"][0]["images"]
        status, headers, data = self.request("GET", route("pptx", "Slides", "/media/" + quote(name, safe="")))
        self.assertEqual((200, "image/jpeg", JPEG), (status, headers["Content-Type"], data))
        self.assertEqual(400, self.request("GET", route("pptx", "Slides", "/media/%2e%2e%2fprivate.jpg"))[0])
        self.assertEqual(3, len(self.json_request("GET", route("docx", "Document"))["paragraphs"]))
        self.post(route("docx", "Document"), {"paragraphs": ["Changed"]})
        self.assertEqual("Changed", DocxParser.parse(word)["paragraphs"][0]["text"])
        self.assertEqual(36, self.json_request("GET", route("image", "Image", "/exif"))["width"])
        requested = {"itemIds": [items["Image"]["id"]] * 2, "outputTitle": "PDF album.pdf", "jpegQuality": 80}
        task = self.post("/api/tools/images-to-pdf", requested)["taskId"]
        finished = wait_for(lambda: self.task_finished(task))
        self.assertEqual("COMPLETED", finished["status"], finished)
        pdf_id = finished["resultId"]
        self.assertEqual(2, self.json_request("GET", f"/api/reader/pdf/{pdf_id}/info")["pageCount"])
        self.assertEqual("PDF album", self.catalog()["PDF album"]["title"])
        task = self.post("/api/tools/pdf-compress", {"itemId": pdf_id, "preset": "grayscale_doc",
                                                     "maxDim": 12, "jpegQuality": 50,
                                                     "replaceOriginal": True})["taskId"]
        finished = wait_for(lambda: self.task_finished(task))
        self.assertEqual(("COMPLETED", pdf_id), (finished["status"], finished["resultId"]), finished)
        self.assertEqual(2, self.json_request("GET", f"/api/reader/pdf/{pdf_id}/info")["pageCount"])
        self.assertEqual(2, self.post("/api/tasks/clear")["clearedCount"])
        self.assertEqual([], self.json_request("GET", "/api/tasks")["tasks"])

    def test_task_cancel_endpoint_keeps_active_entry_until_runner_exits(self):
        started, finish = threading.Event(), threading.Event()
        self.addCleanup(finish.set)

        def runner(reporter):
            started.set()
            finish.wait(2)
            reporter.check_cancelled()

        task_id = self.index.tasks.enqueue("TEST", "Slow", "", runner)
        self.assertTrue(started.wait(2))
        self.post(f"/api/tasks/{task_id}/cancel")
        self.assertEqual(0, self.post("/api/tasks/clear")["clearedCount"])
        finish.set()
        self.assertEqual("CANCELLED", wait_for(lambda: self.task_finished(task_id))["status"])
        self.post(f"/api/tasks/{task_id}/cancel", expected=404)
        self.assertEqual(1, self.post("/api/tasks/clear")["clearedCount"])

    def test_vault_config_opaque_upload_decoy_thumbnail_range_head_and_delete(self):
        self.assertFalse(self.json_request("GET", "/api/vault/config")["configured"])
        config = {"initialized": True, "hasDecoy": True, "saltB64": "YWJj", "verifierB64": "ZGVm",
                  "decoySaltB64": "aGk=", "decoyVerifierB64": "eXo="}
        self.post("/api/vault/config", config)
        self.post("/api/vault/config", {"pin": "1234"}, expected=400)
        self.assertEqual(dict(config, configured=True), self.json_request("GET", "/api/vault/config"))
        self.assertEqual(403, self.request("POST", "/api/vault/config", b"{}", {"Origin": "https://another.invalid"})[0])
        data = b"MRV1" + os.urandom(140000)
        headers = {"X-File-Name": quote("写真 + a.jpg"), "X-Title": quote("写真 + a"),
                   "X-Media-Type": "IMAGE", "X-Original-Size": "120000", "X-Is-Decoy": "0"}
        real = self.json_request("POST", "/api/vault/upload", data, headers)
        decoy = self.json_request("POST", "/api/vault/upload", b"MRV1 decoy", dict(headers, **{"X-Is-Decoy": "1"}))
        self.assertEqual("写真 + a", real["title"])
        self.assertEqual(120000, real["fileSizeBytes"])
        self.assertEqual([real["id"]], [item["id"] for item in self.json_request("GET", "/api/vault/items?decoy=0")["items"]])
        self.assertEqual([decoy["id"]], [item["id"] for item in self.json_request("GET", "/api/vault/items?decoy=1")["items"]])
        self.assertEqual([], self.json_request("GET", "/api/catalog"))
        blob = f"/api/vault/blob/{real['id']}"
        status, resp, payload = self.request("GET", blob, headers={"Range": "bytes=65532-65545"})
        self.assertEqual(206, status)
        self.assertEqual(f"bytes 65532-65545/{len(data)}", resp["Content-Range"])
        self.assertEqual(data[65532:65546], payload)
        self.assertEqual("application/octet-stream", resp["Content-Type"])
        self.assertEqual("no-store", resp["Cache-Control"])
        status, resp, payload = self.request("HEAD", blob, headers={"Range": "bytes=-51"})
        self.assertEqual((206, "51", b""), (status, resp["Content-Length"], payload))
        self.assertEqual(416, self.request("GET", blob, headers={"Range": f"bytes={len(data)}-"})[0])
        thumb = f"/api/vault/thumb/{real['id']}"
        self.assertEqual(404, self.request("GET", thumb)[0])
        self.json_request("POST", thumb, b"encrypted preview")
        self.assertEqual(b"encrypted preview", self.request("GET", thumb)[2])
        reloaded = PcLibraryIndex(self.root, [], "Restarted PC")
        self.addCleanup(reloaded.close)
        self.assertTrue(reloaded.vault.items(False)[0]["hasThumb"])
        self.assertTrue(reloaded.vault.config()["initialized"])
        self.assertEqual(2, len(list(self.index.vault.directory.glob("*.blob"))))
        self.json_request("DELETE", f"/api/vault/item/{real['id']}")
        self.assertEqual(404, self.request("GET", blob)[0])
        self.assertEqual(404, self.request("GET", thumb)[0])
        self.assertEqual([], self.json_request("GET", "/api/vault/items")["items"])
        self.assertEqual(1, len(list(self.index.vault.directory.glob("*.blob"))))

    def test_storage_reports_and_never_traverses_vault_or_dot_directories_for_library(self):
        vault = self.root / ".myreader_vault"
        vault.mkdir()
        (vault / "opaque.tmp").write_bytes(b"cipher")
        (vault / "private.pdf").write_bytes(b"hidden")
        private = self.root / ".hidden"
        private.mkdir()
        (private / "hidden.txt").write_bytes(b"hidden")
        (self.root / "one.pdf").write_bytes(b"same")
        (self.extra / "two.pdf").write_bytes(b"size")
        (self.root / ".upload-abandoned").write_bytes(b"staging")
        self.index.rescan()
        self.assertEqual({"one", "two"}, set(self.catalog()))
        report = self.json_request("GET", "/api/storage/analyze")
        self.assertEqual(7, len(report["buckets"]))
        self.assertEqual(7, report["reclaimableBytes"])
        self.assertEqual(2, report["duplicates"][0]["count"])
        self.assertEqual(12, next(bucket["bytes"] for bucket in report["buckets"] if bucket["key"] == "VAULT"))
        self.assertEqual({"deletedCount": 1, "freedBytes": 7}, self.post("/api/storage/clean-cache"))
        self.assertTrue((vault / "opaque.tmp").exists())
        self.assertEqual(0, self.json_request("GET", "/api/storage/analyze")["reclaimableBytes"])

    def test_novel_source_crud_multi_source_search_chapters_and_save(self):
        class DemoSite(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_GET(self):
                if self.path.startswith("/search?"):
                    body = '<a href="/book">The &amp; Book</a><a href="https://example.invalid/book">external</a>'
                elif self.path == "/book":
                    body = '<ul><li><a href="/chapter">The beginning</a></li></ul>'
                elif self.path == "/chapter":
                    body = '<article><p>Chapter text.</p><script>remove()</script><p>Second paragraph.</p></article>'
                else:
                    self.send_error(404)
                    return
                payload = body.encode()
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)

        port = self.start_server(DemoSite)
        base = f"http://127.0.0.1:{port}"
        original_addresses = pc_engines._public_addresses

        def allow_demo_site(host, target_port):
            if host == "127.0.0.1" and target_port == port:
                return socket.getaddrinfo("127.0.0.1", port, type=socket.SOCK_STREAM)
            return original_addresses(host, target_port)

        with patch.object(pc_engines, "_public_addresses", side_effect=allow_demo_site):
            sources = self.json_request("GET", "/api/novel/sources")["sources"]
            for source in sources:
                self.post("/api/novel/sources/toggle", {"id": source["id"], "enabled": False})
            template = base + "/search?q={query}"
            custom = self.post("/api/novel/sources", {
                "name": "Demo", "searchUrlTemplate": template,
                "resultPattern": r'<a href="(?P<url>[^"]+)">(?P<title>.*?)</a>',
                "chapterPattern": r'<li><a href="(?P<url>[^"]+)">(?P<title>.*?)</a>',
                "contentPattern": r"<article>(?P<content>.*?)</article>",
            })
            second = self.post("/api/novel/sources", {"name": "Other", "searchUrlTemplate": template})
            results = self.post("/api/novel/search", {"query": "The & Book"})["results"]
            self.assertEqual({"Demo", "Other"}, {hit["sourceName"] for hit in results})
            self.assertEqual(["The & Book"] * 2, [hit["title"] for hit in results])
            self.assertEqual(base, custom["baseUrl"])
            self.assertEqual({custom["id"], second["id"]}, {hit["sourceId"] for hit in results})
            chapter, = self.post("/api/novel/chapters", {"bookUrl": base + "/book", "sourceId": custom["id"]})["chapters"]
            content = self.post("/api/novel/chapter-content", {"chapterUrl": chapter["url"], "sourceId": custom["id"]})["content"]
            self.assertEqual("Chapter text.\n\nSecond paragraph.", content)
            self.post("/api/novel/chapter-content", {"chapterUrl": "file:///etc/passwd", "sourceId": custom["id"]}, expected=400)
            saved = self.post("/api/novel/save-book", {"title": "Saved book: Chapter one",
                                                       "chapters": [dict(chapter, content=content)]})
            self.assertEqual("Saved book: Chapter one", saved["title"])
            self.assertTrue((self.root / "Saved book_ Chapter one.txt").exists())
            self.assertEqual(content, self.json_request("GET", f"/api/reader/text/{saved['id']}/chapter/0")["content"])
            self.json_request("DELETE", f"/api/novel/sources/{custom['id']}")
            self.assertNotIn(custom["id"], {s["id"] for s in self.index.novel_sources()})

    def test_lan_handshake_errors_are_actionable_and_redacted(self):
        peer = {"host": "192.168.1.8", "port": 18923}
        errors = [
            (URLError(TimeoutError("private-detail")), 504, "timeout"),
            (URLError(ConnectionRefusedError("private-detail")), 502, "refused"),
            (myreader_pc_server.HTTPError("private-detail", 404, "private-detail", {}, None), 404, "404"),
            (myreader_pc_server.HTTPError("private-detail", 401, "private-detail", {}, None), 401, "pairing_required"),
        ]
        for error, status, hint in errors:
            for path in ("peers/add", "handshake-peer"):
                with self.subTest(path=path, status=status), patch.object(myreader_pc_server, "handshake_peer", side_effect=error) as request:
                    reply = self.post("/api/lan/" + path, peer, expected=status)
                    self.assertIn(hint, reply["error"])
                    self.assertNotIn("private-detail", reply["error"])
                    request.assert_called_once()

    def test_lan_probe_catalog_download_with_bookmarks_and_bidirectional_sync(self):
        remote_root = self.base / "peer"
        remote = PcLibraryIndex(remote_root, [], "Peer PC")
        self.addCleanup(remote.close)
        remote_port = self.start_server(make_handler(remote, 0, static_dir=self.static))
        peer = {"host": "127.0.0.1", "port": remote_port}
        sample = remote_root / "Shared.txt"
        payload = b"Shared content.\n" * 10_000
        sample.write_bytes(payload)
        item, = remote.rescan()
        initial = int(time.time() * 1000) + 10_000
        remote.update_progress(dict(itemId=item["id"], lastOpenedAt=initial, lastPosition=10, totalUnits=20, progress=0.5))
        remote.add_bookmark(item["id"], {"label": "Page 3", "position": 3, "excerpt": "Lines"})
        with allow_loopback_lan():
            self.assertEqual("Peer PC", self.post("/api/lan/peers/add", peer | {"pairingCode": remote.lan.pairing_code})["deviceName"])
            self.assertEqual(1, len(self.json_request("GET", "/api/lan/peers")["peers"]))
            route = f"/api/lan/peer-catalog?host=127.0.0.1&port={remote_port}"
            self.assertEqual(item["id"], self.json_request("GET", route)["items"][0]["id"])
            task_id = self.post("/api/lan/pull", dict(peer, itemId=item["id"]))["taskId"]
            task = wait_for(lambda: self.task_finished(task_id))
            self.assertEqual("COMPLETED", task["status"], task)
            local = self.catalog()["Shared"]
            local_id = task["resultId"]
            self.assertEqual(local_id, local["id"])
            self.assertEqual((0.5, 10, payload), (local["progress"], local["lastPosition"], (self.root / "Shared.txt").read_bytes()))
            self.assertEqual("Page 3", self.json_request("GET", f"/api/bookmarks/{local_id}")[0]["label"])
            self.post("/api/progress", dict(itemId=local_id, lastOpenedAt=initial + 1, lastPosition=12, totalUnits=20, progress=0.6))
            synced = self.post("/api/lan/sync-progress", peer)
            self.assertEqual((1, 0, 1), (synced["pushed"], synced["pulled"], synced["updated"]))
            self.assertEqual(12, remote.catalog_dtos()[0]["lastPosition"])
            remote.update_progress(dict(itemId=item["id"], lastOpenedAt=initial + 2, lastPosition=14,
                                        totalUnits=20, progress=0.7))
            self.assertEqual(1, self.post("/api/lan/sync-progress", peer)["pulled"])
            self.assertEqual(14, self.catalog()["Shared"]["lastPosition"])
            self.post("/api/lan/peers/add", {"host": "127.0.0.1", "port": self.port}, expected=400)

    def test_desktop_launcher_arguments_and_browser_fallback(self):
        url = "http://127.0.0.1:18923/"
        with patch("myreader_pc_server.shutil.which", return_value="edge"), patch("myreader_pc_server.subprocess.Popen") as run:
            self.assertTrue(launch_desktop_window(url))
            self.assertEqual(["edge", f"--app={url}", "--window-size=1380,880"], run.call_args.args[0])
        with patch("myreader_pc_server.shutil.which", return_value=None), patch("myreader_pc_server.webbrowser.open", return_value=True) as web:
            self.assertTrue(launch_desktop_window(url))
            web.assert_called_once_with(url)



class FlagshipApiTests(HttpTests):
    def post_json(self, path, payload, expected=200):
        return self.json_request("POST", path, json.dumps(payload).encode(), {"Content-Type": "application/json"}, expected)

    def library(self):
        return {item["title"]: item for item in self.json_request("GET", "/api/catalog")}

    def test_comics_sort_cache_and_stream_without_extraction(self):
        first = png_image(4, 4)
        archive_path = write_zip(self.root / "Manga.cbz", {
            "vol/page10.jpg": JPEG, "vol/Page2.PNG": first, "vol/page1.gif": b"GIF89a",
            "__MACOSX/cover.jpg": JPEG, "vol/.hidden/cover.jpg": JPEG, ".cover.jpg": JPEG,
            "../escaped.jpg": JPEG, "vol/../../escaped.jpg": JPEG, "/absolute.jpg": JPEG,
            "C:/escaped.jpg": JPEG, "vol\\..\\escaped.jpg": JPEG, "readme.txt": b"not a page",
        })
        with ZipFile(archive_path, "a", compression=ZIP_DEFLATED) as archive:
            symlink = ZipInfo("linked.jpg")
            symlink.create_system = 3
            symlink.external_attr = 0o120777 << 16
            archive.writestr(symlink, b"../escaped.jpg")
            with archive.open("oversize.jpg", "w") as entry:
                megabyte = b"x" * (1024 * 1024)
                for _ in range(40):
                    entry.write(megabyte)
                entry.write(b"x")

        write_zip(self.root / "Comic.zip", {"1.jpg": JPEG})
        write_zip(self.root / "Ordinary.zip", {"report.txt": b"report", "../outside.jpg": JPEG})
        (self.root / "Invalid.cbz").write_bytes(b"not a ZIP file")
        self.index.rescan()
        with patch.object(ZipFile, "extract", side_effect=AssertionError("extract called")), \
                patch.object(ZipFile, "extractall", side_effect=AssertionError("extractall called")):
            items = self.library()
            self.assertEqual({"Manga": "COMIC", "Comic": "COMIC"}, {name: item["mediaType"] for name, item in items.items()})
            route = f"/api/reader/comic/{items['Manga']['id']}"
            expected = {"pageCount": 3, "pages": [
                {"index": 0, "name": "vol/page1.gif"}, {"index": 1, "name": "vol/Page2.PNG"},
                {"index": 2, "name": "vol/page10.jpg"},
            ]}
            self.assertEqual(expected, ComicArchiveParser.list_pages(archive_path))
            with patch.object(pc_engines, "_open_image_zip", side_effect=AssertionError("index cache missed")):
                self.assertEqual(expected, self.json_request("GET", route))
            self.assertEqual((first, "image/png"), ComicArchiveParser.read_page(archive_path, 1))
            files_before = set(self.base.rglob("*"))
            code, headers, data = self.request("GET", route + "/page/1")
            self.assertEqual((200, "image/png", "private, max-age=3600", first),
                             (code, headers["Content-Type"], headers["Cache-Control"], data))
            code, headers, data = self.request("HEAD", route + "/page/2")
            self.assertEqual((200, "image/jpeg", len(JPEG), b""),
                             (code, headers["Content-Type"], int(headers["Content-Length"]), data))
            self.assertEqual(files_before, set(self.base.rglob("*")))
            for page in (-1, 3):
                self.json_request("GET", f"{route}/page/{page}", expected=404)
            self.assertEqual(1, self.json_request("GET", f"/api/reader/comic/{items['Comic']['id']}")["pageCount"])

        write_zip(archive_path, {"updated.jpg": JPEG})
        self.assertEqual({"pageCount": 1, "pages": [{"index": 0, "name": "updated.jpg"}]},
                         self.json_request("GET", route))

    def test_invalid_comic_upload_cannot_replace_a_valid_archive(self):
        original = write_zip(self.base / "original.zip", {"page.jpg": JPEG}).read_bytes()
        invalid = write_zip(self.base / "invalid.zip", {"readme.txt": b"text"}).read_bytes()
        # Make the invalid upload the same length so the server selects the existing file for replacement.
        size = max(len(original), len(invalid))
        invalid, original = invalid.ljust(size, b"\0"), original.ljust(size, b"\0")
        uploaded = self.upload("Book.zip", original)
        error = self.json_request("POST", "/api/upload", invalid,
                                  {"X-File-Name": "Book.zip", "X-Folder-Tag": "Uploads"}, expected=400)
        self.assertIn("no readable image", error["error"])
        self.assertEqual(original, self.request("GET", f"/api/file/{uploaded['id']}")[2])
        self.assertEqual({"Book"}, set(self.library()))
        self.assertEqual(["Book.zip"], [path.name for path in (self.root / "Uploads").iterdir()])

    def make_covers(self, image, jpeg):
        (self.root / "Image.png").write_bytes(image)
        write_zip(self.root / "Comic.cbz", {"page10.jpg": JPEG, "page2.png": image})
        container = '<container><rootfiles><rootfile full-path="OEBPS/book.opf"/></rootfiles></container>'
        cover = '<item id="cover" href="art/cover%20image.png" media-type="image/png"'
        for name, manifest_entry, meta in (
            ("EPUB3", cover + ' properties="foo cover-image"/>', '<meta name="cover" content="decoy"/>'),
            ("EPUB2", cover + '/>', '<meta name="cover" content="cover"/>'),
            ("EPUBFallback", "", ""),
        ):
            entries = {"META-INF/container.xml": container,
                       "OEBPS/book.opf": f'<package><metadata>{meta}</metadata><manifest>{manifest_entry}'
                       '<item id="decoy" href="decoy.jpg"/></manifest></package>',
                       "OEBPS/art/cover image.png": image, "OEBPS/decoy.jpg": JPEG}
            if name == "EPUBFallback":
                entries.update({"OEBPS/images/image10.jpg": JPEG, "OEBPS/images/image2.png": image})
            write_zip(self.root / f"{name}.epub", entries)
        (self.root / "PDF.pdf").write_bytes(
            b"%PDF-1.4\n1 0 obj\n<< /Filter /NotDCTDecode >>\nstream\n" + JPEG + b"\nendstream\nendobj\n"
            b"2 0 obj\n<< /Filter [/DCTDecode] /Length " + str(len(jpeg)).encode() + b" >>\nstream\r\n"
            + jpeg + b"\nendstream\nendobj\n3 0 obj\n<< /Filter /DCTDecode >>\nstream\n" + JPEG
            + b"\nendstream\nendobj\n%%EOF\n"
        )
        (self.root / "NoCover.pdf").write_bytes(b"%PDF-1.4\n% No images\n%%EOF\n")

    def test_thumbnail_raw_disk_cache_invalidation_and_storage_reclaim(self):
        image = png_image(720, 480)
        self.make_covers(image, JPEG)
        (self.root / "Large.png").write_bytes(image.ljust(250 * 1024 + 1, b"\0"))
        self.index.rescan()
        items = self.library()
        cache = self.root / ".myreader_thumbs"
        routes = {name: f"/api/thumb/{item['id']}" for name, item in items.items()}
        with (patch.object(pc_engines, "Image", None),
              patch.object(pc_engines.PcThumbnailManager, "_windows_shell_thumbnail", return_value=None),
              patch.object(pc_engines.PcThumbnailManager, "_windows_pdf_thumbnail", return_value=None)):
            for name in ("Image", "Comic", "EPUB3", "EPUB2", "EPUBFallback", "PDF"):
                with self.subTest(name=name):
                    code, headers, data = self.request("GET", routes[name])
                    mime, expected = ("image/jpeg", JPEG) if name == "PDF" else ("image/png", image)
                    self.assertEqual((200, mime, "private, max-age=86400", expected),
                                     (code, headers["Content-Type"], headers["Cache-Control"], data))
            for name in ("NoCover", "Large"):
                self.json_request("GET", routes[name], expected=404)
            self.json_request("GET", "/api/thumb/unknown", expected=404)

            initial = {entry.name: entry.stat().st_mtime_ns for entry in cache.iterdir()}
            self.assertEqual(6, len(initial))
            self.assertTrue(all(re.fullmatch(r"[a-f0-9]{40}\.jpg", name) for name in initial))
            with patch.object(pc_engines.PcThumbnailManager, "_cover", side_effect=AssertionError("cache missed")):
                code, headers, content = self.request("HEAD", routes["Image"])
                self.assertEqual((200, "image/png", len(image), b""),
                                 (code, headers["Content-Type"], int(headers["Content-Length"]), content))
                self.assertEqual(image, self.request("GET", routes["Image"])[2])
            self.assertEqual(initial, {entry.name: entry.stat().st_mtime_ns for entry in cache.iterdir()})

            replacement = png_image(500, 250, b"\xff\x00\x00")
            (self.root / "Image.png").write_bytes(replacement)
            self.assertEqual(replacement, self.request("GET", routes["Image"])[2])
            self.assertEqual(7, len(list(cache.iterdir())))
            self.assertEqual(set(items), set(self.library()))
            expected_bytes = sum(path.stat().st_size for path in cache.iterdir())
            self.assertEqual(expected_bytes, self.json_request("GET", "/api/storage/analyze")["reclaimableBytes"])
            self.assertEqual({"freedBytes": expected_bytes, "deletedCount": 7}, self.post_json("/api/storage/clean-cache", {}))
            self.assertEqual([], list(cache.iterdir()))
            self.assertEqual(replacement, self.request("GET", routes["Image"])[2])

    def test_pillow_thumbnails_are_scaled_jpegs_when_installed(self):
        if pc_engines.Image is None:
            self.skipTest("Pillow is optional")
        image = png_image(720, 480)
        jpeg = io.BytesIO()
        with pc_engines.Image.open(io.BytesIO(image)) as source:
            source.save(jpeg, "JPEG")
        self.make_covers(image, jpeg.getvalue())
        self.index.rescan()
        items = self.library()
        for name in ("Image", "Comic", "EPUB3", "PDF"):
            with self.subTest(name=name):
                code, headers, data = self.request("GET", f"/api/thumb/{items[name]['id']}")
                self.assertEqual((200, "image/jpeg"), (code, headers["Content-Type"]))
                with pc_engines.Image.open(io.BytesIO(data)) as thumbnail:
                    self.assertEqual(("JPEG", (360, 240)), (thumbnail.format, thumbnail.size))
                    thumbnail.load()

    def test_video_thumbnails_use_shell_then_ffmpeg_and_serve_cached_jpeg(self):
        path = self.root / "Sample.mp4"
        path.write_bytes(b"Synthetic video for the mocked extractors")
        self.index.rescan()
        item = self.library()["Sample"]
        self.assertEqual(("VIDEO", True), (item["mediaType"], item["hasCover"]))
        route = f"/api/thumb/{item['id']}"
        manager = pc_engines.PcThumbnailManager
        with (patch.object(manager, "_windows_shell_thumbnail", return_value=None) as shell,
              patch.object(manager, "_ffmpeg_video_thumbnail", return_value=JPEG) as ffmpeg):
            code, headers, data = self.request("GET", route, headers={"Sec-Fetch-Site": "same-origin"})
            self.assertEqual((200, "image/jpeg"), (code, headers["Content-Type"]))
            self.assertTrue(data.startswith(b"\xff\xd8\xff"))
            shell.assert_called_once_with(path)
            ffmpeg.assert_called_once_with(path)
        code, _, _ = self.request("GET", route, headers={"Host": "192.168.1.8", "User-Agent": "MyReader Android"})
        self.assertEqual(401, code)
        paired = self.json_request(
            "POST",
            "/api/handshake",
            json.dumps({
                "deviceId": "thumb-phone",
                "deviceName": "Thumb Phone",
                "port": 18923,
                "pairingCode": self.index.lan.pairing_code,
            }),
            {"Content-Type": "application/json", "Host": "192.168.1.8"},
        )
        code, headers, lan_data = self.request("GET", route, headers={
            "Host": "192.168.1.8",
            "User-Agent": "MyReader Android",
            "Authorization": f"Bearer {paired['authToken']}",
        })
        self.assertEqual((200, "image/jpeg", data), (code, headers["Content-Type"], lan_data))

    def test_vector_pdf_and_office_use_shell_when_no_embedded_cover(self):
        pdf = self.root / "Vector.pdf"
        pdf.write_bytes(b"%PDF-1.4\n1 0 obj\n<< /Length 9 >>\nstream\n0 0 m S\nendstream\nendobj\n%%EOF\n")
        docx = self.root / "Report.docx"
        docx.touch()
        manager = pc_engines.PcThumbnailManager
        with patch.object(manager, "_windows_shell_thumbnail", return_value=JPEG) as shell:
            self.assertEqual(JPEG, manager._cover(pdf, "PDF"))
            shell.assert_called_once_with(pdf)
            shell.reset_mock()
            self.assertEqual(JPEG, manager._cover(docx, "WORD"))
            shell.assert_called_once_with(docx, thumbnail_only=True)

    @unittest.skipUnless(sys.platform == "win32" and os.environ.get("MYREADER_TEST_NATIVE_PDF", "1") != "0",
                         "requires local Windows.Data.Pdf renderer")
    def test_vector_pdf_thumbnail_uses_windows_renderer_without_a_shell_provider(self):
        drawing = b"1 0 0 rg 20 20 280 220 re f\n"
        objects = [
            b"<</Type/Catalog/Pages 2 0 R>>", b"<</Type/Pages/Count 1/Kids[3 0 R]>>",
            b"<</Type/Page/Parent 2 0 R/MediaBox[0 0 320 260]/Contents 4 0 R/Resources<<>>>>",
            b"<</Length %d>>\nstream\n" % len(drawing) + drawing + b"endstream",
        ]
        data = bytearray(b"%PDF-1.4\n")
        offsets = []
        for number, entry in enumerate(objects, 1):
            offsets.append(len(data))
            data.extend(b"%d 0 obj\n" % number + entry + b"\nendobj\n")
        xref = len(data)
        data.extend(b"xref\n0 5\n0000000000 65535 f \n")
        for offset in offsets:
            data.extend(b"%010d 00000 n \n" % offset)
        data.extend(b"trailer\n<</Size 5/Root 1 0 R>>\nstartxref\n%d\n%%%%EOF\n" % xref)
        (self.root / "Vector drawing.pdf").write_bytes(data)

        self.index.rescan()
        item = self.library()["Vector drawing"]
        with patch.object(pc_engines.PcThumbnailManager, "_windows_shell_thumbnail", return_value=None):
            code, headers, thumbnail = self.request("GET", f"/api/thumb/{item['id']}", timeout=20)
        self.assertEqual((200, "image/jpeg"), (code, headers["Content-Type"]))
        self.assertTrue(thumbnail.startswith(b"\xff\xd8\xff"))
        if pc_engines.Image is not None:
            with pc_engines.Image.open(io.BytesIO(thumbnail)) as image:
                r, g, b = image.getpixel((image.width // 2, image.height // 2))
                self.assertLessEqual(image.width, 360)
                self.assertGreater(r, 200)
                self.assertLess(max(g, b), 50)

    def test_pdf_thumbnail_endpoint_uses_renderer_fallback_when_shell_has_no_thumbnail(self):
        path = self.root / "Vector API fixture.pdf"
        path.write_bytes(b"%PDF-1.4\n% deterministic route fixture\n%%EOF\n")
        self.index.rescan()
        item = self.library()["Vector API fixture"]
        with (patch.object(pc_engines, "Image", None),
              patch.object(pc_engines.PcThumbnailManager, "_windows_shell_thumbnail", return_value=None),
              patch.object(pc_engines.PcThumbnailManager, "_windows_pdf_thumbnail", return_value=JPEG) as renderer):
            code, headers, data = self.request("GET", f"/api/thumb/{item['id']}")
        self.assertEqual((200, "image/jpeg", JPEG), (code, headers["Content-Type"], data))
        renderer.assert_called_once_with(path)

    def test_ffmpeg_falls_back_to_start_of_short_clip(self):
        from subprocess import CompletedProcess

        results = [CompletedProcess([], 0, b""), CompletedProcess([], 0, JPEG)]
        with (patch.object(pc_engines.shutil, "which", return_value="ffmpeg") as which,
              patch.object(pc_engines.subprocess, "run", side_effect=results) as run):
            self.assertEqual(JPEG, pc_engines.PcThumbnailManager._ffmpeg_video_thumbnail(self.root / "Short.mov"))
        which.assert_called_once_with("ffmpeg")
        self.assertEqual(["00:00:01", "0"], [call.args[0][call.args[0].index("-ss") + 1] for call in run.call_args_list])
        self.assertTrue(all(call.kwargs["timeout"] == 8 for call in run.call_args_list))

    @unittest.skipUnless(sys.platform == "win32" and pc_engines.Image is not None, "Windows Shell and Pillow required")
    def test_windows_shell_thumbnails_balance_com_and_gdi_resources(self):
        import ctypes as ct
        from ctypes import wintypes as wt

        ole32 = ct.WinDLL("ole32")
        ole32.CoInitializeEx.argtypes = (ct.c_void_p, wt.DWORD)
        ole32.CoInitializeEx.restype = wt.LONG
        user32, kernel32 = ct.WinDLL("user32"), ct.WinDLL("kernel32")
        user32.GetGuiResources.argtypes = (wt.HANDLE, wt.DWORD)
        user32.GetGuiResources.restype = wt.DWORD
        kernel32.GetCurrentProcess.restype = wt.HANDLE
        process = kernel32.GetCurrentProcess()
        path = self.root / "Sample.png"
        path.write_bytes(png_image(720, 480))
        invalid = self.root / "Broken.mp4"
        invalid.write_bytes(b"This file has no video stream")
        thumbnail = pc_engines.PcThumbnailManager._windows_shell_thumbnail

        def batch():
            self.assertEqual(0, ole32.CoInitializeEx(None, 0))  # The extractor must tolerate an existing MTA.
            try:
                self.assertIsNone(thumbnail(invalid))  # A generic Shell file icon is not a cover.
                result = thumbnail(path)
                self.assertIsNotNone(result)
                with pc_engines.Image.open(io.BytesIO(result)) as image:
                    self.assertEqual("JPEG", image.format)
                    self.assertGreater(image.width, image.height)
                    self.assertLessEqual(image.width, 360)
                    self.assertGreater(image.getpixel((image.width // 2, image.height // 2))[0], 160)
                before = user32.GetGuiResources(process, 0)
                for _ in range(20):
                    self.assertIsNotNone(thumbnail(path))
                    self.assertIsNone(thumbnail(invalid))
                self.assertEqual(before, user32.GetGuiResources(process, 0))
                observed = ole32.CoInitializeEx(None, 0)
                if observed >= 0:
                    ole32.CoUninitialize()
                self.assertEqual(1, observed)  # The caller's COM reference is still active.
            finally:
                ole32.CoUninitialize()

        with ThreadPoolExecutor(max_workers=1) as pool:
            pool.submit(batch).result()

    def test_reading_stats_heatmap_streak_clamps_and_persistence(self):
        route = "/api/stats"
        session = {"itemId": "book", "title": "My Book", "mediaType": "PDF", "units": 3}

        def on_day(day):
            timestamp = datetime(2026, 4, day, 12).timestamp()
            return patch.object(pc_engines, "time", wraps=time, time=lambda: timestamp)

        for day, seconds in ((1, 30), (4, 150), (5, 300), (6, 900), (7, 50_000)):
            with on_day(day):
                result = self.post_json(route + "/session", dict(session, seconds=seconds))
                self.assertEqual(min(seconds, 43_200), result["todaySeconds"])
        with on_day(8):
            result = self.post_json(route + "/session", dict(session, mediaType="text", seconds=-25, units=-5))
            self.assertEqual((0, 4, 6, 44_580), (result["todaySeconds"], result["streakDays"],
                                                  result["totalSessions"], result["totalSeconds"]))
            self.assertEqual({"PDF": 44_580, "TEXT": 0}, result["byMediaType"])
            self.assertEqual(28, len(result["heatmap28"]))
            self.assertEqual("2026-03-12", result["heatmap28"][0]["date"])
            self.assertEqual("2026-04-08", result["heatmap28"][-1]["date"])
            self.assertEqual(result["heatmap28"][-7:], result["last7Days"])
            self.assertEqual([0, 0, 1, 2, 3, 4, 0], [entry["level"] for entry in result["last7Days"]])
            self.assertEqual({**session, "mediaType": "TEXT", "seconds": 0, "units": 0,
                              "endedAt": int(datetime(2026, 4, 8, 12).timestamp() * 1000)}, result["recentSessions"][0])
            self.assertEqual(result, self.json_request("GET", route))
            self.post_json(route + "/session", dict(session, seconds=True), expected=400)

            reloaded = PcLibraryIndex(self.root, [self.extra], "Reloaded PC")
            self.addCleanup(reloaded.close)
            self.assertEqual(result, reloaded.reading_stats())
            saved = reloaded._store.stats()
            self.assertEqual({"seconds": 43_200, "units": 3, "sessions": 1}, saved["daily"]["2026-04-07"])
        with on_day(9):
            self.assertEqual(0, self.json_request("GET", route)["streakDays"])

    def test_reading_stats_keep_forty_sessions_and_roll_back_on_save_failure(self):
        for i in range(42):
            self.index.reading_stats({"itemId": str(i), "title": "Book", "mediaType": "COMIC", "seconds": 1, "units": 1})
        stats = self.json_request("GET", "/api/stats")
        self.assertEqual(42, stats["totalSessions"])
        self.assertEqual([str(i) for i in range(41, 1, -1)], [session["itemId"] for session in stats["recentSessions"]])
        with patch.object(self.index._store, "record_session", side_effect=OSError("disk full")):
            self.post_json("/api/stats/session", dict(itemId="new", title="Book", mediaType="COMIC", seconds=12, units=0),
                           expected=500)
        self.assertEqual(stats, self.json_request("GET", "/api/stats"))

    def test_unified_notes_include_legacy_bookmarks_and_export_markdown_by_book(self):
        self.assertEqual({"notes": [], "totalCount": 0}, self.json_request("GET", "/api/notes/all"))
        (self.root / "Alpha.txt").write_text("Story", encoding="utf-8")
        self.index.rescan()
        items = self.library()
        alpha = items["Alpha"]["id"]
        legacy = {"label": "From phone", "position": 8, "excerpt": "An excerpt", "createdAt": 100}
        beta = self.upload("Beta.txt", b"Other story", **{"X-Bookmarks-Json": quote_plus(json.dumps([legacy]))})["id"]
        with patch("myreader_pc_server.now_ms", return_value=200):
            first = self.post_json(f"/api/bookmarks/{alpha}", {"label": "Opening", "position": 2})
        with patch("myreader_pc_server.now_ms", return_value=300):
            newest = self.post_json(f"/api/bookmarks/{alpha}", {
                "label": "A *label*", "position": 12, "excerpt": "Line 1\nLine 2", "note": "Memo <tag>\n第二行",
            })
        self.post_json(f"/api/bookmarks/{alpha}", {"position": 1, "note": 42}, expected=400)
        data = self.json_request("GET", "/api/notes/all")
        self.assertEqual(3, data["totalCount"])
        self.assertEqual([300, 200, 100], [note["createdAt"] for note in data["notes"]])
        self.assertEqual({**newest, "itemId": alpha, "itemTitle": "Alpha", "mediaType": "TEXT"}, data["notes"][0])
        self.assertEqual("", first["note"])
        old = data["notes"][-1]
        self.assertEqual((beta, "Beta", ""), (old["itemId"], old["itemTitle"], old["note"]))
        self.assertTrue(old["id"].startswith("legacy_"))
        self.assertEqual([legacy], self.json_request("GET", f"/api/bookmarks/{beta}"))
        code, headers, body = self.request("GET", "/api/notes/export.md")
        self.assertEqual((200, "text/markdown; charset=utf-8", 'attachment; filename="MyReader_Notes.md"'),
                         (code, headers["Content-Type"], headers["Content-Disposition"]))
        markdown = body.decode("utf-8")
        self.assertEqual(1, markdown.count("## Alpha\n"))
        for section in ("## Beta", "### A \\*label\\*", "### Opening", "### From phone", "Position 12",
                        "> Line 1\n> Line 2", "> Memo &lt;tag&gt;\n> 第二行", "> An excerpt"):
            self.assertIn(section, markdown)
        self.assertLess(markdown.index("## Alpha"), markdown.index("## Beta"))

    def mock_peer(self, name, catalog, *, block=None):
        class PhoneHandler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_GET(self):
                if self.path == "/api/info":
                    value = {"deviceName": name, "port": self.server.server_port, "itemCount": len(catalog)}
                elif self.path == "/api/catalog":
                    if block is not None:
                        block.wait(4)
                        return
                    value = catalog
                else:
                    self.send_error(404)
                    return
                body = json.dumps(value).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        port = self.start_server(PhoneHandler)
        self.post_json("/api/lan/peers/add", {"host": "127.0.0.1", "port": port})
        return port

    def test_lan_handoff_chooses_latest_and_requires_strictly_newer_progress(self):
        route = "/api/lan/handoff"
        self.assertEqual({"available": False}, self.json_request("GET", route))
        local, _, _ = self.add_sample()
        timestamp = local["lastOpenedAt"]
        winner = {"id": "chapter / 3", "lastOpenedAt": timestamp + 2, "title": "Phone book", "lastPosition": 9}
        with allow_loopback_lan():
            phone_port = self.mock_peer("Phone", [winner, {"id": "bad", "lastOpenedAt": "bad timestamp"}])
            self.mock_peer("Tablet", [{"id": "other", "lastOpenedAt": timestamp + 1}])
            self.assertEqual({"available": True, "peer": {"deviceName": "Phone", "host": "127.0.0.1",
                                                          "port": phone_port, "isPcHost": False}, "item": winner,
                              "streamUrl": f"http://127.0.0.1:{phone_port}/api/file/chapter%20%2F%203"},
                             self.json_request("GET", route))
            self.post_json("/api/progress", {"itemId": local["id"], "lastOpenedAt": timestamp + 2, "lastPosition": 3})
            self.assertEqual({"available": False}, self.json_request("GET", route))

    def test_lan_handoff_queries_peers_in_parallel_and_skips_timeouts(self):
        release = threading.Event()
        self.addCleanup(release.set)
        with allow_loopback_lan():
            self.mock_peer("Slow phone 1", [], block=release)
            self.mock_peer("Slow phone 2", [], block=release)
            winner = {"id": "new", "lastOpenedAt": 1}
            self.mock_peer("Responsive phone", [winner])
            started = time.monotonic()
            try:
                result = self.json_request("GET", "/api/lan/handoff")
                self.assertLess(time.monotonic() - started, 2.7)
                self.assertEqual((True, winner), (result["available"], result["item"]))
            finally:
                release.set()


class RemoteRepositoryTests(HttpTests):
    def setUp(self):
        super().setUp()
        self._original_lan_networks = PcLanPeerManager.LAN_NETWORKS
        loopback_patch = allow_loopback_lan()
        loopback_patch.start()
        self.addCleanup(loopback_patch.stop)

    def post(self, path, payload, expected=200):
        return self.json_request("POST", path, json.dumps(payload), {"Content-Type": "application/json"},
                                 expected=expected)

    def proxy_url(self, route, port, item_id="remote", host="127.0.0.1", **query):
        return f"/api/lan/proxy/{route}?" + urlencode(dict(host=host, port=port, itemId=item_id, **query))

    def start_phone(self, handler):
        class PhoneHandler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def reply(self, status, content=b"", headers=None):
                self.send_response(status)
                for name, value in (headers or {}).items():
                    self.send_header(name, value)
                if not headers or "Content-Length" not in headers:
                    self.send_header("Content-Length", str(len(content)))
                self.end_headers()
                if self.command != "HEAD":
                    self.wfile.write(content)

            def reply_json(self, value):
                self.reply(200, json.dumps(value).encode(), {"Content-Type": "application/json"})

            def do_GET(self):
                handler(self)

            do_HEAD = do_POST = do_GET

        return self.start_server(PhoneHandler)

    def test_pull_item_streams_phone_bytes_preserves_metadata_and_checks_size(self):
        content = bytes(range(256)) * 1000
        requests = []

        def serve_phone(request):
            requests.append(request.path)
            if request.path == "/api/file/short":
                request.reply(200, content[:-1], {"Content-Length": str(len(content))})
            else:
                request.reply(200, content, {"Content-Type": "video/mp4"})

        port = self.start_phone(serve_phone)
        marks = [{"id": "phone-mark", "label": "片段", "position": 10, "note": "记录"}]
        body = {"peerBaseUrl": f"http://127.0.0.1:{port}", "itemId": "phone video/1", "fileName": "movie.mp4",
                "title": "我的视频", "folderTag": "默认书架", "mediaType": "VIDEO", "fileSizeBytes": len(content),
                "lastPosition": 10000, "totalUnits": 60000, "progress": 1 / 6, "lastOpenedAt": 1700000000000,
                "bookmarks": marks}
        path = "/api/lan/pull-item"
        initial = self.json_request("GET", "/api/library/version")
        self.post(path, dict(body, peerBaseUrl="http://8.8.8.8:18923"), expected=403)
        self.post(path, dict(body, peerBaseUrl=f"http://127.0.0.1:{port}/api/info"), expected=400)
        self.post(path, dict(body, fileSizeBytes=len(content) + 1), expected=502)
        self.post(path, dict(body, itemId="short"), expected=502)
        self.assertEqual(initial, self.json_request("GET", "/api/library/version"))
        directory = self.root / "移动端转存"
        self.assertEqual([], list(directory.iterdir()))
        result = self.post(path, body)
        self.assertEqual((True, len(content)), (result["ok"], result["savedBytes"]))
        item = result["item"]
        self.assertEqual({key: body[key] for key in ("title", "folderTag", "mediaType", "fileSizeBytes", "lastPosition",
                                                    "totalUnits", "progress", "lastOpenedAt")},
                         {key: item[key] for key in ("title", "folderTag", "mediaType", "fileSizeBytes", "lastPosition",
                                                     "totalUnits", "progress", "lastOpenedAt")})
        self.assertEqual((1, content), (item["bookmarkCount"], (directory / "movie.mp4").read_bytes()))
        self.assertEqual(marks, self.json_request("GET", f"/api/bookmarks/{item['id']}"))
        self.assertEqual(["/api/file/phone%20video%2F1", "/api/file/short", "/api/file/phone%20video%2F1"], requests)
        self.assertEqual({**initial, "version": initial["version"] + 1, "libraryVersion": initial["libraryVersion"] + 1, "itemCount": 1,
                          "lastEvent": "收到手机转存：《我的视频》"}, self.json_request("GET", "/api/library/version"))

    def test_paired_peers_merge_with_discovery_survive_restart_and_can_be_removed(self):
        info = {"deviceName": "Phone", "deviceId": "phone-1", "itemCount": 7, "isPcHost": False,
                "freeSpaceBytes": 400, "totalSpaceBytes": 800}
        other_info = dict(info, deviceId="phone-2")

        def serve_phone(request, device=info):
            if request.path == "/api/info":
                request.reply_json(dict(device, port=request.server.server_port))
            elif request.path == "/api/catalog":
                request.reply_json([])
            else:
                request.reply(404)

        peer = {"host": "127.0.0.1", "port": self.start_phone(serve_phone)}
        other = dict(peer, port=self.start_phone(lambda request: serve_phone(request, other_info)))
        peers_url = "/api/lan/peers"
        self.index.lan.udp_port = 0
        self.index.lan.start()
        with (patch.object(self.index.lan, "_is_discovery_address", return_value=True),
              socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp):
            packet = dict(app="MyReaderLAN", deviceName="Beacon", port=peer["port"], itemCount=4)
            udp.sendto(json.dumps(packet).encode(), (peer["host"], self.index.lan.udp_port))
            live, = wait_for(lambda: self.json_request("GET", peers_url)["peers"])
        self.assertEqual((False, True), (live["paired"], live["online"]))

        added = self.post(peers_url + "/add", peer)
        self.assertEqual((True, True), (added["paired"], added["online"]))
        self.assertEqual([added], self.json_request("GET", peers_url)["peers"])
        self.assertEqual(added["pairedAt"], self.post(peers_url + "/add", peer)["pairedAt"])
        other_added = self.post(peers_url + "/add", other)
        metadata = self.index.meta_file
        saved = self.index._paired_peers()
        self.assertCountEqual([dict(info | peer, pairedAt=added["pairedAt"]),
                               dict(other_info | other, pairedAt=other_added["pairedAt"])], saved)
        self.index.close()

        restarted = PcLibraryIndex(self.root, [self.extra], "Test PC")
        self.addCleanup(restarted.close)
        self.port = self.start_server(make_handler(restarted, 0, static_dir=self.static))
        restored = {entry["port"]: entry for entry in self.json_request("GET", peers_url)["peers"]}
        self.assertEqual(2, len(restored))
        offline = restored[peer["port"]]
        self.assertEqual((True, False, added["pairedAt"], 400),
                         (offline["paired"], offline["online"], offline["lastSeenAt"], offline["freeSpaceBytes"]))
        self.json_request("GET", "/api/lan/peer-catalog?" + urlencode(peer))
        self.assertTrue(next(p for p in restarted.lan.list_peers() if p["port"] == peer["port"])["online"])

        with patch.object(restarted._store, "save_peers", side_effect=OSError("disk full")):
            self.post(peers_url + "/remove", peer, expected=500)
        self.assertEqual(saved, restarted._paired_peers())
        self.assertEqual(2, len(restarted.lan.list_peers()))
        self.assertTrue(self.post(peers_url + "/remove", peer)["removed"])
        self.assertTrue(self.json_request("DELETE", peers_url + "?" + urlencode(other))["removed"])
        self.assertEqual([], restarted._paired_peers())
        self.assertEqual({"peers": []}, self.json_request("GET", peers_url))
        self.assertFalse(self.post(peers_url + "/remove", peer)["removed"])
        with closing(PcLibraryIndex(self.root, [self.extra], "Test PC")) as reloaded:
            self.assertEqual([], reloaded.lan.list_peers())
        self.assertTrue(metadata.is_file())
        self.assertFalse(set(self.root.iterdir()) - set(PcMetadataStore.files(self.root)))

    def test_proxy_blocks_non_lan_addresses_before_any_upstream_request(self):
        with patch.object(PcLanPeerManager, "LAN_NETWORKS", self._original_lan_networks):
            with patch.object(self.index.lan, "open_peer") as upstream:
                routes = ("file", "thumb", "reader/docx", "reader/text/chapters", "reader/text/chapter/0",
                          "reader/text/search", "reader/pptx", "reader/pptx/media/photo.png", "reader/comic",
                          "reader/comic/page/0")
                for route in routes:
                    with self.subTest(route=route):
                        self.json_request("GET", self.proxy_url(route, 80, host="8.8.8.8"), expected=403)
                for host in ("100.64.0.1", "0.0.0.0", "172.32.0.1", "192.0.2.1", "203.0.113.10", "224.0.0.1",
                             "127.255.10.1", "169.254.0.1", "::1", "::ffff:127.0.0.1", "127.1", "localhost", "public.example"):
                    with self.subTest(host=host):
                        self.json_request("GET", self.proxy_url("file", 80, host=host), expected=403)
                for port in ("", 0, 65536, -1, "abc", "80.5"):
                    self.json_request("GET", self.proxy_url("file", port), expected=400)
                self.post("/api/lan/proxy/progress", {"host": "8.8.8.8", "port": 80, "itemId": "id"}, expected=403)
                self.post("/api/lan/peers/add", {"host": "8.8.8.8", "port": 80}, expected=403)
                self.json_request("GET", self.proxy_url("file", 80), headers={"Sec-Fetch-Site": "cross-site"}, expected=403)
                upstream.assert_not_called()
            for host in ("10.0.0.1", "172.16.0.1", "172.31.255.254", "192.168.0.1"):
                self.assertEqual((host, 65535), self.index.lan.proxy_target(host, "65535"))

    def test_paired_hostname_is_pinned_and_public_rebinding_and_redirects_are_blocked(self):
        requests = []

        def serve_phone(request):
            requests.append(request.path)
            if request.path == "/api/info":
                request.reply_json({"deviceName": "Phone", "itemCount": 1, "port": request.server.server_port})
            elif request.path == "/api/file/redirect":
                request.reply(302, headers={"Location": "/api/file/target"})
            else:
                request.reply(200, b"remote")

        port = self.start_phone(serve_phone)
        name = "phone.test"
        dns_address = "127.0.0.1"
        dns_requests = []
        getaddrinfo = socket.getaddrinfo

        def resolve(host, port, *args, **kwargs):
            if host == name:
                dns_requests.append(host)
                host = dns_address
            return getaddrinfo(host, port, *args, **kwargs)

        with patch.object(socket, "getaddrinfo", side_effect=resolve):
            self.post("/api/lan/peers/add", {"host": name, "port": port})
            self.assertEqual(b"remote", self.request("GET", self.proxy_url("file", port, host=name))[2])
            self.json_request("GET", self.proxy_url("file", port, "redirect", host=name), expected=502)
            dns_address = "8.8.8.8"
            self.json_request("GET", self.proxy_url("file", port, host=name), expected=403)
        self.assertEqual([name] * 4, dns_requests)
        self.assertEqual(["/api/info", "/api/handshake", "/api/file/remote", "/api/file/redirect"], requests)

    def test_proxy_streams_range_and_head_without_a_preview_file(self):
        initial_files = library_files(self.root)
        chunk = pc_engines.CHUNK_SIZE
        data = bytes(range(256)) * (chunk * 3 // 256)
        start, end = 17, chunk * 2 + 16
        total_size = 4 * 1024 ** 3
        range_header = f"bytes={start}-{end}"
        sent_ranges = []
        release = threading.Event()

        def serve_phone(request):
            if request.path == "/api/thumb/remote":
                request.reply(404)
                return
            raw_range = request.headers.get("Range")
            sent_ranges.append((request.command, request.path, raw_range))
            headers = {"Content-Type": "video/mp4", "Accept-Ranges": "bytes"}
            if raw_range is None:
                request.reply(200, data, headers)
            elif raw_range != range_header:
                request.reply(416, headers={"Content-Range": f"bytes */{total_size}"})
            elif request.command == "HEAD":
                request.reply(206, headers=dict(headers, **{"Content-Length": str(end - start + 1),
                                                            "Content-Range": f"bytes {start}-{end}/{total_size}"}))
            else:
                request.send_response(206)
                for name, value in (headers | {"Content-Length": str(end - start + 1),
                                              "Content-Range": f"bytes {start}-{end}/{total_size}"}).items():
                    request.send_header(name, value)
                request.end_headers()
                request.wfile.write(data[start:start + chunk])
                if release.wait(5):
                    request.wfile.write(data[start + chunk:end + 1])

        port = self.start_phone(serve_phone)
        route = self.proxy_url("file", port, "video 1/2")
        self.assertEqual(data, self.request("GET", route)[2])
        with closing(http.client.HTTPConnection("127.0.0.1", self.port, timeout=3)) as connection:
            connection.request("GET", route, headers={"Range": range_header})
            try:
                with connection.getresponse() as response:
                    self.assertEqual(206, response.status)
                    self.assertEqual(data[start:start + chunk], response.read(chunk))
                    self.assertFalse(release.is_set())
                    release.set()
                    self.assertEqual(data[start + chunk:end + 1], response.read())
            finally:
                release.set()
        status, headers, payload = self.request("HEAD", route, headers={"Range": range_header})
        self.assertEqual((206, "video/mp4", str(end - start + 1), f"bytes {start}-{end}/{total_size}", "bytes", b""),
                         (status, headers["Content-Type"], headers["Content-Length"], headers["Content-Range"],
                          headers["Accept-Ranges"], payload))
        status, headers, payload = self.request("GET", route, headers={"Range": f"bytes={total_size}-"})
        self.assertEqual((416, f"bytes */{total_size}", b""), (status, headers["Content-Range"], payload))
        self.assertEqual([("GET", "/api/file/video%201%2F2", None), ("GET", "/api/file/video%201%2F2", range_header),
                          ("HEAD", "/api/file/video%201%2F2", range_header),
                          ("GET", "/api/file/video%201%2F2", f"bytes={total_size}-")], sent_ranges)
        self.json_request("GET", self.proxy_url("thumb", port), expected=404)
        self.assertIsNone(self.index.remote_previews._temp)
        self.assertEqual(initial_files, library_files(self.root))

    def test_client_reset_during_range_closes_upstream_without_server_error(self):
        closed = threading.Event()
        send_after_reset = threading.Event()
        self.addCleanup(send_after_reset.set)
        chunk = b"x" * pc_engines.CHUNK_SIZE

        def serve_phone(request):
            if request.path == "/api/catalog":
                request.reply_json([])
                return
            if request.headers.get("Range") == "bytes=0-9":
                request.reply(206, chunk[:10], {"Content-Type": "video/mp4", "Content-Range": "bytes 0-9/10"})
                return
            length = len(chunk) * 1024
            request.send_response(206)
            request.send_header("Content-Length", str(length))
            request.send_header("Content-Type", "video/mp4")
            request.send_header("Content-Range", f"bytes 0-{length - 1}/{length}")
            request.end_headers()
            request.wfile.write(chunk)
            if send_after_reset.wait(5):
                try:
                    for _ in range(1023):
                        request.wfile.write(chunk)
                except OSError:
                    closed.set()

        port = self.start_phone(serve_phone)
        route = self.proxy_url("file", port)
        with patch.object(ThreadingHTTPServer, "handle_error") as server_error:
            with socket.create_connection(("127.0.0.1", self.port), timeout=5) as downstream:
                downstream.sendall(f"GET {route} HTTP/1.1\r\nHost: localhost\r\nRange: bytes=0-\r\n\r\n".encode())
                with downstream.makefile("rb") as stream:
                    self.assertIn(b" 206 ", stream.readline())
                    while (line := stream.readline()) not in (b"\r\n", b""):
                        pass
                    self.assertEqual(b"x", stream.read(1))
                downstream.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER,
                                      struct.pack("HH" if sys.platform == "win32" else "ii", 1, 0))
            send_after_reset.set()
            self.assertTrue(closed.wait(5), "Proxy did not close its upstream connection after the reset")
            code, _, data = self.request("GET", route, headers={"Range": "bytes=0-9"})
            self.assertEqual((206, b"xxxxxxxxxx"), (code, data))
            catalog = "/api/lan/peer-catalog?" + urlencode({"host": "127.0.0.1", "port": port})
            self.assertEqual({"items": []}, self.json_request("GET", catalog))
            server_error.assert_not_called()

    def test_proxy_preserves_pdf_and_image_types_and_isolates_active_content(self):
        files = {"pdf": ("application/pdf", b"%PDF-1.4\n"), "image": ("image/png", png_image(8, 8)),
                 "page": ("text/html; charset=utf-8", b"<script>document.body.textContent='active'</script>")}

        def serve_phone(request):
            mime, content = files[request.path.removeprefix("/api/file/")]
            request.reply(200, content, {"Content-Type": mime, "Set-Cookie": "upstream=unsafe"})

        port = self.start_phone(serve_phone)
        for item_id, (mime, content) in files.items():
            code, headers, data = self.request("GET", self.proxy_url("file", port, item_id))
            self.assertEqual((200, mime, str(len(content)), content), (code, headers["Content-Type"], headers["Content-Length"], data))
            self.assertIsNone(headers["Set-Cookie"])
            if item_id == "page":
                self.assertEqual("attachment", headers["Content-Disposition"])
                self.assertIn("sandbox", headers["Content-Security-Policy"])
            else:
                self.assertIsNone(headers["Content-Disposition"])
        self.assertIsNone(self.index.remote_previews._temp)

    def test_proxy_thumbnail_uses_android_cover_route_when_thumbnail_is_unavailable(self):
        calls = []

        def serve_phone(request):
            calls.append((request.command, request.path))
            if request.path == "/api/cover/phone-book":
                request.reply(200, JPEG, {"Content-Type": "image/jpeg"})
            else:
                request.reply(404)

        port = self.start_phone(serve_phone)
        route = self.proxy_url("thumb", port, "phone-book")
        status, headers, content = self.request("GET", route)
        self.assertEqual((200, "image/jpeg", JPEG), (status, headers.get_content_type(), content))
        self.assertEqual([("GET", "/api/thumb/phone-book"), ("GET", "/api/cover/phone-book")], calls)
        self.json_request("GET", self.proxy_url("thumb", port, "unknown"), expected=404)
        self.assertEqual([("GET", "/api/thumb/unknown"), ("GET", "/api/cover/unknown")], calls[-2:])

    def test_remote_document_and_comic_readers_share_a_four_file_lru_and_leave_library_untouched(self):
        (self.root / "Existing.txt").write_bytes(b"existing library book")
        (self.extra / "Existing.txt").write_bytes(b"existing second library book")
        image = png_image(12, 9)
        files = {"word": write_docx(self.base / "book.docx").read_bytes(),
                 "text": b"Chapter 1 Opening\nA needle\nChapter 2 Ending\nAnother needle",
                 "slides": write_pptx(self.base / "deck.pptx").read_bytes(),
                 "comic": write_zip(self.base / "comic.cbz", {"page10.jpg": JPEG, "page2.png": image}).read_bytes(),
                 "epub": write_epub(self.base / "book.epub", {
                     "OPS/chap/two.xhtml": '<body><p>Another chapter.</p><img src="../art/map.png"/></body>',
                     "OPS/art/map.png": image,
                 }).read_bytes()}
        downloads = Counter()

        def serve_phone(request):
            item_id = unquote(request.path.removeprefix("/api/file/"))
            if request.path.startswith("/api/file/") and item_id in files:
                downloads[item_id] += 1
                request.reply(200, files[item_id], {"Content-Type": "application/octet-stream"})
            elif request.path == "/api/thumb/comic":
                request.reply(200, image, {"Content-Type": "image/png"})
            else:
                request.reply(404)

        port = self.start_phone(serve_phone)
        before = library_files(self.root, self.extra)
        with closing(sqlite3.connect(self.root / DB_NAME)) as database:
            initial_metadata = list(database.iterdump())

        def read(route, item_id, **query):
            return self.json_request("GET", self.proxy_url("reader/" + route, port, item_id, **query))

        word = read("docx", "word")
        self.assertTrue(word["readOnly"])
        self.assertEqual("Heading italic", word["paragraphs"][0]["text"])
        self.assertEqual([[["cell"]]], word["tables"])
        self.assertEqual("utf-8", read("text/chapters", "text", charset="auto")["detectedCharset"])
        self.assertEqual("Another needle", read("text/chapter/1", "text", charset="auto")["content"])
        self.assertEqual([0, 1], [hit["chapterIndex"] for hit in read("text/search", "text", q="needle")["matches"]])
        slides = read("pptx", "slides")["slides"]
        self.assertEqual("Speaker notes", slides[0]["speakerNotes"])
        media, = slides[0]["images"]
        self.assertEqual(JPEG, self.request("GET", self.proxy_url("reader/pptx/media/" + quote(media, safe=""),
                                                                port, "slides"))[2])
        self.assertEqual(["page2.png", "page10.jpg"], [page["name"] for page in read("comic", "comic")["pages"]])
        code, headers, data = self.request("GET", self.proxy_url("reader/comic/page/0", port, "comic"))
        self.assertEqual((200, "image/png", "no-store", image), (code, headers["Content-Type"], headers["Cache-Control"], data))
        self.assertEqual(image, self.request("GET", self.proxy_url("thumb", port, "comic"))[2])
        cache_dir = Path(self.index.remote_previews._temp.name)
        self.assertEqual(Path(tempfile.gettempdir()).resolve(), cache_dir.resolve().parent)
        self.assertEqual({".docx", ".txt", ".pptx", ".cbz"}, {path.suffix for path in cache_dir.iterdir()})
        read("docx", "word")
        chapter = read("text/chapter/1", "epub")
        self.assertEqual("NCX Two", chapter["title"])
        asset, = re.findall(r'<img[^>]*\bsrc="([^"]+)"', chapter["html"])
        asset = asset.replace("&amp;", "&")
        self.assertTrue(asset.startswith("/api/lan/proxy/reader/epub/asset/"))
        status, headers, body = self.request("GET", asset)
        self.assertEqual((200, "image/png", image), (status, headers.get_content_type(), body))
        self.assertEqual(4, len(list(cache_dir.iterdir())))
        self.assertEqual({"word": 1, "text": 1, "slides": 1, "comic": 1, "epub": 1}, downloads)
        read("text/chapters", "text")
        self.assertEqual(2, downloads["text"])
        self.assertEqual(4, len(list(cache_dir.iterdir())))
        self.assertEqual([], self.json_request("GET", "/api/lan/peers")["peers"])
        self.index.close()
        self.assertFalse(cache_dir.exists())
        self.assertEqual(before, library_files(self.root, self.extra))
        with closing(sqlite3.connect(self.root / DB_NAME)) as database:
            self.assertEqual(initial_metadata, list(database.iterdump()))

    def test_cache_bounds_and_retries_failed_downloads(self):
        calls = Counter()

        def serve_phone(request):
            calls[request.path] += 1
            if request.path.endswith("/large"):
                request.reply(200, b"oversized" * 20)
            elif request.path.endswith("/unknown-length"):
                request.send_response(200)
                request.end_headers()
                request.wfile.write(b"oversized" * 20)
            elif calls[request.path] == 1:
                request.reply(200, b"short", {"Content-Length": "32"})
            else:
                request.reply(200, b"Chapter 1 Opening\nNow the whole file.")

        port = self.start_phone(serve_phone)
        route = "reader/text/chapters"
        with patch.object(pc_engines.PcRemotePreviewCache, "MAX_FILE_BYTES", 64):
            self.json_request("GET", self.proxy_url(route, port, "large"), expected=413)
            self.json_request("GET", self.proxy_url(route, port, "unknown-length"), expected=413)
            self.json_request("GET", self.proxy_url(route, port, "retry"), expected=502)
            self.assertEqual([], list(Path(self.index.remote_previews._temp.name).iterdir()))
            result = self.json_request("GET", self.proxy_url(route, port, "retry"))
            self.assertEqual("Chapter 1 Opening", result["chapters"][0]["title"])

    def test_concurrent_document_requests_reuse_one_download(self):
        started, release = threading.Event(), threading.Event()
        calls = []

        def serve_phone(request):
            calls.append(request.path)
            started.set()
            if release.wait(4):
                request.reply(200, b"Chapter 1 Opening\nShared preview.")

        port = self.start_phone(serve_phone)
        toc = self.proxy_url("reader/text/chapters", port)
        chapter = self.proxy_url("reader/text/chapter/0", port)
        with ThreadPoolExecutor(max_workers=3) as pool:
            requests = [pool.submit(self.json_request, "GET", path) for path in (toc, chapter, chapter)]
            try:
                self.assertTrue(started.wait(2))
                cache_dir = Path(self.index.remote_previews._temp.name)
                self.assertEqual([], list(cache_dir.iterdir()))
            finally:
                release.set()
            self.assertEqual("Chapter 1 Opening", requests[0].result()["chapters"][0]["title"])
            for request in requests[1:]:
                self.assertEqual("Shared preview.", request.result()["text"])
        self.assertEqual(["/api/file/remote"], calls)
        self.assertEqual(1, len(list(cache_dir.iterdir())))

    def test_proxy_pushes_progress_including_legacy_android_catalog_fields(self):
        initial_files = library_files(self.root)
        item = {"id": "old-phone-book", "title": "Phone book", "mediaType": "VIDEO", "fileSizeBytes": 19999}
        received = []

        def serve_phone(request):
            if (request.command, request.path) == ("GET", "/api/catalog"):
                request.reply_json([item])
            elif (request.command, request.path) == ("POST", "/api/progress"):
                payload = json.loads(request.rfile.read(int(request.headers["Content-Length"])))
                received.append(payload)
                is_legacy = payload["itemId"] == item["id"]
                fields = ("title", "mediaType", "fileSizeBytes")
                request.reply_json({"updated": not is_legacy or all(payload.get(field) == item[field] for field in fields)})
            else:
                request.reply(404)

        peer = {"host": "127.0.0.1", "port": self.start_phone(serve_phone)}
        route = "/api/lan/proxy/progress"
        progress = {"itemId": "new-phone-book", "lastPosition": 15, "totalUnits": 20,
                    "progress": 0.75, "lastOpenedAt": 1740000000000}
        self.assertEqual({"updated": True}, self.post(route, peer | progress))
        legacy = dict(progress, itemId=item["id"], lastPosition=16, progress=0.8)
        self.assertEqual({"updated": True}, self.post(route, peer | legacy))
        next_legacy = dict(legacy, lastPosition=17, progress=0.85)
        self.assertEqual({"updated": True}, self.post(route, peer | next_legacy))
        metadata = {key: item[key] for key in ("title", "mediaType", "fileSizeBytes")}
        self.assertEqual([progress, legacy, legacy | metadata, next_legacy | metadata], received)
        self.assertEqual(initial_files, library_files(self.root))


class InterconnectTests(HttpTests):
    def post(self, path, payload, expected=200):
        return self.json_request("POST", path, json.dumps(payload), {"Content-Type": "application/json"},
                                 expected=expected)

    def test_filtered_addresses_and_limited_and_subnet_beacons(self):
        ips = ("198.18.0.1", "198.19.254.1", "169.254.3.14", "127.20.0.3", "0.0.0.0",
               "10.234.92.131", "192.168.5.2", "203.0.113.10")
        masks = {ips[-3]: "255.255.0.0", ips[-2]: "255.255.255.0", ips[-1]: "255.255.255.252"}
        resolution = [(socket.AF_INET, socket.SOCK_STREAM, 0, "", (ip, 0)) for ip in ips]
        stop = threading.Event()
        with (patch.object(myreader_pc_server, "_local_ipv4_interfaces", return_value=masks),
              patch.object(socket, "getaddrinfo", return_value=resolution),
              patch.object(socket, "socket") as socket_factory):
            sock = socket_factory.return_value.__enter__.return_value
            sock.getsockname.return_value = (ips[0], 0)
            self.assertEqual(list(ips[-3:]), myreader_pc_server.detect_local_ipv4s())

            def send(payload, destination):
                if destination[0] == "255.255.255.255":
                    raise OSError("Limited broadcast unavailable")
                if destination[0] == "203.0.113.11":
                    stop.set()

            sock.sendto.side_effect = send
            beacon = myreader_pc_server.start_udp_beacon(self.index, self.port, stop)
            try:
                self.assertTrue(stop.wait(2))
            finally:
                stop.set()
                beacon.join()
            sent = [call.args for call in sock.sendto.call_args_list]
            self.assertEqual([("255.255.255.255", 18924), ("10.234.255.255", 18924),
                              ("192.168.5.255", 18924), ("203.0.113.11", 18924)],
                             [destination for _, destination in sent])
            self.assertTrue(all(json.loads(payload)["deviceId"] == self.index.device_id for payload, _ in sent))
            self.assertIn((("10.234.92.131", 0),), [call.args for call in sock.bind.call_args_list])

    def test_handshake_prefers_source_then_pairs_verified_numeric_lan_url(self):
        phone = {"deviceId": "phone-1", "deviceName": "Phone", "port": 18923, "itemCount": 42,
                 "isPcHost": False, "freeSpaceBytes": 123456, "totalSpaceBytes": 654321}
        candidates = ["http://127.0.0.1:18923", "http://169.254.1.2:18923", "http://198.18.0.1:18923",
                      "http://8.8.8.8:18923", "http://phone.example:18923", "http://[::ffff:127.0.0.1]:18923",
                      "http://10.234.180.48:18923/", "http://username@10.10.10.10:18923",
                      "http://192.168.0.8:18923/api/info", "http://192.168.0.8:18923?x=1",
                      "https://192.168.0.8:18923", "http://10.234.180.49:18923", "http://192.168.0.8:18923"]
        get_request = ThreadingHTTPServer.get_request

        def get_phone_request(server):
            connection, (host, port) = get_request(server)
            return connection, ("10.234.180.48", port)

        def probe(target, path, *, deadline, authenticate=True):
            self.assertEqual("/api/info", path)
            self.assertLessEqual(deadline - time.monotonic(), 1.5)
            if target[0] == "10.234.180.48":
                raise TimeoutError("Source address could not be reached")
            if target[0] == "10.234.180.49":
                return dict(phone, deviceId="different-phone")
            self.assertEqual(("192.168.0.8", 18923), target)
            return phone

        with (patch.object(ThreadingHTTPServer, "get_request", get_phone_request),
              patch.object(self.index.lan, "_json_request", side_effect=probe) as upstream):
            result = self.post("/api/handshake", dict(phone, candidateUrls=candidates, pairingCode=self.index.lan.pairing_code))
            self.assertEqual([("10.234.180.48", 18923), ("10.234.180.49", 18923), ("192.168.0.8", 18923)],
                             [call.args[0] for call in upstream.call_args_list])
        token = result.pop("authToken", "")
        self.assertTrue(len(token) >= 16)
        self.assertEqual({"ok": True, "directReachable": True, "reachableUrl": "http://192.168.0.8:18923",
                          "bridgeSupported": False, "deviceId": self.index.device_id}, result)
        saved, = self.index._paired_peers()
        peer, = self.json_request("GET", "/api/lan/peers")["peers"]
        self.assertEqual(("phone-1", "direct", "direct", False),
                         (saved["deviceId"], saved["connectionMode"], peer["linkMode"], peer["bridgeActive"]))

        with patch.object(self.index.lan, "_json_request") as upstream:
            result = self.json_request(
                "POST", "/api/handshake", json.dumps(dict(phone, candidateUrls=candidates[:6])),
                {"Content-Type": "application/json", "Authorization": f"Bearer {token}"},
            )
            upstream.assert_not_called()
        result.pop("authToken", "")
        self.assertEqual({"ok": True, "directReachable": False, "reachableUrl": None,
                          "bridgeSupported": False, "deviceId": self.index.device_id}, result)

    def test_diagnostics_and_firewall_action_only_from_loopback_ui(self):
        status = {"supported": True, "profiles": ["Public"], "tcpAllowed": False, "udpAllowed": False}
        with (patch.object(myreader_pc_server, "detect_local_ipv4s", return_value=["10.234.92.131"]),
              patch.object(myreader_pc_server, "_firewall_status", return_value=status)):
            result = self.json_request("GET", "/api/lan/diagnostics")
        self.assertEqual((self.index.device_id, self.port, [f"http://10.234.92.131:{self.port}"], [], status),
                         (result["deviceId"], result["port"], result["localUrls"], result["activeBridges"], result["firewall"]))
        with patch.object(myreader_pc_server, "_fix_firewall", return_value={"ok": True, "message": "ok"}) as fix:
            for headers in ({"Host": "10.234.92.131"}, {"Origin": "http://untrusted.example"}):
                self.json_request("POST", "/api/lan/fix-firewall", "{}", headers=headers, expected=403)
            fix.assert_not_called()
            self.assertTrue(self.post("/api/lan/fix-firewall", {})["ok"])
            fix.assert_called_once_with(self.port)

    def test_firewall_script_has_fixed_scoped_rules_and_uac_fallback(self):
        with (patch.object(sys, "platform", "win32"), patch.object(myreader_pc_server, "_windows_powershell") as run):
            run.return_value.returncode = 0
            self.assertTrue(myreader_pc_server._fix_firewall(18923)["ok"])
            script, = run.call_args.args
            self.assertIn("$options.Verb = 'RunAs'", script)
            self.assertIn("Get-NetFirewallRule -PolicyStore ActiveStore", script)
            encoded = re.search(r"'-EncodedCommand', '([\w+/=]+)'", script)[1]
            add_script = base64.b64decode(encoded).decode("utf-16-le")
            self.assertIn(r'\System32\netsh.exe" advfirewall firewall add rule', add_script)
            for name, protocol, port in (("MyReader Desktop Port 18923", "TCP", 18923),
                                         ("MyReader Desktop Discovery 18924", "UDP", 18924)):
                self.assertIn(name, add_script)
                self.assertIn(f"dir=in action=allow protocol={protocol} localport={port} profile=any remoteip=localsubnet",
                              add_script)
            run.return_value.returncode = 1
            self.assertFalse(myreader_pc_server._fix_firewall(18923)["ok"])

    def test_reverse_bridge_catalog_range_post_direct_transition_removal_and_shutdown(self):
        content = bytes(range(256)) * 768
        (self.root / "bridge.mp4").write_bytes(content)
        self.index.rescan()
        item, = self.json_request("GET", "/api/catalog")
        commands, responses = Queue(), Queue()
        handshakes, polls = Queue(), Queue()
        stop_phone = threading.Event()
        offline = threading.Event()
        direct = threading.Event()
        no_content = threading.Event()
        first_poll_lock = threading.Lock()

        class AndroidBridge(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def reply(self, status, payload=None):
                data = json.dumps(payload).encode() if payload is not None else b""
                with suppress(OSError):
                    self.send_response(status)
                    self.send_header("Content-Length", str(len(data)))
                    self.end_headers()
                    self.wfile.write(data)

            def do_GET(self):
                if self.path == "/api/file/mobile-video":
                    self.send_response(200)
                    self.send_header("Content-Length", str(len(content)))
                    self.send_header("Content-Type", "video/mp4")
                    self.end_headers()
                    self.wfile.write(content)
                    return
                self.reply(200, {"deviceName": "Phone", "deviceId": "phone", "port": self.server.server_port,
                                 "itemCount": 0})

            def do_POST(self):
                length = int(self.headers.get("Content-Length", 0))
                try:
                    body = self.rfile.read(length)
                except ConnectionError:
                    return
                if len(body) != length:  # Stopping a worker can interrupt its request body.
                    return
                if self.path == "/api/handshake":
                    handshakes.put(json.loads(body))
                    self.reply(200, {"ok": True, "directReachable": direct.is_set(), "bridgeSupported": True})
                elif self.path == "/api/bridge/poll":
                    polls.put(json.loads(body))
                    with first_poll_lock:
                        if not no_content.is_set():
                            no_content.set()
                            self.reply(204)
                            return
                    while not stop_phone.is_set():
                        if offline.is_set():
                            self.reply(503)
                            break
                        try:
                            command = commands.get(timeout=0.05)
                        except Empty:
                            continue
                        self.reply(200, command)
                        break
                elif self.path.startswith("/api/bridge/respond/"):
                    responses.put((self.path.rsplit("/", 1)[-1], self.headers, body))
                    self.reply(200, {"ok": True})
                else:
                    self.reply(404)

        phone = {"host": "127.0.0.1", "port": self.start_server(AndroidBridge)}
        self.addCleanup(stop_phone.set)

        def workers():
            return [worker for worker in threading.enumerate() if worker.name.startswith(
                f"MyReader bridge 127.0.0.1:{phone['port']} #")]

        def dispatch(req_id, method, path, headers=None, body=b""):
            commands.put(dict(reqId=req_id, method=method, path=path, headers=headers or {},
                              bodyBase64=base64.b64encode(body).decode()))
            response_id, received_headers, received_body = responses.get(timeout=5)
            self.assertEqual(req_id, response_id)
            return received_headers, received_body

        with allow_loopback_lan():
            with patch.object(myreader_pc_server, "detect_local_ipv4s", return_value=["10.234.92.131"]):
                paired = self.post("/api/lan/peers/add", phone)
            self.assertEqual("bridge", paired["linkMode"])
            payload = handshakes.get(timeout=5)
            peer_token = payload.pop("peerToken", "")
            self.assertTrue(len(peer_token) >= 16)
            expected_info = self.index.lan_device_info()
            self.assertEqual((self.port, [f"http://10.234.92.131:{self.port}"]),
                             (payload.pop("port"), payload.pop("candidateUrls")))
            self.assertTrue(0 < payload["freeSpaceBytes"] <= payload["totalSpaceBytes"])
            self.assertEqual({key: value for key, value in expected_info.items() if key != "freeSpaceBytes"},
                             {key: value for key, value in payload.items() if key != "freeSpaceBytes"})
            for _ in range(4):  # Three workers plus immediate repoll after 204.
                poll = polls.get(timeout=5)
                self.assertEqual({name: value for name, value in expected_info.items() if not name.endswith("Bytes")},
                                 {name: value for name, value in poll.items() if not name.endswith("Bytes")})
                self.assertTrue(0 < poll["freeSpaceBytes"] <= poll["totalSpaceBytes"])
            self.assertEqual(3, len(workers()))
            self.assertTrue(all(worker.daemon for worker in workers()))

            headers, body = dispatch("catalog", "GET", "/api/catalog")
            self.assertEqual(("200", [item]), (headers["X-Bridge-Status"], json.loads(body)))
            with patch.object(pc_engines.PcThumbnailManager, "_windows_shell_thumbnail", return_value=JPEG) as extract:
                headers, body = dispatch("video-thumb", "GET", f"/api/thumb/{item['id']}")
                self.assertEqual(("200", "image/jpeg", str(len(body))),
                                 (headers["X-Bridge-Status"], headers["X-Bridge-Content-Type"], headers["Content-Length"]))
                self.assertTrue(body.startswith(b"\xff\xd8\xff"))
                extract.assert_called_once_with(self.root / "bridge.mp4")
            route = f"/api/file/{item['id']}?from=bridge"
            headers, body = dispatch("range", "GET", route, {"rAnGe": "bytes=10-29", "Host": "untrusted.example"})
            self.assertEqual(("206", "video/mp4", f"bytes 10-29/{len(content)}", "bytes", "20", content[10:30]),
                             (headers["X-Bridge-Status"], headers["X-Bridge-Content-Type"],
                              headers["X-Bridge-Content-Range"], headers["X-Bridge-Accept-Ranges"],
                              headers["Content-Length"], body))
            end = pc_engines.CHUNK_SIZE * 2 + 9
            headers, body = dispatch("multi-chunk", "GET", route, {"Range": f"bytes=10-{end}"})
            self.assertEqual(("206", str(end - 9), content[10:end + 1]),
                             (headers["X-Bridge-Status"], headers["Content-Length"], body))
            headers, body = dispatch("head", "HEAD", route, {"Range": "bytes=10-29"})
            self.assertEqual(("206", "0", b""), (headers["X-Bridge-Status"], headers["Content-Length"], body))
            for req_id, blocked in (("blocked", "/static/app.js"), ("local-only", "/api/%6Can/fix-firewall"),
                                    ("storage-only", "/api/storage/%72elocate")):
                headers, body = dispatch(req_id, "POST", blocked)
                self.assertEqual(("403", b""), (headers["X-Bridge-Status"], body))
            progress = {"itemId": item["id"], "progress": 0.5, "lastPosition": 20, "totalUnits": 40,
                        "lastOpenedAt": myreader_pc_server.now_ms() + 1000}
            headers, body = dispatch("progress", "POST", "/api/progress", {"Content-Type": "application/json"},
                                     json.dumps(progress).encode())
            self.assertEqual(("200", {"updated": True}), (headers["X-Bridge-Status"], json.loads(body)))
            start_version = self.json_request("GET", "/api/library/version")["version"]
            metadata = {"peerBaseUrl": "", "itemId": "mobile-video", "fileName": "bridge-pulled.mp4",
                        "fileSizeBytes": len(content), "title": "Bridge pull"}
            headers, body = dispatch("pull", "POST", "/api/lan/pull-item", body=json.dumps(metadata).encode())
            self.assertEqual(("200", len(content)), (headers["X-Bridge-Status"], json.loads(body)["savedBytes"]))
            self.assertEqual(content, (self.root / "移动端转存" / "bridge-pulled.mp4").read_bytes())
            headers, body = dispatch("upload", "POST", "/api/upload", {"X-File-Name": "bridge-small.txt"}, b"small")
            self.assertEqual(("200", 5), (headers["X-Bridge-Status"], json.loads(body)["savedBytes"]))
            self.assertEqual(start_version + 2, self.json_request("GET", "/api/library/version")["version"])
            self.assertTrue(self.json_request("GET", "/api/lan/peers")["peers"][0]["bridgeActive"])
            self.assertEqual([phone | {"mode": "bridge", "state": "connected"}], self.index.bridges.diagnostics())

            offline.set()
            wait_for(lambda: not self.index.lan.list_peers()[0]["bridgeActive"])
            offline.clear()
            headers, body = dispatch("reconnected", "GET", "/api/catalog")
            self.assertEqual("200", headers["X-Bridge-Status"])
            self.assertIn(item["id"], {record["id"] for record in json.loads(body)})
            self.assertTrue(self.index.lan.list_peers()[0]["bridgeActive"])

            direct.set()
            peer = self.post("/api/lan/handshake-peer", phone)["peer"]
            self.assertEqual(("direct", False, []), (peer["linkMode"], peer["bridgeActive"], workers()))
            direct.clear()
            self.assertEqual("bridge", self.post("/api/lan/handshake-peer", phone)["peer"]["linkMode"])
            self.assertEqual(3, len(workers()))
            self.assertTrue(self.post("/api/lan/peers/remove", phone)["removed"])
            self.assertEqual([], workers())

            self.post("/api/lan/peers/add", phone)
            self.assertEqual(3, len(workers()))
            self.index.close()
            self.assertEqual([], workers())
            self.assertEqual([], self.index.bridges.diagnostics())

    def test_embedded_startup_handshakes_saved_peers_using_bound_port(self):
        received = Queue()

        class Phone(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def send_json(self, payload):
                data = json.dumps(payload).encode()
                self.send_response(200)
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def do_GET(self):
                self.send_json({"deviceName": "Saved phone", "port": self.server.server_port, "itemCount": 1})

            def do_POST(self):
                received.put((self.path, json.loads(self.rfile.read(int(self.headers["Content-Length"])))))
                self.send_json({"ok": True, "directReachable": True, "bridgeSupported": True})

        phone_port = self.start_server(Phone)
        with allow_loopback_lan():
            self.index.lan.probe_peer("127.0.0.1", phone_port)
            with patch.object(myreader_pc_server, "detect_local_ipv4s", return_value=["10.234.92.131"]):
                handle = start_embedded_server([self.root], port=0, enable_beacon=False)
                self.addCleanup(handle.stop)
                path, payload = received.get(timeout=5)
            self.assertEqual(("/api/handshake", handle.port, [f"http://10.234.92.131:{handle.port}"]),
                             (path, payload["port"], payload["candidateUrls"]))
            wait_for(lambda: handle.index.lan.list_peers()[0]["linkMode"] == "direct")
            handle.stop()
            self.assertFalse(handle.index._handshake_thread.is_alive())


class SprintAApiTests(HttpTests):
    def setUp(self):
        super().setUp()
        loopback_patch = allow_loopback_lan()
        loopback_patch.start()
        self.addCleanup(loopback_patch.stop)

    def post(self, route, body, expected=200):
        return self.json_request("POST", route, json.dumps(body), {"Content-Type": "application/json"}, expected=expected)

    def make_peer(self, serve):
        class PeerHandler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def reply(self, value, status=200, mime="application/json"):
                data = value if isinstance(value, bytes) else json.dumps(value).encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", mime)
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def dispatch(self):
                serve(self)

            do_GET = do_POST = dispatch

        return self.start_server(PeerHandler)

    def test_online_reading_list_merges_sorts_deletes_and_survives_restart(self):
        route = "/api/novel/reading-list"
        self.assertEqual({"items": []}, self.json_request("GET", route))
        novel = {"sourceId": "fixture-novel", "bookUrl": "https://reader.example/books/中文?v=1&edition=2",
                 "title": "Test Novel", "sourceName": "Fixture", "sourceType": 0, "author": "Author",
                 "coverUrl": "https://reader.example/cover.jpg"}
        manga = {"sourceId": "fixture-comic", "bookUrl": "https://reader.example/manga/2", "title": "Test Manga",
                 "sourceType": 2, "lastChapterUrl": "https://reader.example/chap/2", "lastChapterTitle": "Manga Chapter",
                 "lastChapterIndex": 9, "lastOffset": 37, "totalChapters": 50}
        identity = {key: novel[key] for key in ("sourceId", "bookUrl")}
        reading = {"lastChapterUrl": "https://reader.example/c/2", "lastChapterTitle": "Chapter Two",
                   "lastChapterIndex": 1, "lastOffset": 0.375, "totalChapters": 20}
        with patch.object(myreader_pc_server, "now_ms", side_effect=[100, 200, 300, 400, 500, 600, 700]):
            favorite = self.post(route, dict(novel, isFavorite=True))
            self.assertEqual((f"{novel['sourceId']}|{novel['bookUrl']}", "", 0, 100),
                             (favorite["key"], favorite["lastChapterUrl"], favorite["lastOffset"], favorite["updatedAt"]))
            progress = self.post(route, identity | reading)
            self.assertEqual(favorite | reading | {"updatedAt": 200, "lastReadAt": 200}, progress)
            comic = self.post(route, manga)
            self.assertEqual([progress, comic], self.json_request("GET", route)["items"])
            pinned_comic = self.post(route, {"sourceId": manga["sourceId"], "bookUrl": manga["bookUrl"], "isFavorite": True})
            self.assertEqual((37, 300), (pinned_comic["lastOffset"], pinned_comic["lastReadAt"]))
            self.assertEqual([pinned_comic, progress], self.json_request("GET", route)["items"])
            resumed = self.post(route, identity | {"lastChapterIndex": 4, "totalChapters": 23})
            self.assertEqual((reading["lastChapterUrl"], 0.375, 4),
                             (resumed["lastChapterUrl"], resumed["lastOffset"], resumed["lastChapterIndex"]))
            edited = self.post(route, identity | {"lastChapterUrl": "https://reader.example/c/3", "isFavorite": False})
            self.assertEqual(0, edited["lastOffset"])
        self.post(route, identity | {"lastOffset": 1.1}, expected=400)
        self.post(route, manga | {"lastOffset": 1.5}, expected=400)
        self.assertEqual([pinned_comic, edited], self.json_request("GET", route)["items"])
        delete = route + "?" + urlencode({"key": favorite["key"]})
        self.assertEqual({"ok": True, "removed": True}, self.json_request("DELETE", delete))
        self.assertEqual({"ok": True, "removed": False}, self.json_request("DELETE", delete))
        with closing(PcLibraryIndex(self.root, [self.extra], "Reloaded", config_file=self.config_file)) as reloaded:
            self.assertEqual([pinned_comic], reloaded.online_reads())

    def test_mangadex_multi_page_language_priority_and_quality_endpoints(self):
        source_id = "builtin_comic_mangadex"

        def uid(n):
            return f"00000000-0000-0000-0000-{n:012d}"

        def chapter(n, number, lang):
            return {"id": uid(n), "attributes": {"chapter": number, "translatedLanguage": lang, "pages": 4}}

        releases = {"ja": chapter(1, "1", "ja"), "en": chapter(2, "1.0", "en"),
                    "zh-hk": chapter(3, "1", "zh-hk"), "zh": chapter(4, "1.0", "zh")}
        offsets = []

        def mangadex(path, _deadline):
            if path.startswith("/at-home/server/"):
                self.assertEqual("/at-home/server/" + uid(4), path)
                return {"baseUrl": "https://cdn.mangadex.org/", "chapter": {
                    "hash": "hash", "dataSaver": ["small 1.jpg"], "data": ["large 1.jpg"]}}
            query = parse_qs(urlsplit(path).query)
            self.assertEqual((["100"], ["0"]), (query["limit"], query["includeExternalUrl"]))
            offset = int(query["offset"][0])
            languages = query["translatedLanguage[]"]
            offsets.append((languages, offset))
            if len(languages) == 1:
                lang, = languages
                return {"data": [releases[lang]], "total": 1}
            self.assertEqual(["zh", "zh-hk", "en", "ja"], languages)
            if offset == 0:
                return {"data": [releases["ja"], releases["en"], releases["zh-hk"]], "total": 1000}
            entries = [chapter(n, str(n), "ja") for n in range(offset, offset + 100)]
            if offset == 100:
                entries[0] = releases["zh"]
            return {"data": entries, "total": 1000}

        book = {"sourceId": source_id, "bookUrl": f"https://api.mangadex.org/manga/{uid(999)}"}
        with patch.object(PcWebNovelScraper, "_mangadex_json", side_effect=mangadex):
            chapters = self.post("/api/novel/chapters", book)["chapters"]
            self.assertEqual([0, 100, 200, 300, 400], [offset for _, offset in offsets])
            self.assertEqual(400, len(chapters))
            self.assertTrue(chapters[0]["url"].endswith(uid(4)))
            self.assertTrue(chapters[-1]["url"].endswith(uid(499)))
            for lang, release in releases.items():
                with self.subTest(lang=lang):
                    chosen, = self.post("/api/novel/chapters", book | {"lang": lang})["chapters"]
                    self.assertTrue(chosen["url"].endswith(release["id"]))
                    self.assertEqual(([lang], 0), offsets[-1])
            request = {"sourceId": source_id, "chapterUrl": chapters[0]["url"]}
            for quality, folder, name in (({}, "data-saver", "small"), ({"quality": "data"}, "data", "large")):
                payload = self.post("/api/novel/chapter-content", request | quality)
                self.assertEqual([f"https://cdn.mangadex.org/{folder}/hash/{name}%201.jpg"], payload["images"])
        self.post("/api/novel/chapters", book | {"lang": "de"}, expected=400)
        self.post("/api/novel/chapter-content", request | {"quality": "other"}, expected=400)
        with patch.object(PcWebNovelScraper, "_mangadex_json", return_value={"data": [], "total": 400}) as empty:
            self.assertEqual([], self.post("/api/novel/chapters", book)["chapters"])
            self.assertEqual(1, empty.call_count)

    def test_legado_toc_text_and_images_follow_relative_links_skip_cycles_and_enforce_caps(self):
        base = "https://reader.example"
        toc = {"chapterList": "#toc a", "chapterName": "text", "chapterUrl": "href", "nextTocUrl": ".next@href"}
        novel = {"bookSourceName": "Novel fixture", "bookSourceUrl": base, "ruleToc": toc,
                 "ruleBookInfo": {"tocUrl": ".toc-entry@href"},
                 "ruleContent": {"content": "#prose@html", "nextContentUrl": ".next@href"}}
        comic = {"bookSourceName": "Comic fixture", "bookSourceUrl": base, "bookSourceType": 2,
                 "ruleContent": {"content": "#pages img@src", "nextContentUrl": ".next@href"}}
        sources = self.post("/api/novel/import-legado", {"jsonText": json.dumps([novel, comic])})["sources"]
        ids = {source["name"]: source["id"] for source in sources}
        novel_id, comic_id = ids["Novel fixture"], ids["Comic fixture"]
        parsed = self.index.novel_source(novel_id)
        self.assertEqual(".next@href", parsed["ruleToc"]["nextTocUrl"])
        self.assertEqual(".next@href", parsed["ruleContent"]["nextContentUrl"])
        calls = []

        def fetch(url, *_args, **_kwargs):
            calls.append(url.removeprefix(base))
            path = urlsplit(url).path
            if path == "/book":
                page = '<a class="toc-entry" href="toc/1">TOC</a>'
            else:
                section, number = path.strip("/").split("/")
                i = int(number)
                cycle = '<a class="next" href="1#back">Back to one</a>' if i != 1 else ''
                more = f'<a class="next" href="{i + 1}">Next</a>'
                if section == "toc":
                    page = (f'<div id="toc"><a href="/read/{max(i - 1, 1)}">Overlap</a>'
                            f'<a href="/read/{i}">Chapter {i}</a></div>{cycle}{more}')
                elif section == "read":
                    page = f'<div id="prose"><p>Paragraph {i}</p></div>{cycle}{more}'
                else:
                    page = f'<div id="pages"><img src="/shared.jpg"><img src="//images.example/{i}.png"></div>{cycle}{more}'
            return url, page.encode(), Message()

        with patch.object(pc_engines, "_public_fetch", side_effect=fetch):
            result = self.post("/api/novel/chapters", {"sourceId": novel_id, "bookUrl": base + "/book"})
            self.assertEqual([f"{base}/read/{i}" for i in range(1, 9)], [chapter["url"] for chapter in result["chapters"]])
            self.assertEqual(["/book", *(f"/toc/{i}" for i in range(1, 9))], calls)
            calls.clear()
            text = self.post("/api/novel/chapter-content", {"sourceId": novel_id, "chapterUrl": base + "/read/1"})
            self.assertEqual("\n\n".join(f"Paragraph {i}" for i in range(1, 7)), text["content"])
            self.assertEqual([f"/read/{i}" for i in range(1, 7)], calls)
            calls.clear()
            images = self.post("/api/novel/chapter-content", {"sourceId": comic_id, "chapterUrl": base + "/manga/1"})
            self.assertEqual([base + "/shared.jpg", *(f"https://images.example/{i}.png" for i in range(1, 7))], images["images"])
            self.assertEqual([f"/manga/{i}" for i in range(1, 7)], calls)

    def test_health_check_reports_search_toc_content_statuses_and_disables_a_batch(self):
        names = ("ok", "nohits", "notoc", "nobody", "timeout", "error")
        barrier = threading.Barrier(len(names), timeout=3)
        start_deadlines = {}
        entries = [{"bookSourceName": name, "bookSourceUrl": f"https://{name}.example", "searchUrl": "/s?q={{key}}",
                    "enabled": name != "ok", "ruleSearch": {"bookList": ".book", "name": "text", "bookUrl": "href"},
                    "ruleToc": {"chapterList": ".chapter", "chapterName": "text", "chapterUrl": "href"},
                    "ruleContent": {"content": "#prose@html"}} for name in names]
        sources = self.post("/api/novel/import-legado", {"jsonText": json.dumps(entries)})["sources"]
        ids = {source["name"]: source["id"] for source in sources if source["name"] in names}

        def fetch(url, deadline, *_args, **_kwargs):
            parsed = urlsplit(url)
            name = parsed.hostname.split(".")[0]
            if parsed.path == "/s":
                start_deadlines[name] = deadline
                self.assertEqual({"q": ["剑来"]}, parse_qs(parsed.query))
                barrier.wait()
                if name == "error":
                    raise OSError("unavailable")
                page = '' if name == "nohits" else '<a class="book" href="/book">Novel</a>'
            else:
                self.assertEqual(start_deadlines[name], deadline)
                if parsed.path == "/book":
                    page = '' if name == "notoc" else '<a class="chapter" href="/read">Chapter</a>'
                else:
                    if name == "timeout":
                        raise URLError(TimeoutError("stalled"))
                    page = '' if name == "nobody" else '<div id="prose">Actual content</div>'
            return url, page.encode(), Message()

        route = "/api/novel/health-check"
        with patch.object(pc_engines, "_public_fetch", side_effect=fetch):
            result = self.post(route, {"sourceIds": list(ids.values()), "keyword": "剑来"})["results"]
        expected = {"ok": ("ok", "content"), "nohits": ("empty", "search"), "notoc": ("empty", "toc"),
                    "nobody": ("empty", "content"), "timeout": ("timeout", "content"), "error": ("error", "search")}
        self.assertEqual(expected, {row["name"]: (row["status"], row["stage"]) for row in result})
        for row in result:
            self.assertEqual(ids[row["name"]], row["id"])
            self.assertTrue(0 <= row["latencyMs"] <= 8000)
            self.assertTrue(row["detail"])
        self.post(route, {"sourceIds": [ids["ok"]] * 25, "keyword": "剑来"}, expected=400)
        self.post(route, {"sourceIds": ["unknown"], "keyword": "剑来"}, expected=404)
        self.post("/api/novel/sources/disable", {"sourceIds": [ids["notoc"], ids["error"]]})
        self.assertFalse(self.index.novel_source(ids["notoc"])["enabled"])
        self.assertFalse(self.index.novel_source(ids["error"])["enabled"])
        self.assertTrue(self.index.novel_source(ids["nohits"])["enabled"])

    def test_latest_handoff_uses_in_memory_reads_and_modern_peer_without_catalog(self):
        route = "/api/handoff/latest"
        sample, _, _ = self.add_sample()
        self.assertIsNone(self.json_request("GET", route))
        timestamp = sample["lastOpenedAt"] + 100
        update = {"itemId": sample["id"], "lastOpenedAt": timestamp, "lastPosition": 1250, "totalUnits": 5000, "progress": 0.25}
        self.assertTrue(self.post("/api/progress", update)["updated"])
        with patch.object(self.index, "_scan_items", side_effect=AssertionError("Handoff scanned the library")):
            latest = self.json_request("GET", route)
        self.assertEqual(update | {key: sample[key] for key in ("title", "mediaType", "fileSizeBytes", "folderTag")}
                         | {"deviceName": "Test PC", "deviceId": self.index.device_id}, latest)
        requests = []
        newest = dict(latest, itemId="phone item", title="Android Book", deviceId="android", deviceName="Android",
                      mediaType="WORD", lastOpenedAt=timestamp + 1)
        peer_item = {"item": newest}

        def serve(request):
            requests.append(request.path)
            if request.path == "/api/info":
                request.reply({"deviceName": "Android", "deviceId": "android", "port": request.server.server_port, "itemCount": 1})
            elif request.path == route:
                request.reply(peer_item)
            else:
                request.reply(None, 404)

        port = self.make_peer(serve)
        self.index.lan.probe_peer("127.0.0.1", port)
        choice = self.json_request("GET", "/api/lan/handoff")
        self.assertEqual("android", choice["peer"]["deviceId"])
        self.assertEqual((True, newest | {"id": "phone item"}, f"http://127.0.0.1:{port}/api/file/phone%20item"),
                         (choice["available"], choice["item"], choice["streamUrl"]))
        peer_item["item"] = None
        self.assertEqual({"available": False}, self.json_request("GET", "/api/lan/handoff"))
        self.assertEqual(["/api/info", route, route], requests)

    def test_pc_push_to_phone_sends_dtos_bookmarks_and_no_file_bytes(self):
        first = self.upload("first.txt", b"first content")
        second = self.upload("second.txt", b"second content")
        self.post("/api/progress", {"itemId": first["id"], "lastPosition": 8, "totalUnits": 16, "progress": 0.5})
        bookmark = self.post(f"/api/bookmarks/{first['id']}", {"label": "Bookmark", "position": 8})
        received = []
        fail_id = set()

        def serve(request):
            if request.path == "/api/info":
                request.reply({"deviceName": "Phone", "deviceId": "android", "port": request.server.server_port, "itemCount": 0})
            elif request.path == "/api/lan/pull-from-pc" and request.command == "POST":
                payload = json.loads(request.rfile.read(int(request.headers["Content-Length"])))
                received.append(payload)
                if payload["item"]["id"] in fail_id:
                    request.reply({"ok": False}, 503)
                else:
                    request.reply({"ok": True, "queued": True}, 202)
            else:
                request.reply(None, 404)

        port = self.make_peer(serve)
        self.index.lan.probe_peer("127.0.0.1", port)
        route = "/api/lan/push-to-peer"
        peer = {"host": "127.0.0.1", "port": port}
        self.post(route, peer | {"itemIds": [first["id"], "missing"]}, expected=404)
        self.assertEqual([], received)
        single = self.post(route, peer | {"itemIds": [first["id"]]})
        self.assertEqual({"ok": True, "results": [{"itemId": first["id"], "ok": True}]}, single)
        current = {item["id"]: item for item in self.index.catalog_dtos()}
        self.assertEqual({"pcBaseUrl": f"http://127.0.0.1:{self.port}", "pcDeviceId": self.index.device_id,
                          "pcDeviceName": "Test PC", "item": current[first["id"]], "bookmarks": [bookmark]}, received[0])
        self.assertEqual(0.5, received[0]["item"]["progress"])
        fail_id.add(first["id"])
        batch = self.post(route, peer | {"itemIds": [first["id"], second["id"], second["id"]]})
        self.assertFalse(batch["ok"])
        self.assertEqual([(first["id"], False), (second["id"], True)],
                         [(result["itemId"], result["ok"]) for result in batch["results"]])
        self.assertEqual((current[second["id"]], []), (received[-1]["item"], received[-1]["bookmarks"]))
        self.assertEqual(3, len(received))
        self.post(route, peer | {"host": "8.8.8.8", "itemIds": [first["id"]]}, expected=403)

    def test_batch_folder_and_remote_download_preserve_metadata_and_report_partial_failure(self):
        sample, _, _ = self.add_sample()
        ids = [sample["id"], self.upload("article.txt", b"hello")["id"]]
        self.post("/api/library/folder", {"itemIds": [ids[0], "missing"], "folderTag": "Archive"}, expected=404)
        self.assertEqual(sample["folderTag"], self.index._items_by_id[ids[0]]["folderTag"])
        assigned = self.post("/api/library/folder", {"itemIds": ids, "folderTag": "Archive"})["items"]
        self.assertEqual([(item_id, "Archive") for item_id in ids], [(item["id"], item["folderTag"]) for item in assigned])
        files = {"one": b"chapter one", "two": b"chapter two"}
        marks = [{"label": "mark", "position": 3}]
        calls = Counter()

        def serve(request):
            calls[request.path] += 1
            if request.path == "/api/catalog":
                request.reply([{"id": item_id, "title": item_id, "mediaType": "TEXT", "fileSizeBytes": len(content),
                                "lastPosition": 3, "totalUnits": 10, "progress": 0.3, "lastOpenedAt": 100}
                               for item_id, content in files.items()])
            elif request.path.startswith("/api/bookmarks/"):
                request.reply(marks)
            else:
                request.reply(files[request.path.rsplit("/", 1)[1]], mime="text/plain")

        port = self.make_peer(serve)
        task_id = self.post("/api/lan/pull", {"host": "127.0.0.1", "port": port, "itemIds": ["one", "missing", "two"]})["taskId"]
        task = wait_for(lambda: next((task for task in self.index.tasks.list_tasks()
                                      if task["id"] == task_id and task["status"] != "RUNNING"), None))
        self.assertEqual(("COMPLETED", 1), (task["status"], task["progress"]))
        self.assertIn("2 / 3", task["resultMessage"])
        self.assertEqual(1, calls["/api/catalog"])
        downloaded = {item["title"]: item for item in self.index.catalog_dtos() if item["title"] in files}
        self.assertEqual(set(files), set(downloaded))
        for title, item in downloaded.items():
            mark, = self.index.get_bookmarks(item["id"])
            self.assertEqual(marks[0], {key: mark[key] for key in marks[0]})
            self.assertEqual((0.3, files[title]), (item["progress"], self.index.item_path(item["id"]).read_bytes()))

    def test_video_speed_accepts_range_preserves_other_settings_and_survives_restart(self):
        route = "/api/settings"
        self.assertEqual(1.0, self.json_request("GET", route)["videoSpeed"])
        self.assertEqual(0.5, self.post(route, {"videoSpeed": 0.5})["videoSpeed"])
        self.assertEqual(3.0, self.post(route, {"videoSpeed": 3.0})["videoSpeed"])
        self.assertEqual(1.75, self.post(route, {"videoSpeed": 1.75, "hideCovers": True})["videoSpeed"])
        for invalid in (0.49, 3.01, True, "1.5", None, float("nan")):
            with self.subTest(invalid=invalid):
                self.post(route, {"videoSpeed": invalid}, expected=400)
        with closing(PcLibraryIndex(self.root, [self.extra], "Reloaded", config_file=self.config_file)) as reloaded:
            port = self.start_server(make_handler(reloaded, 0, static_dir=self.static))
            self.port = port
            self.assertEqual({"videoSpeed": 1.75, "hideCovers": True}, self.json_request("GET", route))


class SprintBApiTests(HttpTests):
    def test_pdfjs_distribution_is_served_from_local_static_storage(self):
        static = myreader_pc_server.STATIC_DIR
        self.port = self.start_server(make_handler(self.index, 0, static_dir=static))
        vendor = "vendor/pdfjs/"
        for asset in ("pdf.min.mjs", "pdf.worker.min.mjs", "pdf_viewer.mjs", "pdf_viewer.css", "LICENSE",
                      "cmaps/Adobe-Japan1-UCS2.bcmap", "standard_fonts/LiberationSans-Regular.ttf"):
            with self.subTest(asset=asset):
                path = vendor + asset
                status, headers, data = self.request("GET", "/static/" + path)
                self.assertEqual(200, status)
                self.assertTrue(data)
                self.assertEqual((static / path).read_bytes(), data)
                if asset.endswith(".mjs"):
                    self.assertIn(headers.get_content_type(), ("text/javascript", "application/javascript"))
                    self.assertGreater(len(data), 100_000)
        readers = self.request("GET", "/static/readers.js")[2].decode("utf-8")
        self.assertTrue("/static/vendor/pdfjs/" in readers, "reader should load the local PDF.js distribution")
        self.assertIsNone(re.search(r"https?://[^\s'\"]+(?:pdfjs-dist|pdf\.(?:worker\.)?min\.(?:mjs|js))", readers))

    def test_catalog_requests_use_memory_and_explicit_refresh_replaces_indexed_state(self):
        original, file_path, data = self.add_sample()
        file_path.unlink()
        new_path = self.extra / "External.txt"
        new_path.write_bytes(data)
        with (patch.object(self.index, "rescan", side_effect=AssertionError("catalog attempted a rescan")),
              patch.object(self.index, "_scan_items", side_effect=AssertionError("catalog touched the filesystem"))):
            for _ in range(3):
                self.assertEqual([original], self.json_request("GET", "/api/catalog"))
        refreshed = self.json_request("POST", "/api/library/rescan")
        current, = refreshed["items"]
        self.assertEqual((1, "External", len(data)), (refreshed["count"], current["title"], current["fileSizeBytes"]))
        self.assertNotEqual(original["id"], current["id"])
        self.assertEqual([current], self.json_request("GET", "/api/catalog"))

    def test_background_scan_updates_external_changes_and_stops_with_embedded_server(self):
        with (patch.object(PcLibraryIndex, "SCAN_INTERVAL_SECONDS", 0.05),
              patch("pc_watcher._WindowsApi", side_effect=OSError("Directory notifications unavailable")),
              patch.object(myreader_pc_server, "DISCOVERY_UDP_PORT", 0)):
            handle = start_embedded_server([self.root], port=0, enable_beacon=False, config_file=self.config_file)
            self.addCleanup(handle.stop)
            self.port = handle.port
            initial = self.json_request("GET", "/api/version")
            path = self.root / "Added.txt"
            path.write_bytes(b"original")
            current, = wait_for(lambda: self.json_request("GET", "/api/catalog"))
            self.assertEqual(("Added", len(b"original")), (current["title"], current["fileSizeBytes"]))
            self.assertGreater(self.json_request("GET", "/api/version")["libraryVersion"], initial["libraryVersion"])
            path.write_bytes(b"another number of bytes")

            def changed_in_place():
                item, = self.json_request("GET", "/api/catalog")
                return item if item["fileSizeBytes"] != current["fileSizeBytes"] else None

            edited = wait_for(changed_in_place)
            self.assertEqual((current["id"], path.stat().st_size), (edited["id"], edited["fileSizeBytes"]))
            path.unlink()
            wait_for(lambda: not self.json_request("GET", "/api/catalog"))
            self.assertEqual(initial["progressVersion"], self.json_request("GET", "/api/version")["progressVersion"])
            handle.stop()
            self.assertFalse(handle.index._scan_thread.is_alive())

    @unittest.skipUnless(sys.platform == "win32", "ReadDirectoryChangesW requires Windows")
    def test_windows_directory_watcher_updates_subtree_without_full_scan(self):
        startup_reconciled = threading.Event()
        refresh = self.index._refresh_index

        def reconcile(**kwargs):
            refresh(**kwargs)
            startup_reconciled.set()

        with patch.object(self.index, "_refresh_index", side_effect=reconcile):
            self.index.start_index_refresh()
            self.assertTrue(startup_reconciled.wait(2))
        watcher = self.index._watcher
        self.assertEqual({self.root, self.extra}, watcher.active_roots)

        with patch.object(self.index, "_collect_scan", wraps=self.index._collect_scan) as scan:
            folder = self.root / "Changes" / "Nested"
            folder.mkdir(parents=True)
            source = folder / "Added.txt"
            source.write_bytes(b"hello")
            hidden = folder / ".hidden"
            hidden.mkdir()
            (hidden / "Hidden.txt").write_bytes(b"ignored")
            vault = self.root / ".myreader_vault"
            vault.mkdir(exist_ok=True)
            (vault / "Ignored.txt").write_bytes(b"ignored")

            def items():
                return {item["title"]: item for item in self.index.catalog_dtos()}

            added = wait_for(lambda: items().get("Added"))
            self.assertEqual("Changes/Nested", added["folderTag"])
            source.write_bytes(b"hello again")
            wait_for(lambda: items().get("Added", {}).get("fileSizeBytes") == len(b"hello again"))
            self.assertEqual(added["id"], items()["Added"]["id"])
            renamed = folder / "Renamed.txt"
            source.rename(renamed)
            wait_for(lambda: set(items()) == {"Renamed"})
            renamed.unlink()
            wait_for(lambda: not items())

            self.assertGreaterEqual(scan.call_count, 4)
            self.assertTrue(all(call.kwargs.get("starts") for call in scan.call_args_list), scan.call_args_list)

        started = time.monotonic()
        self.index.close()
        self.assertLess(time.monotonic() - started, 1.5)
        self.assertFalse(watcher.active_roots)
        self.assertFalse(self.index._scan_thread.is_alive())

    def test_reading_progress_has_its_own_version_and_incremental_response(self):
        (self.root / "First.pdf").write_bytes(b"first")
        (self.root / "Second.pdf").write_bytes(b"second")
        self.index.rescan()
        items = {item["title"]: item for item in self.json_request("GET", "/api/catalog")}
        first, second = items["First"], items["Second"]
        timestamp = max(first["lastOpenedAt"], second["lastOpenedAt"]) + 1000
        initial = self.json_request("GET", "/api/version")
        self.assertEqual(initial, self.json_request("GET", "/api/library/version"))
        base = initial["progressVersion"]
        self.assertEqual({"progressVersion": base, "reset": True, "items": []}, self.json_request("GET", "/api/progress"))

        def save(item, page, timestamp, ratio):
            fields = {"lastPosition": page, "totalUnits": 15, "progress": ratio, "lastOpenedAt": timestamp}
            update = dict(fields, itemId=item["id"])
            result = self.json_request("POST", "/api/progress", json.dumps(update), {"Content-Type": "application/json"})
            return result["updated"], dict(fields, id=item["id"])

        changed, first_row = save(first, 3, timestamp, 0.2)
        self.assertTrue(changed)
        changed, last_page = save(second, 15, timestamp + 1, 1.0)
        self.assertTrue(changed)
        self.assertFalse(save(second, 14, timestamp - 1, 14 / 15)[0])
        self.assertEqual(initial | {"progressVersion": base + 2}, self.json_request("GET", "/api/version"))
        info = self.json_request("GET", "/api/info")
        self.assertEqual((initial["libraryVersion"], base + 2), (info["libraryVersion"], info["progressVersion"]))
        self.assertEqual({"progressVersion": base + 2, "reset": False, "items": [last_page]},
                         self.json_request("GET", f"/api/progress?since={base + 1}"))
        self.assertEqual({"progressVersion": base + 2, "reset": False, "items": []},
                         self.json_request("GET", f"/api/progress?since={base + 2}"))
        current = self.json_request("GET", "/api/progress")
        self.assertEqual((base + 2, True), (current["progressVersion"], current["reset"]))
        self.assertCountEqual([first_row, last_page], current["items"])
        entries = {item["id"]: item for item in self.json_request("GET", "/api/catalog")}
        self.assertEqual(last_page, {key: entries[second["id"]][key] for key in last_page})

    def test_epub_chapter_html_embeds_safe_local_assets_only(self):
        png = png_image(1, 1)
        gif = base64.b64decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7")
        webp = base64.b64decode("UklGRiIAAABXRUJQVlA4IBYAAAAwAQCdASoBAAEADsD+JaQAA3AAAAAA")
        svg = (b'<svg xmlns="http://www.w3.org/2000/svg" width="24" height="24">'
               b'<rect width="24" height="24" fill="red"/>'
               b'<script type="application/json">{"marker":"svg-metadata"}</script></svg>')
        archive = write_epub(self.base / "book.epub", {
            "OPS/chap/one page.xhtml": (
                '<html><body><h1>Opening</h1><h4>Section</h4><p>First &amp; '
                '<strong>bold</strong> <em>italic</em>.</p><blockquote>Quotation</blockquote><hr/>'
                '<script type="application/json">{"marker":"chapter-metadata"}</script>'
                '<p onclick="" style="color: red">Plain paragraph</p><a href="javascript:">Keep text</a>'
                '<img src="../art/cover%20page.png" alt="Cover &amp; map" onload=""/>'
                '<svg xmlns:xlink="http://www.w3.org/1999/xlink"><image xlink:href="../art/vector.svg"/></svg>'
                '<img src="https://example.invalid/remote.png"/><img src="../art/notes.xhtml"/>'
                '</body></html>'
            ),
            "OPS/art/cover page.png": png, "OPS/art/sample.jpg": JPEG,
            "OPS/art/sample.gif": gif, "OPS/art/sample.webp": webp,
            "OPS/art/vector.svg": svg, "OPS/art/notes.xhtml": "<p>Not an image resource</p>",
            "OPS/../synthetic.png": png,
        })
        book = self.upload("Artwork.epub", archive.read_bytes())
        item_id = book["id"]
        before = set(self.root.rglob("*"))
        chapter = self.json_request("GET", f"/api/reader/text/{item_id}/chapter/0")
        html = chapter["html"]
        for fragment in ("<h1>Opening</h1>", "<h4>Section</h4>", "First &amp;", "<strong>bold</strong>",
                         "<em>italic</em>", "<blockquote>Quotation</blockquote>", "<hr", "Keep text", "Plain paragraph"):
            self.assertIn(fragment, html)
        for banned in ("<script", "chapter-metadata", "onclick", "onload", "style=", "javascript:",
                       "example.invalid", "notes.xhtml", "xlink:href"):
            self.assertNotIn(banned, html)
        route = f"/api/reader/epub/{item_id}/asset/"
        picture_routes = re.findall(r'<img[^>]*\bsrc="([^"]+)"', html)
        self.assertEqual([route + "OPS/art/cover%20page.png", route + "OPS/art/vector.svg"], picture_routes)
        for name, mime, image in (("cover%20page.png", "image/png", png), ("sample.jpg", "image/jpeg", JPEG),
                                  ("sample.gif", "image/gif", gif), ("sample.webp", "image/webp", webp)):
            with self.subTest(asset=name):
                status, headers, body = self.request("GET", route + "OPS/art/" + name)
                self.assertEqual((200, mime, image), (status, headers["Content-Type"], body))
        status, headers, body = self.request("GET", picture_routes[1])
        self.assertEqual((200, "image/svg+xml"), (status, headers.get_content_type()))
        self.assertIn(b"<rect", body)
        self.assertTrue(b"<script" not in body or "sandbox" in headers.get("Content-Security-Policy", ""))
        for invalid in ("OPS/art/missing.png", "OPS/art/notes.xhtml", "OPS/%2E%2E/synthetic.png",
                        "%2FOPS/art/cover%20page.png", "OPS%5Cart%5Ccover%20page.png"):
            with self.subTest(invalid=invalid):
                self.assertIn(self.request("GET", route + invalid)[0], (400, 404, 415))
        self.assertEqual(before, set(self.root.rglob("*")))

    def test_thumbnail_generation_caps_concurrency_at_two_and_reuses_results(self):
        routes = [f"/api/thumb/{self.upload(f'Cover {i}.mp4', bytes([i]))['id']}" for i in range(8)]
        active = peak = 0
        lock, two_ready, overflow, finish = threading.Lock(), threading.Event(), threading.Event(), threading.Event()

        def cover(path, media_type):
            nonlocal active, peak
            with lock:
                active += 1
                peak = max(active, peak)
                if active == 2:
                    two_ready.set()
                if active > 2:
                    overflow.set()
            try:
                self.assertTrue(finish.wait(4))
                return JPEG
            finally:
                with lock:
                    active -= 1

        with (patch.object(pc_engines.PcThumbnailManager, "_cover", side_effect=cover),
              patch.object(pc_engines, "Image", None), ThreadPoolExecutor(max_workers=len(routes)) as pool):
            requests = [pool.submit(self.request, "GET", route) for route in routes]
            try:
                self.assertTrue(two_ready.wait(3))
                self.assertFalse(overflow.wait(0.2))
            finally:
                finish.set()
            self.assertEqual([200] * len(routes), [request.result()[0] for request in requests])
        self.assertEqual(2, peak)
        with patch.object(pc_engines.PcThumbnailManager, "_cover", side_effect=AssertionError("cache missed")):
            self.assertEqual([JPEG] * len(routes), [self.request("GET", route)[2] for route in routes])

    def test_handshake_and_beacon_move_one_paired_repository_in_place(self):
        port = 18923
        first_host, second_host, third_host = "192.168.17.10", "192.168.18.10", "192.168.19.10"
        info = {"deviceId": "continuous-phone", "deviceName": "Phone", "port": port, "itemCount": 1}
        source = [first_host]
        accept = ThreadingHTTPServer.get_request

        def receive_request(server):
            connection, address = accept(server)
            return connection, (source[0], address[1])

        def handshake(body=None, headers=None):
            req_headers = {"Content-Type": "application/json"}
            if headers:
                req_headers.update(headers)
            return self.json_request("POST", "/api/handshake", json.dumps(body or info), req_headers)

        with (patch.object(ThreadingHTTPServer, "get_request", receive_request),
              patch.object(self.index.lan, "_json_request", return_value=info) as upstream):
            first_res = handshake(info | {"pairingCode": self.index.lan.pairing_code})
            auth_token = first_res["authToken"]
            self.assertEqual(f"http://{first_host}:{port}", first_res["reachableUrl"])
            original, = self.index.lan.list_peers()
            source[0] = second_host
            self.assertEqual(f"http://{second_host}:{port}", handshake(headers={"Authorization": f"Bearer {auth_token}"})["reachableUrl"])
            self.assertEqual([(first_host, port), (second_host, port)], [call.args[0] for call in upstream.call_args_list])
        paired, = self.json_request("GET", "/api/lan/peers")["peers"]
        self.assertEqual((second_host, original["pairedAt"], True), (paired["host"], paired["pairedAt"], paired["paired"]))

        with patch.object(self.index.lan, "_json_request", return_value=info | {"deviceId": "other-phone"}):
            self.index.lan._remember(third_host, port, info)
        self.assertEqual([paired], self.json_request("GET", "/api/lan/peers")["peers"])

        # Token-paired peers reject unauthenticated UDP beacon moves; moving IP requires authenticated handshake.
        latest = info | {"itemCount": 2}
        with patch.object(self.index.lan, "_json_request", return_value=latest):
            self.index.lan._remember(third_host, port, latest | {"app": "MyReaderLAN"})
        self.assertEqual([paired], self.json_request("GET", "/api/lan/peers")["peers"])
        source[0] = third_host
        with (patch.object(ThreadingHTTPServer, "get_request", receive_request),
              patch.object(self.index.lan, "_json_request", return_value=latest)):
            self.assertEqual(f"http://{third_host}:{port}",
                             handshake(latest, {"Authorization": f"Bearer {auth_token}"})["reachableUrl"])
        moved, = self.json_request("GET", "/api/lan/peers")["peers"]
        self.assertEqual((info["deviceId"], third_host, f"http://{third_host}:{port}", 2, original["pairedAt"]),
                         (moved["deviceId"], moved["host"], moved["baseUrl"], moved["itemCount"], moved["pairedAt"]))

        query = urlencode({"host": first_host, "port": port, "deviceId": info["deviceId"]})
        with patch.object(self.index.lan, "_json_request", return_value=[]) as upstream:
            self.assertEqual({"items": []}, self.json_request("GET", "/api/lan/peer-catalog?" + query))
            self.assertEqual(((third_host, port), "/api/catalog"), upstream.call_args.args)

        with closing(PcLibraryIndex(self.root, [self.extra], "Reloaded", config_file=self.config_file)) as restarted:
            restored, = restarted.lan.list_peers()
            self.assertEqual((moved["deviceId"], third_host, moved["pairedAt"]),
                             (restored["deviceId"], restored["host"], restored["pairedAt"]))

    def test_bridge_workers_retarget_by_device_id_after_beacon(self):
        polls = Queue()
        first_target, next_target = ("192.168.17.11", 18923), ("192.168.18.11", 18923)
        info = {"deviceId": "bridge-phone", "deviceName": "Phone", "port": first_target[1], "itemCount": 1}

        def observe_poll(bridge, lane):
            polls.put((bridge, lane))
            bridge._stop.wait(5)

        def query(target, route, *args, **kwargs):
            if route == "/api/info":
                return info
            self.assertEqual("/api/handshake", route)
            return {"ok": True, "directReachable": False, "bridgeSupported": True}

        def three_workers(target):
            observed = [polls.get(timeout=5) for _ in range(3)]
            bridge = observed[0][0]
            self.assertEqual({1, 2, 3}, {lane for _, lane in observed})
            self.assertTrue(all(worker_bridge is bridge for worker_bridge, _ in observed))
            self.assertEqual((target, self.port), (bridge.target, bridge.local_port))
            return bridge

        with (patch.object(pc_engines.PcReverseBridge, "_poll", new=observe_poll),
              patch.object(self.index.lan, "_json_request", side_effect=query),
              patch.object(myreader_pc_server, "detect_local_ipv4s", return_value=["192.168.17.1"])):
            body = json.dumps({"host": first_target[0], "port": first_target[1]})
            paired = self.json_request("POST", "/api/lan/peers/add", body, {"Content-Type": "application/json"})
            self.assertEqual("bridge", paired["linkMode"])
            old_bridge = three_workers(first_target)
            session_keys = tuple(self.index.bridges._peers)
            self.index.lan._remember(*next_target, info)
            new_bridge = three_workers(next_target)
            self.assertIsNot(old_bridge, new_bridge)
            self.assertEqual(session_keys, tuple(self.index.bridges._peers))
            self.assertTrue(old_bridge._stop.is_set())
            peer, = self.json_request("GET", "/api/lan/peers")["peers"]
            session, = self.index.bridges.diagnostics()
            self.assertEqual((next_target[0], "bridge", paired["pairedAt"]),
                             (peer["host"], peer["linkMode"], peer["pairedAt"]))
            self.assertEqual(next_target, (session["host"], session["port"]))
            self.index.lan._remember(*next_target, info)
            self.assertTrue(polls.empty())
            self.assertFalse(new_bridge._stop.is_set())


class SecurityAndVaultP0Tests(HttpTests):
    def test_no_wildcard_cors_across_desktop_lan_and_static_routes(self):
        item, _, _ = self.add_sample()
        (self.static / "app.js").parent.mkdir(parents=True, exist_ok=True)
        (self.static / "app.js").write_bytes(b"console.log('ok');")
        same_origin = f"http://127.0.0.1:{self.port}"
        for route in ("/api/info", "/api/catalog", f"/api/file/{item['id']}", "/static/app.js"):
            with self.subTest(origin=same_origin, route=route):
                status, headers, _ = self.request("GET", route, headers={"Origin": same_origin})
                self.assertEqual(200, status)
                self.assertIsNone(headers.get("Access-Control-Allow-Origin"))
            with self.subTest(origin="https://evil.example", route=route):
                status, headers, _ = self.request("GET", route, headers={"Origin": "https://evil.example"})
                self.assertEqual(200 if route == "/api/info" else (401 if route.startswith("/api/") else 403), status)
                self.assertIsNone(headers.get("Access-Control-Allow-Origin"))

    def test_pairing_code_bearer_auth_rate_limit_rotation_and_loopback_isolation(self):
        item, _, _ = self.add_sample()
        lan_headers = {"Host": "192.168.1.50", "Origin": "https://attacker.example"}
        self.assertEqual(401, self.request("GET", "/api/catalog", headers=lan_headers)[0])
        self.assertEqual(401, self.request("GET", f"/api/file/{item['id']}", headers=lan_headers)[0])

        valid_code = self.index.lan.pairing_code
        wrong_code = "000000" if valid_code != "000000" else "999999"
        for _ in range(5):
            code, _, _ = self.request(
                "POST",
                "/api/handshake",
                json.dumps({"deviceId": "bad-phone", "deviceName": "Bad", "port": 18923, "pairingCode": wrong_code}),
                {"Content-Type": "application/json", "Host": "192.168.1.50"},
            )
            self.assertEqual(401, code)
        # 6th attempt from same source is blocked even with the valid pairing code during lockout backoff.
        self.assertEqual(401, self.request(
            "POST",
            "/api/handshake",
            json.dumps({"deviceId": "bad-phone", "deviceName": "Bad", "port": 18923, "pairingCode": valid_code}),
            {"Content-Type": "application/json", "Host": "192.168.1.50"},
        )[0])

        self.index.lan._pairing_failures.clear()
        rotated = self.json_request("POST", "/api/lan/pairing-code/rotate", "{}", {"Content-Type": "application/json"})
        new_code = rotated["pairingCode"]
        self.assertRegex(new_code, r"^\d{6}$")
        self.assertNotEqual(valid_code, new_code)
        self.assertEqual(401, self.request(
            "POST",
            "/api/handshake",
            json.dumps({"deviceId": "good-phone", "deviceName": "Good", "port": 18923, "pairingCode": valid_code}),
            {"Content-Type": "application/json", "Host": "192.168.1.50"},
        )[0])
        paired = self.json_request(
            "POST",
            "/api/handshake",
            json.dumps({"deviceId": "good-phone", "deviceName": "Good", "port": 18923, "pairingCode": new_code}),
            {"Content-Type": "application/json", "Host": "192.168.1.50"},
        )
        token = paired["authToken"]
        self.assertEqual(200, self.request("GET", "/api/catalog", headers={"Host": "192.168.1.50", "Authorization": f"Bearer {token}"})[0])

        auth_lan = {"Host": "192.168.1.50", "Authorization": f"Bearer {token}", "Content-Type": "application/json"}
        for method, route in (
            ("DELETE", f"/api/file/{item['id']}"),
            ("POST", f"/api/reader/docx/{item['id']}"),
            ("GET", "/api/vault/items"),
            ("GET", "/api/notes"),
            ("POST", "/api/settings"),
            ("GET", "/api/storage/analyze"),
            ("POST", "/api/library/rescan"),
            ("GET", f"/api/reader/pptx/{item['id']}"),
        ):
            with self.subTest(method=method, route=route):
                self.assertEqual(403, self.request(method, route, body=b"{}" if method == "POST" else None, headers=auth_lan)[0])

    def test_reverse_bridge_allowlist_and_production_lan_networks_rejection(self):
        item, _, _ = self.add_sample()
        for bad_ip in ("127.0.0.1", "127.255.10.1", "::1", "169.254.169.254"):
            with self.subTest(bad_ip=bad_ip):
                with self.assertRaises(pc_engines.PeerAddressForbidden):
                    self.index.lan._lan_target(bad_ip, 18923)

        responded = []

        class MockBridge(pc_engines.PcReverseBridge):
            def _respond(self, req_id, status, upstream=None, *, head_only=False):
                payload = upstream.read() if upstream is not None and not head_only else b""
                responded.append((req_id, status, payload))

        bridge = MockBridge(("192.168.1.8", 18923), ("192.168.1.8", 18923), self.port, {"deviceId": "bridge-allow"})
        for req_id, method, route in (
            ("vault", "GET", "/api/vault/items"),
            ("settings", "POST", "/api/settings"),
            ("delete", "DELETE", f"/api/file/{item['id']}"),
        ):
            bridge._forward({"reqId": req_id, "method": method, "path": route})
        self.assertEqual([("vault", 403, b""), ("settings", 403, b""), ("delete", 403, b"")], responded)

        paired = self.json_request(
            "POST",
            "/api/handshake",
            json.dumps({"deviceId": "bridge-allow", "deviceName": "Phone", "port": 18923, "pairingCode": self.index.lan.pairing_code}),
            {"Content-Type": "application/json", "Host": "192.168.1.8"},
        )
        authed_bridge = MockBridge(
            ("192.168.1.8", 18923), ("192.168.1.8", 18923), self.port, {"deviceId": "bridge-allow"},
            inbound_token=paired["authToken"],
        )
        authed_bridge._respond = bridge._respond
        responded.clear()
        authed_bridge._forward({"reqId": "cat-ok", "method": "GET", "path": "/api/catalog"})
        authed_bridge._forward({"reqId": "file-ok", "method": "GET", "path": f"/api/file/{item['id']}"})
        self.assertEqual(200, responded[0][1])
        self.assertEqual([item], json.loads(responded[0][2]))
        self.assertEqual(200, responded[1][1])

    def test_web_novel_scraper_blocks_ssrf_and_preserves_clash_fake_ip_for_public_domains(self):
        for forbidden in ("http://127.0.0.1:18923/", "http://169.254.169.254/latest/meta-data/"):
            with self.subTest(forbidden=forbidden):
                with self.assertRaises(pc_engines.PeerAddressForbidden):
                    PcWebNovelScraper._fetch(forbidden, {"baseUrl": forbidden, "headers": {}}, time.monotonic() + 5)

        source = {"baseUrl": "https://clash.example.org", "headers": {}}

        class FakeSock:
            def settimeout(self, _timeout):
                pass

        class FakeResp:
            status = 200
            headers = Message()
            headers["Content-Type"] = "text/plain; charset=utf-8"

            def __init__(self):
                self._done = False

            def __enter__(self):
                return self

            def __exit__(self, *_args):
                return False

            def isclosed(self):
                return self._done

            def read1(self, _cap=None):
                if self._done:
                    return b""
                self._done = True
                return b"fake-ip-ok"

        class FakeConnection:
            def __init__(self, host, port, **_):
                self.host = host
                self.port = port
                self.sock = FakeSock()

            def connect(self):
                pass

            def request(self, *_args, **_kwargs):
                pass

            def getresponse(self):
                return FakeResp()

            def close(self):
                pass

        fake_dns = [(socket.AF_INET, socket.SOCK_STREAM, 0, "", ("198.18.0.1", 443))]
        with (patch.object(socket, "getaddrinfo", return_value=fake_dns),
              patch.object(pc_engines, "HTTPSConnection", FakeConnection)):
            final_url, text = PcWebNovelScraper._fetch("https://clash.example.org/book", source, time.monotonic() + 5)
        self.assertEqual(("https://clash.example.org/book", "fake-ip-ok"), (final_url, text))

    def test_vault_sw_encrypted_meta_migration_and_chunked_preview_sessions(self):
        self.static.mkdir(parents=True, exist_ok=True)
        (self.static / "vault_sw.js").write_bytes(b"self.addEventListener('fetch', () => {});")
        for sw_path in ("/vault-sw.js", "/static/vault_sw.js"):
            status, headers, _ = self.request("GET", sw_path)
            self.assertEqual(200, status)
            self.assertEqual("/", headers.get("Service-Worker-Allowed"))

        opaque_meta = base64.b64encode(os.urandom(36)).decode("ascii")
        uploaded = self.json_request(
            "POST",
            "/api/vault/upload",
            b"encrypted-blob-bytes",
            {
                "X-File-Name": "SecretNovel.epub",
                "X-Title": "My Secret Title",
                "X-Media-Type": "EPUB",
                "X-Encrypted-Meta": opaque_meta,
            },
        )
        raw_index = (self.root / ".myreader_vault" / "index.json").read_text(encoding="utf-8")
        self.assertNotIn("SecretNovel", raw_index)
        self.assertNotIn("My Secret Title", raw_index)
        self.assertIn(opaque_meta, raw_index)
        self.assertEqual(opaque_meta, uploaded["encMeta"])

        legacy = self.json_request(
            "POST",
            "/api/vault/upload",
            b"legacy-blob",
            {
                "X-File-Name": "LegacyDoc.docx",
                "X-Title": "Legacy Secret",
                "X-Media-Type": "WORD",
                "X-Original-Size": "11",
            },
        )
        migrated = self.json_request(
            "POST",
            "/api/vault/migrate-meta",
            json.dumps({"items": [{"id": legacy["id"], "encMeta": opaque_meta}]}),
            {"Content-Type": "application/json"},
        )
        self.assertEqual({"ok": True, "migrated": 1}, migrated)
        migrated_index = (self.root / ".myreader_vault" / "index.json").read_text(encoding="utf-8")
        self.assertNotIn("Legacy Secret", migrated_index)
        self.assertNotIn("LegacyDoc", migrated_index)
        for media, name in (("EPUB", "a.epub"), ("WORD", "b.docx"), ("PPT", "c.pptx"), ("COMIC", "d.cbz")):
            entry = self.json_request(
                "POST",
                "/api/vault/upload",
                b"blob",
                {"X-File-Name": name, "X-Title": name, "X-Media-Type": media, "X-Original-Size": "4"},
            )
            self.assertEqual(media, entry["mediaType"])

        text_payload = b"Chapter 1\n\nSecret paragraph inside encrypted vault.\n"
        part1, part2 = text_payload[:20], text_payload[20:]
        session = self.json_request(
            "POST",
            "/api/vault/preview-session",
            part1,
            {"X-Media-Type": "TEXT", "X-File-Name": "secret.txt", "X-Total-Size": str(len(text_payload))},
        )
        sid = session["sessionId"]
        self.json_request(
            "POST",
            f"/api/vault/preview-session/{sid}",
            part2,
            {"X-Offset": str(len(part1))},
        )
        chapter = self.json_request("GET", f"/api/vault/preview-reader/{sid}/text/chapter/0")
        self.assertIn("Secret paragraph inside encrypted vault.", chapter["content"])
        preview_dir = self.index.vault._previews[sid][1].parent
        self.assertTrue(preview_dir.exists())
        self.json_request("POST", "/api/vault/lock", "{}", {"Content-Type": "application/json"})
        self.assertFalse(preview_dir.exists())
        self.assertEqual(404, self.request("GET", f"/api/vault/preview-reader/{sid}/text/chapter/0")[0])

        session2 = self.json_request(
            "POST",
            "/api/vault/preview-session",
            text_payload,
            {"X-Media-Type": "TEXT", "X-File-Name": "secret2.txt", "X-Total-Size": str(len(text_payload))},
        )
        sid2 = session2["sessionId"]
        dir2 = self.index.vault._previews[sid2][1].parent
        self.json_request("DELETE", f"/api/vault/preview-session/{sid2}")
        self.assertFalse(dir2.exists())

    def test_persistent_regex_worker_reuses_pid_and_recovers_after_timeout(self):
        pc_engines._REGEX_WORKER.close()
        self.addCleanup(pc_engines._REGEX_WORKER.close)
        first = PcWebNovelScraper._matches(r"(?P<title>\w+)", "alpha beta", time.monotonic() + 5, 10)
        pid_one = pc_engines._REGEX_WORKER.process.pid
        second = PcWebNovelScraper._matches(r"(?P<title>\w+)", "gamma", time.monotonic() + 5, 10)
        pid_two = pc_engines._REGEX_WORKER.process.pid
        self.assertEqual([["alpha", ["alpha"], {"title": "alpha"}], ["beta", ["beta"], {"title": "beta"}]], first)
        self.assertEqual([["gamma", ["gamma"], {"title": "gamma"}]], second)
        self.assertEqual(pid_one, pid_two)

        # Simulate timeout and verify clean kill + respawn on next call.
        with patch.object(pc_engines._REGEX_WORKER._responses, "get", side_effect=Empty):
            with self.assertRaises(TimeoutError):
                PcWebNovelScraper._matches(r"(?P<title>\w+)", "slow", time.monotonic() + 5, 10)
        self.assertIsNone(pc_engines._REGEX_WORKER.process)
        recovered = PcWebNovelScraper._matches(r"(?P<title>\w+)", "delta", time.monotonic() + 5, 10)
        self.assertEqual([["delta", ["delta"], {"title": "delta"}]], recovered)
        self.assertNotEqual(pid_one, pc_engines._REGEX_WORKER.process.pid)


class DesktopPerformanceTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.base = Path(temp.name).resolve()
        self.library = self.base / "library"
        self.library.mkdir()

    def test_webview_migrates_legacy_profile_to_local_app_data_once(self):
        legacy = self.library / ".myreader_webview" / "Default"
        legacy.mkdir(parents=True)
        preferences = legacy / "Preferences"
        preferences.write_bytes(b"old profile")
        local = self.base / "Local"
        expected = local / "MyReader" / "WebView2"

        with (patch.object(myreader_desktop.sys, "platform", "win32"),
              patch.dict(os.environ, {"LOCALAPPDATA": str(local)})):
            self.assertEqual(expected, myreader_desktop.resolve_webview_data_dir(self.library))
            migrated = expected / "Default" / "Preferences"
            self.assertEqual(b"old profile", migrated.read_bytes())
            migrated.write_bytes(b"new profile")
            self.assertEqual(expected, myreader_desktop.resolve_webview_data_dir(self.library))
        self.assertEqual(b"new profile", migrated.read_bytes())
        self.assertEqual(b"old profile", preferences.read_bytes())

    def test_webview_uses_home_cache_and_can_retry_partial_copy(self):
        legacy = self.library / ".myreader_webview"
        legacy.mkdir()
        (legacy / "Preferences").write_bytes(b"legacy")
        expected = self.base / ".cache" / "myreader" / "webview"

        def fail_copy(source, destination, **kwargs):
            destination.mkdir()
            (destination / "partial").write_bytes(b"interrupted")
            raise OSError("The legacy WebView2 is in use")

        with (patch.object(myreader_desktop.sys, "platform", "linux"),
              patch.object(Path, "home", return_value=self.base)):
            with patch.object(myreader_desktop.shutil, "copytree", side_effect=fail_copy):
                self.assertEqual(expected, myreader_desktop.resolve_webview_data_dir(self.library))
                self.assertEqual([], list(expected.parent.iterdir()))
            self.assertEqual(expected, myreader_desktop.resolve_webview_data_dir(self.library))
        self.assertEqual(b"legacy", (expected / "Preferences").read_bytes())

    def test_pdf_cover_requests_share_render_even_when_cache_cannot_be_written(self):
        from concurrent.futures import Future

        path = self.library / "shared.pdf"
        path.write_bytes(b"%PDF-1.4\n%%EOF\n")
        manager = pc_engines.PcThumbnailManager(self.base / "unavailable" / "thumbs")
        started, waiting, finish = threading.Event(), threading.Event(), threading.Event()

        class TrackedRender(Future):
            def result(self, timeout=None):
                waiting.set()
                return super().result(timeout)

        def render(path):
            started.set()
            self.assertTrue(finish.wait(3))
            return JPEG

        with (patch.object(pc_engines, "Future", TrackedRender),
              patch.object(pc_engines, "Image", None),
              patch.object(pc_engines.PcThumbnailManager, "_windows_shell_thumbnail", return_value=None),
              patch.object(pc_engines.PcThumbnailManager, "_windows_pdf_thumbnail", side_effect=render) as fallback,
              ThreadPoolExecutor(max_workers=2) as pool):
            first = pool.submit(manager.get_thumbnail, path, "PDF")
            try:
                self.assertTrue(started.wait(2))
                second = pool.submit(manager.get_thumbnail, path, "PDF")
                self.assertTrue(waiting.wait(2))
            finally:
                finish.set()
            self.assertEqual((JPEG, "image/jpeg"), first.result(2))
            self.assertEqual(first.result(2), second.result(2))
        fallback.assert_called_once_with(path)

    def test_pdf_cover_caps_parallel_fallback_and_skips_unchanged_failures(self):
        paths = [self.library / f"Broken {number}.pdf" for number in range(5)]
        for path in paths:
            path.write_bytes(b"%PDF-1.4\n%%EOF\n")
        manager = pc_engines.PcThumbnailManager(self.library / ".myreader_thumbs")
        lock = threading.Lock()
        two_active, overflow, finish = threading.Event(), threading.Event(), threading.Event()
        active = peak = 0

        def render(path):
            nonlocal active, peak
            with lock:
                active += 1
                peak = max(peak, active)
                if active == 2:
                    two_active.set()
                if active > 2:
                    overflow.set()
            try:
                self.assertTrue(finish.wait(3))
                return None
            finally:
                with lock:
                    active -= 1

        with (patch.object(pc_engines.PcThumbnailManager, "_windows_shell_thumbnail", return_value=None),
              patch.object(pc_engines.PcThumbnailManager, "_windows_pdf_thumbnail", side_effect=render) as fallback,
              ThreadPoolExecutor(max_workers=len(paths)) as pool):
            jobs = [pool.submit(manager.get_thumbnail, path, "PDF") for path in paths]
            try:
                self.assertTrue(two_active.wait(2))
                self.assertFalse(overflow.wait(0.15))
            finally:
                finish.set()
            self.assertEqual([None] * len(paths), [job.result(2) for job in jobs])
            self.assertEqual(2, peak)
            self.assertEqual([None] * len(paths), [manager.get_thumbnail(path, "PDF") for path in paths])
            self.assertEqual(len(paths), fallback.call_count)
            paths[0].write_bytes(b"%PDF-1.4\nUpdated\n%%EOF\n")
            self.assertIsNone(manager.get_thumbnail(paths[0], "PDF"))
            after = paths[1].stat()
            os.utime(paths[1], ns=(after.st_atime_ns, after.st_mtime_ns + 2_000_000_000))
            self.assertIsNone(manager.get_thumbnail(paths[1], "PDF"))
            self.assertEqual(len(paths) + 2, fallback.call_count)


class Stage3InterconnectAndEcosystemTests(RemoteRepositoryTests):
    def test_pairing_qr_one_time_token_and_discovery_address_filter(self):
        with patch.object(myreader_pc_server, "detect_local_ipv4s", return_value=["192.168.1.50"]):
            head_code, head_headers, head_body = self.request("HEAD", "/api/lan/pairing-qr")
            self.assertEqual((200, "image/svg+xml", "no-store", b""), (
                head_code,
                head_headers.get_content_type(),
                head_headers.get("Cache-Control"),
                head_body,
            ))
            self.assertIsNone(self.index.lan._pairing_token)

            seeded = self.index.lan.issue_pairing_token()
            self.request("HEAD", "/api/lan/pairing-qr")
            self.assertEqual(seeded, self.index.lan._pairing_token)

            get_code, get_headers, get_body = self.request("GET", "/api/lan/pairing-qr")
            self.assertEqual((200, "image/svg+xml", "no-store"), (
                get_code,
                get_headers.get_content_type(),
                get_headers.get("Cache-Control"),
            ))
            self.assertIn(b"<svg", get_body)
            qr_token = self.index.lan._pairing_token
            self.assertTrue(qr_token)

        auth_body = json.dumps({
            "deviceId": "qr-phone-1",
            "deviceName": "QR Phone",
            "port": 18923,
            "pairingCode": qr_token,
        })
        first = self.json_request("POST", "/api/handshake", auth_body, {"Content-Type": "application/json"})
        self.assertTrue(first["ok"])
        self.assertTrue(first["authToken"])
        self.json_request("POST", "/api/handshake", auth_body, {"Content-Type": "application/json"}, expected=401)

        self.assertTrue(PcLanPeerManager._is_discovery_address("192.168.1.20"))
        self.assertTrue(PcLanPeerManager._is_discovery_address("10.0.0.5"))
        self.assertFalse(PcLanPeerManager._is_discovery_address("127.0.0.1"))
        self.assertFalse(PcLanPeerManager._is_discovery_address("169.254.1.2"))
        self.assertFalse(PcLanPeerManager._is_discovery_address("198.18.0.1"))

    def test_content_fingerprint_bidirectional_sync_conflicts_and_offline_queue(self):
        payload = bytes((i * 31) % 251 for i in range(180_000))
        original = self.base / "original_name.txt"
        original.write_bytes(payload)
        fp = pc_lan_sync.content_fingerprint(original)
        renamed_src = self.base / "renamed_source.txt"
        original.rename(renamed_src)
        self.assertEqual(fp, pc_lan_sync.content_fingerprint(renamed_src))

        local_book = self.root / "Desktop Book.txt"
        local_book.write_bytes(payload)
        self.index.rescan()
        local_item, = self.json_request("GET", "/api/catalog")
        self.assertEqual(fp, local_item["contentFingerprint"])

        pairs = list(pc_lan_sync.match_items(
            [local_item],
            [{"id": "remote-1", "title": "Phone Renamed", "mediaType": "TEXT",
              "fileSizeBytes": len(payload), "contentFingerprint": fp}],
        ))
        self.assertEqual([(local_item["id"], "remote-1")], [(a["id"], b["id"]) for a, b in pairs])

        legacy_pairs = list(pc_lan_sync.match_items(
            [{"id": "l1", "title": "Legacy", "mediaType": "WORD", "fileSizeBytes": 42}],
            [{"id": "r1", "title": "Legacy", "mediaType": "DOCX", "fileSizeBytes": 42}],
        ))
        self.assertEqual([("l1", "r1")], [(a["id"], b["id"]) for a, b in legacy_pairs])

        self.index.update_progress({
            "itemId": local_item["id"],
            "lastPosition": 100,
            "totalUnits": 1000,
            "progress": 0.1,
            "lastOpenedAt": 2000,
        })
        self.index.apply_item_metadata(local_item["id"], {
            "folderTag": "DesktopFolder",
            "metadataUpdatedAt": 1000,
            "bookmarks": [{"label": "Local Mark", "position": 100, "excerpt": "", "note": "", "createdAt": 10}],
        })

        remote_state = {
            "progress": 0.8,
            "lastPosition": 800,
            "totalUnits": 1000,
            "lastOpenedAt": 1500,
            "folderTag": "PhoneFolder",
            "metadataUpdatedAt": 1500,
            "bookmarks": [{"label": "Phone Mark", "position": 800, "excerpt": "", "note": "Keep", "createdAt": 20}],
            "progress_updates": [],
            "metadata_updates": [],
        }

        def serve_phone(request):
            path = urlsplit(request.path).path
            if path == "/api/info":
                request.reply_json({
                    "deviceId": "sync-phone-1",
                    "deviceName": "Sync Phone",
                    "port": request.server.server_port,
                    "itemCount": 1,
                    "isPcHost": False,
                    "metadataSyncVersion": 1,
                    "libraryStateVersion": 1,
                })
            elif path == "/api/handshake":
                request.reply_json({"ok": True, "deviceId": "sync-phone-1", "authToken": "phone-token"})
            elif path == "/api/catalog":
                request.reply_json([{
                    "id": "remote-1",
                    "title": "Phone Renamed",
                    "mediaType": "TEXT",
                    "fileSizeBytes": len(payload),
                    "contentFingerprint": fp,
                    "lastPosition": remote_state["lastPosition"],
                    "totalUnits": remote_state["totalUnits"],
                    "progress": remote_state["progress"],
                    "lastOpenedAt": remote_state["lastOpenedAt"],
                    "folderTag": remote_state["folderTag"],
                    "metadataUpdatedAt": remote_state["metadataUpdatedAt"],
                    "bookmarkCount": len(remote_state["bookmarks"]),
                }])
            elif path == "/api/metadata/remote-1":
                if request.command == "GET":
                    request.reply_json({
                        "itemId": "remote-1",
                        "title": "Phone Renamed",
                        "folderTag": remote_state["folderTag"],
                        "metadataUpdatedAt": remote_state["metadataUpdatedAt"],
                        "bookmarks": remote_state["bookmarks"],
                        "contentFingerprint": fp,
                    })
                else:
                    body = json.loads(request.rfile.read(int(request.headers["Content-Length"])))
                    remote_state["metadata_updates"].append(body)
                    request.reply_json({"updated": True})
            elif path == "/api/progress":
                body = json.loads(request.rfile.read(int(request.headers["Content-Length"])))
                remote_state["progress_updates"].append(body)
                remote_state["lastPosition"] = body.get("lastPosition", remote_state["lastPosition"])
                remote_state["progress"] = body.get("progress", remote_state["progress"])
                remote_state["lastOpenedAt"] = body.get("lastOpenedAt", remote_state["lastOpenedAt"])
                request.reply_json({"updated": True})
            else:
                request.reply(404)

        phone_port = self.start_phone(serve_phone)
        self.post("/api/lan/peers/add", {"host": "127.0.0.1", "port": phone_port})

        # Latest strategy: local lastOpenedAt (2000) > remote lastOpenedAt (1500), remote metadata (1500) > local (1000).
        self.assertEqual({"lanAutoSync": True, "lanConflictRule": "latest"}, self.json_request("GET", "/api/lan/sync-settings"))
        res_latest = self.index.sync_peer(("127.0.0.1", phone_port), device_id="sync-phone-1")
        self.assertGreaterEqual(res_latest["pushed"], 1)
        self.assertEqual(1, res_latest["metadataUpdated"])
        self.assertEqual("PhoneFolder", self.index.item_metadata(local_item["id"])["folderTag"])
        conflicts = self.json_request("GET", "/api/lan/conflicts")["items"]
        self.assertTrue(any(c["kind"] == "progress" and c["rule"] == "latest" and c["chosen"] == "desktop" for c in conflicts))

        # Furthest strategy: remote progress (0.95) > local progress (0.1) even with older timestamp.
        self.post("/api/lan/sync-settings", {"lanAutoSync": False, "lanConflictRule": "furthest"})
        self.assertEqual({"lanAutoSync": False, "lanConflictRule": "furthest"}, self.json_request("GET", "/api/lan/sync-settings"))
        remote_state["progress"] = 0.95
        remote_state["lastPosition"] = 950
        remote_state["lastOpenedAt"] = 1800
        self.index.update_progress({
            "itemId": local_item["id"],
            "lastPosition": 100,
            "totalUnits": 1000,
            "progress": 0.1,
            "lastOpenedAt": 2500,
        })
        res_furthest = self.index.sync_peer(("127.0.0.1", phone_port), device_id="sync-phone-1")
        self.assertGreaterEqual(res_furthest["pulled"], 1)
        self.assertAlmostEqual(0.95, self.index.catalog_dtos()[0]["progress"], places=4)
        conflicts = self.json_request("GET", "/api/lan/conflicts")["items"]
        self.assertTrue(any(c["kind"] == "progress" and c["rule"] == "furthest" and c["chosen"] == "peer" for c in conflicts))

        # Offline progress retry queue when paired peer is unreachable, then replay on reconnect.
        with patch.object(self.index.lan, "push_progress", side_effect=OSError("peer offline")):
            queued = self.index.save_remote_progress(("127.0.0.1", phone_port), {
                "itemId": "remote-1",
                "lastPosition": 990,
                "totalUnits": 1000,
                "progress": 0.99,
                "lastOpenedAt": 3000,
            })
            self.assertEqual({"updated": False, "queued": True}, queued)
        replayed = self.index._replay_lan_progress(("127.0.0.1", phone_port), "sync-phone-1")
        self.assertTrue(replayed.get("updated"))
        self.assertEqual(990, remote_state["progress_updates"][-1]["lastPosition"])
        self.assertEqual([], self.index._store.pending_lan_progress("sync-phone-1"))

    def test_library_state_exchange_and_combined_stats(self):
        info = self.json_request("GET", "/api/info")
        self.assertEqual(1, info["libraryStateVersion"])

        paired = self.json_request(
            "POST",
            "/api/handshake",
            json.dumps({
                "deviceId": "state-phone-1",
                "deviceName": "State Phone",
                "port": 18923,
                "pairingCode": self.index.lan.pairing_code,
            }),
            {"Content-Type": "application/json", "Host": "192.168.1.9"},
        )
        token = paired["authToken"]

        payload = {
            "deviceId": "state-phone-1",
            "sources": [
                {
                    "id": "remote-src-ok",
                    "bookSourceName": "Shareable Novel",
                    "bookSourceUrl": "https://novel.example.com",
                    "bookSourceType": 0,
                    "enabled": True,
                    "updatedAt": int(time.time() * 1000),
                    "searchUrl": "/search?q={{key}}",
                    "ruleSearch": {"bookList": ".item", "name": ".title", "bookUrl": "a@href"},
                    "ruleToc": {"chapterList": ".ch", "chapterName": "a", "chapterUrl": "a@href"},
                    "ruleContent": {"content": "#content"},
                },
                {
                    "id": "remote-src-header",
                    "bookSourceName": "Private Header Source",
                    "bookSourceUrl": "https://private.example.com",
                    "header": "{\"Cookie\":\"secret\"}",
                    "updatedAt": int(time.time() * 1000),
                },
                {
                    "id": "remote-src-secret-url",
                    "bookSourceName": "Secret Token Source",
                    "bookSourceUrl": "https://secret.example.com?token=abc",
                    "updatedAt": int(time.time() * 1000),
                },
            ],
            "onlineReads": [
                {
                    "key": "remote-src-ok|https://novel.example.com/book/1",
                    "sourceId": "remote-src-ok",
                    "bookUrl": "https://novel.example.com/book/1",
                    "sourceType": 0,
                    "title": "Remote Book",
                    "lastChapterIndex": 12,
                    "totalChapters": 50,
                    "lastOffset": 0,
                    "isFavorite": True,
                    "updatedAt": int(time.time() * 1000),
                }
            ],
            "stats": {
                "daily": {"2026-12-07": {"seconds": 120, "sessions": 2}},
                "byMediaType": {"EPUB": 120},
            },
        }
        headers = {
            "Content-Type": "application/json",
            "Host": "192.168.1.9",
            "Authorization": f"Bearer {token}",
        }
        # Authentication is checked before reading the body. Use an empty probe
        # so TCP teardown with unread bytes cannot discard the rejection on Windows.
        self.json_request("POST", "/api/lan/library-state", headers={"Content-Type": "application/json"}, expected=403)
        self.json_request("POST", "/api/lan/library-state", headers={"Content-Type": "application/json", "Host": "192.168.1.9"}, expected=401)
        self.assertFalse(any(item.get("sourceId") == "remote-src-ok"
                             for item in self.index.online_reads()))
        exchanged = self.json_request("POST", "/api/lan/library-state", json.dumps(payload), headers=headers)
        self.assertEqual(self.index.device_id, exchanged["deviceId"])

        sources = self.json_request("GET", "/api/novel/sources")["sources"]
        names = {s["bookSourceName"] for s in sources}
        self.assertIn("Shareable Novel", names)
        self.assertNotIn("Private Header Source", names)
        self.assertNotIn("Secret Token Source", names)

        reads = self.json_request("GET", "/api/novel/reading-list")["items"]
        self.assertTrue(any(r["bookUrl"] == "https://novel.example.com/book/1" and r["lastChapterIndex"] == 12 for r in reads))

        stats = self.json_request("GET", "/api/stats")
        self.assertGreaterEqual(stats["totalSeconds"], 120)
        self.assertGreaterEqual(stats["byMediaType"].get("EPUB", 0), 120)

        merged = pc_library_state.combined_stats(
            {"daily": {"2026-12-07": {"seconds": 30, "sessions": 1, "units": 5}}, "byMediaType": {"EPUB": 30}},
            {"peer-a": {"daily": {"2026-12-07": {"seconds": 45, "sessions": 2}}, "byMediaType": {"EPUB": 45}}},
        )
        self.assertEqual(75, merged["daily"]["2026-12-07"]["seconds"])
        self.assertEqual(75, merged["byMediaType"]["EPUB"])

    def test_resumable_chunked_upload_and_download(self):
        data = bytes((i * 17) % 251 for i in range(180_000))
        total = len(data)
        fp = hashlib.sha256(data[:65536] + data[-65536:] + total.to_bytes(8, "big")).hexdigest()
        transfer_id = "chunk_transfer_0123456789abcdef"

        base_headers = {
            "X-File-Name": quote_plus("resumed_book.txt"),
            "X-Folder-Tag": quote_plus("Uploads"),
            "X-MyReader-Transfer-Id": transfer_id,
            "X-Content-Fingerprint": fp,
        }

        part1 = self.json_request(
            "POST", "/api/upload", data[:65536],
            {**base_headers, "Content-Range": f"bytes 0-65535/{total}"},
        )
        self.assertEqual({"ok": True, "savedBytes": 65536, "complete": False}, part1)

        out_of_order = self.json_request(
            "POST", "/api/upload", data[70000:100000],
            {**base_headers, "Content-Range": f"bytes 70000-99999/{total}"},
            expected=409,
        )
        self.assertEqual(65536, out_of_order["savedBytes"])

        overlap = self.json_request(
            "POST", "/api/upload", data[32768:100000],
            {**base_headers, "Content-Range": f"bytes 32768-99999/{total}"},
        )
        self.assertEqual({"ok": True, "savedBytes": 100000, "complete": False}, overlap)

        bad_fp_headers = {**base_headers, "X-MyReader-Transfer-Id": "chunk_transfer_bad_fp_0123456789", "X-Content-Fingerprint": "0" * 64}
        self.json_request("POST", "/api/upload", data[:100000], {**bad_fp_headers, "Content-Range": f"bytes 0-99999/{total}"})
        self.json_request(
            "POST", "/api/upload", data[100000:],
            {**bad_fp_headers, "Content-Range": f"bytes 100000-{total - 1}/{total}"},
            expected=400,
        )

        transfer_id_ok = "chunk_transfer_ok_0123456789abcdef"
        ok_headers = {**base_headers, "X-MyReader-Transfer-Id": transfer_id_ok}
        self.json_request("POST", "/api/upload", data[:100000], {**ok_headers, "Content-Range": f"bytes 0-99999/{total}"})
        done = self.json_request(
            "POST", "/api/upload", data[100000:],
            {**ok_headers, "Content-Range": f"bytes 100000-{total - 1}/{total}"},
        )
        self.assertTrue(done["complete"])
        self.assertIn("id", done)
        self.assertEqual(data, (self.root / "Uploads" / "resumed_book.txt").read_bytes())

        receipt = self.json_request(
            "POST", "/api/upload", data[100000:],
            {**ok_headers, "Content-Range": f"bytes 100000-{total - 1}/{total}"},
        )
        self.assertEqual(done["id"], receipt["id"])

        # resume_download unit test using partial .part file
        part_file = self.base / "download.part"
        part_file.write_bytes(data[:50000])

        class FakeResponse:
            def __init__(self, status, body, headers):
                self.status = status
                self._buf = io.BytesIO(body)
                self.length = len(body)
                self.headers = Message()
                for k, v in headers.items():
                    self.headers[k] = v

            def getheader(self, name, default=None):
                return self.headers.get(name, default)

            def read1(self, n=-1):
                return self._buf.read(n)

            def read(self, n=-1):
                return self._buf.read(n)

            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

        seen_ranges = []

        def open_peer(_target, _route, timeout=30, range_header=None):
            seen_ranges.append(range_header)
            if range_header == "bytes=50000-":
                return FakeResponse(206, data[50000:], {
                    "Content-Type": "application/octet-stream",
                    "Accept-Ranges": "bytes",
                    "Content-Range": f"bytes 50000-{total - 1}/{total}",
                })
            return FakeResponse(200, data, {"Content-Type": "application/octet-stream"})

        saved_bytes, _ = pc_lan_sync.resume_download(
            open_peer, ("127.0.0.1", 18923), "/api/file/1", part_file, total, expected_fingerprint=fp,
        )
        self.assertEqual(total, saved_bytes)
        self.assertEqual(["bytes=50000-"], seen_ranges)
        self.assertEqual(data, part_file.read_bytes())

        part_file.write_bytes(data[:50000])
        with self.assertRaises(ValueError):
            pc_lan_sync.resume_download(
                open_peer, ("127.0.0.1", 18923), "/api/file/1", part_file, total,
                expected_fingerprint="f" * 64,
            )

    def test_cross_device_vault_proxy_security_and_mrv1_streaming(self):
        unpaired_port = self.start_phone(lambda req: req.reply_json({"items": []}))
        valid_auth_headers = {
            "X-Vault-Timestamp": "1700000000",
            "X-Vault-Auth": "A" * 43 + "=",
        }
        unpaired_route = "/api/lan/vault/catalog?" + urlencode({"host": "127.0.0.1", "port": unpaired_port})
        self.json_request("GET", unpaired_route, headers=valid_auth_headers, expected=403)

        encrypted_blob = b"MRV1" + b"\x00" * 28 + b"CIPHERTEXT_PAYLOAD_0123456789"
        mode = {"mrv1": True}

        def serve_vault_phone(request):
            path = urlsplit(request.path).path
            if path == "/api/info":
                request.reply_json({
                    "deviceId": "vault-phone-1",
                    "deviceName": "Vault Phone",
                    "authRequired": True,
                    "port": request.server.server_port,
                    "itemCount": 1,
                    "isPcHost": False,
                })
            elif path == "/api/handshake":
                # A mock peer must consume the complete request before closing;
                # otherwise Windows can reset the connection with unread bytes.
                payload = json.loads(request.rfile.read(int(request.headers["Content-Length"])))
                if not payload.get("peerToken"):
                    request.reply(400)
                    return
                request.reply_json({"ok": True, "deviceId": "vault-phone-1", "authToken": "vault-peer-token"})
            elif path == "/api/vault/catalog":
                if request.headers.get("Authorization") != "Bearer vault-peer-token":
                    request.reply(401)
                    return
                request.reply_json([{"id": "v1", "title": "Secret.pdf", "mediaType": "PDF"}])
            elif path == "/api/vault/file/v1":
                if not mode["mrv1"]:
                    request.reply(200, b"plaintext", {"Content-Type": "application/pdf"})
                    return
                slice_bytes = encrypted_blob[0:32]
                request.reply(206, slice_bytes, {
                    "Content-Type": "application/octet-stream",
                    "X-Vault-Encrypted": "MRV1",
                    "Accept-Ranges": "bytes",
                    "Content-Range": f"bytes 0-31/{len(encrypted_blob)}",
                })
            else:
                request.reply(404)

        phone_port = self.start_phone(serve_vault_phone)
        peer = self.post("/api/lan/peers/add", {"host": "127.0.0.1", "port": phone_port})
        self.assertEqual("vault-phone-1", peer["deviceId"])
        self.assertEqual("vault-phone-1", self.index.lan.paired_device(("127.0.0.1", phone_port)))

        base_q = urlencode({"host": "127.0.0.1", "port": phone_port, "itemId": "v1"})
        self.json_request("GET", f"/api/lan/vault/catalog?{base_q}", expected=403)
        self.json_request("GET", f"/api/lan/vault/catalog?{base_q}", headers={"X-Vault-Timestamp": "bad", "X-Vault-Auth": "bad"}, expected=403)

        cat = self.json_request("GET", f"/api/lan/vault/catalog?{base_q}", headers=valid_auth_headers)
        self.assertEqual([{"id": "v1", "title": "Secret.pdf", "mediaType": "PDF"}], cat)

        code, resp_headers, data = self.request(
            "GET", f"/api/lan/vault/file?{base_q}", headers={**valid_auth_headers, "Range": "bytes=0-31"},
        )
        self.assertEqual(206, code)
        self.assertEqual("application/octet-stream", resp_headers.get_content_type())
        self.assertEqual(encrypted_blob[0:32], data)

        mode["mrv1"] = False
        self.json_request("GET", f"/api/lan/vault/file?{base_q}", headers=valid_auth_headers, expected=502)

    def test_webdav_and_opds_remote_libraries_browse_cache_and_xxe_rejection(self):
        epub_bytes = b"PK\x03\x04fake-epub-content"

        connection_state = {"drop": False}

        class MockRemoteHandler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_PROPFIND(self):
                # Windows can reset a mock socket if it closes with unread POST data.
                size = int(self.headers.get("Content-Length", "0"))
                request_body = self.rfile.read(size)
                if not request_body or b"<propfind" not in request_body or self.headers.get("Depth") != "1":
                    self.send_error(400)
                    return
                if connection_state["drop"]:
                    self.close_connection = True
                    return
                if self.path.startswith("/dav"):
                    xml_body = """<?xml version="1.0" encoding="utf-8"?>
<d:multistatus xmlns:d="DAV:">
  <d:response><d:href>/dav/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
  <d:response><d:href>/dav/Books/</d:href><d:propstat><d:prop><d:displayname>Books</d:displayname><d:resourcetype><d:collection/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
  <d:response><d:href>/dav/Novel.epub</d:href><d:propstat><d:prop><d:displayname>Novel</d:displayname><d:getcontenttype>application/epub+zip</d:getcontenttype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
  <d:response><d:href>/dav/virus.exe</d:href><d:propstat><d:prop><d:getcontenttype>application/octet-stream</d:getcontenttype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
  <d:response><d:href>/outside/secret.epub</d:href><d:propstat><d:prop><d:getcontenttype>application/epub+zip</d:getcontenttype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
</d:multistatus>""".encode("utf-8")
                    self.send_response(207)
                    self.send_header("Content-Type", "application/xml; charset=utf-8")
                    self.send_header("Content-Length", str(len(xml_body)))
                    self.end_headers()
                    self.wfile.write(xml_body)
                else:
                    self.send_error(404)

            def do_GET(self):
                if self.path == "/dav/Novel.epub":
                    self.send_response(200)
                    self.send_header("Content-Type", "application/epub+zip")
                    self.send_header("Content-Length", str(len(epub_bytes)))
                    self.end_headers()
                    self.wfile.write(epub_bytes)
                elif self.path == "/opds":
                    atom = """<?xml version="1.0" encoding="utf-8"?>
<feed xmlns="http://www.w3.org/2005/Atom">
  <link rel="next" href="/opds?page=2"/>
  <entry><title>Sci-Fi</title><link type="application/atom+xml" href="/opds/scifi"/></entry>
  <entry><title>Atom Book</title><link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="/dav/Novel.epub"/></entry>
</feed>""".encode("utf-8")
                    self.send_response(200)
                    self.send_header("Content-Type", "application/atom+xml; charset=utf-8")
                    self.send_header("Content-Length", str(len(atom)))
                    self.end_headers()
                    self.wfile.write(atom)
                elif self.path == "/opds2":
                    feed = json.dumps({
                        "navigation": [{"title": "Shelf", "href": "/opds2/shelf"}],
                        "publications": [{
                            "metadata": {"title": "OPDS2 Book"},
                            "links": [{"rel": "http://opds-spec.org/acquisition", "type": "application/epub+zip", "href": "/dav/Novel.epub"}],
                        }],
                        "links": [{"rel": "next", "href": "/opds2?page=2"}],
                    }).encode("utf-8")
                    self.send_response(200)
                    self.send_header("Content-Type", "application/opds+json")
                    self.send_header("Content-Length", str(len(feed)))
                    self.end_headers()
                    self.wfile.write(feed)
                elif self.path == "/xxe":
                    bad = b'<!DOCTYPE feed SYSTEM "http://127.0.0.1/evil.dtd"><feed/>'
                    self.send_response(200)
                    self.send_header("Content-Type", "application/atom+xml")
                    self.send_header("Content-Length", str(len(bad)))
                    self.end_headers()
                    self.wfile.write(bad)
                else:
                    self.send_error(404)

        remote_port = self.start_server(MockRemoteHandler)

        dav = self.post("/api/remote-libraries/save", {
            "type": "webdav",
            "name": "My NAS",
            "url": f"http://127.0.0.1:{remote_port}/dav/",
            "username": "reader",
            "password": "secret-password",
        })
        self.assertEqual("webdav", dav["type"])
        listed = self.json_request("GET", "/api/remote-libraries")
        self.assertEqual(1, len(listed["sources"]))
        self.assertNotIn("password", listed["sources"][0])
        self.assertNotIn("protectedPassword", listed["sources"][0])

        connection_state["drop"] = True
        failure = self.post("/api/remote-libraries/browse", {"id": dav["id"]}, expected=502)
        self.assertEqual("The remote host or request timed out or was unavailable", failure["error"])
        connection_state["drop"] = False
        dav_browse = self.post("/api/remote-libraries/browse", {"id": dav["id"]})
        titles = [(entry["kind"], entry["title"]) for entry in dav_browse["items"]]
        self.assertEqual([("folder", "Books"), ("book", "Novel")], titles)

        cached1 = self.post("/api/remote-libraries/cache", {
            "id": dav["id"],
            "url": f"http://127.0.0.1:{remote_port}/dav/Novel.epub",
            "title": "Cached Novel",
        })
        cached2 = self.post("/api/remote-libraries/cache", {
            "id": dav["id"],
            "url": f"http://127.0.0.1:{remote_port}/dav/Novel.epub",
            "title": "Cached Novel",
        })
        self.assertEqual(cached1["id"], cached2["id"])
        self.assertEqual("远程书库缓存", cached1["folderTag"])
        self.assertEqual(epub_bytes, (self.root / "远程书库缓存" / "Cached Novel.epub").read_bytes())

        opds = self.post("/api/remote-libraries/save", {
            "type": "opds",
            "name": "Atom OPDS",
            "url": f"http://127.0.0.1:{remote_port}/opds",
        })
        opds_items = self.post("/api/remote-libraries/browse", {"id": opds["id"]})["items"]
        self.assertEqual([("folder", "Sci-Fi"), ("book", "Atom Book"), ("folder", "下一页")],
                         [(i["kind"], i["title"]) for i in opds_items])

        opds2 = self.post("/api/remote-libraries/save", {
            "type": "opds",
            "name": "JSON OPDS",
            "url": f"http://127.0.0.1:{remote_port}/opds2",
        })
        opds2_items = self.post("/api/remote-libraries/browse", {"id": opds2["id"]})["items"]
        self.assertEqual([("folder", "Shelf"), ("book", "OPDS2 Book"), ("folder", "下一页")],
                         [(i["kind"], i["title"]) for i in opds2_items])

        xxe = self.post("/api/remote-libraries/save", {
            "type": "opds",
            "name": "Bad OPDS",
            "url": f"http://127.0.0.1:{remote_port}/xxe",
        })
        self.post("/api/remote-libraries/browse", {"id": xxe["id"]}, expected=400)

        for src in (dav, opds, opds2, xxe):
            self.post("/api/remote-libraries/remove", {"id": src["id"]})
        self.assertEqual([], self.json_request("GET", "/api/remote-libraries")["sources"])


def _rar4_vint_crc_block(head_type: int, flags: int, body: bytes, extra: bytes = b"") -> bytes:
    header_size = 7 + len(body)
    without_crc = struct.pack("<BHH", head_type, flags, header_size) + body
    crc = zlib.crc32(without_crc) & 0xFFFF
    return struct.pack("<H", crc) + without_crc + extra


def _make_stored_rar4(filename: str, payload: bytes) -> bytes:
    sig = b"Rar!\x1a\x07\x00"
    main_hdr = _rar4_vint_crc_block(0x73, 0x0000, b"\x00" * 6)
    name_bytes = filename.encode("utf-8")
    file_crc = zlib.crc32(payload) & 0xFFFFFFFF
    # RAR4 FILE_HEAD body: PACK_SIZE(I), UNP_SIZE(I), HOST_OS(B), FILE_CRC(I), FTIME(I), UNP_VER(B), METHOD(B), NAME_SIZE(H), ATTR(I)
    file_body = struct.pack(
        "<IIBIIBBHI",
        len(payload),
        len(payload),
        0,
        file_crc,
        0,
        29,
        0x30,
        len(name_bytes),
        0,
    ) + name_bytes
    file_hdr = _rar4_vint_crc_block(0x74, 0x8000, file_body, extra=payload)
    end_hdr = _rar4_vint_crc_block(0x7B, 0x4000, b"")
    return sig + main_hdr + file_hdr + end_hdr


class Stage4ReadersAndMediaTests(HttpTests):
    def post_json(self, path, payload, expected=200):
        return self.json_request(
            "POST",
            path,
            json.dumps(payload),
            {"Content-Type": "application/json"},
            expected=expected,
        )

    def test_text_book_lru_byte_budget_and_oversize_skip(self):
        TextBookParser._cached.cache_clear()
        p1 = self.root / "b1.txt"
        p2 = self.root / "b2.txt"
        p1.write_text("第一章 开始\n" + ("甲" * 1000), encoding="utf-8")
        p2.write_text("第一章 继续\n" + ("乙" * 1000), encoding="utf-8")
        TextBookParser.chapters(p1)
        TextBookParser.chapters(p2)
        info = TextBookParser._cached.cache_info()
        self.assertGreaterEqual(info["currsize"], 2)
        self.assertGreater(info["currbytes"], 0)
        self.assertLessEqual(info["currbytes"], info["maxbytes"])

        # Oversize entry (> _CACHE_MAX_BYTES) must not pollute cache
        orig_limit = TextBookParser._CACHE_MAX_BYTES
        try:
            TextBookParser._CACHE_MAX_BYTES = 16
            p3 = self.root / "b3.txt"
            p3.write_text("第一章 大章\n" + ("丙" * 5000), encoding="utf-8")
            TextBookParser.chapters(p3)
            after = TextBookParser._cached.cache_info()
            self.assertEqual(info["currsize"], after["currsize"])
        finally:
            TextBookParser._CACHE_MAX_BYTES = orig_limit

    def test_epub_tables_ruby_and_frontend_tags(self):
        container = '<container><rootfiles><rootfile full-path="OEBPS/book.opf"/></rootfiles></container>'
        opf = (
            '<package xmlns="http://www.idpf.org/2007/opf">'
            '<manifest><item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/></manifest>'
            '<spine><itemref idref="c1"/></spine></package>'
        )
        xhtml = (
            '<html xmlns="http://www.w3.org/1999/xhtml"><head><title>Ch1</title></head><body>'
            '<h1>第1章</h1>'
            '<p><ruby>漢<rt>かん</rt><rp>(</rp><rp>)</rp></ruby></p>'
            '<table><thead><tr><th colspan="2">表头</th></tr></thead>'
            '<tbody><tr><td>左</td><td>右</td></tr></tbody></table>'
            '</body></html>'
        )
        write_zip(
            self.root / "Rich.epub",
            {"META-INF/container.xml": container, "OEBPS/book.opf": opf, "OEBPS/c1.xhtml": xhtml},
        )
        item, = self.index.rescan()
        chapter = self.json_request("GET", f"/api/reader/text/{item['id']}/chapter/0")
        html = chapter["html"]
        self.assertIn("<table", html)
        self.assertIn("<ruby", html)
        self.assertIn("<rt", html)
        self.assertIn("colspan=\"2\"", html)

        readers_js = (Path(__file__).resolve().parent / "static" / "readers.js").read_text(encoding="utf-8")
        for tag in ("'table'", "'tr'", "'td'", "'th'", "'ruby'", "'rt'", "'rp'"):
            self.assertIn(tag, readers_js)

    def test_comic_handle_pool_folder_rar4_cb7_and_zoom_controls(self):
        # 1. ZIP comic handle reuse + invalidation on delete
        cbz_path = self.root / "Manga.cbz"
        write_zip(cbz_path, {"01.jpg": JPEG, "02.jpg": JPEG})
        # 2. Image directory comic
        folder_dir = self.root / "FolderManga"
        folder_dir.mkdir(parents=True)
        (folder_dir / ".myreader_comic").write_text("", encoding="utf-8")
        (folder_dir / "page2.jpg").write_bytes(JPEG)
        (folder_dir / "page10.jpg").write_bytes(JPEG)
        # 3. Stored RAR4 comic (.cbr)
        cbr_path = self.root / "RarComic.cbr"
        cbr_path.write_bytes(_make_stored_rar4("01.jpg", JPEG))

        items = {it["title"]: it for it in self.index.rescan()}
        self.assertEqual("COMIC", items["Manga"]["mediaType"])
        self.assertEqual("COMIC", items["FolderManga"]["mediaType"])
        self.assertEqual("COMIC", items["RarComic"]["mediaType"])

        self.assertEqual(2, self.json_request("GET", f"/api/reader/comic/{items['Manga']['id']}")["pageCount"])
        code, _, data = self.request("GET", f"/api/reader/comic/{items['Manga']['id']}/page/1")
        self.assertEqual((200, JPEG), (code, data))

        folder_meta = self.json_request("GET", f"/api/reader/comic/{items['FolderManga']['id']}")
        self.assertEqual(["page2.jpg", "page10.jpg"], [p["name"] for p in folder_meta["pages"]])
        self.assertEqual((200, JPEG), self.request("GET", f"/api/reader/comic/{items['FolderManga']['id']}/page/0")[0::2])

        cbr_meta = self.json_request("GET", f"/api/reader/comic/{items['RarComic']['id']}")
        self.assertEqual(["01.jpg"], [p["name"] for p in cbr_meta["pages"]])
        self.assertEqual((200, JPEG), self.request("GET", f"/api/reader/comic/{items['RarComic']['id']}/page/0")[0::2])

        # 4. .cb7 via mocked CLI extractor
        cb7_path = self.root / "SevenZ.cb7"
        cb7_path.write_bytes(b"7z\xbc\xaf\x27\x1c" + b"\x00" * 26)
        fake_list = unittest.mock.MagicMock(returncode=0, stdout=b"Path = 001.jpg\nSize = " + str(len(JPEG)).encode() + b"\n\n")

        def fake_7z_run(cmd, **_kwargs):
            if "l" in cmd:
                return fake_list
            for arg in cmd:
                if str(arg).startswith("-o"):
                    out_dir = Path(str(arg)[2:])
                    out_dir.mkdir(parents=True, exist_ok=True)
                    (out_dir / "001.jpg").write_bytes(JPEG)
                    return unittest.mock.MagicMock(returncode=0, stdout=b"")
            return unittest.mock.MagicMock(returncode=1, stdout=b"")

        with (patch.object(ComicArchiveParser, "_cli_extractor", return_value=("7z", "7z.exe")),
              patch("pc_engines.subprocess.run", side_effect=fake_7z_run)):
            self.assertEqual([{"index": 0, "name": "001.jpg"}], ComicArchiveParser.list_pages(cb7_path)["pages"])
            self.assertEqual(JPEG, ComicArchiveParser.read_page(cb7_path, 0)[0])

        readers_js = (Path(__file__).resolve().parent / "static" / "readers.js").read_text(encoding="utf-8")
        for marker in ("cm-zoom-in", "cm-zoom-out", "cm-zoom-reset", "cm-webtoon", "cm-cover-alone"):
            self.assertIn(marker, readers_js)

    def test_pptx_positioned_elements_and_frontend_layout(self):
        pres = (
            '<p:presentation xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" '
            'xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">'
            '<p:sldSz cx="9144000" cy="5143500"/>'
            '<p:sldIdLst><p:sldId id="256" r:id="rId1"/></p:sldIdLst></p:presentation>'
        )
        pres_rels = (
            '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
            '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide1.xml"/>'
            '</Relationships>'
        )
        slide1 = (
            '<p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" '
            'xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" '
            'xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">'
            '<p:cSld><p:bg><p:bgPr><a:solidFill><a:srgbClr val="F4F6FA"/></a:solidFill></p:bgPr></p:bg>'
            '<p:spTree><p:sp><p:nvSpPr><p:cNvPr id="2" name="Title"/><p:nvPr><p:ph type="title"/></p:nvPr></p:nvSpPr>'
            '<p:spPr><a:xfrm><a:off x="914400" y="514350"/><a:ext cx="4572000" cy="1028700"/></a:xfrm></p:spPr>'
            '<p:txBody><a:bodyPr/><a:p><a:pPr algn="ctr"/><a:r><a:rPr b="1" sz="2800"/><a:t>精排标题</a:t></a:r></a:p></p:txBody></p:sp>'
            '<p:pic><p:nvPicPr><p:cNvPr id="3" name="Img"/><p:nvPr/></p:nvPicPr>'
            '<p:blipFill><a:blip r:embed="rId2"/></p:blipFill>'
            '<p:spPr><a:xfrm><a:off x="5000000" y="1500000"/><a:ext cx="2000000" cy="2000000"/></a:xfrm></p:spPr></p:pic>'
            '</p:spTree></p:cSld></p:sld>'
        )
        slide_rels = (
            '<Relationships xmlns="http://www.openxmlformats.org/package/2006/relationships">'
            '<Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="../media/s1.jpg"/>'
            '</Relationships>'
        )
        write_zip(
            self.root / "Deck.pptx",
            {
                "ppt/presentation.xml": pres,
                "ppt/_rels/presentation.xml.rels": pres_rels,
                "ppt/slides/slide1.xml": slide1,
                "ppt/slides/_rels/slide1.xml.rels": slide_rels,
                "ppt/media/s1.jpg": JPEG,
            },
        )
        item, = self.index.rescan()
        parsed = self.json_request("GET", f"/api/reader/pptx/{item['id']}")
        self.assertAlmostEqual(16 / 9, parsed["aspectRatio"], places=2)
        sl = parsed["slides"][0]
        self.assertEqual("#F4F6FA", sl["backgroundColor"])
        self.assertEqual(2, len(sl["elements"]))
        self.assertIsNotNone(sl["elements"][0]["rect"])
        self.assertTrue(sl["elements"][0]["styledParagraphs"][0]["bold"])

        readers_js = (Path(__file__).resolve().parent / "static" / "readers.js").read_text(encoding="utf-8")
        for token in ("pptx-canvas-mode", "backgroundColor", "aspectRatio", "el.rect"):
            self.assertIn(token, readers_js)

    def test_docx_images_media_endpoint_and_incremental_save(self):
        doc_xml = (
            '<?xml version="1.0" encoding="UTF-8"?>'
            '<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" '
            'xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" '
            'xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">'
            '<w:body>'
            '<w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:rPr><w:b/></w:rPr><w:t>第一章 保留样式</w:t></w:r></w:p>'
            '<w:p><w:r><w:t>原始正文</w:t></w:r></w:p>'
            '<w:p><w:r><w:drawing><a:blip r:embed="rIdImg1"/></w:drawing></w:r></w:p>'
            '<w:sectPr><w:headerReference w:type="default" r:id="rIdHdr1"/></w:sectPr>'
            '</w:body></w:document>'
        )
        rels_xml = (
            '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
            '<Relationship Id="rIdImg1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="media/pic.jpg"/>'
            '<Relationship Id="rIdHdr1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/header" Target="header1.xml"/>'
            '</Relationships>'
        )
        hdr_xml = '<w:hdr xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:p><w:r><w:t>页眉保留</w:t></w:r></w:p></w:hdr>'
        docx_path = self.root / "RichDoc.docx"
        write_zip(
            docx_path,
            {
                "word/document.xml": doc_xml,
                "word/_rels/document.xml.rels": rels_xml,
                "word/header1.xml": hdr_xml,
                "word/media/pic.jpg": JPEG,
            },
        )
        item, = self.index.rescan()
        parsed = self.json_request("GET", f"/api/reader/docx/{item['id']}")
        self.assertEqual(["pic.jpg"], parsed["images"])
        self.assertTrue(any(b["type"] == "image" and b["mediaName"] == "pic.jpg" for b in parsed["blocks"]))
        code, headers, body = self.request("GET", f"/api/reader/docx/{item['id']}/media/pic.jpg")
        self.assertEqual((200, JPEG), (code, body))
        self.assertIn("image/jpeg", headers["Content-Type"])

        self.post_json(f"/api/reader/docx/{item['id']}", {"paragraphs": ["第一章 保留样式", "修订正文", ""]})
        with ZipFile(docx_path) as zf:
            saved_doc = zf.read("word/document.xml").decode("utf-8")
            self.assertIn("<w:sectPr", saved_doc)
            self.assertIn("<w:b", saved_doc)
            self.assertIn("修订正文", saved_doc)
            self.assertIn("word/header1.xml", zf.namelist())
            self.assertEqual(JPEG, zf.read("word/media/pic.jpg"))

        readers_js = (Path(__file__).resolve().parent / "static" / "readers.js").read_text(encoding="utf-8")
        self.assertIn("saveDocxProgress", readers_js)
        self.assertIn("onDocKey", readers_js)

    def test_video_transcoder_probe_ass_and_url_revoke(self):
        self.assertEqual("direct", pc_engines.PcVideoTranscoder.decide_strategy("a.mp4", "h264", "aac"))
        self.assertEqual("remux", pc_engines.PcVideoTranscoder.decide_strategy("a.mkv", "h264", "aac"))
        self.assertEqual("transcode_audio", pc_engines.PcVideoTranscoder.decide_strategy("a.mkv", "h264", "ac3"))
        self.assertEqual("transcode_video", pc_engines.PcVideoTranscoder.decide_strategy("a.mkv", "hevc", "aac"))

        ass_sample = (
            "[Script Info]\nTitle: Test\n\n[Events]\n"
            "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n"
            "Dialogue: 0,0:00:01.20,0:00:03.50,Default,,0,0,0,,{\\pos(10,20)}你好\\N世界\n"
        )
        vtt = pc_engines.PcVideoTranscoder.ass_to_vtt(ass_sample)
        self.assertTrue(vtt.startswith("WEBVTT"))
        self.assertIn("00:00:01.200 --> 00:00:03.500", vtt)
        self.assertIn("你好\n世界", vtt)
        self.assertNotIn("{\\pos", vtt)

        mkv = self.root / "Movie.mkv"
        mkv.write_bytes(b"\x1a\x45\xdf\xa3" + b"\x00" * 64)
        item, = self.index.rescan()
        probe_payload = json.dumps({
            "format": {"duration": "120.5"},
            "streams": [
                {"index": 0, "codec_type": "video", "codec_name": "h264"},
                {"index": 1, "codec_type": "audio", "codec_name": "ac3"},
                {"index": 2, "codec_type": "subtitle", "codec_name": "ass", "tags": {"language": "chi", "title": "简体"}},
            ],
        }).encode("utf-8")
        with (patch.object(pc_engines.PcVideoTranscoder, "find_ffmpeg", return_value="ffmpeg"),
              patch.object(pc_engines.PcVideoTranscoder, "find_ffprobe", return_value="ffprobe"),
              patch("pc_engines.subprocess.run", return_value=unittest.mock.MagicMock(returncode=0, stdout=probe_payload))):
            probed = self.json_request("GET", f"/api/reader/video/{item['id']}/probe")
        self.assertEqual("transcode_audio", probed["strategy"])
        self.assertTrue(probed["needsTranscode"])
        self.assertTrue(probed["ffmpegAvailable"])
        self.assertEqual(1, len(probed["subtitleTracks"]))

        readers_js = (Path(__file__).resolve().parent / "static" / "readers.js").read_text(encoding="utf-8")
        self.assertIn("URL.revokeObjectURL", readers_js)
        self.assertIn("assToVtt", readers_js)

    def test_remote_pdf_bookmark_proxy_and_annotation_enable(self):
        remote_dir = self.base / "remote_lib"
        remote_extra = self.base / "remote_extra"
        remote = PcLibraryIndex(remote_dir, [remote_extra], "Remote PC", config_file=self.base / "rcfg.json")
        self.addCleanup(remote.close)
        (remote_dir / "RemoteDoc.pdf").write_bytes(b"%PDF-1.4\n%%EOF\n")
        remote_item, = remote.rescan()
        remote_port = self.start_server(make_handler(remote, 0))
        peer = {"host": "127.0.0.1", "port": remote_port}
        with allow_loopback_lan():
            self.post_json("/api/lan/peers/add", peer | {"pairingCode": remote.lan.pairing_code})
            res = self.post_json("/api/lan/proxy/bookmarks", {
                **peer,
                "itemId": remote_item["id"],
                "title": remote_item["title"],
                "mediaType": "PDF",
                "lastPosition": 4,
                "totalUnits": 10,
                "progress": 0.5,
                "label": "第 5 页",
                "position": 4,
                "excerpt": "RemoteDoc",
            })
        self.assertTrue(res["ok"])
        self.assertEqual("第 5 页", remote.get_bookmarks(remote_item["id"])[0]["label"])

        readers_js = (Path(__file__).resolve().parent / "static" / "readers.js").read_text(encoding="utf-8")
        self.assertIn("pdfjs.AnnotationMode.ENABLE", readers_js)
        self.assertIn("/api/lan/proxy/bookmarks", readers_js)

    def test_audio_item_catalog_and_open_player(self):
        audio_path = self.root / "Chapter01.mp3"
        audio_path.write_bytes(b"ID3\x03\x00\x00\x00\x00\x00\x00" + b"\xff\xfb\x90\x00" * 16)
        item, = self.index.rescan()
        self.assertEqual("AUDIO", item["mediaType"])
        code, headers, body = self.request("GET", f"/api/file/{item['id']}", headers={"Range": "bytes=0-9"})
        self.assertEqual((206, b"ID3\x03\x00\x00\x00\x00\x00\x00"), (code, body))
        self.assertIn("bytes 0-9/", headers["Content-Range"])

        readers_js = (Path(__file__).resolve().parent / "static" / "readers.js").read_text(encoding="utf-8")
        app_js = (Path(__file__).resolve().parent / "static" / "app.js").read_text(encoding="utf-8")
        self.assertIn("openAudioPlayer", readers_js)
        self.assertIn("openAudioPlayer", app_js)


if __name__ == "__main__":
    unittest.main()
