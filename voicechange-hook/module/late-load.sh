#!/system/bin/sh
# KernelSU late-load 模式入口(模块在开机之后才加载;Magisk 忽略本文件)。
# 与 hal-wrapper 模块同款: 有 metamodule 时 mount-overlay.sh 自己会跳过;
# 没有 metamodule 时补挂 overlay。
exec sh "${0%/*}/mount-overlay.sh"
