#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DIST_DIR="$SCRIPT_DIR/dist"
OUT_WGT="$DIST_DIR/osm_map_tizen.wgt"

mkdir -p "$DIST_DIR"

if command -v tizen >/dev/null 2>&1; then
  echo "[tizen-watchapp] Packaging & signing with Tizen CLI..."
  tizen package -t wgt -o "$DIST_DIR" -- "$SCRIPT_DIR"
  BUILT=$(ls -t "$DIST_DIR"/*.wgt | head -n1)
  if [ "$BUILT" != "$OUT_WGT" ]; then
    cp "$BUILT" "$OUT_WGT"
  fi
  echo "[tizen-watchapp] Built signed WGT: $OUT_WGT"
else
  echo "[tizen-watchapp] Tizen CLI not found; creating unsigned .wgt archive (sign with Tizen Studio before installing to watch)..."
  rm -f "$OUT_WGT"
  (cd "$SCRIPT_DIR" && zip -qr "$OUT_WGT" config.xml index.html icon.png css js)
  echo "[tizen-watchapp] Built unsigned WGT: $OUT_WGT"
fi
