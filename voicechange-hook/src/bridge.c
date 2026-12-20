/*
 * bridge.c — 替身库 ↔ root relay 的非阻塞 PCM 桥（RVC2 协议）
 *
 * 线程模型:
 *   - 音频线程(RecordThread/Binder)只调用 configure/submit/output_*;
 *     每次只做带短 mutex 的内存拷贝, 绝不做 socket syscall / 等待推理。
 *   - 一个 detached I/O 线程负责 AF_UNIX 连接/重连、发送输入帧、接收输出帧;
 *     wake pipe 让新入队的输入立即唤醒 poll, 不依赖 sleep 轮询延迟。
 *
 * 协议(RVC2, 全部 little-endian, header 24B):
 *   +0  magic=0x52564332 ('RVC2')
 *   +4  sample_rate
 *   +8  channels
 *   +12 format (1=PCM16)
 *   +16 bytes (payload byte length; 0 = reset/new generation marker)
 *   +20 generation
 *   后跟 bytes 字节 PCM。
 *   stub→relay: 每帧输入 PCM；reset 帧 bytes=0, 新 generation 第一条。
 *   relay/App→stub: 带同格式 header 的输出 PCM；stub 只接受 generation
 *   与 configure 时的 fs/ch/format 全匹配的帧, 追加到输出 FIFO。
 *
 * 回退语义:
 *   - 未连接/无输出/输出不足一帧: configure 仍 active, 但 stub 的 getNumSamples
 *     走旧透传分支(stub 层实现)或 output_copy 返回 0 → 音频线程保留原输入。
 *   - I/O 线程只访问自己的 fd/tx/rx 缓冲; 环与状态在 g_mu 内。
 *
 * 安全: 仅 Unix 文件系统 socket(默认 /data/vendor/audio/vc_rvc.sock),
 *   RX payload 上限 256KB、输入整帧上限 32KB; 畸形 header 直接断开重连。
 */
#include "bridge.h"

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#ifdef HOST_TEST
enum { BR_LOG_INFO = 4, BR_LOG_WARN = 5, BR_LOG_ERROR = 6 };
static void br_log_print(int prio, const char *fmt, ...)
{
    va_list ap;
    fprintf(stderr, "[VoiceChangeRepl/%d] ", prio);
    va_start(ap, fmt);
    vfprintf(stderr, fmt, ap);
    va_end(ap);
    fputc('\n', stderr);
}
#else
#include <android/log.h>
enum { BR_LOG_INFO = ANDROID_LOG_INFO, BR_LOG_WARN = ANDROID_LOG_WARN,
       BR_LOG_ERROR = ANDROID_LOG_ERROR };
static void br_log_print(int prio, const char *fmt, ...)
{
    va_list ap;
    va_start(ap, fmt);
    __android_log_vprint(prio, "VoiceChangeRepl", fmt, ap);
    va_end(ap);
}
#endif

#define BR_LOGI(...) br_log_print(BR_LOG_INFO, __VA_ARGS__)
#define BR_LOGW(...) br_log_print(BR_LOG_WARN, __VA_ARGS__)
#define BR_LOGE(...) br_log_print(BR_LOG_ERROR, __VA_ARGS__)

#define BR_HDR VC_BRIDGE_HEADER_SIZE
#define BR_MAGIC VC_BRIDGE_MAGIC
#define BR_FMT_PCM16 VC_BRIDGE_FORMAT_PCM16

#define BR_IN_CAP (256u * 1024u)
#define BR_OUT_CAP (1024u * 1024u)
#define BR_MAX_SUBMIT_BYTES (32u * 1024u)
#define BR_MAX_RX_PAYLOAD (256u * 1024u)
#define BR_TX_CAP (BR_HDR + BR_MAX_SUBMIT_BYTES)
#define BR_RX_CAP (BR_HDR + BR_MAX_RX_PAYLOAD)

typedef struct {
    uint8_t *buf;
    size_t cap;
    size_t head;
    size_t len;
} Ring;

static uint8_t g_in_buf[BR_IN_CAP];
static uint8_t g_out_buf[BR_OUT_CAP];
static uint8_t g_tx_buf[BR_TX_CAP];
static uint8_t g_rx_buf[BR_RX_CAP];

