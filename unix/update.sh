#!/usr/bin/env bash
# Checks GitHub releases for a newer TeleDrive and installs it over this unix folder.
# Asks for confirmation first; keeps node_modules, vendor and your ~/.config/teledrive data.
set -euo pipefail
DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="alok0248/teledrive"
API="https://api.github.com/repos/$REPO/releases/latest"

LOCAL="$(cat "$DIR/VERSION" 2>/dev/null || echo 0.0.0)"
echo "Installed version: $LOCAL"
echo "Checking GitHub releases ($REPO)..."

if ! command -v curl >/dev/null 2>&1; then
  echo "curl is required. Install it first: sudo apt-get install -y curl" >&2
  exit 1
fi

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
info="$(curl -fsSL -H 'User-Agent: TeleDrive-update' -H 'Accept: application/vnd.github+json' "$API")"

ver=""
url=""
if command -v python3 >/dev/null 2>&1; then
  ver="$(printf '%s' "$info" | python3 -c 'import sys,json; j=json.load(sys.stdin); print(str(j.get("tag_name","")).lstrip("vV"))')"
  url="$(printf '%s' "$info" | python3 -c 'import sys,json; j=json.load(sys.stdin); a=[x for x in j.get("assets",[]) if x.get("name","").lower().endswith(".tar.gz") and "unix" in x.get("name","").lower()]; print(a[0].get("browser_download_url","") if a else "")')"
else
  ver="$(printf '%s' "$info" | grep -o '"tag_name"[[:space:]]*:[[:space:]]*"[^"]*"' | head -n1 | sed -E 's/.*"([^"]*)"$/\1/' | sed -E 's/^[vV]//')"
  url="$(printf '%s' "$info" | tr ',' '\n' | grep -o '"browser_download_url"[[:space:]]*:[[:space:]]*"[^"]*"' | sed -E 's/.*"([^"]*)"$/\1/' | grep -iE 'unix.*\.tar\.gz$' | head -n1 || true)"
fi

if [ -z "$ver" ]; then
  echo "Could not read the latest release from GitHub." >&2
  exit 1
fi
echo "Latest release: $ver"

newest="$(printf '%s\n%s\n' "$LOCAL" "$ver" | sort -V | tail -n 1)"
if [ "$LOCAL" = "$ver" ] || [ "$newest" = "$LOCAL" ]; then
  echo "Already up to date (v$LOCAL)."
  exit 0
fi
if [ -z "$url" ]; then
  echo "Version $ver is available, but the release has no Unix package (TeleDrive-Unix-*.tar.gz)." >&2
  echo "See https://github.com/$REPO/releases" >&2
  exit 1
fi

printf 'Download and install version %s over %s? [y/N] ' "$ver" "$DIR"
read -r ans || true
case "$ans" in
  y|Y|yes|YES) ;;
  *) echo "Cancelled."; exit 0 ;;
esac

echo "Downloading..."
curl -fsSL -H 'User-Agent: TeleDrive-update' "$url" -o "$tmp/teledrive-unix.tar.gz"
mkdir -p "$tmp/extract"
tar -xzf "$tmp/teledrive-unix.tar.gz" -C "$tmp/extract"
src="$(find "$tmp/extract" -maxdepth 2 -type d -name unix | head -n 1 || true)"
if [ -z "$src" ]; then src="$tmp/extract"; fi
if [ ! -f "$src/teledrive.js" ]; then
  echo "The downloaded package does not look like a TeleDrive Unix package." >&2
  exit 1
fi

echo "Installing v$ver..."
if command -v rsync >/dev/null 2>&1; then
  rsync -a --exclude node_modules --exclude vendor --exclude .git "$src"/ "$DIR"/
else
  (cd "$src" && for f in * .[!.]*; do
    [ -e "$f" ] || continue
    [ "$f" = "node_modules" ] && continue
    [ "$f" = "vendor" ] && continue
    [ "$f" = ".git" ] && continue
    cp -a "$f" "$DIR"/
  done)
fi
printf '%s\n' "$ver" > "$DIR/VERSION"
chmod +x "$DIR/teledrive-s3.sh" "$DIR/install.sh" "$DIR/install-service.sh" "$DIR/update.sh" 2>/dev/null || true

if command -v npm >/dev/null 2>&1 && [ -f "$DIR/package.json" ]; then
  (cd "$DIR" && npm install --omit=dev --no-audit --no-fund >/dev/null 2>&1 || true)
fi

if command -v systemctl >/dev/null 2>&1 && systemctl is-active --quiet teledrive-s3.service 2>/dev/null; then
  echo "Restarting the teledrive-s3 service..."
  if [ "$(id -u)" -eq 0 ]; then systemctl restart teledrive-s3.service; else sudo systemctl restart teledrive-s3.service; fi
fi

echo "Updated to v$ver. If you run ./teledrive-s3.sh in a terminal, restart it to use the new version."
