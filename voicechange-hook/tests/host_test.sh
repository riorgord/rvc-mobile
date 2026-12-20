#!/bin/sh
# host_test.sh — 在 WSL 主机编译并运行替身库逻辑自测(x86_64, HOST_TEST 日志到 stderr)
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
TMP="${TMPDIR:-/tmp}/voicechange_host_test.$$"
mkdir -p "$TMP"
trap 'rm -rf "$TMP"' EXIT

CC="${CC:-gcc}"
CFLAGS="-O1 -g -Wall -Wextra -Wno-unused-parameter -DHOST_TEST -I$ROOT/src"
"$CC" $CFLAGS -c "$ROOT/src/bridge.c" -o "$TMP/bridge.o"
"$CC" $CFLAGS -c "$ROOT/src/vc_stub.c" -o "$TMP/vc_stub.o"
"$CC" $CFLAGS -c "$ROOT/src/youme_stub.c" -o "$TMP/youme_stub.o"
"$CC" $CFLAGS -c "$ROOT/tests/host_test.c" -o "$TMP/host_test.o"
"$CC" "$TMP/host_test.o" "$TMP/vc_stub.o" "$TMP/youme_stub.o" "$TMP/bridge.o" -pthread -o "$TMP/host_test"
"$TMP/host_test"

"$CC" $CFLAGS -c "$ROOT/tests/bridge_test.c" -o "$TMP/bridge_test.o"
"$CC" "$TMP/bridge_test.o" "$TMP/youme_stub.o" "$TMP/bridge.o" -pthread -o "$TMP/bridge_test"
"$TMP/bridge_test"

# relay 主机冒烟:--echo 回显 + normal 模式 TCP<->AF_UNIX 双向与 socket 清理
"$CC" -O1 -g -Wall -Wextra -o "$TMP/rvc_vc_relay_host" "$ROOT/src/vc_rvc_relay.c"
if command -v python3 >/dev/null 2>&1; then
    python3 "$ROOT/tests/relay_test.py" "$TMP/rvc_vc_relay_host"
else
    echo "relay host test skipped: python3 not found"
fi
