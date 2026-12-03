/* The app's side of vaenc.h: starts wegc-vaenc (beside this library), speaks to it and ends it. */
#define _GNU_SOURCE
#include "vaenc.h"
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <spawn.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

#define VLOG(...) do { fprintf(stderr, "wegc-media: " __VA_ARGS__); fputc('\n', stderr); } while (0)
#define HELPERS 8   /* at the same time in a process */

struct vaenc { int32_t sock, pidfd, dead; pid_t pid; uint8_t *map; vaenc_config c; vaenc_sink sink; void *u; };
static atomic_int open_count, broken;   /* broken: a helper died in its work, encoding is software from now on */
extern char **environ;

static int32_t start(vaenc *v, int32_t sock) {
    Dl_info me;
    char path[512];
    if (!dladdr((void *)vaenc_open, &me) || !me.dli_fname) return -1;
    const char *slash = strrchr(me.dli_fname, '/');
    snprintf(path, sizeof path, "%.*swegc-vaenc", slash ? (int)(slash - me.dli_fname + 1) : 0, me.dli_fname);
    int32_t n = 0;
    while (environ[n]) n++;
    char **env = calloc((size_t)n + 2, sizeof *env);
    if (!env) return -1;
    int32_t k = 0;
    for (int32_t i = 0; i < n; i++)   /* the app's libraries are not its */
        if (strncmp(environ[i], "LD_", 3) != 0) env[k++] = environ[i];
    env[k] = "MESA_SHADER_CACHE_DISABLE=true";   /* it writes no files */
    posix_spawn_file_actions_t fa; posix_spawnattr_t at; sigset_t none, all;
    sigemptyset(&none); sigfillset(&all);
    posix_spawn_file_actions_init(&fa); posix_spawnattr_init(&at);
    posix_spawn_file_actions_adddup2(&fa, sock, 3);
    posix_spawn_file_actions_addopen(&fa, 0, "/dev/null", O_RDONLY, 0);
    posix_spawn_file_actions_adddup2(&fa, 2, 1);
    posix_spawn_file_actions_addclosefrom_np(&fa, 4);
    posix_spawnattr_setflags(&at, POSIX_SPAWN_SETSIGMASK | POSIX_SPAWN_SETSIGDEF);
    posix_spawnattr_setsigmask(&at, &none); posix_spawnattr_setsigdefault(&at, &all);
    int32_t r = posix_spawn(&v->pid, path, &fa, &at, (char *[]){"wegc-vaenc", NULL}, env);
    posix_spawn_file_actions_destroy(&fa); posix_spawnattr_destroy(&at);
    free(env);
    if (r != 0) { VLOG("%s: %s", path, strerror(r)); v->pid = 0; return -1; }
    v->pidfd = (int32_t)syscall(SYS_pidfd_open, v->pid, 0);
    return 0;
}

static int32_t lost(vaenc *v, const char *why) {
    kill(v->pid, SIGKILL);   /* reaped here: after the codec's error, MediaCodec closes it only when it is destroyed, later */
    while (waitpid(v->pid, NULL, 0) < 0 && errno == EINTR) { }
    if (v->pidfd >= 0) close(v->pidfd);
    v->pid = 0; v->pidfd = -1;
    VLOG("the VA-API encoder's process %s; software encoders from now on", why);
    v->dead = 1; atomic_store(&broken, 1);
    return -1;
}

