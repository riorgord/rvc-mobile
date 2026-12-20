#!/system/bin/sh
# post-fs-data 阶段(Magisk 与 KernelSU 语义一致)。
#
# - Magisk: 什么都不做(magic mount 自己挂模块的 system/ 目录)。
# - KernelSU + metamodule(如 meta-overlayfs): 什么都不做(metamount.sh 在本阶段后段挂载)。
# - KernelSU 无 metamodule: 调 mount-overlay.sh 自建 overlayfs 兜底。
#   注意: 没有 payload 库或挂载失败时 mount-overlay.sh 会自行跳过, 不破坏开机。
MODDIR="${0%/*}"

is_ksu=0
case "${KSU:-}" in
    true|TRUE|1) is_ksu=1 ;;
esac
[ -x /data/adb/ksud ] && is_ksu=1
[ "$is_ksu" = 1 ] || exit 0

# 有 metamodule 就交给它(符号链接 /data/adb/metamodule 由 KernelSU 建立)
[ -e /data/adb/metamodule ] && exit 0

exec sh "$MODDIR/mount-overlay.sh"
