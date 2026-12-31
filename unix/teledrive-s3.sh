#!/usr/bin/env bash
# Starts the TeleDrive S3 gateway (Telegram storage) on Linux / macOS.
set -euo pipefail
DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

if ! command -v node >/dev/null 2>&1; then
  echo "Node.js not found. Run $DIR/install.sh first." >&2
  exit 1
fi

exec node "$DIR/teledrive.js" "$@"
