/*
 * bridge.h — 替身库 ↔ 新 root 桥/relay 的非阻塞 PCM 桥接层
 *
 * 设计约束:
 *   - 音频线程(RecordThread/Binder)永不阻塞: 所有 socket I/O 在独立 I/O 线程;
 *     音频线程只做带锁短内存拷贝, 无数据/未连接/超时一律回退透传。
 *   - 新线路完全独立: AF_UNIX /data/vendor/audio/vc_rvc.sock, TCP 127.0.0.1:24682,
 *     协议 RVC2(24B LE header), 不复用 HAL 的 rvc.sock / 24681 / RVC1。
 *   - 每代替身库各自静态链接本文件(符号 hidden), 由 stub 的 configure/process/stop
 *     调用; 没有后端时保持现有透传语义(不修改 PCM)。
 */
#ifndef VC_BRIDGE_H
#define VC_BRIDGE_H

#include <stdint.h>
#include <stddef.h>

#if defined(__GNUC__)
#define VC_BRIDGE_HIDDEN __attribute__((visibility("hidden")))
#else
#define VC_BRIDGE_HIDDEN
#endif

#define VC_BRIDGE_HEADER_SIZE 24u
#define VC_BRIDGE_MAGIC 0x52564332u /* "RVC2" little-endian */
#define VC_BRIDGE_FORMAT_PCM16 1u
#define VC_BRIDGE_DEFAULT_SOCKET "/data/vendor/audio/vc_rvc.sock"

/* 可选: 测试用改 socket 路径(必须在首次 configure 前调用; 默认不使用) */
VC_BRIDGE_HIDDEN void vc_bridge_set_socket_path(const char *path);

/*
 * 配置/启动当前段:
 *   - active 由 0→1 或 fs/ch/format 变化时 generation+1、清空输入/输出环,
 *     并向 backend 发送一条 bytes=0 的 reset 帧。
 *   - 合法参数: fs 16000/44100/48000 等 >0; ch 1..8; format 仅 PCM16(1)。
 *   - 返回 0 成功(active=1), -1 失败(替身保持原透传行为)。
 */
VC_BRIDGE_HIDDEN int vc_bridge_configure(uint32_t sample_rate, uint32_t channels,
                                         uint32_t format);

/* 停止当前段: active=0, 清环, I/O 线程关闭连接; 之后 process/get/output 回退透传 */
VC_BRIDGE_HIDDEN void vc_bridge_stop(void);

VC_BRIDGE_HIDDEN int vc_bridge_is_active(void);
VC_BRIDGE_HIDDEN int vc_bridge_is_connected(void);

/*
 * 音频线程提交一块输入 PCM(16-bit):
 *   - frames = 每声道样本数; 使用 configure 时的 channels/format;
 *   - 仅 active && connected && 输入环有空间时整帧入队并唤醒 I/O 线程, 返回 1;
 *   - 否则返回 0(调用方保持透传; 不会部分入队)。
 */
VC_BRIDGE_HIDDEN int vc_bridge_submit(const void *pcm, uint32_t frames, int bits);

/* 当前输出 FIFO 中按 configure 的 channels/PCM16 对齐的完整帧数 */
VC_BRIDGE_HIDDEN uint32_t vc_bridge_output_frames(void);

/*
 * 从输出 FIFO 取 frames 帧写入 buf; 返回写入字节数;
 * 不足 frames 帧时不修改 buf 并返回 0(调用方保持原输入 → 透传)。
 */
VC_BRIDGE_HIDDEN uint32_t vc_bridge_output_copy(void *buf, uint32_t frames);

/* 输出累计统计到 logcat(或 HOST_TEST stderr) */
VC_BRIDGE_HIDDEN void vc_bridge_log_stats(const char *who);

#endif /* VC_BRIDGE_H */