static Ring g_in = { g_in_buf, BR_IN_CAP, 0, 0 };
static Ring g_out = { g_out_buf, BR_OUT_CAP, 0, 0 };

static pthread_mutex_t g_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_once_t g_once = PTHREAD_ONCE_INIT;

static int g_wake_r = -1;
static int g_wake_w = -1;
static int g_thread_ok = 0;

static char g_sock_path[256] = VC_BRIDGE_DEFAULT_SOCKET;

static int g_active = 0;
static int g_connected = 0;
static uint32_t g_gen = 0;
static uint32_t g_fs = 16000;
static uint32_t g_ch = 1;
static uint32_t g_fmt = BR_FMT_PCM16;

static uint64_t g_connects = 0;
static uint64_t g_disconnects = 0;
static uint64_t g_tx_msgs = 0;
static uint64_t g_tx_bytes = 0;
static uint64_t g_rx_msgs = 0;
static uint64_t g_rx_bytes = 0;
static uint64_t g_drop_no_conn = 0;
static uint64_t g_drop_ringfull = 0;
static uint64_t g_out_overflow = 0;
static uint64_t g_out_frames = 0;
static uint64_t g_out_bytes = 0;
static uint64_t g_resets = 0;

/* ---------- LE header helpers ---------- */

static void wr32le(uint8_t *p, uint32_t v)
{
    p[0] = (uint8_t)(v & 0xffu);
    p[1] = (uint8_t)((v >> 8) & 0xffu);
    p[2] = (uint8_t)((v >> 16) & 0xffu);
    p[3] = (uint8_t)((v >> 24) & 0xffu);
}

static uint32_t rd32le(const uint8_t *p)
{
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) |
           ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

static void make_header(uint8_t *h, uint32_t fs, uint32_t ch, uint32_t fmt,
                        uint32_t bytes, uint32_t gen)
{
    wr32le(h + 0, BR_MAGIC);
    wr32le(h + 4, fs);
    wr32le(h + 8, ch);
    wr32le(h + 12, fmt);
    wr32le(h + 16, bytes);
    wr32le(h + 20, gen);
}

/* ---------- byte ring (caller holds g_mu for shared rings) ---------- */

static size_t ring_free(const Ring *r)
{
    return r->cap - r->len;
}

static void ring_clear(Ring *r)
{
    r->head = 0;
    r->len = 0;
}

/* 调用方保证 n <= ring_free; 返回实际写入字节数(n 或 0) */
static size_t ring_write(Ring *r, const void *src, size_t n)
{
    const uint8_t *p = (const uint8_t *)src;
    size_t tail, first;

    if (n == 0)
        return 0;
    if (n > ring_free(r))
        return 0;
    tail = (r->head + r->len) % r->cap;
    first = r->cap - tail;
    if (first > n)
        first = n;
    memcpy(r->buf + tail, p, first);
    if (n > first)
        memcpy(r->buf, p + first, n - first);
    r->len += n;
    return n;
}

/* 不影响 head/len 地读取 [off, off+n) */
static void ring_peek(const Ring *r, size_t off, void *dst, size_t n)
{
    uint8_t *p = (uint8_t *)dst;
    size_t pos, first;

    if (n == 0)
        return;
    pos = (r->head + off) % r->cap;
    first = r->cap - pos;
    if (first > n)
        first = n;
    memcpy(p, r->buf + pos, first);
    if (n > first)
        memcpy(p + first, r->buf, n - first);
}

static void ring_consume(Ring *r, size_t n)
{
    if (n > r->len)
        n = r->len;
    r->len -= n;
    if (r->len == 0)
        r->head = 0;
    else
        r->head = (r->head + n) % r->cap;
}

/* ---------- logging / wake ---------- */

static void wake_thread(void)
{
    int w = g_wake_w;
    if (w >= 0) {
        char c = 1;
        ssize_t r = write(w, &c, 1);
        (void)r; /* EAGAIN 时说明已有 wake 未消费 */
    }
}

