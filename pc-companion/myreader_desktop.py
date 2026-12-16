"""Native Windows entry point for MyReader PC Companion."""

import argparse
import ctypes
import ipaddress
import json
import os
import queue
import secrets
import time
import shutil
import stat
import sys
import tempfile
import threading
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, closing, suppress
from http.client import HTTPConnection
from pathlib import Path

import pc_regex_worker
from pc_desktop_native import DesktopInstance, ingest_paths
from pc_engines import _legado_rule, _rule_document, atomic_json
from myreader_pc_server import (
    DEFAULT_HTTP_PORT, EXT_TO_MEDIA_TYPE, PC_VERSION, STATIC_DIR, configured_storage_dirs, detect_local_ipv4s,
    launch_desktop_window, start_embedded_server, _windows_powershell,
)


from pc_companion.profile import PREVIEW_BUILD, preview_profile_dir
from pc_companion.native_presentation import TRAY, apply_caption, initial_palette, language, tray_state


TITLE = "MyReader Desktop Preview" if PREVIEW_BUILD else "MyReader Desktop"
SMOKE_OK = "DESKTOP_EXE_SMOKE_OK"


def enable_high_dpi():
    if sys.platform != "win32":
        return
    try:
        result = ctypes.windll.shcore.SetProcessDpiAwareness(2)
        # E_ACCESSDENIED means the process already has a DPI mode.
        if result in (0, ctypes.c_long(0x80070005).value):
            return
    except (AttributeError, OSError):
        pass
    ctypes.windll.user32.SetProcessDPIAware()


def _windows_stream(handle_number, mode):
    """Recover a redirected stream when the GUI subsystem left it unset in Python."""
    import msvcrt
    from ctypes import wintypes

    get_handle = ctypes.windll.kernel32.GetStdHandle
    get_handle.argtypes = [wintypes.DWORD]
    get_handle.restype = wintypes.HANDLE
    handle = get_handle(handle_number)
    if not handle or handle == ctypes.c_void_p(-1).value:
        return None
    flags = os.O_BINARY | (os.O_RDONLY if mode == "rb" else os.O_WRONLY)
    return os.fdopen(msvcrt.open_osfhandle(handle, flags), mode)


def _write_cli(message, *, error=False):
    stream = sys.stderr if error else sys.stdout
    if stream is not None:
        print(message, file=stream, flush=True)
    elif sys.platform == "win32":
        stream = _windows_stream(-12 if error else -11, "wb")
        if stream is not None:
            with stream:
                stream.write((message + "\n").encode("utf-8"))
        elif ctypes.windll.kernel32.AttachConsole(-1):
            with open("CONOUT$", "w", encoding="utf-8") as console:
                print(message, file=console)


