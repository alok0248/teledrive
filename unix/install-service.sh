#!/usr/bin/env bash
# Installs TeleDrive S3 gateway as a systemd service (Ubuntu / Debian and other systemd distros).
# Run it with sudo AFTER signing in once interactively with ./teledrive-s3.sh.
set -euo pipefail
DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

if [ "$(id -u)" -ne 0 ]; then
  echo "Run with sudo: sudo $0" >&2
  exit 1
fi

NODE_BIN="$(command -v node || true)"
if [ -z "$NODE_BIN" ]; then
  echo "Node.js not found. Run $DIR/install.sh first." >&2
  exit 1
fi
if [ ! -f "$DIR/teledrive.js" ]; then
  echo "teledrive.js not found in $DIR" >&2
  exit 1
fi

RUN_USER="${SUDO_USER:-$(id -un)}"
RUN_HOME="$(getent passwd "$RUN_USER" | cut -d: -f6 || true)"
if [ -z "$RUN_HOME" ]; then RUN_HOME="$HOME"; fi
DATA_DIR="${TELEDRIVE_HOME:-$RUN_HOME/.config/teledrive}"
if [ ! -f "$DATA_DIR/config.json" ]; then
  echo "No config found at $DATA_DIR/config.json."
  echo "Run '$DIR/teledrive-s3.sh' once as $RUN_USER to sign in to Telegram first."
  exit 1
fi

SERVICE="/etc/systemd/system/teledrive-s3.service"
cat > "$SERVICE" <<EOF
[Unit]
Description=TeleDrive S3 gateway (Telegram storage)
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=$RUN_USER
WorkingDirectory=$DIR
Environment=TELEDRIVE_HOME=$DATA_DIR
ExecStart=$NODE_BIN $DIR/teledrive.js
Restart=always
RestartSec=5
StandardOutput=journal
StandardError=journal

[Install]
WantedBy=multi-user.target
EOF

systemctl daemon-reload
systemctl enable --now teledrive-s3.service
echo "Installed and started: $SERVICE"
echo "Status: systemctl status teledrive-s3"
echo "Logs:   journalctl -u teledrive-s3 -f"