static void drain_wake(void)
{
    char tmp[64];
    int r = g_wake_r;
    if (r < 0)
        return;
    while (read(r, tmp, sizeof(tmp)) > 0) {
        /* drain */
    }
}

static void wait_wake(int timeout_ms)
{
    int r = g_wake_r;
    if (r >= 0) {
        struct pollfd p;
        p.fd = r;
        p.events = POLLIN;
        p.revents = 0;
        if (poll(&p, 1, timeout_ms) > 0 && (p.revents & POLLIN))
            drain_wake();
    } else {
        struct pollfd dummy;
        dummy.fd = -1;
        dummy.events = 0;
        dummy.revents = 0;
        (void)poll(&dummy, 0, timeout_ms);
    }
}

/* ---------- ring state helpers (g_mu) ---------- */

static void enqueue_reset_locked(void)
{
    uint8_t h[BR_HDR];
    make_header(h, g_fs, g_ch, g_fmt, 0, g_gen);
    if (ring_write(&g_in, h, sizeof(h)) == sizeof(h)) {
        g_resets++;
    } else {
        BR_LOGE("bridge: internal reset enqueue failed (in ring full)");
    }
}

static void next_generation_locked(void)
{
    g_gen++;
    if (g_gen == 0)
        g_gen = 1;
}

static void br_disconnect_locked(void)
{
    if (g_connected) {
        g_connected = 0;
        g_disconnects++;
    }
    ring_clear(&g_in);
    ring_clear(&g_out);
}

static void br_disconnect_log(const char *reason)
{
    int was_connected;
    pthread_mutex_lock(&g_mu);
    was_connected = g_connected;
    br_disconnect_locked();
    pthread_mutex_unlock(&g_mu);
    if (was_connected)
        BR_LOGI("bridge disconnected (%s)", reason);
}

/* ---------- socket connect ---------- */

static int set_nonblock(int fd)
{
    int fl = fcntl(fd, F_GETFL, 0);
    if (fl < 0)
        return -1;
    return fcntl(fd, F_SETFL, fl | O_NONBLOCK);
}

static int unix_connect(const char *path, int timeout_ms, int *err_out)
{
    int fd, rc, soerr = 0;
    socklen_t sl = sizeof(soerr);
    struct sockaddr_un sa;

    *err_out = 0;
    if (!path || path[0] == '\0' || strlen(path) >= sizeof(sa.sun_path)) {
        *err_out = EINVAL;
        return -1;
    }
    fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) {
        *err_out = errno;
        return -1;
    }
    (void)fcntl(fd, F_SETFD, FD_CLOEXEC);
    if (set_nonblock(fd) != 0) {
        *err_out = errno;
        close(fd);
        return -1;
    }
    memset(&sa, 0, sizeof(sa));
    sa.sun_family = AF_UNIX;
    memcpy(sa.sun_path, path, strlen(path) + 1);

    rc = connect(fd, (struct sockaddr *)&sa, sizeof(sa));
    if (rc != 0 && errno == EINPROGRESS) {
        struct pollfd p;
        p.fd = fd;
        p.events = POLLOUT;
        p.revents = 0;
        do {
            rc = poll(&p, 1, timeout_ms);
        } while (rc < 0 && errno == EINTR);
        if (rc == 0) {
            *err_out = ETIMEDOUT;
            close(fd);
            return -1;
        }
        if (rc < 0) {
            *err_out = errno;
            close(fd);
            return -1;
        }
        if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &soerr, &sl) != 0)
            soerr = errno;
        if (soerr != 0) {
            *err_out = soerr;
            close(fd);
            return -1;
        }
        rc = 0;
    }
    if (rc != 0) {
        *err_out = errno;
        close(fd);
        return -1;
    }
    return fd;
}

/* ---------- I/O pump helpers (only I/O thread; g_tx_buf/g_rx_buf local) ---------- */

/*
 * 返回 1=有进展(发送/装载/重试已处理), 0=当前无数据或 EAGAIN,
 *     -1=错误(错误码写入 *err_out)。
 * 一次只把一个完整消息装进 g_tx_buf; configure 清空 g_in 不会截断在途消息。
 */
