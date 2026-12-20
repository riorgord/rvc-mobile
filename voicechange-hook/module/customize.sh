#!/system/bin/sh
# Xiaomi VoiceChange Hook Replacer - installer (Magisk + KernelSU)。
#
# 要点:
# - 安装与更新都会重跑本脚本(Magisk 与 KernelSU 语义一致;KSU 刷 zip 统一走 install)。
# - 本模块只替换 audioserver 运行时加载的处理库(见 PAYLOAD.md), 并附带独立 root 中继
#   rvc_vc_relay(AF_UNIX /data/vendor/audio/vc_rvc.sock <-> TCP 127.0.0.1:24682);
#   不碰 libaudioflinger.so / libaudioflingerimpl.so / 原厂 HAL / 系统属性。
# - 骨架阶段允许没有 payload 库: 只提示、不中止;没有 payload 时运行时脚本全部 no-op。
# - KernelSU: 新版把 system 挂载委托给 metamodule(如 meta-overlayfs)。
#     /data/adb/metamodule 存在 -> 交给它 overlay 挂载 /system 与 /system_ext;
#     不存在 -> post-fs-data.sh 调 mount-overlay.sh 自建 overlayfs 兜底(需内核支持 overlayfs)。
#   Magisk: 走自身 magic mount,不需要脚本挂载。
#
# 注意: KernelSU 安装器会把 system/system_ext/... 按设备情况挪到模块根 system_ext/...,
# 所以下面清点 payload 时两处都找;脚本运行时也会兼容两种布局。

MODPATH="${MODPATH:-${MODDIR:-}}"
[ -n "$MODPATH" ] || { ui_print "!! 找不到模块目录(MODPATH)"; exit 1; }
ui_print "- Xiaomi VoiceChange Hook Replacer: 安装/更新开始"

# ---- 1. 脚本/中继权限 ----
for f in customize.sh post-fs-data.sh late-load.sh mount-overlay.sh post-mount.sh service.sh uninstall.sh; do
    [ -f "$MODPATH/$f" ] && chmod 755 "$MODPATH/$f" 2>/dev/null
done
[ -f "$MODPATH/rvc_vc_relay" ] && chmod 755 "$MODPATH/rvc_vc_relay" 2>/dev/null

# ---- 2. 运行环境识别 ----
is_ksu=0
if [ -n "$KSU" ] || [ -x /data/adb/ksud ]; then
    is_ksu=1
    ui_print "- 环境: KernelSU"
    if [ -e /data/adb/metamodule ]; then
        ui_print "- 检测到元模块(/data/adb/metamodule): 由它 overlay 挂载 /system 与 /system_ext"
    else
        ui_print "- 未检测到元模块: 开机由 post-fs-data.sh 自建 overlayfs 兜底(需内核 overlayfs)"
    fi
else
    ui_print "- 环境: Magisk (magic mount)"
fi

# ---- 3. 动态追加 root 域 sepolicy 规则(v0.3 bridge) ----
# KSU 无 magisk 类型(root 在 su 域), Magisk 用 magisk 域; sepolicy.rule 只放公共规则,
# 安装/更新时按环境追加; KSU 的 sepolicy.rule 注入在 install 阶段完成, 追加后即可生效。
if [ "$is_ksu" = 1 ]; then
    cat >> "$MODPATH/sepolicy.rule" <<'EOF'

# KSU: rvc_vc_relay 运行在 su 域(创建/监听 Unix socket 与 TCP loopback, 写日志)
allow su vendor_audio_data_file dir { search read write open getattr add_name remove_name }
allow su vendor_audio_data_file sock_file { create unlink read write open getattr setattr append }
allow su vendor_audio_data_file file { create read write open getattr append setattr }
allow su vendor_audio_data_file unix_stream_socket { create bind listen accept connect read write getattr setattr shutdown getopt setopt }
allow su tcp_socket { create bind listen accept read write getattr setattr shutdown getopt setopt }
allow su untrusted_app tcp_socket { read write }
allow audioserver su unix_stream_socket { connectto connect read write getattr shutdown getopt setopt }
allow untrusted_app su tcp_socket { connect read write }
EOF
    ui_print "- KSU: 已追加 su 域 sepolicy 规则"
else
    cat >> "$MODPATH/sepolicy.rule" <<'EOF'

