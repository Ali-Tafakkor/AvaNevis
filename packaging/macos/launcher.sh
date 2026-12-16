#!/bin/sh
set -eu
resources=$(CDPATH= cd -- "$(dirname -- "$0")/../Resources" && pwd)
exec "$resources/python/bin/python3.13" -I -B "$resources/launcher.py" "$@"