def run_smoke_test(storage_dirs=None):
    """Check the bundled UI and API with a fresh loopback server."""
    import qrcode.image.svg  # noqa: F401
    import zeroconf  # noqa: F401
    if sys.platform == "win32":
        import pystray  # noqa: F401
        import send2trash  # noqa: F401

    page = _rule_document("<p>ready</p>")
    rule = '@XPath://p/text()@js: result.toUpperCase()'
    if _legado_rule(page, rule, time.monotonic() + 2) != ["READY"]:
        raise RuntimeError("The bundled Legado rule engine did not initialize")
    with tempfile.TemporaryDirectory(prefix="myreader-smoke-") as temp_dir, ExitStack() as restore:
        verify_demo = PREVIEW_BUILD and not storage_dirs
        if verify_demo:
            old_appdata = os.environ.get("LOCALAPPDATA")
            if old_appdata is None:
                restore.callback(os.environ.pop, "LOCALAPPDATA", None)
            else:
                restore.callback(os.environ.__setitem__, "LOCALAPPDATA", old_appdata)
            os.environ["LOCALAPPDATA"] = temp_dir
            storage_dirs = [preview_profile_dir() / "Library"]
        server_handle = start_embedded_server(storage_dirs or [temp_dir], port=0, enable_beacon=False,
                                              config_file=Path(temp_dir) / "config.json", local_only=True)
        try:
            for path in ("/", "/api/info", "/api/version", "/api/progress", "/api/storage/location",
                         "/static/app.js", "/static/readers.js", "/static/styles.css",
                         "/static/vault_crypto.js", "/static/vault_sw.js", "/vault-sw.js",
                         "/static/vendor/pdfjs/pdf.min.mjs", "/static/vendor/pdfjs/pdf.worker.min.mjs"):
                with closing(HTTPConnection("127.0.0.1", server_handle.port, timeout=5)) as connection:
                    connection.request("GET", path)
                    with connection.getresponse() as response:
                        if response.status != 200:
                            raise RuntimeError(f"GET {path} returned HTTP {response.status}")
                        body = response.read()
                        if path == "/api/info" and json.loads(body).get("isPcHost") is not True:
                            raise RuntimeError("The server did not identify itself as a MyReader PC host")
                        if path == "/api/info" and json.loads(body).get("version") != PC_VERSION:
                            raise RuntimeError("Incorrect desktop version")
                        if path == "/api/version" and not {"libraryVersion", "progressVersion"} <= json.loads(body).keys():
                            raise RuntimeError("The server did not expose library and progress versions")
                        if path.endswith(".mjs") and response.headers.get_content_type() not in {"text/javascript", "application/javascript"}:
                            raise RuntimeError(f"Incorrect JavaScript module MIME type for {path}")
                        asset = "index.html" if path == "/" else "vault_sw.js" if path == "/vault-sw.js" else path.removeprefix("/static/")
                        if (path == "/" or path == "/vault-sw.js" or path.startswith("/static/")) and body != (STATIC_DIR / asset).read_bytes():
                            raise RuntimeError(f"Served content differs from the bundled {asset}")
            if verify_demo:
                # Drive the actual embedded server and assets, never a user's real profile.
                origin = f"http://127.0.0.1:{server_handle.port}"
                for added, existing in ((5, 0), (0, 5)):
                    with closing(HTTPConnection("127.0.0.1", server_handle.port, timeout=12)) as connection:
                        connection.request("POST", "/api/preview/demo", "{}",
                                           {"Origin": origin, "Content-Type": "application/json"})
                        with connection.getresponse() as response:
                            result = json.loads(response.read())
                            if response.status != 200 or result != {
                                "added": added, "existing": existing, "preserved": 0, "folder": "测试样例"
                            }:
                                raise RuntimeError("Embedded preview sample install or duplicate protection failed")
                entries = server_handle.index.catalog_dtos()
                if {item["mediaType"] for item in entries} != {"VIDEO", "WORD", "TEXT", "COMIC", "PDF"}:
                    raise RuntimeError("The embedded preview sample catalog is incomplete")
                _write_cli("DESKTOP_EMBEDDED_DEMO_OK")
        finally:
            server_handle.stop()
    _write_cli(SMOKE_OK)
    return 0


