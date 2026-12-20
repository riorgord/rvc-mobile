/*
 * bridge_test.c — x86_64 主机侧桥接端到端自测(Unix socket echo + YouMe stub)。
 * 覆盖:
 *   1) 真实 AF_UNIX 连接/握手/reset 帧;
 *   2) 输入 PCM 经 stub[vtable 0x50] -> bridge -> echo server -> vtable 0x60 原样写回；
 *   3) 对端断开后 bridge 清除输出, YouMe 替身回退旧透传语义(字节不变)。
 * 仅在 HOST_TEST 下使用; 不运行在 Android。
 */
#include <assert.h>
#include <errno.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include "bridge.h"

extern void *YouMeMagicVoiceEngine_createMagicVoiceEngine(void);
extern void YouMeMagicVoiceEngine_releaseMagicVoiceEngine(void *p);
extern int YouMeMagicVoiceEngine_setMagicVoiceInfo(const char *s);
extern int YouMeMagicVoiceEngine_clearMagicVoiceInfo(void);
extern int YouMeMagicVoiceEngine_setMagicVoiceAdjust(double a, double b);

static void fill_pcm(int16_t *p, int n, int seed)
{
    int i;
    for (i = 0; i < n; i++)
        p[i] = (int16_t)(((i * 977 + seed * 131) & 0x3fff) - 0x2000);
}

static int write_full(int fd, const void *buf, size_t len)
{
    const unsigned char *p = (const unsigned char *)buf;
    while (len > 0) {
        ssize_t n = write(fd, p, len);
        if (n < 0) {
            if (errno == EINTR)
                continue;
            return -1;
        }
        p += n;
        len -= (size_t)n;
    }
    return 0;
}

typedef struct {
    const char *path;
    int threshold; /* 收到并回显这么多字节后关闭连接与监听(触发断开回退测试) */
    volatile int ready;
    int listen_fd;
} EchoCtx;

static void *echo_server_main(void *arg)
{
    EchoCtx *c = (EchoCtx *)arg;
    int lfd, cfd;

    unlink(c->path);
    lfd = socket(AF_UNIX, SOCK_STREAM, 0);
    assert(lfd >= 0);
    struct sockaddr_un sa;
    memset(&sa, 0, sizeof(sa));
    sa.sun_family = AF_UNIX;
    strncpy(sa.sun_path, c->path, sizeof(sa.sun_path) - 1);
    assert(bind(lfd, (struct sockaddr *)&sa, sizeof(sa)) == 0);
    assert(listen(lfd, 4) == 0);
    c->listen_fd = lfd;
    c->ready = 1;

    cfd = accept(lfd, NULL, NULL);
    if (cfd < 0)
        return NULL;

    size_t total = 0;
    unsigned char buf[4096];
    for (;;) {
        ssize_t n = read(cfd, buf, sizeof(buf));
        if (n <= 0)
            break;
        assert(write_full(cfd, buf, (size_t)n) == 0);
        total += (size_t)n;
        if (total >= (size_t)c->threshold)
            break;
    }
    close(cfd);
    close(lfd);
    unlink(c->path);
    return NULL;
}

static int wait_connected(int want, int timeout_ms)
{
    int waited = 0;
    while (vc_bridge_is_connected() != want) {
        if (waited >= timeout_ms)
            return 0;
        usleep(5000);
        waited += 5;
    }
    return 1;
}

int main(void)
{
    char path[128];
    EchoCtx ctx;
    pthread_t th;
    void *e;
    uintptr_t *vt;
    int16_t pcm1[320], pcm2[320], pcm3[320];
    int16_t out[320];
    uint64_t samples = 320;
    uint32_t got_samples;
    int i;

    snprintf(path, sizeof(path), "/tmp/vc_bridge_echo_%ld.sock", (long)getpid());
    memset(&ctx, 0, sizeof(ctx));
    ctx.path = path;
    ctx.threshold = 24 + (24 + 640) * 2; /* reset + 2 input frames */
    unlink(path);
    assert(pthread_create(&th, NULL, echo_server_main, &ctx) == 0);
    for (i = 0; i < 1000 && !ctx.ready; i++)
        usleep(1000);
    assert(ctx.ready == 1);

    /* 必须在第一次 configure 前设置测试 socket 路径 */
    vc_bridge_set_socket_path(path);

    e = YouMeMagicVoiceEngine_createMagicVoiceEngine();
    assert(e != NULL);
    vt = *(uintptr_t **)e;
    assert(((int (*)(void *))vt[2])(e) == 1);
    ((int (*)(void *, uint32_t))vt[5])(e, 16000u);
    ((int (*)(void *, uint32_t))vt[6])(e, 1u);
    ((int (*)(void *, int32_t))vt[7])(e, 140);
    ((int (*)(void *, float))vt[8])(e, 0.5f);
    ((int (*)(void *, int32_t))vt[9])(e, 20);
    ((int (*)(void *))vt[3])(e);
    assert(((int (*)(void *))vt[2])(e) == 2);

    assert(wait_connected(1, 2000));
    /* 等 reset 帧先发出/回显(不影响数据, 只保证测试顺序稳定) */
    usleep(50000);

    fill_pcm(pcm1, 320, 1);
    assert(((int (*)(void *, void *, uint64_t, int))vt[10])(e, pcm1, samples, 16) == 0);

    /* 等回显帧进入输出 FIFO */
    for (i = 0; i < 400; i++) {
        got_samples = ((uint32_t (*)(void *))vt[11])(e);
        if (got_samples >= 320)
            break;
        usleep(5000);
    }
    assert(got_samples >= 320);
    memset(out, 0, sizeof(out));
    assert(((int (*)(void *, void *, uint64_t))vt[12])(e, out, samples) == 1);
    assert(memcmp(out, pcm1, sizeof(pcm1)) == 0);

    /* 第二帧: echo server 收到后关闭连接/监听, 触发断开回退 */
    fill_pcm(pcm2, 320, 2);
    assert(((int (*)(void *, void *, uint64_t, int))vt[10])(e, pcm2, samples, 16) == 0);
    assert(wait_connected(0, 3000));

    /* 断开后旧透传语义: getNumSamples 返回 last_samples, output 不写 buffer */
    fill_pcm(pcm3, 320, 3);
    memcpy(out, pcm3, sizeof(out));
    assert(((int (*)(void *, void *, uint64_t, int))vt[10])(e, out, samples, 16) == 0);
    assert(((uint32_t (*)(void *))vt[11])(e) == 320u);
    assert(((int (*)(void *, void *, uint64_t))vt[12])(e, out, samples) == 1);
    assert(memcmp(out, pcm3, sizeof(out)) == 0);

    YouMeMagicVoiceEngine_releaseMagicVoiceEngine(e);
    assert(YouMeMagicVoiceEngine_setMagicVoiceInfo("x") == 0);
    assert(YouMeMagicVoiceEngine_clearMagicVoiceInfo() == 0);
    assert(YouMeMagicVoiceEngine_setMagicVoiceAdjust(1.0, 0.5) == 0);
    pthread_join(th, NULL);
    unlink(path);
    printf("BRIDGE ECHO TEST PASS\n");
    return 0;
}
