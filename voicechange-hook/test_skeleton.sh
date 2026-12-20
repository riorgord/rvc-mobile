#!/bin/sh
# 本地(WSL/Linux)骨架自检: 语法检查(sh + busybox ash) + customize.sh mock 运行。
# 用法: sh test_skeleton.sh
set -u
HERE=$(cd "$(dirname "$0")" && pwd)
MOD="$HERE/module"
fail=0

for f in customize.sh post-fs-data.sh late-load.sh mount-overlay.sh post-mount.sh service.sh uninstall.sh; do
    sh -n "$MOD/$f" || { echo "SYNTAX FAIL(sh): $f"; fail=1; }
    busybox sh -n "$MOD/$f" 2>/dev/null || { echo "SYNTAX FAIL(busybox): $f"; fail=1; }
    echo "syntax OK: $f"
done

tmp=$(mktemp -d)
cp -r "$MOD" "$tmp/module"
cat > "$tmp/run_customize.sh" <<'EOF'
ui_print() { echo "[ui] $*"; }
MODPATH="$1"
export MODPATH
# 官方安装器是 source 本脚本(同 shell,ui_print 已定义)
. "$MODPATH/customize.sh"
EOF

echo "--- mock customize: Magisk env ---"
sh "$tmp/run_customize.sh" "$tmp/module"; rc=$?; [ "$rc" = 0 ] || { echo "FAIL customize rc=$rc"; fail=1; }

echo "--- mock customize: KSU env (KSU=true) ---"
KSU=true sh "$tmp/run_customize.sh" "$tmp/module"; rc=$?; [ "$rc" = 0 ] || { echo "FAIL customize(KSU) rc=$rc"; fail=1; }

echo "--- zip payload check ---"
python3 - "$HERE" <<'PY' || fail=1
import os, sys, zipfile
root = sys.argv[1]
zp = os.path.join(root, "voicechange_hook_replacer.zip")
z = zipfile.ZipFile(zp)
need = ["module.prop", "customize.sh", "post-fs-data.sh", "late-load.sh",
        "mount-overlay.sh", "post-mount.sh", "service.sh", "uninstall.sh",
        "sepolicy.rule", "PAYLOAD.md",
        "system/lib64/libvoicechange.so", "system/lib64/libXiaoMiMagicVoice.so",
        "system/system_ext/lib64/libvoicechange.so",
        "system/system_ext/lib64/libXiaoMiMagicVoice.so",
        "system/system_ext/lib64/libYouMeMagicVoiceEngine.so"]
names = z.namelist()
miss = [n for n in need if n not in names]
if miss:
    print("ZIP MISSING:", miss); sys.exit(1)
for n in need:
    if n.endswith(".so") and z.read(n)[:4] != b"\x7fELF":
        print("NOT ELF:", n); sys.exit(1)
for i in z.infolist():
    mode = (i.external_attr >> 16) & 0o777
    data = z.read(i.filename)
    if i.filename.endswith(".sh") and mode != 0o755:
        print("BAD MODE:", i.filename, oct(mode)); sys.exit(1)
    if not i.filename.endswith(".so") and b"\r\n" in data:
        print("CRLF:", i.filename); sys.exit(1)
print("zip OK:", zp, len(names), "entries")
PY

rm -rf "$tmp"
if [ "$fail" = 0 ]; then echo "ALL OK"; else echo "SOME CHECKS FAILED"; exit 1; fi