class DesktopBridge:
    def __init__(self, index, activations):
        self._index = index
        self._activations = activations
        self._drops = {}
        self._lock = threading.Lock()
        self._imports = threading.Lock()
        self._closing = threading.Event()
        self._window = None
        self._hwnd = 0
        self._refresh_tray = None
        saved = self._index.settings() if self._index is not None else {}
        self._ui_language = language(saved.get("uiLanguage"))
        self._palette = initial_palette(STATIC_DIR / "css" / "base.css", saved.get("skinId"))

    def _label(self, key):
        return TRAY[self._ui_language][key]

    def _apply_caption(self):
        return apply_caption(self._hwnd, *self._palette)

    def set_presentation(self, locale, dark, caption, foreground):
        old = self._ui_language
        self._ui_language = language(locale)
        self._palette = (dark is True, caption, foreground)
        if old != self._ui_language:
            with suppress(Exception):
                self._window.set_title(self._label("preview" if PREVIEW_BUILD else "title"))
            if self._refresh_tray:
                with suppress(Exception):
                    self._refresh_tray()
        return self._apply_caption()

    def _drop(self, paths):
        if paths:
            token = secrets.token_urlsafe(18)
            with self._lock:
                current = time.monotonic()
                self._drops = {key: entry for key, entry in self._drops.items() if current < entry[0]}
                if len(self._drops) >= 8:
                    return
                self._drops[token] = (current + 120, paths)
            try:
                self._window.evaluate_js(
                    "window.myreaderNativeDrop?.(" + json.dumps({"token": token, "names": [Path(path).name for path in paths]}) + ")"
                )
            except Exception:
                with self._lock:
                    self._drops.pop(token, None)

    def import_drop(self, token, mode):
        with self._lock:
            expires, paths = self._drops.pop(token, (0, ()))
        if time.monotonic() >= expires:
            return {"errors": ["The drop expired. Drop the files again."], "items": []}
        return self._ingest(paths, mode)

    def choose_paths(self, folder=False):
        from webview import FileDialog

        if self._index is None:
            return {"errors": ["Native import is unavailable while attached to another server."], "items": []}
        paths = self._window.create_file_dialog(FileDialog.FOLDER if folder else FileDialog.OPEN,
                                                allow_multiple=not folder)
        return self._ingest(paths or (), "add")

    def toggle_fullscreen(self):
        self._window.toggle_fullscreen()

    def _ingest(self, paths, mode):
        if not paths:
            return {"items": [], "errors": []}
        if self._index is None:
            return {"items": [], "errors": ["Native import is unavailable while attached to another server."]}
        with self._imports:
            if self._closing.is_set():
                return {"items": [], "errors": []}
            try:
                return ingest_paths(self._index, paths, mode, EXT_TO_MEDIA_TYPE)
            except (ValueError, OSError, RuntimeError) as exc:
                return {"items": [], "errors": [str(exc)]}

    def _stop_imports(self):
        self._closing.set()
        with self._imports:
            pass

    def _deliver_activations(self):
        if self._window.events.loaded.wait(20):
            while not self._window.events.closed.is_set():
                try:
                    paths = self._activations.get(timeout=0.3)
                except queue.Empty:
                    continue
                try:
                    if str(self._window.native.WindowState) == "Minimized":
                        self._window.restore()
                    self._window.show()
                    result = self._ingest(paths, "add")
                    self._window.evaluate_js("window.myreaderNativeOpen?.(" + json.dumps(result) + ")")
                except Exception:
                    if self._window.events.closed.is_set():
                        return


def _window_options(bounds_file):
    try:
        bounds = json.loads(bounds_file.read_text(encoding="utf-8"))
        if not isinstance(bounds, dict):
            return {}
        width, height = bounds["width"], bounds["height"]
        if type(width) is not int or type(height) is not int or not (960 <= width <= 32768 and 620 <= height <= 32768):
            return {}
        x, y = bounds.get("x"), bounds.get("y")
        position = {}
        if type(x) is int and type(y) is int and abs(x) <= 65535 and abs(y) <= 65535:
            from ctypes.wintypes import RECT

            region = RECT(x, y, x + min(width, 250), y + 60)
            if ctypes.windll.user32.MonitorFromRect(ctypes.byref(region), 0):
                position = {"x": x, "y": y}
        return {"width": width, "height": height, "maximized": bounds.get("maximized") is True, **position}
    except (OSError, ValueError, KeyError, AttributeError):
        return {}