static int pump_send(int fd, size_t *tx_len, size_t *tx_off, int *err_out)
{
    ssize_t n;

    if (*tx_off >= *tx_len) {
        *tx_off = 0;
        *tx_len = 0;
        pthread_mutex_lock(&g_mu);
        if (g_in.len >= BR_HDR) {
            uint8_t hdr[BR_HDR];
            uint32_t magic, bytes;
            size_t total;

            ring_peek(&g_in, 0, hdr, sizeof(hdr));
            magic = rd32le(hdr + 0);
            bytes = rd32le(hdr + 16);
            total = (size_t)BR_HDR + (size_t)bytes;
            if (magic != BR_MAGIC || total > sizeof(g_tx_buf) || total > g_in.len) {
                BR_LOGE("bridge: bad queued header magic=0x%08x bytes=%u ring=%zu; drop input ring",
                        magic, bytes, g_in.len);
                ring_clear(&g_in);
            } else {
                ring_peek(&g_in, 0, g_tx_buf, total);
                ring_consume(&g_in, total);
                *tx_len = total;
                *tx_off = 0;
                if (bytes > 0) {
                    g_tx_msgs++;
                    g_tx_bytes += bytes;
                }
            }
        }
        pthread_mutex_unlock(&g_mu);
    }
    if (*tx_off >= *tx_len)
        return 0;

    for (;;) {
        n = send(fd, g_tx_buf + *tx_off, *tx_len - *tx_off,
                 MSG_NOSIGNAL | MSG_DONTWAIT);
        if (n > 0) {
            *tx_off += (size_t)n;
            return 1;
        }
        if (n < 0 && errno == EINTR)
            continue;
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK))
            return 0;
        *err_out = (n < 0 && errno != 0) ? errno : EPIPE;
        return -1;
    }
}

/*
 * 非阻塞 recv 一次并解析 rx 缓冲中的完整帧; 返回 1=读到了字节, 0=EAGAIN,
 * -1=对端关闭/协议错误/socket 错误。
 */
static int pump_recv(int fd, size_t *rxlen, int *err_out)
{
    ssize_t n;

    if (*rxlen >= BR_RX_CAP) {
        *err_out = EMSGSIZE;
        return -1;
    }
    for (;;) {
        n = recv(fd, g_rx_buf + *rxlen, BR_RX_CAP - *rxlen, MSG_DONTWAIT);
        if (n < 0 && errno == EINTR)
            continue;
        break;
    }
    if (n == 0) {
        *err_out = ECONNRESET;
        return -1;
    }
    if (n < 0) {
        if (errno == EAGAIN || errno == EWOULDBLOCK)
            return 0;
        *err_out = errno;
        return -1;
    }
    *rxlen += (size_t)n;

    while (*rxlen >= BR_HDR) {
        const uint8_t *h = g_rx_buf;
        uint32_t magic = rd32le(h + 0);
        uint32_t fs = rd32le(h + 4);
        uint32_t ch = rd32le(h + 8);
        uint32_t fmt = rd32le(h + 12);
        uint32_t bytes = rd32le(h + 16);
        uint32_t gen = rd32le(h + 20);
        size_t total;

        if (magic != BR_MAGIC) {
            BR_LOGE("bridge: rx bad magic=0x%08x", magic);
            *err_out = EPROTO;
            return -1;
        }
        if (bytes > BR_MAX_RX_PAYLOAD) {
            *err_out = EMSGSIZE;
            return -1;
        }
        total = (size_t)BR_HDR + (size_t)bytes;
        if (*rxlen < total)
            break;
        if (bytes > 0) {
            int accepted = 0;
            pthread_mutex_lock(&g_mu);
            if (g_active && g_connected && gen == g_gen &&
                fs == g_fs && ch == g_ch && fmt == g_fmt) {
                if (ring_free(&g_out) >= bytes) {
                    ring_write(&g_out, h + BR_HDR, bytes);
                    g_rx_msgs++;
                    g_rx_bytes += bytes;
                    accepted = 1;
                } else {
                    g_out_overflow++;
                }
            }
            pthread_mutex_unlock(&g_mu);
            (void)accepted;
        }
        if (total < *rxlen)
            memmove(g_rx_buf, g_rx_buf + total, *rxlen - total);
        *rxlen -= total;
    }
    return 1;
}

