/*
 * vc_rvc_relay — 小米变声替身库(root) ↔ RVC App 的新线路中继
 *
 * 路由(与旧 HAL 线路完全独立):
 *   audioserver 替身库(AF_UNIX 客户端) → /data/vendor/audio/vc_rvc.sock
 *   ←→ 本进程(root, Magisk magisk 域 / KernelSU su 域)
 *   ←→ App(TCP 127.0.0.1:24682, RVC App / HookRvcBridge)
 *
 * 会话规则:
 *   - 正常模式先等 App TCP 连接, 再创建/监听 Unix socket 等 stub 连接;
 *     两者都连上后双向原样转发字节流(RVC2 帧由两端解析); 任一端断开就同时
 *     关闭两端并删除 socket, 让 stub 重新连接并发送新的 generation reset 帧,
 *     避免跨会话残帧/半帧污染。
 *   - --echo 调试模式(仅 M0 真机桥接实验): 不建 TCP, 直接把 stub 的字节流
 *     原样回显; 库里无 App 时可验证 stub<->relay 双向路径。
 *   - 所有 log 追加写 --log(default /data/adb/voicechange_hook/relay.log)。
 *
 * 构建: 见 src/build_so.sh (NDK clang, aarch64-linux-android26)。
 */
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#define DEFAULT_SOCKET_PATH "/data/vendor/audio/vc_rvc.sock"
#define DEFAULT_TCP_PORT 24682
#define DEFAULT_LOG_PATH "/data/adb/voicechange_hook/relay.log"

static const char *g_socket_path = DEFAULT_SOCKET_PATH;
static int g_tcp_port = DEFAULT_TCP_PORT;
static const char *g_log_path = DEFAULT_LOG_PATH;

static void log_msg(const char *fmt, ...)
{
    char buf[1024];
    va_list ap;
    FILE *f;

    va_start(ap, fmt);
    vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    f = fopen(g_log_path, "a");
    if (!f)
        return;
    fprintf(f, "%s\n", buf);
    fclose(f);
}

static int write_all(int fd, const void *data, size_t len)
{
    const unsigned char *p = (const unsigned char *)data;
    while (len > 0) {
        ssize_t n = send(fd, p, len, MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR)
                continue;
            return -1;
        }
        if (n == 0)
            return -1;
        p += (size_t)n;
        len -= (size_t)n;
    }
    return 0;
}

static void set_cloexec(int fd)
{
    int fl = fcntl(fd, F_GETFD, 0);
    if (fl >= 0)
        (void)fcntl(fd, F_SETFD, fl | FD_CLOEXEC);
}

static int create_unix_listener(void)
{
    int fd;
    struct sockaddr_un sa;
    size_t plen = strlen(g_socket_path);

    if (plen == 0 || plen >= sizeof(sa.sun_path)) {
        log_msg("unix socket path invalid: %s", g_socket_path);
        return -1;
    }
    unlink(g_socket_path);
    fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) {
        log_msg("unix socket() failed: %s", strerror(errno));
        return -1;
    }
    set_cloexec(fd);
    memset(&sa, 0, sizeof(sa));
    sa.sun_family = AF_UNIX;
    memcpy(sa.sun_path, g_socket_path, plen + 1);
    if (bind(fd, (struct sockaddr *)&sa, sizeof(sa)) != 0) {
        log_msg("unix bind(%s) failed: %s", g_socket_path, strerror(errno));
        close(fd);
        return -1;
    }
    if (chmod(g_socket_path, 0666) != 0)
        log_msg("unix chmod(%s, 0666) failed: %s", g_socket_path, strerror(errno));
    if (listen(fd, 4) != 0) {
        log_msg("unix listen(%s) failed: %s", g_socket_path, strerror(errno));
        close(fd);
        unlink(g_socket_path);
        return -1;
    }
    return fd;
}

static int create_tcp_listener(void)
{
    int fd, one = 1;
    struct sockaddr_in addr;

    fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) {
        log_msg("tcp socket() failed: %s", strerror(errno));
        return -1;
    }
    set_cloexec(fd);
    (void)setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons((uint16_t)g_tcp_port);
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        log_msg("tcp bind(127.0.0.1:%d) failed: %s", g_tcp_port, strerror(errno));
        close(fd);
        return -1;
    }
    if (listen(fd, 4) != 0) {
        log_msg("tcp listen(127.0.0.1:%d) failed: %s", g_tcp_port, strerror(errno));
        close(fd);
        return -1;
    }
    return fd;
}

static void echo_session(int stub_fd)
{
    unsigned char buf[8192];

    for (;;) {
        struct pollfd p;
        int pr;
        ssize_t n;

        p.fd = stub_fd;
        p.events = POLLIN;
        p.revents = 0;
        do {
            pr = poll(&p, 1, 1000);
        } while (pr < 0 && errno == EINTR);
        if (pr < 0)
            break;
        if (pr == 0)
            continue;
        if (p.revents & (POLLERR | POLLNVAL))
            break;
        if (p.revents & (POLLIN | POLLHUP)) {
            n = read(stub_fd, buf, sizeof(buf));
            if (n <= 0)
                break;
            if (write_all(stub_fd, buf, (size_t)n) != 0)
                break;
        }
    }
}

