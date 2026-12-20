/*
 * vc_stub.c — 小米变声钩子替身库: libvoicechange.so (fat ABI)
 *
 * 同时导出两代 ABI, 默认行为 = 透传(PCM 原地不动) + logcat 日志。
 *   旧 ABI (MIUI13/14, OS1/OS2/OS3): libaudioflingerimpl.so 通过 DT_NEEDED
 *     libvoicechange.so 直接引用 ComprehensiveVocoderStereo 的 6 个 C++ 方法;
 *     对象由 impl 用 operator new(16) 分配, 再调 newCVocoder(this), 内存布局:
 *       [+0..7]  本替身不写入(由 registry 按对象指针查状态)
 *       [+8]     impl 写 2 (channel)
 *       [+12]    impl 写 32768
 *   新 ABI (HyperOS4 / A17): impl dlopen + dlsym 6 个 C 符号:
 *     VocoderStereo_create/destroy, Vocoder_setMode/Channel/Fs, Vocoder_process.
 *
 * 编译: 见 build_so.sh (NDK clang, C 模式, 不依赖 libc++/libstdc++)。
 * 来源依据: research/rvc/voicechange-hook/re/step1~7*.sh 反汇编(见 README).
 * 桥接: process 按当前 fs/ch 提交输入并取输出 FIFO 回写; 无后端/无输出时原输入不动。
 */
#include "bridge.h"
#include <stdint.h>
#include <stddef.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <pthread.h>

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

#define VC_MAX_OBJS 16
#define VC_STATE_MAGIC 0x56435331u /* "VCS1" */

typedef struct VcState {
    uint32_t magic;
    int channel;
    int fs;
    uint32_t mode;
    uint64_t calls;
    uint64_t bytes;
    int32_t last_len;
    uint32_t last_mode;
    int32_t last_ch;
    int32_t last_fs;
    uint8_t rand_unused[4];
} VcState;

typedef struct {
    void *obj;
    VcState *st;
} VcSlot;

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static VcSlot g_slots[VC_MAX_OBJS];

static VcState *vc_find_locked(void *obj)
{
    int i;
    if (!obj)
        return NULL;
    for (i = 0; i < VC_MAX_OBJS; i++) {
        if (g_slots[i].obj == obj)
            return g_slots[i].st;
    }
    return NULL;
}

static VcState *vc_create_locked(void *obj)
{
    VcState *st;
    int i;
    st = vc_find_locked(obj);
    if (st)
        return st;
    for (i = 0; i < VC_MAX_OBJS; i++) {
        if (!g_slots[i].obj) {
            st = (VcState *)calloc(1, sizeof(*st));
            if (!st)
                return NULL;
            st->magic = VC_STATE_MAGIC;
            st->channel = 2;
            st->fs = 16000;
            st->mode = 0;
            st->last_len = -1;
            g_slots[i].obj = obj;
            g_slots[i].st = st;
            return st;
        }
    }
    LOGE("vc registry full (max %d) obj=%p — pass-through without state", VC_MAX_OBJS, obj);
    return NULL;
}

static void vc_destroy_state(void *obj)
{
    VcState *st = NULL;
    uint64_t calls = 0, bytes = 0;
    int i;

    if (!obj)
        return;
    pthread_mutex_lock(&g_lock);
    for (i = 0; i < VC_MAX_OBJS; i++) {
        if (g_slots[i].obj == obj) {
            st = g_slots[i].st;
            g_slots[i].obj = NULL;
            g_slots[i].st = NULL;
            if (st) {
                calls = st->calls;
                bytes = st->bytes;
                st->magic = 0;
            }
            break;
        }
    }
    pthread_mutex_unlock(&g_lock);
    free(st);
    vc_bridge_stop();
    vc_bridge_log_stats("voicechange-destroy");
    LOGI("ComprehensiveVocoderStereo destructor obj=%p calls=%llu bytes=%llu (stub state freed)",
         obj, (unsigned long long)calls, (unsigned long long)bytes);
}

/* ---------- 内部公共初始化/调用 ---------- */

static void vc_new_cvocoder_impl(void *self)
{
    VcState *st;
    int fresh = 0;
    int fs = 0, ch = 0;
    uint32_t mode = 0;

    if (!self) {
        LOGE("newCVocoder(NULL) ignored");
        return;
    }
    pthread_mutex_lock(&g_lock);
    st = vc_find_locked(self);
    if (!st) {
        st = vc_create_locked(self);
        fresh = 1;
    }
    if (st) {
        fs = st->fs;
        ch = st->channel;
        mode = st->mode;
    }
    pthread_mutex_unlock(&g_lock);
    if (!st) {
        LOGE("newCVocoder obj=%p: no registry slot; pass-through only", self);
        return;
    }
    LOGI("newCVocoder obj=%p fresh=%d fs=%d channel=%d mode=%u (stub, PASS-THROUGH)",
         self, fresh, fs, ch, mode);
}

