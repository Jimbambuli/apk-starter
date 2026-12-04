/* LD_PRELOAD for app processes: getuid() & co. report the Android uid where the kernel has another: for isolated processes
 * (wegc_set_uid; they run under their app's uid), and in a Flatpak sub-sandbox for every process (WEGC_UID: the portal has
 * no user namespace with a mapping of our choice, as broker/box.sh has outside Flatpak). Only what Process.myUid()/Os.getuid() read, and chown to that uid
 * (ContextImpl.ensurePrivateDirExists: files are the user's, owned by "the app" as far as the app can tell), and the
 * real ids in passed socket credentials. */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <pthread.h>
#include <stdint.h>
#include <netinet/in.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <unistd.h>

static int32_t cached = -1;
void wegc_set_uid(uint32_t u) { cached = (int32_t)u; }   /* an isolated process forked from the zygote */
static uint32_t wegc_id(void) {
    if (cached < 0) {
        const char *s = getenv("WEGC_UID");
        cached = s != NULL ? (int32_t)strtoul(s, NULL, 10) : 0;
    }
    return (uint32_t)cached;
}

uid_t getuid(void) { return (uid_t)wegc_id(); }
uid_t geteuid(void) { return (uid_t)wegc_id(); }
gid_t getgid(void) { return (gid_t)wegc_id(); }
gid_t getegid(void) { return (gid_t)wegc_id(); }

/* a chown to the app's own uid (or -1), with any group (Android's cache/ext gids of the app), changes nothing here:
 * there are no such groups; anything else goes to the real call */
static int32_t own(uid_t u, gid_t g) {
    (void)g;
    return u == (uid_t)-1 || u == (uid_t)wegc_id();
}
int chown(const char *p, uid_t u, gid_t g) {
    if (own(u, g)) return 0;
    int (*f)(const char *, uid_t, gid_t) = (int (*)(const char *, uid_t, gid_t))dlsym(RTLD_NEXT, "chown");
    return f(p, u, g);
}
int lchown(const char *p, uid_t u, gid_t g) {
    if (own(u, g)) return 0;
    int (*f)(const char *, uid_t, gid_t) = (int (*)(const char *, uid_t, gid_t))dlsym(RTLD_NEXT, "lchown");
    return f(p, u, g);
}
int fchown(int fd, uid_t u, gid_t g) {
    if (own(u, g)) return 0;
    int (*f)(int, uid_t, gid_t) = (int (*)(int, uid_t, gid_t))dlsym(RTLD_NEXT, "fchown");
    return f(fd, u, g);
}

/* credentials passed over Unix sockets (SCM_CREDENTIALS, e.g. libpulse) are checked by the kernel against the real
 * ids: the app's uid in them becomes the real one again */
static void net_apply(int fd, const struct sockaddr *a, socklen_t n);
ssize_t sendmsg(int fd, const struct msghdr *m, int flags) {
    for (struct cmsghdr *c = CMSG_FIRSTHDR(m); c != NULL; c = CMSG_NXTHDR((struct msghdr *)m, c)) {
        if (c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_CREDENTIALS) continue;
        struct ucred *u = (struct ucred *)CMSG_DATA(c);
        if (u->uid == (uid_t)wegc_id()) u->uid = (uid_t)syscall(SYS_getuid);
        if (u->gid == (gid_t)wegc_id()) u->gid = (gid_t)syscall(SYS_getgid);
    }
    net_apply(fd, (const struct sockaddr *)m->msg_name, m->msg_namelen);   /* below: a socket of a network */
    ssize_t (*f)(int, const struct msghdr *, int) = (ssize_t (*)(int, const struct msghdr *, int))dlsym(RTLD_NEXT, "sendmsg");
    return f(fd, m, flags);
}

/* ... and the other way round: a peer with the real uid is the app (LocalSocket.getPeerCredentials in a Flatpak) */
int getsockopt(int fd, int level, int opt, void *v, socklen_t *n) {
    int (*f)(int, int, int, void *, socklen_t *) = (int (*)(int, int, int, void *, socklen_t *))dlsym(RTLD_NEXT, "getsockopt");
    int r = f(fd, level, opt, v, n);
    if (r == 0 && level == SOL_SOCKET && opt == SO_PEERCRED && *n >= sizeof(struct ucred)) {
        struct ucred *u = v;
        if (u->uid == (uid_t)syscall(SYS_getuid)) u->uid = (uid_t)wegc_id();
        if (u->gid == (gid_t)syscall(SYS_getgid)) u->gid = (gid_t)wegc_id();
    }
    return r;
}