def _run_native_window(server, webview_data_dir, activations):
    import webview
    from PIL import Image
    from pystray import Icon, Menu, MenuItem

    url = server.url
    webview.settings["ALLOW_DOWNLOADS"] = True
    bounds_file = webview_data_dir.parent / "desktop-window.json"
    options = {"width": 1380, "height": 880, **_window_options(bounds_file)}
    bridge = DesktopBridge(server.index, activations)
    window = webview.create_window(bridge._label("preview" if PREVIEW_BUILD else "title"),
                                   url=url, min_size=(960, 620), js_api=bridge,
                                   text_select=True, zoomable=True, **options)
    bridge._window = window
    tray_ready = threading.Event()
    exiting = threading.Event()

    def save_bounds():
        native = window.native
        window_state = str(native.WindowState)
        if window_state == "Minimized" or native.FormBorderStyle.ToString() == "None":
            return
        rect = native.RestoreBounds if window_state == "Maximized" else native.Bounds
        with suppress(OSError):
            atomic_json(bounds_file, {"x": rect.X, "y": rect.Y, "width": rect.Width,
                                      "height": rect.Height, "maximized": window_state == "Maximized"})

    def close_window():
        if startup_complete.is_set() and not failure:
            save_bounds()
        if not exiting.is_set() and not failure and tray_ready.is_set():
            window.hide()
            return False
        return True

    def show_window(*_):
        if str(window.native.WindowState) == "Minimized":
            window.restore()
        window.show()

    def sharing_paused():
        return server.index is not None and server.index.sharing_paused.is_set()

    def sharing_address():
        if server.index is None or not server.allow_lan or sharing_paused():
            return None
        try:
            for candidate in detect_local_ipv4s():
                address = ipaddress.IPv4Address(candidate)
                if not address.is_loopback and not address.is_unspecified and not address.is_link_local:
                    return f"http://{address}:{int(server.port)}"
        except (OSError, ValueError):
            pass
        return None

    def menu_state():
        return tray_state(managed=server.index is not None, supported=server.allow_lan,
                          paused=sharing_paused(), address=sharing_address())

    def copy_lan(*_):
        address = sharing_address()
        if not address:
            return
        try:
            _windows_powershell(f"Set-Clipboard -Value '{address}'", timeout=5, sta=True).check_returncode()
        except Exception:
            _show_message(bridge._label("copy_failed"), title=bridge._label("preview" if PREVIEW_BUILD else "title"))

    def toggle_sharing(tray, _):
        if server.index is not None and server.allow_lan:
            server.set_sharing_paused(not sharing_paused())
            tray.update_menu()

    def show_settings(*_):
        show_window()
        with suppress(Exception):
            window.evaluate_js("window.myreaderOpenDesktopSettings?.()")

    def exit_tray(*_):
        exiting.set()
        window.destroy()

    def tray_setup(icon):
        icon.visible = True
        tray_ready.set()

    icon_path = STATIC_DIR.parent / "assets" / "myreader.ico"
    with Image.open(icon_path) as bitmap:
        tray_image = bitmap.copy()
    tray = Icon("MyReaderDesktop", tray_image, bridge._label("preview" if PREVIEW_BUILD else "title"), Menu(
        MenuItem(lambda _: bridge._label("open"), show_window, default=True),
        MenuItem(lambda _: bridge._label("settings"), show_settings),
        Menu.SEPARATOR,
        MenuItem(lambda _: bridge._label(menu_state()[0]), lambda: None, enabled=False),
        MenuItem(lambda _: bridge._label("resume" if sharing_paused() else "pause"), toggle_sharing,
                 enabled=lambda _: menu_state()[1], visible=lambda _: menu_state()[1]),
        MenuItem(lambda _: bridge._label("copy"), copy_lan, enabled=lambda _: menu_state()[2]),
        Menu.SEPARATOR,
        MenuItem(lambda _: bridge._label("exit"), exit_tray),
    ))

    def refresh_tray():
        tray.title = bridge._label("preview" if PREVIEW_BUILD else "title")
        tray.update_menu()

    bridge._refresh_tray = refresh_tray
    window.events.closing += close_window
    startup_complete = threading.Event()
    failure = []

    def monitor_initialization():
        # pywebview can log an asynchronous WebView2 failure or select MSHTML
        # without propagating an exception back to start().
        if webview.renderer != "edgechromium":
            failure.append("The Edge WebView2 runtime is unavailable")
        elif not startup_complete.wait(20):
            failure.append("Edge WebView2 did not load the MyReader page")
        if failure and window.events.shown.wait(5) and not window.events.closed.is_set():
            window.destroy()

    def watch_initialization():
        with suppress(Exception):
            bridge._hwnd = int(window.native.Handle.ToInt64())
            bridge._apply_caption()
        if webview.renderer == "edgechromium":
            native_webview = window.native.webview

            def guard_navigation(_, event):
                if event.Uri != url and not event.Uri.startswith(url + "/"):
                    event.Cancel = True

            def receive_native_drop(_, event):
                if (event.Source != url and not event.Source.startswith(url + "/")) or (
                        event.get_WebMessageAsJson() != '"FilesDropped"'):
                    return
                objects = event.get_AdditionalObjects()
                if objects is None:
                    return
                paths = [file.Path for file in list(objects)[:64]
                         if "CoreWebView2File" in str(type(file))]
                if paths:
                    threading.Thread(target=bridge._drop, args=(paths,), daemon=True,
                                     name="MyReader native drop").start()

            hooked_fullscreen = False
            fullscreen_owned = False

            def on_web_fullscreen_changed(core, _):
                # WebView2's Fullscreen API covers the client area. The host mirrors it into
                # pywebview's real fullscreen mode, and restores only a mode it entered.
                nonlocal fullscreen_owned
                try:
                    native = window.native
                    if core.ContainsFullScreenElement and not native.is_fullscreen:
                        native.toggle_fullscreen()
                        fullscreen_owned = True
                    elif not core.ContainsFullScreenElement and fullscreen_owned:
                        if native.is_fullscreen:
                            native.toggle_fullscreen()
                        fullscreen_owned = False
                        bridge._hwnd = int(native.Handle.ToInt64())
                        bridge._apply_caption()
                except Exception:
                    fullscreen_owned = False

            def hook_fullscreen():
                nonlocal hooked_fullscreen
                core = native_webview.CoreWebView2
                if core is not None and not hooked_fullscreen:
                    core.ContainsFullScreenElementChanged += on_web_fullscreen_changed
                    hooked_fullscreen = True

            def initialized(sender, args):
                if not args.IsSuccess:
                    failure.append(f"Edge WebView2 initialization failed: {args.InitializationException}")
                    startup_complete.set()
                    return
                with suppress(Exception):
                    hook_fullscreen()

            with suppress(Exception):
                hook_fullscreen()
            native_webview.WebMessageReceived += receive_native_drop
            native_webview.NavigationStarting += guard_navigation
            native_webview.CoreWebView2InitializationCompleted += initialized

    window.events.before_show += watch_initialization
    window.events.loaded += startup_complete.set
    window.events.closed += startup_complete.set
    monitor = threading.Thread(target=monitor_initialization, daemon=True, name="MyReader WebView2 startup")
    def on_start():
        monitor.start()
        tray.run_detached(setup=tray_setup)
        bridge._deliver_activations()

    try:
        webview.start(on_start, gui="edgechromium", private_mode=False, storage_path=str(webview_data_dir),
                      icon=str(icon_path))
    finally:
        exiting.set()
        tray.stop()
        bridge._stop_imports()
        startup_complete.set()
        if monitor.ident is not None:
            monitor.join()
    if failure or not window.events.shown.is_set():
        raise RuntimeError(failure[0] if failure else "The native window did not start")


