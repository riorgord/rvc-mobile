#!/bin/sh
# build_so.sh — 在 WSL 用 NDK clang 编译替身库并放入模块 payload 目录。
# 用法(在仓库 voicechange-hook/ 目录): wsl -d <WSL_DISTRO> -- sh ./src/build_so.sh
set -eu

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
SRC="$ROOT/src"
OUT="$ROOT/build/out"
MOD="$ROOT/module"
NDK="${ANDROID_NDK_HOME:-$HOME/android-ndk-r27d}"
CC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang"
READELF="${READELF:-llvm-readelf-14}"
NM="${NM:-llvm-nm-14}"

[ -x "$CC" ] || { echo "!! NDK clang not found: $CC" >&2; exit 1; }
mkdir -p "$OUT" "$MOD/system/lib64" "$MOD/system/system_ext/lib64"

CFLAGS="-O2 -fPIC -Wall -Wextra -Wno-unused-parameter -fno-strict-aliasing"
COMMON="$CFLAGS -shared -Wl,-z,noexecstack -Wl,-z,relro -Wl,-z,now"

echo "== build bridge.o (non-blocking stub<->relay PCM bridge, RVC2 protocol)"
"$CC" $CFLAGS -c "$SRC/bridge.c" -o "$OUT/bridge.o"

echo "== build rvc_vc_relay (root relay daemon, aarch64 PIE)"
"$CC" -O2 -Wall -Wextra -fPIE -pie -Wl,-z,relro -Wl,-z,now \
    -o "$OUT/rvc_vc_relay" "$SRC/vc_rvc_relay.c"

echo "== build libvoicechange.so (fat: old C++ class + C6)"
"$CC" $COMMON -Wl,-soname,libvoicechange.so \
    -o "$OUT/libvoicechange.so" "$SRC/vc_stub.c" "$OUT/bridge.o" -llog

echo "== build libXiaoMiMagicVoice.so (SONAME=libYouMeMagicVoice.so, 对齐旧 stock)"
"$CC" $COMMON -Wl,-soname,libYouMeMagicVoice.so \
    -o "$OUT/libXiaoMiMagicVoice.so" "$SRC/youme_stub.c" "$OUT/bridge.o" -llog

echo "== build libYouMeMagicVoiceEngine.so (OS4)"
"$CC" $COMMON -Wl,-soname,libYouMeMagicVoiceEngine.so \
    -o "$OUT/libYouMeMagicVoiceEngine.so" "$SRC/youme_stub.c" "$OUT/bridge.o" -llog

# 安装 5 个 payload 到模块目录 (zip 布局; KSU 安装器按设备迁移 system/system_ext)
cp -f "$OUT/libvoicechange.so"                 "$MOD/system/lib64/libvoicechange.so"
cp -f "$OUT/libXiaoMiMagicVoice.so"            "$MOD/system/lib64/libXiaoMiMagicVoice.so"
cp -f "$OUT/libvoicechange.so"                 "$MOD/system/system_ext/lib64/libvoicechange.so"
cp -f "$OUT/libXiaoMiMagicVoice.so"            "$MOD/system/system_ext/lib64/libXiaoMiMagicVoice.so"
cp -f "$OUT/libYouMeMagicVoiceEngine.so"       "$MOD/system/system_ext/lib64/libYouMeMagicVoiceEngine.so"
chmod 644 "$MOD/system/lib64/"*.so "$MOD/system/system_ext/lib64/"*.so

# 根中继二进制放模块根目录(zip 布局),不是系统 payload;由 service.sh 启动
cp -f "$OUT/rvc_vc_relay" "$MOD/rvc_vc_relay"
chmod 755 "$MOD/rvc_vc_relay"

echo "== payload sha256"
sha256sum "$MOD/system/lib64/"*.so "$MOD/system/system_ext/lib64/"*.so "$MOD/rvc_vc_relay"

echo "== exported symbols check: libvoicechange.so"
"$NM" -D --defined-only "$OUT/libvoicechange.so" | grep -E 'ComprehensiveVocoderStereo| Vocoder' | awk '{print $3}' | sort

echo "== exported symbols check: youme libs"
"$NM" -D --defined-only "$OUT/libYouMeMagicVoiceEngine.so" | grep -E 'YouMeMagicVoiceEngine_' | awk '{print $3}' | sort

echo "== NEEDED / SONAME"
for f in "$OUT/libvoicechange.so" "$OUT/libXiaoMiMagicVoice.so" "$OUT/libYouMeMagicVoiceEngine.so"; do
    echo "-- $(basename "$f")"
    "$READELF" -d "$f" | grep -E 'NEEDED|SONAME'
done

echo "== done"