# Magisk: rvc_vc_relay 运行在 magisk 域(创建/监听 Unix socket 与 TCP loopback, 写日志)
allow magisk vendor_audio_data_file dir { search read write open getattr add_name remove_name }
allow magisk vendor_audio_data_file sock_file { create unlink read write open getattr setattr append }
allow magisk vendor_audio_data_file file { create read write open getattr append setattr }
allow magisk vendor_audio_data_file unix_stream_socket { create bind listen accept connect read write getattr setattr shutdown getopt setopt }
allow magisk tcp_socket { create bind listen accept read write getattr setattr shutdown getopt setopt }
allow magisk untrusted_app tcp_socket { read write }
allow audioserver magisk unix_stream_socket { connectto connect read write getattr shutdown getopt setopt }
allow untrusted_app magisk tcp_socket { connect read write }
EOF
    ui_print "- Magisk: 已追加 magisk 域 sepolicy 规则"
fi

# ---- 4. payload 清点 + 权限/上下文 ----
# 5 个目标文件(见 PAYLOAD.md):
#   /system/lib64/libvoicechange.so
#   /system/lib64/libXiaoMiMagicVoice.so
#   /system_ext/lib64/libvoicechange.so
#   /system_ext/lib64/libXiaoMiMagicVoice.so
#   /system_ext/lib64/libYouMeMagicVoiceEngine.so
found=0
missing=""
for pair in \
  "system/lib64/libvoicechange.so|/system/lib64/libvoicechange.so" \
  "system/lib64/libXiaoMiMagicVoice.so|/system/lib64/libXiaoMiMagicVoice.so" \
  "system/system_ext/lib64/libvoicechange.so|/system_ext/lib64/libvoicechange.so" \
  "system/system_ext/lib64/libXiaoMiMagicVoice.so|/system_ext/lib64/libXiaoMiMagicVoice.so" \
  "system/system_ext/lib64/libYouMeMagicVoiceEngine.so|/system_ext/lib64/libYouMeMagicVoiceEngine.so"; do
    rel=${pair%%|*}
    tgt=${pair#*|}
    f="$MODPATH/$rel"
    alt=""
    case "$rel" in
      system/system_ext/*) alt="$MODPATH/system_ext/${rel#system/system_ext/}" ;;
    esac
    if [ -f "$f" ]; then
        use="$f"
    elif [ -n "$alt" ] && [ -f "$alt" ]; then
        use="$alt"
    else
        missing="$missing $tgt"
        continue
    fi
    found=$((found + 1))
    chmod 644 "$use" 2>/dev/null
    chown 0:0 "$use" 2>/dev/null

    # SELinux 上下文: 对齐原库里同目录参考文件的上下文;失败只警告
    ctx=""
    if command -v chcon >/dev/null 2>&1; then
        for ref in "$tgt" "${tgt%/*}/libaudioflinger.so" "${tgt%/*}/libaudioflingerimpl.so"; do
            if [ -e "$ref" ]; then
                c=$(ls -Zd "$ref" 2>/dev/null | awk '{print $1}')
                if [ -n "$c" ] && [ "$c" != "?" ]; then
                    ctx="$c"
                    break
                fi
            fi
        done
        if [ -n "$ctx" ]; then
            chcon "$ctx" "$use" 2>/dev/null || ui_print "!! 警告: chcon 失败($tgt),可能沿用默认上下文"
        fi
    fi
done

if [ "$found" = 0 ]; then
    ui_print "- [骨架模式] 未内置任何替身库: 本次安装不会替换任何系统文件"
    ui_print "  放入 PAYLOAD.md 列的 5 个库后重新打包即可生效"
else
    ui_print "- 已内置 $found/5 个替身库"
    [ -n "$missing" ] && ui_print "!! 缺少:$missing (对应路径保持原厂库)"
fi
if [ -x "$MODPATH/rvc_vc_relay" ]; then
    ui_print "- 已内置 rvc_vc_relay (新线路 AF_UNIX /data/vendor/audio/vc_rvc.sock <-> TCP 127.0.0.1:24682)"
else
    ui_print "!! 未内置 rvc_vc_relay, 替身库无后端时将回退透传"
fi

ui_print "- 完成;重启后生效(卸载模块即恢复原状)"