def _show_message(message, flags=0, *, title=None):
    if sys.platform == "win32":
        ctypes.windll.user32.MessageBoxW(None, message, title or TITLE, flags)
    else:
        _write_cli(message, error=True)


def resolve_webview_data_dir(primary_dir, *, migrate=True):
    """Resolve the user cache and publish a complete copy of the legacy profile if needed."""
    if sys.platform == "win32":
        local_app_data = os.environ.get("LOCALAPPDATA")
        cache_root = Path(local_app_data) if local_app_data else Path.home() / "AppData" / "Local"
        destination = preview_profile_dir() / "WebView2" if PREVIEW_BUILD else cache_root / "MyReader" / "WebView2"
    else:
        destination = Path.home() / ".cache" / "myreader" / "webview"

    if not migrate or PREVIEW_BUILD:
        return destination

    legacy = Path(primary_dir) / ".myreader_webview"

    def is_link(path):
        info = path.lstat()
        return stat.S_ISLNK(info.st_mode) or bool(
            getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT)

    def ignore_links(directory, names):
        return [name for name in names if is_link(Path(directory) / name)]

    try:
        if not destination.exists() and legacy.is_dir() and not is_link(legacy):
            destination.parent.mkdir(parents=True, exist_ok=True)
            with tempfile.TemporaryDirectory(prefix=".webview-migration-", dir=destination.parent) as stage:
                profile = Path(stage) / "profile"
                shutil.copytree(legacy, profile, ignore=ignore_links)
                if not destination.exists():
                    profile.rename(destination)
    except OSError:
        pass  # The runtime can initialize a fresh profile if the old files are locked or unavailable.
    return destination