static void vc_set_fs_impl(void *self, float fs)
{
    VcState *st;
    int ival = (int)fs;

    if (!self)
        return;
    pthread_mutex_lock(&g_lock);
    st = vc_find_locked(self);
    if (!st)
        st = vc_create_locked(self);
    if (st)
        st->fs = ival;
    pthread_mutex_unlock(&g_lock);
    LOGI("setFs obj=%p fs=%.1f (int=%d)", self, (double)fs, ival);
}

static void vc_set_channel_impl(void *self, int channel)
{
    VcState *st;

    if (!self)
        return;
    pthread_mutex_lock(&g_lock);
    st = vc_find_locked(self);
    if (!st)
        st = vc_create_locked(self);
    if (st)
        st->channel = channel;
    pthread_mutex_unlock(&g_lock);
    LOGI("setChannel obj=%p channel=%d", self, channel);
}

static void vc_set_mode_impl(void *self, uint32_t mode)
{
    VcState *st;

    if (!self)
        return;
    pthread_mutex_lock(&g_lock);
    st = vc_find_locked(self);
    if (!st)
        st = vc_create_locked(self);
    if (st)
        st->mode = mode;
    pthread_mutex_unlock(&g_lock);
    LOGI("setMode obj=%p mode=%u", self, mode);
}

static int16_t vc_s16_at(const unsigned char *p, int idx)
{
    int16_t v = 0;
    memcpy(&v, p + (size_t)idx * 2, 2);
    return v;
}

static void vc_process_impl(void *self, unsigned char *data, int len, const char *via)
{
    VcState *st;
    uint64_t calls = 0, bytes = 0;
    int32_t mode = -1, ch = -1, fs = -1;
    int log_now = 0;
    int16_t s0 = 0, s1 = 0, s2 = 0, s3 = 0;
    uint32_t bridge_wrote = 0;

    if (!self) {
        LOGI("[%s] process self=NULL len=%d (ignored)", via, len);
        return;
    }
    pthread_mutex_lock(&g_lock);
    st = vc_find_locked(self);
    if (!st)
        st = vc_create_locked(self);
    if (st) {
        st->calls++;
        if (len > 0)
            st->bytes += (uint64_t)len;
        calls = st->calls;
        bytes = st->bytes;
        mode = (int32_t)st->mode;
        ch = st->channel;
        fs = st->fs;
        if (calls == 1 || calls == 16 || (calls & 1023) == 0 || st->last_len != len)
            log_now = 1;
        st->last_len = len;
    } else {
        log_now = 1;
    }
    pthread_mutex_unlock(&g_lock);

    if (log_now && data && len >= 8) {
        s0 = vc_s16_at(data, 0);
        s1 = vc_s16_at(data, 1);
        s2 = vc_s16_at(data, 2);
        s3 = vc_s16_at(data, 3);
    }
    if (log_now) {
        if (st) {
            LOGI("[%s] process obj=%p buf=%p len=%d calls=%llu bytes=%llu mode=%d fs=%d ch=%d s16[0..3]=%d,%d,%d,%d",
                 via, self, (const void *)data, len,
                 (unsigned long long)calls, (unsigned long long)bytes,
                 (int)mode, (int)fs, (int)ch, s0, s1, s2, s3);
        } else {
            LOGI("[%s] process obj=%p buf=%p len=%d (no state)", via, self,
                 (const void *)data, len);
        }
    }

    /*
     * 旧 ABI 的 process 是原地(buffer 写回), 没有独立 output 槽:
     * 输入提交到桥后, 若已有延迟输出帧就覆盖 buffer; 若没有则保留原输入(透传)。
     * 真实后端(370ms 块)需要预先写入静音/延迟队列; 这里先提供非阻塞基础能力。
     */
    if (st && data && len > 0 && ch >= 1 && ch <= 8) {
        uint32_t bfs = (fs > 0 && fs <= 384000) ? (uint32_t)fs : 16000u;
        uint32_t bch = (uint32_t)ch;
        uint32_t fbytes = bch * 2u;
        if (((uint32_t)len % fbytes) == 0) {
            uint32_t frames = (uint32_t)len / fbytes;
            if (vc_bridge_configure(bfs, bch, VC_BRIDGE_FORMAT_PCM16) == 0) {
                vc_bridge_submit(data, frames, 16);
                if (vc_bridge_is_active() && vc_bridge_is_connected())
                    bridge_wrote = vc_bridge_output_copy(data, frames);
            }
        }
    }
    if (bridge_wrote > 0 && log_now)
        LOGI("[%s] bridge output WRITE obj=%p bytes=%u", via, self, bridge_wrote);
}

static int vc_get_channel_impl(void *self)
{
    VcState *st;
    int ch = 0;

    pthread_mutex_lock(&g_lock);
    st = vc_find_locked(self);
    if (st)
        ch = st->channel;
    pthread_mutex_unlock(&g_lock);
    return ch;
}

/* ---------- 旧 ABI: ComprehensiveVocoderStereo C++ 方法 (mangled) ---------- */

void vc_newCVocoder(void *self)
    __asm__("_ZN26ComprehensiveVocoderStereo11newCVocoderEv");
