/*
 * youme_stub.c — 小米 YouMe 变声引擎替身库
 *   (安装名 libXiaoMiMagicVoice.so [旧] / libYouMeMagicVoiceEngine.so [OS4])
 *
 * 行为: 5 个 dlsym 入口全部导出; createMagicVoiceEngine() 返回一个自带
 * 32 槽 vtable 的假引擎对象, 协议照抄反汇编验证过的 impl 调用槽位:
 *   [0x10] int  getState()
 *   [0x18] void configure_done()          (processMagicVoiceParameter 末尾)
 *   [0x20] void stop()                    (stopYouMeMagicVoice)
 *   [0x28] void setA(uint)                (processMagicVoiceParameter w1)
 *   [0x30] void setB(uint)                (processMagicVoiceParameter w2)
 *   [0x38] void setC(int)                 (140)
 *   [0x40] void setD(float)               (0.5f)
 *   [0x48] void setE(int)                 (20)
 *   [0x50] int  process(buf, nsamples, 16)   ← 输入入桥(非阻塞); 不改 buf
 *   [0x58] uint getNumSamples()           ← 桥无输出时回退旧 last_samples 透传行为
 *   [0x60] int  output(buf, nsamples)      ← 同一 buf 写回桥输出; 无数据则透传
 * 状态机: create→1; configure_done→2; stop→4; configure_done→2。
 * 依据: GOT/PLT 与 impl voiceProcess/processMagicVoiceParameter 反汇编
 *   (K50U 旧库与 songyuan OS4 库两代一致, 见 re/ 与 k100pm_analysis/dis/)。
 * 桥协议/回退: 见 src/bridge.h、src/bridge.c。无后端/无数据时字节级保持原输入。
 */
#include "bridge.h"
#include <stdint.h>
#include <stddef.h>
#include <stdlib.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

#ifdef HOST_TEST
#include <stdarg.h>
#include <stdio.h>
enum { ANDROID_LOG_INFO = 4, ANDROID_LOG_WARN = 5, ANDROID_LOG_ERROR = 6 };
static int __android_log_print(int prio, const char *tag, const char *fmt, ...)
{
    va_list ap;
    int r;
    fprintf(stderr, "[%s/%d] ", tag, prio);
    va_start(ap, fmt);
    r = vfprintf(stderr, fmt, ap);
    va_end(ap);
    fputc('\n', stderr);
    return r;
}
#else
#include <android/log.h>
#endif

#define LOG_TAG "VoiceChangeRepl"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#define YM_MAGIC 0x594d4531u /* "YME1" */
#define YM_VT_SIZE 32

typedef struct YmEngine {
    const uintptr_t *vtable; /* +0x00 — impl 读 [engine] 得 vtable */
    uint32_t magic;
    int32_t state;           /* 1=need configure, 2=active, 4=stopped */
    uint64_t calls50;
    uint64_t calls60;
    uint64_t last_samples;
    int32_t last_bits;
    uint64_t total_samples;
    void *last_buf;
    uint32_t cfg_a;
    uint32_t cfg_b;
    int32_t cfg_c;
    float cfg_d;
    int32_t cfg_e;
    int cv_configured;
    int getstate_logged;
} YmEngine;

static char g_voice_info[256];
static double g_adjust_a = 0.0, g_adjust_b = 0.0;

/* ---------- vtable 槽实现 ---------- */

static int ym_ok(const YmEngine *e)
{
    return e && e->magic == YM_MAGIC;
}

/* configure/setA/setB 的 fs/channel; 与 m0:0 证据一致, 异常值回退 16k/mono */
static void ym_bridge_cfg(const YmEngine *e, uint32_t *fs, uint32_t *ch)
{
    uint32_t r = e ? e->cfg_a : 0;
    uint32_t c = e ? e->cfg_b : 0;
    *fs = (r > 0 && r <= 384000u) ? r : 16000u;
    *ch = (c >= 1u && c <= 8u) ? c : 1u;
}

