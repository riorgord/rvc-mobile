#!/system/bin/sh
# KernelSU post-mount 阶段(元模块/兜底 overlay 挂载完成之后运行;Magisk 忽略此文件)。
#
# 1) 比对 5 个目标路径是否真的显示的是模块里的替身库(sha256),写日志;
# 2) 若 audioserver 已经在跑(late-load / 软重启),重启它,让 DT_NEEDED 的
#    libvoicechange.so 重新加载(YouMe 库是懒加载,重启不是必需但无害)。
# 标准开机时 post-mount 在 audioserver 启动之前,不会重启任何服务。
MODDIR="${0%/*}"
LOGDIR=/data/adb/voicechange_hook
LOG=$LOGDIR/mount.log
mkdir -p "$LOGDIR" 2>/dev/null
log() { echo "[$(date +%H:%M:%S)] post-mount: $*" >> "$LOG" 2>/dev/null; }

visible=0
mismatch=0
missing=0
seen=0

check() { # $1=module payload file(可能为空/不存在) $2=target path
    mf="$1"; tg="$2"
    [ -f "$mf" ] || return 0
    seen=$((seen + 1))
    if [ ! -f "$tg" ]; then
        log "MISSING target $tg"
        missing=$((missing + 1))
        return 0
    fi
    if command -v sha256sum >/dev/null 2>&1; then
        a=$(sha256sum "$mf" 2>/dev/null | awk '{print $1}')
        b=$(sha256sum "$tg" 2>/dev/null | awk '{print $1}')
        if [ -n "$a" ] && [ "$a" = "$b" ]; then
            log "OK $tg = module payload"
            visible=$((visible + 1))
        else
            log "DIFF $tg != module payload (stock or other)"
            mismatch=$((mismatch + 1))
        fi
    else
        log "present $tg (no sha256sum; skip compare)"
        visible=$((visible + 1))
    fi
}

# /system 两个
check "$MODDIR/system/lib64/libvoicechange.so"      /system/lib64/libvoicechange.so
check "$MODDIR/system/lib64/libXiaoMiMagicVoice.so" /system/lib64/libXiaoMiMagicVoice.so
# /system_ext 三个(兼容 Magisk 布局 system/system_ext 与 KSU 挪动后的 system_ext)
for n in libvoicechange.so libXiaoMiMagicVoice.so libYouMeMagicVoiceEngine.so; do
    mf="$MODDIR/system_ext/lib64/$n"
    [ -f "$mf" ] || mf="$MODDIR/system/system_ext/lib64/$n"
    check "$mf" "/system_ext/lib64/$n"
done

if [ "$seen" = 0 ]; then
    log "no payload libs in module (skeleton); nothing to verify"
    exit 0
fi

log "summary: visible=$visible mismatch=$mismatch missing=$missing"

if [ "$visible" -gt 0 ] && [ -n "$(pidof audioserver 2>/dev/null)" ]; then
    if command -v stop >/dev/null 2>&1 && command -v start >/dev/null 2>&1; then
        stop audioserver 2>/dev/null || true
        start audioserver 2>/dev/null || true
        log "audioserver restarted (visible=$visible mismatch=$mismatch)"
    else
        log "audioserver running but stop/start unavailable; restart manually"
    fi
else
    log "no running audioserver; no restart needed"
fi
exit 0
