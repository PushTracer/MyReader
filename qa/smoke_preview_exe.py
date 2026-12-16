"""Run the frozen entry point and require a verified version and smoke marker."""

import argparse
import subprocess
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("executable", type=Path)
    parser.add_argument("version")
    args = parser.parse_args()
    result = subprocess.run(
        [str(args.executable.resolve(strict=True)), "--smoke-test", "--expect-version", args.version],
        capture_output=True, encoding="utf-8", errors="replace", timeout=90, check=False,
    )
    print(result.stdout + result.stderr, end="")
    expected = {"DESKTOP_EXE_SMOKE_OK", "DESKTOP_EMBEDDED_DEMO_OK"}
    if result.returncode != 0 or not expected.issubset(result.stdout.splitlines()):
        raise SystemExit("Frozen MyReader or embedded demo smoke test failed")


if __name__ == "__main__":
    main()
