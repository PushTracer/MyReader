"""Windows-native caption palette and tray copy; keeps the system title bar and menu."""

from __future__ import annotations

import ctypes
import re
import sys

COLORS = re.compile(r"#[0-9a-fA-F]{6}\Z")
DEFAULT = 0xFFFFFFFF
DWMWA_USE_IMMERSIVE_DARK_MODE = 20
DWMWA_CAPTION_COLOR = 35
DWMWA_TEXT_COLOR = 36
_WIN11 = 22000

TRAY = {
    "zh-CN": {
        "title": "MyReader 桌面版",
        "preview": "MyReader 桌面预览版",
        "open": "显示 MyReader",
        "settings": "应用设置…",
        "lan_on": "局域网共享：已开启",
        "lan_off": "局域网共享：已暂停",
        "lan_local": "局域网共享：仅本机",
        "lan_attached": "局域网共享：由其他窗口管理",
        "pause": "暂停局域网共享",
        "resume": "恢复局域网共享",
        "copy": "复制本机共享地址",
        "copy_failed": "未能复制本机共享地址。",
        "exit": "退出 MyReader",
    },
    "en": {
        "title": "MyReader Desktop",
        "preview": "MyReader Desktop Preview",
        "open": "Show MyReader",
        "settings": "App settings…",
        "lan_on": "LAN sharing: on",
        "lan_off": "LAN sharing: paused",
        "lan_local": "LAN sharing: local only",
        "lan_attached": "LAN sharing: managed by another window",
        "pause": "Pause LAN sharing",
        "resume": "Resume LAN sharing",
        "copy": "Copy local sharing address",
        "copy_failed": "Could not copy the local sharing address.",
        "exit": "Exit MyReader",
    },
}


def language(value):
    return "en" if value == "en" else "zh-CN"


def tray_state(*, managed, supported, paused, address):
    if not managed:
        return "lan_attached", False, False
    if not supported:
        return "lan_local", False, False
    if paused:
        return "lan_off", True, False
    return "lan_on", True, bool(address)


def _components(rgb):
    return tuple(int(rgb[start:start+2], 16) for start in (1, 3, 5))


def _luminance(rgb):
    def channel(c):
        s = c / 255.0
        return s / 12.92 if s <= 0.04045 else ((s + 0.055) / 1.055) ** 2.4
    return sum(channel(c) * weight for c, weight in zip(_components(rgb), (0.2126, 0.7152, 0.0722)))


def _contrast(a, b):
    low, high = sorted((_luminance(a), _luminance(b)))
    return (high + .05) / (low + .05)


def _colorref(rgb):
    r, g, b = _components(rgb)
    return r | (g << 8) | (b << 16)


def caption_attributes(build, high_contrast, dark, caption, foreground):
    if build < _WIN11:
        return {}
    if high_contrast or not all(isinstance(c, str) and COLORS.fullmatch(c) for c in (caption, foreground)):
        return {DWMWA_USE_IMMERSIVE_DARK_MODE: 0, DWMWA_CAPTION_COLOR: DEFAULT, DWMWA_TEXT_COLOR: DEFAULT}
    if _contrast(caption, foreground) < 4.5:
        foreground = max(("#000000", "#FFFFFF"), key=lambda color: _contrast(caption, color))
    return {
        DWMWA_USE_IMMERSIVE_DARK_MODE: int(bool(dark)),
        DWMWA_CAPTION_COLOR: _colorref(caption),
        DWMWA_TEXT_COLOR: _colorref(foreground),
    }


def initial_palette(css_path, skin):
    if not isinstance(skin, str) or not re.fullmatch(r"[a-z_]+", skin):
        skin = "paper_light"
    try:
        css = css_path.read_text(encoding="utf-8")
        match = re.search(r'\[data-skin="' + re.escape(skin) + r'"\]\s*\{([^}]+)\}', css)
        if not match:
            return False, "#f6f6fb", "#201f34"
        block = match.group(1)
        caption = re.search(r"--bg:\s*(#[0-9a-f]{6})\s*;", block, re.I).group(1)
        foreground = re.search(r"--text:\s*(#[0-9a-f]{6})\s*;", block, re.I).group(1)
        return bool(re.search(r"color-scheme:\s*dark\s*;", block)), caption, foreground
    except (OSError, AttributeError):
        return False, "#f6f6fb", "#201f34"


def _high_contrast():
    class Info(ctypes.Structure):
        _fields_ = [("size", ctypes.c_uint32), ("flags", ctypes.c_uint32), ("scheme", ctypes.c_wchar_p)]
    value = Info(ctypes.sizeof(Info), 0, None)
    success = ctypes.windll.user32.SystemParametersInfoW(0x0042, value.size, ctypes.byref(value), 0)
    return not success or bool(value.flags & 1)


def apply_caption(hwnd, dark, caption, foreground):
    """Use documented DWM color attributes; never replace or emulate the system frame."""
    if sys.platform != "win32" or not hwnd:
        return False
    try:
        attrs = caption_attributes(sys.getwindowsversion().build, _high_contrast(), dark, caption, foreground)
        if not attrs:
            return False
        from ctypes.wintypes import HWND, DWORD
        set_attr = ctypes.windll.dwmapi.DwmSetWindowAttribute
        set_attr.argtypes = (HWND, DWORD, ctypes.c_void_p, DWORD)
        set_attr.restype = ctypes.c_long
        succeeded = True
        for attr, color in attrs.items():
            v = ctypes.c_uint32(color)
            if set_attr(HWND(hwnd), attr, ctypes.byref(v), ctypes.sizeof(v)) != 0:
                succeeded = False
        if not succeeded:
            for attr in (DWMWA_CAPTION_COLOR, DWMWA_TEXT_COLOR):
                v = ctypes.c_uint32(DEFAULT)
                set_attr(HWND(hwnd), attr, ctypes.byref(v), ctypes.sizeof(v))
        return succeeded
    except (AttributeError, OSError, TypeError, ValueError):
        return False

