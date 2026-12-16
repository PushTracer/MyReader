"""Channel-specific defaults, fixed by the Windows packaging entry point."""

import os
import sys
from pathlib import Path


# Set by a bundled PyInstaller runtime hook, not by the downloaded filename.
PREVIEW_BUILD = getattr(sys, "_myreader_preview", False) is True


def preview_profile_dir():
    local = os.environ.get("LOCALAPPDATA")
    root = Path(local) if local else Path.home() / "AppData" / "Local"
    return root / "MyReaderPreview"
