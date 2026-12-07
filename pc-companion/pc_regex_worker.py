"""Isolated subprocess for applying editable web-novel patterns with a deadline."""

import json
import re
import sys


def _matches(request):
    matches = []
    total_chars = 0
    for match in re.finditer(request["pattern"], request["text"], re.I | re.S):
        whole, groups, named = match.group(), match.groups(), match.groupdict()
        total_chars += len(whole) + sum(len(group or "") for group in (*groups, *named.values()))
        if total_chars > 8 * 1024 * 1024:
            break
        matches.append([whole, groups, named])
        if len(matches) >= request["limit"]:
            break
    return matches


def run(stdin, stdout):
    stdout.write(json.dumps(_matches(json.load(stdin)), ensure_ascii=False).encode("utf-8"))
    stdout.flush()


def run_loop(stdin, stdout):
    for line in stdin:
        request_id = None
        try:
            request = json.loads(line)
            request_id = request["id"]
            response = {"id": request_id, "matches": _matches(request)}
        except (ValueError, TypeError, KeyError, re.error, OverflowError, RecursionError):
            response = {"id": request_id, "error": "Source regex could not be applied"}
        stdout.write(json.dumps(response, ensure_ascii=False).encode("utf-8") + b"\n")
        stdout.flush()


if __name__ == "__main__":
    worker = run_loop if sys.argv[1:] == ["--loop"] else run
    worker(sys.stdin.buffer, sys.stdout.buffer)