static int run_echo_mode(void)
{
    int un = create_unix_listener();
    if (un < 0)
        return 1;
    log_msg("relay start mode=echo socket=%s", g_socket_path);
    for (;;) {
        int stub;
        do {
            stub = accept(un, NULL, NULL);
        } while (stub < 0 && errno == EINTR);
        if (stub < 0) {
            log_msg("echo accept failed: %s", strerror(errno));
            sleep(1);
            continue;
        }
        set_cloexec(stub);
        log_msg("echo: stub connected");
        echo_session(stub);
        close(stub);
        log_msg("echo: stub disconnected");
    }
}

static void relay_pair(int stub_fd, int app_fd)
{
    unsigned char buf[8192];

    for (;;) {
        struct pollfd fds[2];
        int r;

        fds[0].fd = stub_fd;
        fds[0].events = POLLIN;
        fds[0].revents = 0;
        fds[1].fd = app_fd;
        fds[1].events = POLLIN;
        fds[1].revents = 0;
        r = poll(fds, 2, -1);
        if (r <= 0) {
            if (r < 0 && errno == EINTR)
                continue;
            break;
        }
        if (fds[0].revents & (POLLIN | POLLHUP | POLLERR)) {
            ssize_t n = read(stub_fd, buf, sizeof(buf));
            if (n <= 0)
                break;
            if (write_all(app_fd, buf, (size_t)n) != 0)
                break;
        }
        if (fds[1].revents & (POLLIN | POLLHUP | POLLERR)) {
            ssize_t n = read(app_fd, buf, sizeof(buf));
            if (n <= 0)
                break;
            if (write_all(stub_fd, buf, (size_t)n) != 0)
                break;
        }
    }
}

static int run_normal_mode(void)
{
    int tcp = create_tcp_listener();
    if (tcp < 0)
        return 1;
    log_msg("relay start mode=normal tcp=127.0.0.1:%d socket=%s", g_tcp_port,
            g_socket_path);

    for (;;) {
        int app_fd = -1;
        int un = -1;
        int stub_fd = -1;

        log_msg("waiting app on tcp 127.0.0.1:%d", g_tcp_port);
        do {
            app_fd = accept(tcp, NULL, NULL);
        } while (app_fd < 0 && errno == EINTR);
        if (app_fd < 0) {
            log_msg("accept app failed: %s", strerror(errno));
            sleep(1);
            continue;
        }
        set_cloexec(app_fd);
        log_msg("app connected; opening unix listener");

        un = create_unix_listener();
        if (un < 0) {
            close(app_fd);
            sleep(1);
            continue;
        }
        log_msg("waiting stub on unix %s", g_socket_path);

        for (;;) {
            struct pollfd p;
            int pr;
            char c;
            ssize_t pk;

            p.fd = un;
            p.events = POLLIN;
            p.revents = 0;
            pr = poll(&p, 1, 500);
            if (pr < 0 && errno == EINTR)
                continue;
            if (pr < 0) {
                log_msg("poll unix listener failed: %s", strerror(errno));
                break;
            }
            /* 不消费 App 数据, 只 peek 判断是否已在 stub 到达前断开 */
            pk = recv(app_fd, &c, 1, MSG_PEEK | MSG_DONTWAIT);
            if (pk == 0) {
                log_msg("app closed before stub connected");
                break;
            }
            if (pk < 0 && errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR) {
                log_msg("app error before stub: %s", strerror(errno));
                break;
            }
            if (pr > 0 && (p.revents & POLLIN)) {
                do {
                    stub_fd = accept(un, NULL, NULL);
                } while (stub_fd < 0 && errno == EINTR);
                if (stub_fd >= 0)
                    break;
                log_msg("accept stub failed: %s", strerror(errno));
                if (errno != EINTR) {
                    sleep(1);
                    break;
                }
            }
        }

        if (stub_fd < 0) {
            close(app_fd);
            close(un);
            unlink(g_socket_path);
            log_msg("session aborted (no stub)");
            continue;
        }
        set_cloexec(stub_fd);
        log_msg("stub connected; relaying");
        relay_pair(stub_fd, app_fd);
        log_msg("session ended; closing both ends and removing unix socket");
        close(stub_fd);
        close(app_fd);
        close(un);
        unlink(g_socket_path);
    }
}

int main(int argc, char **argv)
{
    int echo_mode = 0;
    int i;

    signal(SIGPIPE, SIG_IGN);
    for (i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--echo") == 0) {
            echo_mode = 1;
        } else if (strcmp(argv[i], "--socket") == 0 && i + 1 < argc) {
            g_socket_path = argv[++i];
        } else if (strcmp(argv[i], "--port") == 0 && i + 1 < argc) {
            g_tcp_port = atoi(argv[++i]);
            if (g_tcp_port <= 0 || g_tcp_port > 65535)
                g_tcp_port = DEFAULT_TCP_PORT;
        } else if (strcmp(argv[i], "--log") == 0 && i + 1 < argc) {
            g_log_path = argv[++i];
        } else {
            log_msg("unknown arg: %s", argv[i]);
        }
    }
    if (echo_mode)
        return run_echo_mode();
    return run_normal_mode();
}
