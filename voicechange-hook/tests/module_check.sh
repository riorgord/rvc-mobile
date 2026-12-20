#!/bin/sh
# module_check.sh — 本地检查模块 shell 语法、中继 ELF、替身库 hidden 符号(在 WSL 运行)
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
for f in service.sh customize.sh uninstall.sh post-fs-data.sh late-load.sh mount-overlay.sh post-mount.sh; do
    sh -n "$ROOT/module/$f"
    echo "syntax ok: $f"
done
RELAY="$ROOT/module/rvc_vc_relay"
[ -f "$RELAY" ] || { echo "missing relay: $RELAY" >&2; exit 1; }
file "$RELAY"
READELF="${READELF:-llvm-readelf-14}"
NM="${NM:-llvm-nm-14}"
"$READELF" -h "$RELAY" | grep -E 'Class:|Type:|Machine:'
"$READELF" -d "$RELAY" | grep NEEDED || true
echo "bridge exported symbols (expect 0):"
"$NM" -D --defined-only "$ROOT/build/out/libXiaoMiMagicVoice.so" | grep -c 'vc_bridge_' || true
echo "module_check ok"