/* ---------- I/O thread ---------- */

static void *bridge_thread_main(void *arg)
{
    int fd = -1;
    size_t tx_len = 0, tx_off = 0;
    size_t rxlen = 0;

    (void)arg;
    for (;;) {
        int active;

        pthread_mutex_lock(&g_mu);
        active = g_active;
        pthread_mutex_unlock(&g_mu);

        if (!active) {
            if (fd >= 0) {
                close(fd);
                fd = -1;
                br_disconnect_log("inactive");
                tx_len = tx_off = 0;
                rxlen = 0;
            }
            wait_wake(100);
            continue;
        }

        if (fd < 0) {
            char path[sizeof(g_sock_path)];
            int cerr = 0;
            int ok = 0;
            uint32_t gen_log = 0;
            static int fail_logged = 0;
            static time_t fail_last = 0;

            pthread_mutex_lock(&g_mu);
            memcpy(path, g_sock_path, sizeof(path));
            pthread_mutex_unlock(&g_mu);
            path[sizeof(path) - 1] = '\0';

            fd = unix_connect(path, 50, &cerr);
            if (fd < 0) {
                time_t now = time(NULL);
                if (!fail_logged || now - fail_last >= 30) {
                    BR_LOGW("bridge connect(%s) failed: %s; retrying", path,
                            strerror(cerr));
                    fail_logged = 1;
                    fail_last = now;
                }
                wait_wake(200);
                continue;
            }
            fail_logged = 0;
            tx_len = tx_off = 0;
            rxlen = 0;

            pthread_mutex_lock(&g_mu);
            if (g_active) {
                br_disconnect_locked(); /* 清掉上一条连接残留(计数仅当原连接存在) */
                g_connected = 1;
                g_connects++;
                enqueue_reset_locked();
                gen_log = g_gen;
                ok = 1;
            }
            pthread_mutex_unlock(&g_mu);
            if (!ok) {
                close(fd);
                fd = -1;
                continue;
            }
            BR_LOGI("bridge connected path=%s gen=%u", path, gen_log);
            continue;
        }

        /* pump until idle */
        {
            int io_err = 0;
            int pump_failed = 0;
            for (;;) {
                int s = pump_send(fd, &tx_len, &tx_off, &io_err);
                int r;
                if (s < 0) {
                    pump_failed = 1;
                    break;
                }
                r = pump_recv(fd, &rxlen, &io_err);
                if (r < 0) {
                    pump_failed = 1;
                    break;
                }
                if (s == 0 && r == 0)
                    break;
            }
            if (pump_failed) {
                close(fd);
                fd = -1;
                br_disconnect_log(strerror(io_err ? io_err : EIO));
                tx_len = tx_off = 0;
                rxlen = 0;
                wait_wake(50);
                continue;
            }
        }

        /* wait for socket / wake */
        {
            struct pollfd pfds[2];
            int want_out = (tx_off < tx_len);
            int pr;

            pfds[0].fd = g_wake_r;
            pfds[0].events = POLLIN;
            pfds[0].revents = 0;
            pfds[1].fd = fd;
            pfds[1].events = POLLIN | (want_out ? POLLOUT : 0);
            pfds[1].revents = 0;
            pr = poll(pfds, 2, 100);
            if (pr < 0 && errno != EINTR) {
                int e = errno;
                close(fd);
                fd = -1;
                br_disconnect_log(strerror(e));
                tx_len = tx_off = 0;
                rxlen = 0;
                wait_wake(50);
                continue;
            }
            if (pr > 0) {
                if (pfds[0].revents & POLLIN)
                    drain_wake();
                if (pfds[1].revents & (POLLERR | POLLNVAL)) {
                    close(fd);
                    fd = -1;
                    br_disconnect_log("poll error");
                    tx_len = tx_off = 0;
                    rxlen = 0;
                    wait_wake(50);
                    continue;
                }
                /* POLLHUP / POLLIN / POLLOUT 都交回 pump 处理:
                   POLLHUP 时 pump_recv 会读到 0 → 断开, 有数据则先读完。 */
            }
        }
    }
    return NULL;
}