void vc_setChannel(void *self, int channel)
    __asm__("_ZN26ComprehensiveVocoderStereo10setChannelEi");
void vc_setFs(void *self, float fs)
    __asm__("_ZN26ComprehensiveVocoderStereo5setFsEf");
void vc_setMode(void *self, uint32_t mode)
    __asm__("_ZN26ComprehensiveVocoderStereo7setModeEj");
void vc_process_bytes(void *self, unsigned char *data, int len)
    __asm__("_ZN26ComprehensiveVocoderStereo7processEPhi");
int vc_getChannel(void *self)
    __asm__("_ZN26ComprehensiveVocoderStereo10getChannelEv");
void vc_D1(void *self)
    __asm__("_ZN26ComprehensiveVocoderStereoD1Ev");
void vc_D2(void *self)
    __asm__("_ZN26ComprehensiveVocoderStereoD2Ev");
int vc_process_shorts(void *self, short *data, int len)
    __asm__("_ZN26ComprehensiveVocoderStereo7processEPsi");
int vc_push(void *self, short *data, int len)
    __asm__("_ZN26ComprehensiveVocoderStereo4pushEPsi");
int vc_pop(void *self, short *data, int len)
    __asm__("_ZN26ComprehensiveVocoderStereo3popEPsi");
int vc_reset(void *self)
    __asm__("_ZN26ComprehensiveVocoderStereo5resetEv");
int vc_setPitchShiftRatio(void *self, float ratio)
    __asm__("_ZN26ComprehensiveVocoderStereo18setPitchShiftRatioEf");
int vc_setTimeStrechRatio(void *self, float ratio)
    __asm__("_ZN26ComprehensiveVocoderStereo18setTimeStrechRatioEf");

void vc_newCVocoder(void *self)
{
    vc_new_cvocoder_impl(self);
}

void vc_setChannel(void *self, int channel)
{
    vc_set_channel_impl(self, channel);
}

void vc_setFs(void *self, float fs)
{
    vc_set_fs_impl(self, fs);
}

void vc_setMode(void *self, uint32_t mode)
{
    vc_set_mode_impl(self, mode);
}

void vc_process_bytes(void *self, unsigned char *data, int len)
{
    vc_process_impl(self, data, len, "old-cpp");
}

int vc_getChannel(void *self)
{
    return vc_get_channel_impl(self);
}

void vc_D1(void *self)
{
    vc_destroy_state(self);
}

void vc_D2(void *self)
{
    vc_destroy_state(self);
}

/* 以下 7 个旧方法在审计范围内不被任何 impl 引用; 留作 ABI 完整性的 no-op stub */
int vc_process_shorts(void *self, short *data, int len)
{
    (void)self; (void)data; (void)len;
    return 0;
}

int vc_push(void *self, short *data, int len)
{
    (void)self; (void)data; (void)len;
    return 0;
}

int vc_pop(void *self, short *data, int len)
{
    (void)self; (void)data; (void)len;
    return 0;
}

int vc_reset(void *self)
{
    (void)self;
    return 0;
}

int vc_setPitchShiftRatio(void *self, float ratio)
{
    (void)self; (void)ratio;
    return 0;
}

int vc_setTimeStrechRatio(void *self, float ratio)
{
    (void)self; (void)ratio;
    return 0;
}

/* ---------- 新 ABI: HyperOS4 C 符号 ---------- */

void *VocoderStereo_create(void)
{
    unsigned char *obj = (unsigned char *)calloc(1, 16);
    if (!obj) {
        LOGE("VocoderStereo_create: calloc(16) failed");
        return NULL;
    }
    /* 照抄 stock 顺序: +8=2 → newCVocoder(this) → +12=32768 */
    *(uint32_t *)(obj + 8) = 2;
    vc_new_cvocoder_impl(obj);
    *(uint32_t *)(obj + 12) = 32768;
    LOGI("VocoderStereo_create -> %p (c6)", (void *)obj);
    return (void *)obj;
}

void VocoderStereo_destroy(void *obj)
{
    if (!obj)
        return;
    vc_destroy_state(obj);
    LOGI("VocoderStereo_destroy obj=%p (c6, object freed)", obj);
    free(obj);
}

void Vocoder_setMode(void *obj, uint32_t mode)
{
    if (!obj)
        return;
    vc_set_mode_impl(obj, mode);
}

void Vocoder_setChannel(void *obj, int channel)
{
    if (!obj)
        return;
    vc_set_channel_impl(obj, channel);
}

void Vocoder_setFs(void *obj, float fs)
{
    if (!obj)
        return;
    vc_set_fs_impl(obj, fs);
}

int Vocoder_process(void *obj, unsigned char *data, int len)
{
    if (!obj) {
        LOGE("Vocoder_process(NULL) len=%d ignored", len);
        return 0;
    }
    vc_process_impl(obj, data, len, "c6");
    return 0;
}

__attribute__((constructor)) static void vc_stub_ctor(void)
{
    LOGI("libvoicechange stub loaded pid=%d (fat ABI: old C++ 14 syms + C6; PASS-THROUGH)",
         (int)getpid());
}
