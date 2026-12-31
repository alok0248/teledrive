#!/usr/bin/env bash
# TeleDrive S3 gateway installer for Ubuntu / Debian (and other Linux distros with apt).
# Installs Node.js, downloads a current rclone (needed for "rclone serve s3"), copies the shared
# drive modules and installs the Node dependencies.
set -euo pipefail
DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

SUDO=""
if [ "$(id -u)" -ne 0 ]; then
  if command -v sudo >/dev/null 2>&1; then SUDO="sudo"; else
    echo "Run this script as root or install sudo." >&2
    exit 1
  fi
fi
APT=""
if command -v apt-get >/dev/null 2>&1; then APT="apt-get"; fi

echo "== TeleDrive S3 for Linux =="
echo "Folder: $DIR"

# 1) Basic tools
if [ -n "$APT" ]; then
  missing=""
  for p in curl ca-certificates; do
    if ! dpkg -s "$p" >/dev/null 2>&1; then missing="$missing $p"; fi
  done
  if [ -n "$missing" ]; then
    echo "Installing system packages:$missing"
    $SUDO apt-get update -y
    $SUDO apt-get install -y $missing
  fi
fi

# 2) Node.js 18+
node_ok=0
if command -v node >/dev/null 2>&1; then
  major="$(node -p 'process.versions.node.split(".")[0]' 2>/dev/null || echo 0)"
  if [ "${major:-0}" -ge 18 ] 2>/dev/null; then node_ok=1; fi
fi
if [ "$node_ok" -ne 1 ]; then
  echo "Installing Node.js 20..."
  if [ -n "$APT" ]; then
    if [ -n "$SUDO" ]; then
      curl -fsSL https://deb.nodesource.com/setup_20.x | $SUDO -E bash -
    else
      curl -fsSL https://deb.nodesource.com/setup_20.x | bash -
    fi
    $SUDO apt-get install -y nodejs
  else
    echo "Please install Node.js 18+ and run this script again." >&2
    exit 1
  fi
fi
echo "Node.js $(node -v), npm $(npm -v)"

# 3) rclone (latest local binary: older distro packages may not have "serve s3")
if [ ! -x "$DIR/vendor/rclone" ]; then
  arch="$(uname -m)"
  case "$arch" in
    x86_64|amd64) rarch="amd64" ;;
    aarch64|arm64) rarch="arm64" ;;
    armv7l|armv7) rarch="arm" ;;
    armv6l) rarch="arm-v6" ;;
    *) echo "Unknown CPU architecture: $arch, trying amd64"; rarch="amd64" ;;
  esac
  echo "Downloading rclone ($rarch)..."
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' EXIT
  curl -fsSL "https://downloads.rclone.org/rclone-current-linux-${rarch}.zip" -o "$tmp/rclone.zip"
  if command -v unzip >/dev/null 2>&1; then
    unzip -q "$tmp/rclone.zip" -d "$tmp"
  elif command -v python3 >/dev/null 2>&1; then
    python3 -m zipfile -e "$tmp/rclone.zip" "$tmp"
  else
    $SUDO apt-get install -y unzip
    unzip -q "$tmp/rclone.zip" -d "$tmp"
  fi
  bin="$(find "$tmp" -type f -name rclone | head -n 1)"
  if [ -z "$bin" ]; then echo "Could not extract rclone." >&2; exit 1; fi
  mkdir -p "$DIR/vendor"
  cp "$bin" "$DIR/vendor/rclone"
  chmod +x "$DIR/vendor/rclone"
fi
echo "rclone: $("$DIR/vendor/rclone" version | head -n 1)"

# 4) Shared drive modules (from windows/src) and Node dependencies
if [ -d "$DIR/../windows/src" ]; then
  rm -rf "$DIR/app-src"
  cp -r "$DIR/../windows/src" "$DIR/app-src"
  rm -f "$DIR/app-src/api_pass.txt" "$DIR/app-src/chave-api.dat"
  echo "Copied drive modules to $DIR/app-src"
fi
echo "Installing Node dependencies..."
cd "$DIR"
npm install --omit=dev --no-audit --no-fund

chmod +x "$DIR/teledrive-s3.sh" "$DIR/install-service.sh" "$DIR/update.sh" 2>/dev/null || true

echo
echo "Done."
echo "Run it once to sign in to Telegram (it prints the S3 endpoint, access key and secret key):"
echo "  $DIR/teledrive-s3.sh"
echo "Optional background service (systemd) - do this after the first sign-in:"
echo "  sudo $DIR/install-service.sh"
echo "Update later from GitHub releases (asks before installing):"
echo "  $DIR/update.sh"
