"""Isolated subprocess for applying editable web-novel patterns with a deadline."""

import json
import re
import sys


def run(stdin, stdout):
    request = json.load(stdin)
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
    stdout.write(json.dumps(matches, ensure_ascii=False).encode("utf-8"))
    stdout.flush()


if __name__ == "__main__":
    run(sys.stdin.buffer, sys.stdout.buffer)
