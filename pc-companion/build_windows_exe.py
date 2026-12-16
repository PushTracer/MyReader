"""Generate the MyReader icon and package the Windows desktop executable."""

import argparse
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path


COMPANION_DIR = Path(__file__).resolve().parent
ICON_PATH = COMPANION_DIR / "assets" / "myreader.ico"
ICON_SIZES = (16, 24, 32, 48, 64, 128, 256)
STATIC_DIR = COMPANION_DIR / "static"
PDFJS_FILES = ("pdf.min.mjs", "pdf.worker.min.mjs", "pdf_viewer.mjs", "pdf_viewer.css")


def generate_icon(destination=ICON_PATH):
    from PIL import Image, ImageDraw

    scale = 4
    canvas_size = 256 * scale
    image = Image.new("RGBA", (canvas_size, canvas_size))
    draw = ImageDraw.Draw(image)

    def box(coords):
        return tuple(int(coord * scale) for coord in coords)

    draw.rounded_rectangle(box((8, 8, 248, 248)), radius=51 * scale, fill="#232843")
    tile = Image.new("L", image.size)
    ImageDraw.Draw(tile).rounded_rectangle(box((11, 11, 245, 245)), radius=48 * scale, fill=255)
    gradient = Image.new("RGBA", image.size)
    shading = ImageDraw.Draw(gradient)
    top, bottom = (77, 87, 137), (42, 46, 75)
    for y in range(canvas_size):
        color = tuple(round(start + (end - start) * y / (canvas_size - 1)) for start, end in zip(top, bottom))
        shading.line((0, y, canvas_size - 1, y), fill=color + (255,))
    image.paste(gradient, mask=tile)

    left_cover = [(40, 82), (56, 77), (83, 79), (107, 89), (128, 105), (128, 195),
                  (111, 188), (90, 182), (67, 181), (40, 187)]
    left_page = [(47, 73), (63, 69), (81, 69), (97, 73), (112, 80), (123, 89),
                 (123, 179), (110, 171), (95, 165), (80, 162), (64, 162), (47, 166)]

    def draw_book_half(coords, left_color, right_color):
        draw.polygon([(x * scale, y * scale) for x, y in coords], fill=left_color)
        draw.polygon([((256 - x) * scale, y * scale) for x, y in coords], fill=right_color)

    draw_book_half(left_cover, "#c5ad8c", "#ad9277")
    draw_book_half(left_page, "#fff1d5", "#f3dfb9")
    image = image.resize((256, 256), Image.Resampling.LANCZOS)
    destination.parent.mkdir(parents=True, exist_ok=True)
    image.save(destination, sizes=[(size, size) for size in ICON_SIZES])
    return destination


def verify_static_assets(executable, static_dir=STATIC_DIR):
    from PyInstaller.archive.readers import CArchiveReader

    files = {f"static/{file.relative_to(static_dir).as_posix()}": file
             for file in static_dir.rglob("*") if file.is_file()}
    for name in PDFJS_FILES:
        if f"static/vendor/pdfjs/{name}" not in files:
            raise RuntimeError(f"Required PDF.js file missing: {name}")
    archive = CArchiveReader(str(executable))
    bundled = {name.replace("\\", "/"): name for name in archive.toc
               if name.replace("\\", "/").startswith("static/")}
    missing = files.keys() - bundled.keys()
    extra = bundled.keys() - files.keys()
    if missing or extra:
        raise RuntimeError(f"Bundled static paths differ (missing: {sorted(missing)}, extra: {sorted(extra)})")
    for name, file in sorted(files.items()):
        if archive.extract(bundled[name]) != file.read_bytes():
            raise RuntimeError(f"Bundled static file differs: {name}")
    return len(files)


def build_executable(icon, *, preview=False):
    build_dir = Path(tempfile.gettempdir()) / "myreader_exe_build"
    build_dir.mkdir(parents=True, exist_ok=True)
    dist = COMPANION_DIR / "dist"
    dist.mkdir(parents=True, exist_ok=True)
    name = "MyReaderDesktopPreview" if preview else "MyReaderDesktop"
    executable = dist / (name + ".exe")
    with tempfile.TemporaryDirectory(prefix="build-", dir=build_dir) as work:
        work = Path(work)
        options = []
        if preview:
            hook = work / "preview_channel.py"
            hook.write_text("import sys\nsys._myreader_preview = True\n", encoding="utf-8")
            from pc_companion.demo_pack import SOURCE, verify_pack

            verify_pack()
            options.extend(("--runtime-hook", str(hook), "--add-data", f"{SOURCE}{os.pathsep}myreader-demo"))
        subprocess.run([
            sys.executable, "-m", "PyInstaller",
            "--onefile", "--windowed", "--noupx", "--noconfirm", "--name", name, *options,
            "--icon", str(icon),
            "--add-data", f"{STATIC_DIR}{os.pathsep}static",
            "--add-data", f"{icon}{os.pathsep}assets",
            "--collect-all", "webview",
            "--hidden-import", "pystray._win32",
            "--collect-all", "pythonnet",
            "--collect-all", "clr_loader",
            "--collect-submodules", "zeroconf",
            "--collect-submodules", "qrcode",
            "--collect-submodules", "pc_companion",
            "--collect-submodules", "pc_server_internal",
            "--workpath", str(work / "work"), "--specpath", str(work), "--distpath", str(work / "dist"),
            str(COMPANION_DIR / "myreader_desktop.py"),
        ], cwd=work, check=True)
        built = work / "dist" / executable.name
        count = verify_static_assets(built)
        with tempfile.NamedTemporaryFile(prefix=".myreader-", suffix=".exe", dir=dist, delete=False) as output:
            incoming = Path(output.name)
        try:
            shutil.copyfile(built, incoming)
            os.replace(incoming, executable)
        finally:
            incoming.unlink(missing_ok=True)
        print(f"Verified {count} embedded static files byte for byte", flush=True)
    return executable


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--no-build", "--icon-only", action="store_true", help="Generate the icon only")
    parser.add_argument("--preview", action="store_true", help="Use isolated preview defaults")
    args = parser.parse_args()
    if not args.no_build and sys.platform != "win32":
        parser.error("Build the Windows executable on Windows, or use --icon-only")
    icon = generate_icon()
    print(f"Generated {icon}", flush=True)
    if not args.no_build:
        print(f"Built {build_executable(icon, preview=args.preview)}", flush=True)


if __name__ == "__main__":
    main()