static void start_thread_once(void)
{
    int p[2];
    pthread_t th;

    if (pipe(p) != 0) {
        BR_LOGE("bridge: pipe() failed: %s", strerror(errno));
        g_thread_ok = 0;
        return;
    }
    (void)fcntl(p[0], F_SETFD, FD_CLOEXEC);
    (void)fcntl(p[1], F_SETFD, FD_CLOEXEC);
    if (set_nonblock(p[0]) != 0 || set_nonblock(p[1]) != 0) {
        BR_LOGE("bridge: set_nonblock(pipe) failed: %s", strerror(errno));
        close(p[0]);
        close(p[1]);
        g_thread_ok = 0;
        return;
    }
    if (pthread_create(&th, NULL, bridge_thread_main, NULL) != 0) {
        BR_LOGE("bridge: pthread_create failed");
        close(p[0]);
        close(p[1]);
        g_thread_ok = 0;
        return;
    }
    g_wake_r = p[0];
    g_wake_w = p[1];
    pthread_detach(th);
    g_thread_ok = 1;
}

static int ensure_thread(void)
{
    pthread_once(&g_once, start_thread_once);
    return g_thread_ok;
}

/* ---------- public API ---------- */

void vc_bridge_set_socket_path(const char *path)
{
    pthread_mutex_lock(&g_mu);
    if (path && path[0]) {
        snprintf(g_sock_path, sizeof(g_sock_path), "%s", path);
    } else {
        g_sock_path[0] = '\0';
    }
    pthread_mutex_unlock(&g_mu);
    wake_thread();
}

int vc_bridge_configure(uint32_t sample_rate, uint32_t channels, uint32_t format)
{
    int changed = 0;

    if (!ensure_thread())
        return -1;
    if (sample_rate == 0 || sample_rate > 384000u || channels < 1u ||
        channels > 8u || format != BR_FMT_PCM16)
        return -1;

    pthread_mutex_lock(&g_mu);
    if (!g_active || sample_rate != g_fs || channels != g_ch || format != g_fmt) {
        g_active = 1;
        next_generation_locked();
        g_fs = sample_rate;
        g_ch = channels;
        g_fmt = format;
        ring_clear(&g_in);
        ring_clear(&g_out);
        enqueue_reset_locked();
        changed = 1;
    }
    pthread_mutex_unlock(&g_mu);
    if (changed)
        wake_thread();
    return 0;
}

void vc_bridge_stop(void)
{
    int was_active;
    pthread_mutex_lock(&g_mu);
    was_active = g_active;
    if (g_active) {
        g_active = 0;
        ring_clear(&g_in);
        ring_clear(&g_out);
    }
    pthread_mutex_unlock(&g_mu);
    if (was_active)
        wake_thread();
}

int vc_bridge_is_active(void)
{
    int v;
    pthread_mutex_lock(&g_mu);
    v = g_active;
    pthread_mutex_unlock(&g_mu);
    return v;
}

int vc_bridge_is_connected(void)
{
    int v;
    pthread_mutex_lock(&g_mu);
    v = g_connected;
    pthread_mutex_unlock(&g_mu);
    return v;
}

int vc_bridge_submit(const void *pcm, uint32_t frames, int bits)
{
    uint32_t frame_bytes, payload, total;
    uint8_t hdr[BR_HDR];
    int queued = 0;

    if (!pcm || frames == 0 || bits != 16)
        return 0;

    pthread_mutex_lock(&g_mu);
    if (!g_active || !g_connected) {
        g_drop_no_conn++;
        pthread_mutex_unlock(&g_mu);
        return 0;
    }
    {
        uint64_t fb64 = (uint64_t)frames * (uint64_t)g_ch * 2u;
        if (fb64 > BR_MAX_SUBMIT_BYTES || fb64 > 0xffffffffu - BR_HDR) {
            pthread_mutex_unlock(&g_mu);
            return 0;
        }
        frame_bytes = (uint32_t)fb64;
    }
    payload = frame_bytes;
    total = BR_HDR + payload;
    if (ring_free(&g_in) < total) {
        g_drop_ringfull++;
        pthread_mutex_unlock(&g_mu);
        return 0;
    }
    make_header(hdr, g_fs, g_ch, g_fmt, payload, g_gen);
    if (ring_write(&g_in, hdr, sizeof(hdr)) != sizeof(hdr) ||
        ring_write(&g_in, pcm, payload) != payload) {
        ring_clear(&g_in);
        pthread_mutex_unlock(&g_mu);
        return 0;
    }
    queued = 1;
    pthread_mutex_unlock(&g_mu);
    if (queued)
        wake_thread();
    return queued;
}