static int32_t request(vaenc *v, const vaenc_msg *m, int32_t fd) {
    if (v->dead) return -1;
    struct iovec io = {(void *)m, sizeof *m};
    union { char b[CMSG_SPACE(sizeof(int))]; struct cmsghdr align; } cb = {0};
    struct msghdr h = {.msg_iov = &io, .msg_iovlen = 1};
    if (fd >= 0) {
        h.msg_control = cb.b; h.msg_controllen = sizeof cb.b;
        struct cmsghdr *cm = CMSG_FIRSTHDR(&h);
        cm->cmsg_level = SOL_SOCKET; cm->cmsg_type = SCM_RIGHTS; cm->cmsg_len = CMSG_LEN(sizeof(int));
        memcpy(CMSG_DATA(cm), &fd, sizeof fd);
    }
    ssize_t n;
    while ((n = sendmsg(v->sock, &h, MSG_NOSIGNAL)) < 0 && errno == EINTR) { }
    if (n != (ssize_t)sizeof *m) return lost(v, "is gone");
    const uint32_t lo = vaenc_out(&v->c), hi = vaenc_size(&v->c);
    for (;;) {
        struct pollfd p = {v->sock, POLLIN, 0};
        int32_t r;
        while ((r = poll(&p, 1, 10000)) < 0 && errno == EINTR) { }
        if (r <= 0) return lost(v, "does not answer");
        vaenc_msg a;
        while ((n = recv(v->sock, &a, sizeof a, 0)) < 0 && errno == EINTR) { }
        if (n <= 0) return lost(v, "ended");
        if (n != (ssize_t)sizeof a) return lost(v, "sent nonsense");
        if (a.type == VAENC_DONE) return a.status == 0 ? 0 : -1;
        if (a.type != VAENC_PACKET || a.offset < lo || a.offset > hi || a.size == 0 || a.size > hi - a.offset) return lost(v, "sent nonsense");
        uint8_t *d = malloc(a.size);   /* the helper could change what it wrote */
        if (!d) return lost(v, "sent more than there is memory");
        memcpy(d, v->map + a.offset, a.size);
        v->sink(v->u, d, (int32_t)a.size, a.tag, (int32_t)a.flags);
        free(d);
    }
}

vaenc *vaenc_open(const vaenc_config *c, vaenc_sink sink, void *u) {
    if (c->width < 1 || c->height < 1 || c->width > VAENC_MAX || c->height > VAENC_MAX || atomic_load(&broken)) return NULL;
    vaenc *v = calloc(1, sizeof *v);
    if (!v) return NULL;
    *v = (vaenc){.sock = -1, .pidfd = -1, .c = *c, .sink = sink, .u = u, .map = MAP_FAILED};
    int32_t sv[2] = {-1, -1}, ok = 0, mem = -1;
    if (atomic_fetch_add(&open_count, 1) < HELPERS && (mem = memfd_create("wegc-vaenc", MFD_CLOEXEC | MFD_ALLOW_SEALING)) >= 0
        && ftruncate(mem, vaenc_size(c)) == 0 && fcntl(mem, F_ADD_SEALS, F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_SEAL) == 0
        && (v->map = mmap(NULL, vaenc_size(c), PROT_READ | PROT_WRITE, MAP_SHARED, mem, 0)) != MAP_FAILED
        && socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, sv) == 0 && start(v, sv[1]) == 0) {
        v->sock = sv[0]; sv[0] = -1;
        close(sv[1]); sv[1] = -1;   /* now its end is seen */
        const vaenc_msg m = {.type = VAENC_OPEN, .c = *c};
        ok = request(v, &m, mem) == 0;
    }
    for (int32_t i = 0; i < 2; i++) if (sv[i] >= 0) close(sv[i]);
    if (mem >= 0) close(mem);
    if (ok) return v;
    vaenc_close(v);
    return NULL;
}
uint8_t *vaenc_picture(vaenc *v) { return v->map; }
int32_t vaenc_frame(vaenc *v, int64_t tag, int64_t time_us, int32_t key) {
    const vaenc_msg m = {.type = VAENC_FRAME, .flags = key ? VAENC_KEY : 0, .tag = tag, .time_us = time_us};
    return request(v, &m, -1);
}
int32_t vaenc_drain(vaenc *v) { const vaenc_msg m = {.type = VAENC_DRAIN}; return request(v, &m, -1); }
int32_t vaenc_flush(vaenc *v) { const vaenc_msg m = {.type = VAENC_FLUSH}; return request(v, &m, -1); }
int32_t vaenc_bitrate(vaenc *v, int32_t bitrate) { const vaenc_msg m = {.type = VAENC_BITRATE, .c.bitrate = bitrate}; return request(v, &m, -1); }
void vaenc_close(vaenc *v) {
    if (!v) return;
    if (v->sock >= 0) { shutdown(v->sock, SHUT_RDWR); close(v->sock); }
    if (v->pid > 0) {
        struct pollfd p = {v->pidfd, POLLIN, 0};
        if (v->pidfd < 0 || poll(&p, 1, 2000) <= 0) kill(v->pid, SIGKILL);   /* its pid is kept until the wait */
        while (waitpid(v->pid, NULL, 0) < 0 && errno == EINTR) { }
        if (v->pidfd >= 0) close(v->pidfd);
    }
    if (v->map != MAP_FAILED) munmap(v->map, vaenc_size(&v->c));
    atomic_fetch_sub(&open_count, 1);
    free(v);
}