static int ym_get_state(YmEngine *e)
{
    int st;
    if (!ym_ok(e))
        return 0;
    st = e->state;
    if (!e->getstate_logged) {
        e->getstate_logged = 1;
        LOGI("youme vtable[0x10] getState -> %d (first call, engine=%p)", st, (void *)e);
    }
    return st;
}

static int ym_configure(YmEngine *e)
{
    int old;
    if (!ym_ok(e))
        return 0;
    old = e->state;
    e->state = 2;
    {
        uint32_t fs, ch;
        ym_bridge_cfg(e, &fs, &ch);
        if (vc_bridge_configure(fs, ch, VC_BRIDGE_FORMAT_PCM16) != 0)
            LOGE("youme configure: bridge configure failed (fs=%u ch=%u)", fs, ch);
    }
    LOGI("youme vtable[0x18] configure: engine=%p state %d -> 2 params[a=%u b=%u c=%d d=%.3f e=%d]",
         (void *)e, old, e->cfg_a, e->cfg_b, e->cfg_c, (double)e->cfg_d, e->cfg_e);
    return 0;
}

static int ym_stop(YmEngine *e)
{
    int old;
    if (!ym_ok(e))
        return 0;
    old = e->state;
    e->state = 4;
    vc_bridge_stop();
    vc_bridge_log_stats("youme-stop");
    LOGI("youme vtable[0x20] stop: engine=%p state %d -> 4 (bridge stopped)", (void *)e, old);
    return 0;
}

static int ym_set_a(YmEngine *e, uint32_t v)
{
    if (!ym_ok(e))
        return 0;
    e->cfg_a = v;
    LOGI("youme vtable[0x28] setA(%u)", v);
    return 0;
}

static int ym_set_b(YmEngine *e, uint32_t v)
{
    if (!ym_ok(e))
        return 0;
    e->cfg_b = v;
    LOGI("youme vtable[0x30] setB(%u)", v);
    return 0;
}

static int ym_set_c(YmEngine *e, int32_t v)
{
    if (!ym_ok(e))
        return 0;
    e->cfg_c = v;
    LOGI("youme vtable[0x38] setC(%d)", v);
    return 0;
}

static int ym_set_d(YmEngine *e, float v)
{
    if (!ym_ok(e))
        return 0;
    e->cfg_d = v;
    LOGI("youme vtable[0x40] setD(%.4f)", (double)v);
    return 0;
}

static int ym_set_e(YmEngine *e, int32_t v)
{
    if (!ym_ok(e))
        return 0;
    e->cfg_e = v;
    LOGI("youme vtable[0x48] setE(%d)", v);
    return 0;
}

static int ym_process50(YmEngine *e, void *buf, uint64_t nsamples, int bits)
{
    uint64_t n;
    int queued = 0;

    if (!ym_ok(e)) {
        LOGE("youme vtable[0x50] process: bad engine=%p", (void *)e);
        return 0;
    }
    n = ++e->calls50;
    e->last_samples = nsamples;
    e->last_bits = bits;
    e->last_buf = buf;
    e->total_samples += nsamples;

    if (buf && nsamples > 0 && nsamples <= 0xffffffffu) {
        uint32_t fs, ch;
        ym_bridge_cfg(e, &fs, &ch);
        if (vc_bridge_configure(fs, ch, VC_BRIDGE_FORMAT_PCM16) == 0)
            queued = vc_bridge_submit(buf, (uint32_t)nsamples, bits);
    }

    if (n == 1 || n == 16 || (n & 1023) == 0) {
        int16_t s0 = 0, s1 = 0, s2 = 0, s3 = 0;
        if (buf && nsamples >= 4 && bits == 16) {
            memcpy(&s0, (const unsigned char *)buf + 0, 2);
            memcpy(&s1, (const unsigned char *)buf + 2, 2);
            memcpy(&s2, (const unsigned char *)buf + 4, 2);
            memcpy(&s3, (const unsigned char *)buf + 6, 2);
        }
        LOGI("youme vtable[0x50] process #%llu engine=%p buf=%p samples=%llu bits=%d total_samples=%llu queued=%d s16[0..3]=%d,%d,%d,%d",
             (unsigned long long)n, (void *)e, buf,
             (unsigned long long)nsamples, bits, (unsigned long long)e->total_samples,
             queued, s0, s1, s2, s3);
    }
    return 0;
}

