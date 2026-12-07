#!/bin/sh
script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd) || exit 1
exec python3 -B "$script_dir/myreader_pc_server.py" --app "$@"