/* the network of a socket, as netd's client marks it (fwmark): chosen for the process (bindProcessToNetwork; libwegc_netd's
 * setNetworkForProcess tells its interface) or for one socket (setNetworkForSocket: wegc_net_socket). Linux has no fwmark
 * routing without CAP_NET_ADMIN; the socket is bound to the network's interface (SO_BINDTOIFINDEX, allowed once without
 * CAP_NET_RAW) when it connects or sends to an address. Not for an address of this machine (loopback, its own addresses):
 * on Android those go through the local table before any network's rules, so a socket of a network reaches them; bound to
 * an interface, it would not. A socket's own choice is kept by its cookie (SO_COOKIE: the socket, whichever descriptor of
 * it is used; Network.bindSocket marks a dup) until it connects or sends; with the table full it is bound at once. */
#ifndef SO_BINDTOIFINDEX
#define SO_BINDTOIFINDEX 62
#endif
#define NET_SOCKS 256
static volatile int32_t net_ifindex;
static pthread_mutex_t net_lock = PTHREAD_MUTEX_INITIALIZER;
static struct { uint64_t cookie; int32_t ifindex; } net_sock[NET_SOCKS];
static int32_t net_socks;   /* entries in use */
void wegc_net_process(int32_t ifindex) { net_ifindex = ifindex; }
static uint64_t cookie(int fd) { uint64_t c = 0; socklen_t l = sizeof c; return getsockopt(fd, SOL_SOCKET, SO_COOKIE, &c, &l) == 0 ? c : 0; }
/* the slot of a socket's choice, or of a free one (c 0); -1 none */
static int32_t net_slot(uint64_t c) {
    for (int32_t i = 0; i < NET_SOCKS; i++) if (net_sock[i].cookie == c) return i;
    return -1;
}
/* 0 recorded, -1 not (bind at once) */
int32_t wegc_net_socket(int fd, int32_t ifindex) {
    uint64_t c = cookie(fd);
    if (c == 0) return -1;
    pthread_mutex_lock(&net_lock);
    int32_t s = net_slot(c);
    if (s < 0 && (s = net_slot(0)) >= 0) { net_sock[s].cookie = c; net_socks++; }
    if (s >= 0) net_sock[s].ifindex = ifindex;
    pthread_mutex_unlock(&net_lock);
    return s >= 0 ? 0 : -1;
}
/* an address of this machine: one a socket can bind to */
static int32_t local_addr(const struct sockaddr *a, socklen_t n) {
    struct sockaddr_storage s;
    if (n > sizeof s) return 0;
    memcpy(&s, a, n);
    if (s.ss_family == AF_INET) ((struct sockaddr_in *)&s)->sin_port = 0; else ((struct sockaddr_in6 *)&s)->sin6_port = 0;
    int t = (int)syscall(SYS_socket, s.ss_family, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (t < 0) return 0;
    int32_t r = bind(t, (struct sockaddr *)&s, n) == 0;
    close(t);
    return r;
}
static void net_apply(int fd, const struct sockaddr *a, socklen_t n) {
    if (a == NULL || (a->sa_family != AF_INET && a->sa_family != AF_INET6)) return;
    int32_t i = net_ifindex, s = -1, cur = 0;
    uint64_t c = __atomic_load_n(&net_socks, __ATOMIC_RELAXED) > 0 ? cookie(fd) : 0;
    if (c != 0) {
        pthread_mutex_lock(&net_lock);
        if ((s = net_slot(c)) >= 0) i = net_sock[s].ifindex;
        pthread_mutex_unlock(&net_lock);
    }
    socklen_t l = sizeof cur;
    if (i <= 0 || getsockopt(fd, SOL_SOCKET, SO_BINDTOIFINDEX, &cur, &l) != 0 || cur != 0 || local_addr(a, n)) return;
    if (setsockopt(fd, SOL_SOCKET, SO_BINDTOIFINDEX, &i, sizeof i) != 0 || s < 0) return;
    pthread_mutex_lock(&net_lock);   /* bound: its choice is done */
    if (net_sock[s].cookie == c) { net_sock[s].cookie = 0; net_socks--; }
    pthread_mutex_unlock(&net_lock);
}
int connect(int fd, const struct sockaddr *a, socklen_t n) {
    static int (*f)(int, const struct sockaddr *, socklen_t);
    if (f == NULL) f = (int (*)(int, const struct sockaddr *, socklen_t))dlsym(RTLD_NEXT, "connect");
    net_apply(fd, a, n);
    return f(fd, a, n);
}
ssize_t sendto(int fd, const void *b, size_t len, int flags, const struct sockaddr *a, socklen_t n) {
    static ssize_t (*f)(int, const void *, size_t, int, const struct sockaddr *, socklen_t);
    if (f == NULL) f = (ssize_t (*)(int, const void *, size_t, int, const struct sockaddr *, socklen_t))dlsym(RTLD_NEXT, "sendto");
    net_apply(fd, a, n);
    return f(fd, b, len, flags, a, n);
}
