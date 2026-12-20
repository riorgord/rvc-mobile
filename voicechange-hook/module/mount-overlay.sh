#!/system/bin/sh
# KernelSU 无 metamodule 兜底: 自建 overlayfs,把替身库叠到 /system 与 /system_ext。
# 仅 KernelSU 调用(post-fs-data.sh / late-load.sh);Magisk 不跑本脚本(magic mount 自己挂)。
#
# 设计(沿用 hal-wrapper 模块的经验):
# - upper/work 放 /dev(tmpfs),每次开机重建,不写物理分区;
# - 装了 metamodule(/data/adb/metamodule 存在)直接退出,交给它挂;
# - 没有任何 payload 库时直接退出(骨架模式不动系统);
# - /system 与 /system_ext 分开 overlay,各只叠本分区 payload;
# - 某个分区 mount 失败只记日志并跳过(该分区保持原厂库,不破坏开机);
# - 日志 /data/adb/voicechange_hook/mount.log; audioserver 重启在 post-mount.sh。
#
# 注意: 本脚本只做文件级叠加(lowerdir=原分区),不替换 impl/flinger,不改属性。

MODDIR="${1:-${0%/*}}"
OVL=/dev/voicechange_overlay
LOGDIR=/data/adb/voicechange_hook
LOG=$LOGDIR/mount.log
mkdir -p "$LOGDIR" 2>/dev/null
: > "$LOG" 2>/dev/null
log() { echo "[$(date +%H:%M:%S)] $*" >> "$LOG" 2>/dev/null; }

if [ -e /data/adb/metamodule ]; then
    log "metamodule active (/data/adb/metamodule); skip self overlay"
    exit 0
fi

# 源目录: Magisk 布局(system/system_ext/...)与 KSU 安装器挪动后的 system_ext/... 都兼容
SRC_SYS="$MODDIR/system/lib64"
SRC_SE=""
if [ -f "$MODDIR/system_ext/lib64/libvoicechange.so" ] || \
   [ -f "$MODDIR/system_ext/lib64/libXiaoMiMagicVoice.so" ] || \
   [ -f "$MODDIR/system_ext/lib64/libYouMeMagicVoiceEngine.so" ]; then
    SRC_SE="$MODDIR/system_ext/lib64"
else
    SRC_SE="$MODDIR/system/system_ext/lib64"
fi

has_payload=0
for f in "$SRC_SYS/libvoicechange.so" "$SRC_SYS/libXiaoMiMagicVoice.so" \
         "$SRC_SE/libvoicechange.so" "$SRC_SE/libXiaoMiMagicVoice.so" \
         "$SRC_SE/libYouMeMagicVoiceEngine.so"; do
    [ -f "$f" ] && has_payload=1
done
if [ "$has_payload" = 0 ]; then
    log "no payload libs (skeleton); skip self overlay"
    exit 0
fi

# 清掉同 boot 内可能残留的上次 overlay 数据(tmpfs 开机本来就是空的)
rm -rf "$OVL" 2>/dev/null
mkdir -p "$OVL" 2>/dev/null || { log "ERROR: cannot create $OVL"; exit 1; }

ctx_of() {
    c=$(ls -Zd "$1" 2>/dev/null | awk '{print $1}')
    [ "$c" = "?" ] && c=""
    printf '%s' "$c"
}

overlay_part() { # $1=part(system|system_ext) $2=src_lib64_dir $3=ref_file_for_ctx $4=fallback_ctx
    part="$1"; src="$2"; ref="$3"; fb="$4"
    upper="$OVL/upper/$part/lib64"
    work="$OVL/work/$part"

    if [ ! -d "/$part" ]; then
        log "$part: /$part not present; skip"
        return 0
    fi
    mkdir -p "$upper" "$work" 2>/dev/null || { log "$part: mkdir failed"; return 1; }

    n=0
    for name in libvoicechange.so libXiaoMiMagicVoice.so libYouMeMagicVoiceEngine.so; do
        [ -n "$src" ] && [ -f "$src/$name" ] || continue
        cp -f "$src/$name" "$upper/$name" || { log "$part: copy $name failed"; continue; }
        chmod 644 "$upper/$name" 2>/dev/null
        n=$((n + 1))
    done
    if [ "$n" = 0 ]; then
        log "$part: no payload for this partition; skip"
        return 0
    fi

    # SELinux 上下文: 对齐同分区参考库;取不到则用 fallback
    ctx=""
    [ -e "$ref" ] && ctx=$(ctx_of "$ref")
    [ -n "$ctx" ] || ctx="$fb"
    if command -v chcon >/dev/null 2>&1; then
        for f in "$upper/libvoicechange.so" "$upper/libXiaoMiMagicVoice.so" "$upper/libYouMeMagicVoiceEngine.so"; do
            [ -f "$f" ] && chcon "$ctx" "$f" 2>/dev/null
        done
        chcon "$ctx" "$upper" "$(dirname "$upper")" 2>/dev/null
        chcon u:object_r:system_file:s0 "$work" 2>/dev/null || true
    fi

    lower="/$part"
    if mount -t overlay -o "lowerdir=$lower,upperdir=$OVL/upper/$part,workdir=$work" KSU "/$part" 2>>"$LOG"; then
        log "$part: overlay mounted ($n libs, ctx=$ctx)"
        return 0
    else
        log "$part: ERROR overlay mount failed (keep stock libs)"
        return 1
    fi
}

# 参考库: /system/lib64/libaudioflinger.so 各代都在; /system_ext/lib64 用 impl
overlay_part system     "$SRC_SYS" /system/lib64/libaudioflinger.so        u:object_r:system_file:s0
overlay_part system_ext "$SRC_SE"  /system_ext/lib64/libaudioflingerimpl.so u:object_r:system_ext_file:s0

# 自检: 目标路径是否可见(只记日志;是否为我们替身库由 post-mount.sh 比对 sha)
for p in /system/lib64/libvoicechange.so /system/lib64/libXiaoMiMagicVoice.so \
         /system_ext/lib64/libvoicechange.so /system_ext/lib64/libXiaoMiMagicVoice.so \
         /system_ext/lib64/libYouMeMagicVoiceEngine.so; do
    [ -f "$p" ] && log "visible: $p"
done
exit 0
