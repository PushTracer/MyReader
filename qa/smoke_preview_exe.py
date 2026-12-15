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
    if result.returncode != 0 or "DESKTOP_EXE_SMOKE_OK" not in result.stdout.splitlines():
        raise SystemExit("Frozen MyReader smoke test failed")


if __name__ == "__main__":
    main()
