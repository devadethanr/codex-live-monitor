#!/bin/sh
# Installs only an independent read-only monitor; no services or Codex changes.
set -eu
root="$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)"
dest="${XDG_DATA_HOME:-$HOME/.local/share}/agent-watch"
mkdir -p "$dest"
cp "$root/host/monitor.py" "$dest/monitor.py"
echo "Agent Watch installed at $dest. Leave this terminal running."
exec python3 "$dest/monitor.py" "$@"