def run_desktop(storage_dirs, port, device_name, enable_beacon, paths=(), *, local_only=False):
    enable_high_dpi()
    storage_dirs = configured_storage_dirs(storage_dirs)
    profile = resolve_webview_data_dir(storage_dirs[0], migrate=False)
    instance = DesktopInstance(profile.parent) if sys.platform == "win32" else None
    activations = queue.Queue(maxsize=32)
    paths = [os.path.abspath(path) for path in paths]
    activations.put_nowait(paths)

    def activate(incoming):
        try:
            activations.put_nowait(incoming)
        except queue.Full as exc:
            raise ValueError("The desktop activation queue is full") from exc

    try:
        if instance is not None:
            if not instance.claim():
                instance.forward(paths)
                return 0
            instance.listen(activate)
        with ThreadPoolExecutor(max_workers=1, thread_name_prefix="MyReader startup") as startup:
            server = startup.submit(
                start_embedded_server, storage_dirs, port, device_name, enable_beacon, local_only=local_only
            ).result()
        try:
            primary = server.index.primary_dir if server.index else Path(storage_dirs[0]).resolve()
            webview_data_dir = resolve_webview_data_dir(primary)
            try:
                _run_native_window(server, webview_data_dir, activations)
            except Exception as exc:
                def keep_server_for_browser():
                    _show_message("MyReader is open in your browser. Select OK when you are finished to stop MyReader.")

                owns_server = server.index is not None
                if owns_server:
                    while not activations.empty():
                        pending = activations.get_nowait()
                        if pending:
                            result = ingest_paths(server.index, pending, "add", EXT_TO_MEDIA_TYPE)
                            if result["errors"]:
                                _show_message("\n".join(result["errors"]))
                if not launch_desktop_window(
                    server.url,
                    browser_profile=webview_data_dir / "fallback-browser" if owns_server else None,
                    on_default_browser=keep_server_for_browser if owns_server else None,
                ):
                    raise RuntimeError(f"Could not open the MyReader window or browser.\n\n{exc}") from exc
        finally:
            server.stop()
    finally:
        if instance is not None:
            instance.close()
    return 0


def main():
    if sys.argv[1:] in (["--internal-regex-worker"], ["--internal-regex-worker-loop"]):
        worker = pc_regex_worker.run_loop if sys.argv[1].endswith("-loop") else pc_regex_worker.run
        with closing(sys.stdin.buffer if sys.stdin else _windows_stream(-10, "rb")) as stdin:
            with closing(sys.stdout.buffer if sys.stdout else _windows_stream(-11, "wb")) as stdout:
                worker(stdin, stdout)
        return 0

    parser = argparse.ArgumentParser(description=TITLE)
    parser.add_argument("--dir", action="append", type=Path, help="Storage folder (repeat for additional folders)")
    parser.add_argument("--port", type=int, default=0 if PREVIEW_BUILD else DEFAULT_HTTP_PORT, help="Preferred HTTP port")
    if PREVIEW_BUILD:
        parser.add_argument("--enable-lan", action="store_true", help="Allow LAN testing with the preview library")
    parser.add_argument("--name", help="Device name shown to other MyReader devices")
    parser.add_argument("--no-beacon", action="store_true", help="Disable UDP discovery broadcasts")
    parser.add_argument("--smoke-test", action="store_true", help="Verify the embedded server and exit")
    parser.add_argument("--expect-version", help="Require this embedded version during a smoke test")
    parser.add_argument("paths", nargs="*", help="Local files or folders to open")
    args = parser.parse_args()
    try:
        if args.expect_version and not args.smoke_test:
            parser.error("--expect-version requires --smoke-test")
        if args.smoke_test:
            if args.expect_version and args.expect_version != PC_VERSION:
                raise RuntimeError(f"Expected {args.expect_version}, got {PC_VERSION}")
            return run_smoke_test(args.dir)
        local_only = PREVIEW_BUILD and not args.enable_lan
        return run_desktop(args.dir, args.port, args.name, not args.no_beacon, args.paths, local_only=local_only)
    except Exception as exc:
        if args.smoke_test:
            _write_cli(f"MyReader smoke test failed: {exc}", error=True)
        else:
            _show_message(f"MyReader could not start.\n\n{exc}", flags=0x10)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
