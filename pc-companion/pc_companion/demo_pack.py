"""Sample media bundled only in the preview build, imported into its isolated library."""

import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import sys
import tempfile
import threading

from pc_companion.profile import preview_profile_dir

FOLDER = "测试样例"
_NAME = re.compile(r"[a-z0-9-]+\.[a-z0-9]+")
_SHA = re.compile(r"[a-f0-9]{64}")
_FORMATS = {".mp4", ".docx", ".txt", ".cbz", ".pdf"}
_LOCK = threading.Lock()
SOURCE = (
    Path(sys._MEIPASS) / "myreader-demo" if getattr(sys, "frozen", False)
    else Path(__file__).resolve().parents[2] / "demo-pack" / "assets" / "myreader-demo"
)


def _linked(st):
    return stat.S_ISLNK(st.st_mode) or bool(getattr(st, "st_file_attributes", 0) & 0x400)


def _matches(path, size, digest):
    info = path.lstat()
    if _linked(info) or not stat.S_ISREG(info.st_mode) or info.st_size != size:
        return False
    sha = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(128 * 1024), b""):
            sha.update(block)
    return sha.hexdigest() == digest


def verify_pack(source=SOURCE):
    manifest = json.loads((source / "manifest.json").read_text(encoding="utf-8"))
    items = manifest["items"]
    if manifest["revision"] != 1 or len(items) != len(_FORMATS):
        raise ValueError("预览包内样例清单不正确")
    found = set()
    titles = set()
    for row in items:
        name, size, sha, title = (row[key] for key in ("name", "bytes", "sha256", "title"))
        if (not _NAME.fullmatch(name) or not _SHA.fullmatch(sha) or not 0 < size <= 16 * 1024**2
                or not title or len(title) > 100 or re.search(r'[<>:"/\\|?*\x00-\x1f]', title)):
            raise ValueError("预览包内样例条目不正确")
        kind = Path(name).suffix
        if kind not in _FORMATS or kind in found or title in titles:
            raise ValueError("预览包内样例格式重复或不正确")
        if not _matches(source / name, size, sha):
            raise ValueError("安装包内样例校验失败")
        titles.add(title)
        found.add(kind)
    return items


def isolated_root(primary_dir):
    profile = preview_profile_dir()
    return primary_dir == profile.parent.resolve() / profile.name / "Library"


def install(index):
    if not isolated_root(index.primary_dir):
        raise ValueError("请将预览版存储位置切回默认后载入测试样例")
    # Existing storage-write guard prevents relocating the index during the import.
    with _LOCK:
        source = SOURCE
        rows = verify_pack(source)
        folder = index.primary_dir / FOLDER
        folder.mkdir(exist_ok=True)
        if folder.resolve(strict=True) != folder or _linked(folder.lstat()) or not folder.is_dir():
            raise ValueError("测试样例文件夹位置已被占用，未覆盖")
        added, existing, preserved = 0, 0, 0
        for row in rows:
            suffix = Path(row["name"]).suffix
            dest = folder / f'{row["title"]}{suffix}'
            if os.path.lexists(dest):
                if _matches(dest, row["bytes"], row["sha256"]):
                    existing += 1
                else:
                    preserved += 1
                continue
            stage = None
            try:
                with tempfile.NamedTemporaryFile(dir=folder, prefix=".myreader-demo-", delete=False) as tmp:
                    stage = Path(tmp.name)
                    with (source / row["name"]).open("rb") as payload:
                        shutil.copyfileobj(payload, tmp, length=128 * 1024)
                    tmp.flush()
                    os.fsync(tmp.fileno())
                if not _matches(stage, row["bytes"], row["sha256"]):
                    raise ValueError("落盘样例校验失败")
                # An atomic, no-replace commit. Don't overwrite files even on a race.
                try:
                    os.link(stage, dest)
                    added += 1
                except FileExistsError:
                    preserved += 1
            finally:
                if stage is not None:
                    stage.unlink(missing_ok=True)
        index.rescan()
        return {"added": added, "existing": existing, "preserved": preserved, "folder": FOLDER}

