#!/system/bin/sh
# late_start service 阶段(Magisk/KernelSU 都跑):
#   1) 启动 root 中继 rvc_vc_relay (AF_UNIX /data/vendor/audio/vc_rvc.sock <-> TCP 127.0.0.1:24682)
#      默认 normal 模式; 若 /data/adb/voicechange_hook/relay_mode 内容为 echo, 则以 --echo 启动(M0 调试)。
#   2) 记一条 audioserver maps 审计日志(方便确认替身库已加载)。
# 只写 /data/adb/voicechange_hook/*, 不重启任何服务, 不阻塞开机。
MODDIR="${0%/*}"
LOGDIR=/data/adb/voicechange_hook
RELAY="$MODDIR/rvc_vc_relay"
mkdir -p "$LOGDIR" 2>/dev/null

start_relay() {
    if [ ! -x "$RELAY" ]; then
        echo "service.sh: relay binary missing: $RELAY" >> "$LOGDIR/relay.log" 2>/dev/null
        return 0
    fi
    if [ -f "$LOGDIR/relay.pid" ]; then
        old=$(cat "$LOGDIR/relay.pid" 2>/dev/null)
        [ -n "$old" ] && kill "$old" 2>/dev/null
        rm -f "$LOGDIR/relay.pid" 2>/dev/null
    fi
    rm -f /data/vendor/audio/vc_rvc.sock 2>/dev/null
    : > "$LOGDIR/relay.log" 2>/dev/null
    mode=""
    if [ -f "$LOGDIR/relay_mode" ] && [ "$(cat "$LOGDIR/relay_mode" 2>/dev/null)" = "echo" ]; then
        mode="--echo"
    fi
    if command -v setsid >/dev/null 2>&1; then
        setsid "$RELAY" --log "$LOGDIR/relay.log" $mode >/dev/null 2>&1 < /dev/null &
    else
        "$RELAY" --log "$LOGDIR/relay.log" $mode >/dev/null 2>&1 < /dev/null &
    fi
    pid=$!
    echo "$pid" > "$LOGDIR/relay.pid" 2>/dev/null
    echo "service.sh: started relay pid=$pid mode=${mode:-normal}" >> "$LOGDIR/relay.log" 2>/dev/null
}

(
    sleep 8
    start_relay
    LOG="$LOGDIR/audit.log"
    pid=""
    for i in 1 2 3 4 5; do
        pid=$(pidof audioserver 2>/dev/null | awk '{print $1}')
        [ -n "$pid" ] && break
        sleep 2
    done
    {
        echo "=== $(date) audioserver pid=${pid:-?} ==="
        rpid=$(pidof rvc_vc_relay 2>/dev/null | awk '{print $1}')
        echo "relay pid=${rpid:-?} sock=$([ -S /data/vendor/audio/vc_rvc.sock ] && echo yes || echo no)"
        if [ -n "$pid" ] && [ -r "/proc/$pid/maps" ]; then
            grep -E 'libvoicechange\.so|libXiaoMiMagicVoice\.so|libYouMeMagicVoiceEngine\.so|libaudioflinger(impl)?\.so' \
                "/proc/$pid/maps" 2>/dev/null | awk '{print $6}' | sort -u
        else
            echo "(audioserver not running or maps unreadable)"
        fi
    } >> "$LOG" 2>/dev/null
) &
exit 0
