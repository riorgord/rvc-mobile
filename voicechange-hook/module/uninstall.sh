#!/system/bin/sh
# 卸载时清掉中继进程、新线路 socket、overlay 运行时数据、日志目录与侧栏缓存(重启后 /dev 自动清空)。
PIDFILE=/data/adb/voicechange_hook/relay.pid
if [ -f "$PIDFILE" ]; then
    old=$(cat "$PIDFILE" 2>/dev/null)
    [ -n "$old" ] && kill "$old" 2>/dev/null
fi
for p in $(pidof rvc_vc_relay 2>/dev/null); do
    kill "$p" 2>/dev/null
done
rm -f /data/vendor/audio/vc_rvc.sock 2>/dev/null || true
rm -rf /dev/voicechange_overlay 2>/dev/null || true
rm -rf /data/adb/voicechange_hook 2>/dev/null || true
rm -f /data/system/rvc_sidebar_cache.json 2>/dev/null || true
exit 0