static uint32_t ym_get_samples(YmEngine *e)
{
    uint64_t s;

    if (!ym_ok(e))
        return 0;
    /*
     * 桥已连接时: 输出 FIFO 的完整帧数就是就绪量。
     *   - 返回 0 或 < 本次请求帧数 → impl 跳过 output, 保留原输入缓冲(无输出时透传);
     *   - 返回 >= 请求帧数 → impl 调 output(同 buf, 请求帧数) 写回。
     * 桥未连接/非 16-bit 时保持 v0.2 的旧透传语义(返回 last_samples, output 不写)。
     */
    if (e->last_bits == 16 && vc_bridge_is_active() && vc_bridge_is_connected())
        return vc_bridge_output_frames();
    s = e->last_samples;
    if (s > 0xFFFFFFFFu)
        s = 0xFFFFFFFFu;
    return (uint32_t)s;
}

static int ym_output60(YmEngine *e, void *buf, uint64_t nsamples)
{
    uint64_t n;
    int wrote = 0;
    uint32_t copied = 0;
    int16_t s0 = 0, s1 = 0, s2 = 0, s3 = 0;

    if (!ym_ok(e))
        return 0;
    n = ++e->calls60;
    if (buf && e->last_bits == 16 && nsamples > 0 && nsamples <= 0xffffffffu &&
        vc_bridge_is_active() && vc_bridge_is_connected()) {
        copied = vc_bridge_output_copy(buf, (uint32_t)nsamples);
        if (copied > 0)
            wrote = 1;
    }
    if (n == 1 || n == 16 || (n & 1023) == 0) {
        if (wrote && buf && nsamples >= 4) {
            memcpy(&s0, (const unsigned char *)buf + 0, 2);
            memcpy(&s1, (const unsigned char *)buf + 2, 2);
            memcpy(&s2, (const unsigned char *)buf + 4, 2);
            memcpy(&s3, (const unsigned char *)buf + 6, 2);
        }
        LOGI("youme vtable[0x60] output #%llu %s engine=%p buf=%p samples=%llu bytes=%u s16[0..3]=%d,%d,%d,%d",
             (unsigned long long)n, wrote ? "WRITE" : "PASS-THROUGH",
             (void *)e, buf, (unsigned long long)nsamples, copied,
             s0, s1, s2, s3);
    }
    return 1;
}

static uintptr_t ym_noop(void)
{
    return 0;
}

#define YM_NOOP ((uintptr_t)&ym_noop)

