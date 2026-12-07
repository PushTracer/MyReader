"""Native Windows entry point for MyReader PC Companion."""

import argparse
import ctypes
import json
import os
import shutil
import stat
import sys
import tempfile
import threading
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from http.client import HTTPConnection
from pathlib import Path

import pc_regex_worker
from myreader_pc_server import (
    DEFAULT_HTTP_PORT, STATIC_DIR, configured_storage_dirs, launch_desktop_window, start_embedded_server,
)


TITLE = "MyReader Desktop"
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
    with tempfile.TemporaryDirectory(prefix="myreader-smoke-") as temp_dir:
        server_handle = start_embedded_server(storage_dirs or [temp_dir], port=0, enable_beacon=False,
                                              config_file=Path(temp_dir) / "config.json")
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
                        if path == "/api/version" and not {"libraryVersion", "progressVersion"} <= json.loads(body).keys():
                            raise RuntimeError("The server did not expose library and progress versions")
                        if path.endswith(".mjs") and response.headers.get_content_type() not in {"text/javascript", "application/javascript"}:
                            raise RuntimeError(f"Incorrect JavaScript module MIME type for {path}")
                        asset = "index.html" if path == "/" else "vault_sw.js" if path == "/vault-sw.js" else path.removeprefix("/static/")
                        if (path == "/" or path == "/vault-sw.js" or path.startswith("/static/")) and body != (STATIC_DIR / asset).read_bytes():
                            raise RuntimeError(f"Served content differs from the bundled {asset}")
        finally:
            server_handle.stop()
    _write_cli(SMOKE_OK)
    return 0


def _run_native_window(url, webview_data_dir):
    import webview

    webview.settings["ALLOW_DOWNLOADS"] = True
    window = webview.create_window(TITLE, url=url, width=1380, height=880, min_size=(960, 620),
                                   text_select=True, zoomable=True)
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
        if webview.renderer == "edgechromium":
            def initialized(sender, args):
                if not args.IsSuccess:
                    failure.append(f"Edge WebView2 initialization failed: {args.InitializationException}")
                    startup_complete.set()

            window.native.webview.CoreWebView2InitializationCompleted += initialized

    window.events.before_show += watch_initialization
    window.events.loaded += startup_complete.set
    window.events.closed += startup_complete.set
    monitor = threading.Thread(target=monitor_initialization, daemon=True, name="MyReader WebView2 startup")
    icon = STATIC_DIR.parent / "assets" / "myreader.ico"
    try:
        webview.start(monitor.start, gui="edgechromium", private_mode=False, storage_path=str(webview_data_dir),
                      icon=str(icon) if icon.is_file() else None)
    finally:
        startup_complete.set()
        if monitor.ident is not None:
            monitor.join()
    if failure or not window.events.shown.is_set():
        raise RuntimeError(failure[0] if failure else "The native window did not start")


def _show_message(message, flags=0):
    if sys.platform == "win32":
        ctypes.windll.user32.MessageBoxW(None, message, TITLE, flags)
    else:
        _write_cli(message, error=True)


def resolve_webview_data_dir(primary_dir):
    """Resolve the user cache and publish a complete copy of the legacy profile if needed."""
    if sys.platform == "win32":
        local_app_data = os.environ.get("LOCALAPPDATA")
        cache_root = Path(local_app_data) if local_app_data else Path.home() / "AppData" / "Local"
        destination = cache_root / "MyReader" / "WebView2"
    else:
        destination = Path.home() / ".cache" / "myreader" / "webview"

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


def run_desktop(storage_dirs, port, device_name, enable_beacon):
    enable_high_dpi()
    storage_dirs = configured_storage_dirs(storage_dirs)
    with ThreadPoolExecutor(max_workers=1, thread_name_prefix="MyReader startup") as startup:
        server_handle = startup.submit(start_embedded_server, storage_dirs, port, device_name, enable_beacon).result()
    try:
        primary_dir = server_handle.index.primary_dir if server_handle.index else Path(storage_dirs[0]).resolve()
        webview_data_dir = resolve_webview_data_dir(primary_dir)
        try:
            _run_native_window(server_handle.url, webview_data_dir)
        except Exception as exc:
            def keep_server_for_browser():
                _show_message("MyReader is open in your browser. Select OK when you are finished to stop MyReader.")

            owns_server = server_handle.index is not None
            if not launch_desktop_window(
                server_handle.url,
                browser_profile=webview_data_dir / "fallback-browser" if owns_server else None,
                on_default_browser=keep_server_for_browser if owns_server else None,
            ):
                raise RuntimeError(f"Could not open the MyReader window or browser.\n\n{exc}") from exc
    finally:
        server_handle.stop()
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
    parser.add_argument("--port", type=int, default=DEFAULT_HTTP_PORT, help="Preferred HTTP port")
    parser.add_argument("--name", help="Device name shown to other MyReader devices")
    parser.add_argument("--no-beacon", action="store_true", help="Disable UDP discovery broadcasts")
    parser.add_argument("--smoke-test", action="store_true", help="Verify the embedded server and exit")
    args = parser.parse_args()
    try:
        if args.smoke_test:
            return run_smoke_test(args.dir)
        return run_desktop(args.dir, args.port, args.name, not args.no_beacon)
    except Exception as exc:
        if args.smoke_test:
            _write_cli(f"MyReader smoke test failed: {exc}", error=True)
        else:
            _show_message(f"MyReader could not start.\n\n{exc}", flags=0x10)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