uint32_t vc_bridge_output_frames(void)
{
    uint32_t frames = 0;
    size_t frame_bytes;

    pthread_mutex_lock(&g_mu);
    if (g_active && g_connected) {
        frame_bytes = (size_t)g_ch * 2u;
        if (frame_bytes > 0) {
            size_t avail = g_out.len / frame_bytes;
            if (avail > 0xffffffffu)
                avail = 0xffffffffu;
            frames = (uint32_t)avail;
        }
    }
    pthread_mutex_unlock(&g_mu);
    return frames;
}

uint32_t vc_bridge_output_copy(void *buf, uint32_t frames)
{
    uint64_t need;
    size_t frame_bytes;

    if (!buf || frames == 0)
        return 0;
    pthread_mutex_lock(&g_mu);
    if (!g_active || !g_connected) {
        pthread_mutex_unlock(&g_mu);
        return 0;
    }
    frame_bytes = (size_t)g_ch * 2u;
    need = (uint64_t)frames * (uint64_t)frame_bytes;
    if (need == 0 || need > 0xffffffffu || g_out.len < need) {
        pthread_mutex_unlock(&g_mu);
        return 0;
    }
    ring_peek(&g_out, 0, buf, (size_t)need);
    ring_consume(&g_out, (size_t)need);
    g_out_frames += frames;
    g_out_bytes += need;
    pthread_mutex_unlock(&g_mu);
    return (uint32_t)need;
}

void vc_bridge_log_stats(const char *who)
{
    uint32_t gen, fs, ch;
    int active, connected;
    uint64_t connects, disconnects, tx_msgs, tx_bytes, rx_msgs, rx_bytes;
    uint64_t drop_no_conn, drop_ringfull, out_overflow, out_frames, out_bytes, resets;

    pthread_mutex_lock(&g_mu);
    gen = g_gen;
    fs = g_fs;
    ch = g_ch;
    active = g_active;
    connected = g_connected;
    connects = g_connects;
    disconnects = g_disconnects;
    tx_msgs = g_tx_msgs;
    tx_bytes = g_tx_bytes;
    rx_msgs = g_rx_msgs;
    rx_bytes = g_rx_bytes;
    drop_no_conn = g_drop_no_conn;
    drop_ringfull = g_drop_ringfull;
    out_overflow = g_out_overflow;
    out_frames = g_out_frames;
    out_bytes = g_out_bytes;
    resets = g_resets;
    pthread_mutex_unlock(&g_mu);

    BR_LOGI("bridge stats[%s]: gen=%u cfg=%u/%u/%u active=%d connected=%d "
            "connects=%llu disconnects=%llu resets=%llu tx_msgs=%llu tx_bytes=%llu "
            "rx_msgs=%llu rx_bytes=%llu out_frames=%llu out_bytes=%llu "
            "drop_noconn=%llu drop_ringfull=%llu out_overflow=%llu",
            who ? who : "?", gen, fs, ch, g_fmt, active, connected,
            (unsigned long long)connects,
            (unsigned long long)disconnects,
            (unsigned long long)resets,
            (unsigned long long)tx_msgs,
            (unsigned long long)tx_bytes,
            (unsigned long long)rx_msgs,
            (unsigned long long)rx_bytes,
            (unsigned long long)out_frames,
            (unsigned long long)out_bytes,
            (unsigned long long)drop_no_conn,
            (unsigned long long)drop_ringfull,
            (unsigned long long)out_overflow);
}