static const uintptr_t g_ym_vtable[YM_VT_SIZE] = {
    /* 0x00 */ YM_NOOP,
    /* 0x08 */ YM_NOOP,
    /* 0x10 */ (uintptr_t)&ym_get_state,
    /* 0x18 */ (uintptr_t)&ym_configure,
    /* 0x20 */ (uintptr_t)&ym_stop,
    /* 0x28 */ (uintptr_t)&ym_set_a,
    /* 0x30 */ (uintptr_t)&ym_set_b,
    /* 0x38 */ (uintptr_t)&ym_set_c,
    /* 0x40 */ (uintptr_t)&ym_set_d,
    /* 0x48 */ (uintptr_t)&ym_set_e,
    /* 0x50 */ (uintptr_t)&ym_process50,
    /* 0x58 */ (uintptr_t)&ym_get_samples,
    /* 0x60 */ (uintptr_t)&ym_output60,
    /* 0x68 */ YM_NOOP,
    /* 0x70 */ YM_NOOP,
    /* 0x78 */ YM_NOOP,
    /* 0x80 */ YM_NOOP,
    /* 0x88 */ YM_NOOP,
    /* 0x90 */ YM_NOOP,
    /* 0x98 */ YM_NOOP,
    /* 0xa0 */ YM_NOOP,
    /* 0xa8 */ YM_NOOP,
    /* 0xb0 */ YM_NOOP,
    /* 0xb8 */ YM_NOOP,
    /* 0xc0 */ YM_NOOP,
    /* 0xc8 */ YM_NOOP,
    /* 0xd0 */ YM_NOOP,
    /* 0xd8 */ YM_NOOP,
    /* 0xe0 */ YM_NOOP,
    /* 0xe8 */ YM_NOOP,
    /* 0xf0 */ YM_NOOP,
    /* 0xf8 */ YM_NOOP,
};
_Static_assert(sizeof(g_ym_vtable) / sizeof(g_ym_vtable[0]) == YM_VT_SIZE,
               "vtable size mismatch");

/* ---------- 5 个 dlsym 导出符号 ---------- */

void *YouMeMagicVoiceEngine_createMagicVoiceEngine(void)
{
    YmEngine *e = (YmEngine *)calloc(1, sizeof(YmEngine));
    if (!e) {
        LOGE("YouMeMagicVoiceEngine_createMagicVoiceEngine: calloc failed");
        return NULL;
    }
    e->vtable = g_ym_vtable;
    e->magic = YM_MAGIC;
    e->state = 1;
    e->last_bits = 16;
    LOGI("YouMeMagicVoiceEngine_createMagicVoiceEngine -> %p (stub, PASS-THROUGH, state=1)",
         (void *)e);
    return (void *)e;
}

void YouMeMagicVoiceEngine_releaseMagicVoiceEngine(void *p)
{
    YmEngine *e = (YmEngine *)p;
    if (!e) {
        LOGI("YouMeMagicVoiceEngine_releaseMagicVoiceEngine(NULL)");
        return;
    }
    if (!ym_ok(e)) {
        LOGE("YouMeMagicVoiceEngine_releaseMagicVoiceEngine(%p): bad magic, ignored", p);
        return;
    }
    vc_bridge_stop();
    vc_bridge_log_stats("youme-release");
    LOGI("YouMeMagicVoiceEngine_releaseMagicVoiceEngine engine=%p calls50=%llu calls60=%llu total_samples=%llu",
         p, (unsigned long long)e->calls50, (unsigned long long)e->calls60,
         (unsigned long long)e->total_samples);
    e->magic = 0;
    free(e);
}

int YouMeMagicVoiceEngine_setMagicVoiceInfo(const char *info)
{
    if (!info)
        info = "(null)";
    snprintf(g_voice_info, sizeof(g_voice_info), "%s", info);
    LOGI("YouMeMagicVoiceEngine_setMagicVoiceInfo: %.240s", g_voice_info);
    return 0;
}

int YouMeMagicVoiceEngine_clearMagicVoiceInfo(void)
{
    g_voice_info[0] = '\0';
    LOGI("YouMeMagicVoiceEngine_clearMagicVoiceInfo");
    return 0;
}

int YouMeMagicVoiceEngine_setMagicVoiceAdjust(double a, double b)
{
    g_adjust_a = a;
    g_adjust_b = b;
    LOGI("YouMeMagicVoiceEngine_setMagicVoiceAdjust(%.6f, %.6f)", a, b);
    return 0;
}

__attribute__((constructor)) static void youme_stub_ctor(void)
{
    LOGI("YouMe stub loaded pid=%d (exports 5 engine syms + vtable[0x10..0x60]; PASS-THROUGH)",
         (int)getpid());
}
