"""Measure an authorized MyReader test session via adb. Standard library only."""
import argparse
import csv
import io
import json
import math
import re
import subprocess
import time

PACKAGE = "com.myreader"


def analyze(text, refresh_hz=None):
    if refresh_hz is not None and not (math.isfinite(refresh_hz) and refresh_hz > 0):
        raise ValueError("refresh_hz must be positive and finite")
    result = {}
    for label, key in (("Total frames rendered", "frames"), ("Janky frames", "janky")):
        m = re.search(r"^" + label + r":\s*(\d+)", text, re.M)
        if m:
            result[key] = int(m.group(1))
    durations = []
    for section in text.split("---PROFILEDATA---")[1::2]:
        for frame in csv.DictReader(io.StringIO(section.strip())):
            try:
                elapsed = int(frame["FrameCompleted"]) - int(frame["IntendedVsync"])
                if int(frame["Flags"]) == 0 and 0 < elapsed < 60_000_000_000:
                    durations.append(elapsed / 1_000_000)
            except (TypeError, ValueError, KeyError):
                continue
    durations.sort()
    result["sampled_frames"] = len(durations)
    if refresh_hz is not None:
        budget_ms = 1000 / refresh_hz
        result.update(reference_hz=refresh_hz, reference_budget_ms=round(budget_ms, 3))
        if durations:
            over = sum(ms > budget_ms for ms in durations)
            result.update(over_budget_frames=over, over_budget_pct=round(100 * over / len(durations), 2))
    if durations:
        for p in (50, 95, 99):
            result[f"p{p}_ms"] = round(durations[math.ceil(p * len(durations) / 100) - 1], 2)
    return result


def run(args):
    cmd = [args.adb] + (["-s", args.serial] if args.serial else [])

    def adb(*parts):
        return subprocess.run(cmd + ["shell", *parts], capture_output=True, text=True,
                              errors="replace", check=True, timeout=30).stdout

    if not adb("pm", "path", PACKAGE).startswith("package:"):
        raise SystemExit("Install MyReader on the selected test device first.")
    initial = adb("pidof", PACKAGE) if PACKAGE in adb("ps", "-A") else ""
    started = adb("am", "start", "-W", "-n", PACKAGE + "/.MainActivity")
    report = dict(label=args.label, already_running=bool(initial.strip()), seconds=args.seconds)
    for field in ("TotalTime", "WaitTime", "LaunchState"):
        m = re.search(r"^" + field + r":\s*(\S+)", started, re.M)
        if m:
            report[field] = m.group(1)
    time.sleep(1)
    first_pid = adb("pidof", PACKAGE).strip()
    if not first_pid:
        raise RuntimeError("Application did not start")
    adb("dumpsys", "gfxinfo", PACKAGE, "reset")
    print("Measurement started. Exercise the selected reading workflow.", flush=True)
    samples = []
    started_at = time.monotonic()
    while time.monotonic() - started_at < args.seconds:
        usage = adb("dumpsys", "meminfo", PACKAGE)
        match = re.search(r"TOTAL(?: PSS:)?\s+(\d+)", usage)
        if match:
            samples.append(int(match.group(1)))
        time.sleep(1)
    if adb("pidof", PACKAGE).strip() != first_pid:
        raise RuntimeError("Application restarted during the run")
    report.update(analyze(adb("dumpsys", "gfxinfo", PACKAGE, "framestats"), args.refresh_hz))
    report["sampled_peak_pss_kib"] = max(samples, default=None)
    report["memory_samples"] = len(samples)
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--serial")
    parser.add_argument("--label", default="reader")
    parser.add_argument("--seconds", type=int, default=30)
    parser.add_argument("--refresh-hz", type=float, help="Reference Hz for the frame budget only")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.seconds < 1:
        parser.error("--seconds must be positive")
    if args.refresh_hz is not None and not (math.isfinite(args.refresh_hz) and args.refresh_hz > 0):
        parser.error("--refresh-hz must be positive and finite")
    if args.self_test:
        sample = """Total frames rendered: 3
Janky frames: 1
---PROFILEDATA---
Flags,IntendedVsync,FrameCompleted,
0,100,8000100,
0,1100,22001100,
1,2000,70002000,
---PROFILEDATA---"""
        parsed = analyze(sample)
        assert parsed == dict(frames=3, janky=1, sampled_frames=2, p50_ms=8, p95_ms=22, p99_ms=22)
        assert analyze("") == {"sampled_frames": 0}
        ref = analyze(sample, 120)
        assert ref["reference_budget_ms"] == 8.333
        assert ref["over_budget_frames"] == 1 and ref["over_budget_pct"] == 50
        assert analyze(sample, 125)["over_budget_frames"] == 1  # exactly 8 ms is within budget
        assert "over_budget_pct" not in analyze("", 90)
        print("FRAME_PARSER_OK")
    else:
        run(args)
