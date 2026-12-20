/* host_test.c — x86_64 主机侧逻辑自测(不验证 ARM64 调用约定,只验证状态机/透传)。
 * 编译: sh host_test.sh (在 WSL 运行)。 */
#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

/* 旧 ABI: 带 mangled asm label 的声明, 链接到 vc_stub.o 的导出符号 */
extern void vc_newCVocoder(void *self) __asm__("_ZN26ComprehensiveVocoderStereo11newCVocoderEv");
extern void vc_setChannel(void *self, int ch) __asm__("_ZN26ComprehensiveVocoderStereo10setChannelEi");
extern void vc_setFs(void *self, float fs) __asm__("_ZN26ComprehensiveVocoderStereo5setFsEf");
extern void vc_setMode(void *self, uint32_t mode) __asm__("_ZN26ComprehensiveVocoderStereo7setModeEj");
extern void vc_process_bytes(void *self, unsigned char *pcm, int len) __asm__("_ZN26ComprehensiveVocoderStereo7processEPhi");
extern int vc_getChannel(void *self) __asm__("_ZN26ComprehensiveVocoderStereo10getChannelEv");
extern void vc_D1(void *self) __asm__("_ZN26ComprehensiveVocoderStereoD1Ev");
extern void vc_D2(void *self) __asm__("_ZN26ComprehensiveVocoderStereoD2Ev");

/* 新 ABI: C 符号 */
extern void *VocoderStereo_create(void);
extern void VocoderStereo_destroy(void *obj);
extern void Vocoder_setMode(void *obj, uint32_t mode);
extern void Vocoder_setChannel(void *obj, int ch);
extern void Vocoder_setFs(void *obj, float fs);
extern int Vocoder_process(void *obj, unsigned char *pcm, int len);

/* YouMe */
extern void *YouMeMagicVoiceEngine_createMagicVoiceEngine(void);
extern void YouMeMagicVoiceEngine_releaseMagicVoiceEngine(void *p);
extern int YouMeMagicVoiceEngine_setMagicVoiceInfo(const char *s);
extern int YouMeMagicVoiceEngine_clearMagicVoiceInfo(void);
extern int YouMeMagicVoiceEngine_setMagicVoiceAdjust(double a, double b);

static void fill_pcm(int16_t *p, int n)
{
    int i;
    for (i = 0; i < n; i++)
        p[i] = (int16_t)((i * 977 + 12345) & 0x7FFF);
}

static void test_old_abi(void)
{
    unsigned char obj[16];
    int16_t pcm[320], orig[320];
    int i;

    memset(obj, 0xA5, sizeof(obj)); /* 模拟 operator new 后的垃圾字节 */
    *(uint32_t *)(obj + 8) = 2;
    vc_newCVocoder(obj);
    assert(*(uint32_t *)(obj + 8) == 2);
    vc_setFs(obj, 44100.0f);
    vc_setChannel(obj, 2);
    vc_setMode(obj, 5);
    assert(vc_getChannel(obj) == 2);

    fill_pcm(pcm, 320);
    memcpy(orig, pcm, sizeof(pcm));
    for (i = 0; i < 40; i++)
        vc_process_bytes(obj, (unsigned char *)pcm, (int)sizeof(pcm));
    assert(memcmp(pcm, orig, sizeof(pcm)) == 0);
    vc_D1(obj);
    vc_D2(obj); /* 二次析构必须安全(no-op) */
    printf("old ABI: PASS\n");
}

static void test_new_abi(void)
{
    void *obj;
    int16_t pcm[320], orig[320];

    obj = VocoderStereo_create();
    assert(obj != NULL);
    assert(*(uint32_t *)((unsigned char *)obj + 8) == 2);
    assert(*(uint32_t *)((unsigned char *)obj + 12) == 32768);
    Vocoder_setFs(obj, 16000.0f);
    Vocoder_setChannel(obj, 1);
    Vocoder_setMode(obj, 3);
    assert(vc_getChannel(obj) == 1);

    fill_pcm(pcm, 320);
    memcpy(orig, pcm, sizeof(pcm));
    assert(Vocoder_process(obj, (unsigned char *)pcm, (int)sizeof(pcm)) == 0);
    assert(memcmp(pcm, orig, sizeof(pcm)) == 0);
    VocoderStereo_destroy(obj);
    VocoderStereo_destroy(NULL);
    printf("new ABI: PASS\n");
}

static void test_youme(void)
{
    void *e;
    uintptr_t *vt;
    int16_t pcm[320], orig[320];
    uint64_t samples = 320;
    int i;

    e = YouMeMagicVoiceEngine_createMagicVoiceEngine();
    assert(e != NULL);
    vt = *(uintptr_t **)e;
    assert(vt != NULL);
    /* 槽 0x10 = index 2 */
    assert(((int (*)(void *))vt[2])(e) == 1);
    /* 槽 0x28..0x48 = index 5..9 */
    ((int (*)(void *, uint32_t))vt[5])(e, 11u);
    ((int (*)(void *, uint32_t))vt[6])(e, 22u);
    ((int (*)(void *, int32_t))vt[7])(e, 140);
    ((int (*)(void *, float))vt[8])(e, 0.5f);
    ((int (*)(void *, int32_t))vt[9])(e, 20);
    /* 槽 0x18 = index 3, configure */
    ((int (*)(void *))vt[3])(e);
    assert(((int (*)(void *))vt[2])(e) == 2);

    fill_pcm(pcm, 320);
    memcpy(orig, pcm, sizeof(pcm));
    /* 槽 0x50 = index 10: process(buf, samples, 16) */
    assert(((int (*)(void *, void *, uint64_t, int))vt[10])(e, pcm, samples, 16) == 0);
    /* 槽 0x58 = index 11: getNumSamples */
    assert(((uint32_t (*)(void *))vt[11])(e) == 320u);
    /* 槽 0x60 = index 12: output(buf, samples) */
    assert(((int (*)(void *, void *, uint64_t))vt[12])(e, pcm, samples) == 1);
    assert(memcmp(pcm, orig, sizeof(pcm)) == 0);

    /* 槽 0x20 = index 4: stop */
    ((int (*)(void *))vt[4])(e);
    assert(((int (*)(void *))vt[2])(e) == 4);
    ((int (*)(void *))vt[3])(e);
    assert(((int (*)(void *))vt[2])(e) == 2);

    for (i = 0; i < 20; i++)
        ((int (*)(void *, void *, uint64_t, int))vt[10])(e, pcm, samples, 16);

    assert(YouMeMagicVoiceEngine_setMagicVoiceInfo("{\"mode\":\"man\"}") == 0);
    assert(YouMeMagicVoiceEngine_clearMagicVoiceInfo() == 0);
    assert(YouMeMagicVoiceEngine_setMagicVoiceAdjust(3.0, 0.25) == 0);
    YouMeMagicVoiceEngine_releaseMagicVoiceEngine(e);
    YouMeMagicVoiceEngine_releaseMagicVoiceEngine(NULL);
    printf("YouMe: PASS\n");
}

int main(void)
{
    test_old_abi();
    test_new_abi();
    test_youme();
    printf("ALL HOST TESTS PASS\n");
    return 0;
}
