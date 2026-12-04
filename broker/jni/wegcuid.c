/* LD_PRELOAD for app processes: getuid() & co. report the Android uid where the kernel has another: for isolated processes
 * (wegc_set_uid; they run under their app's uid), and in a Flatpak sub-sandbox for every process (WEGC_UID: the portal has
 * no user namespace with a mapping of our choice, as broker/box.sh has outside Flatpak). Only what Process.myUid()/Os.getuid() read, and chown to that uid
 * (ContextImpl.ensurePrivateDirExists: files are the user's, owned by "the app" as far as the app can tell), and the
 * real ids in passed socket credentials. */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdint.h>
#include <stdlib.h>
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
ssize_t sendmsg(int fd, const struct msghdr *m, int flags) {
    for (struct cmsghdr *c = CMSG_FIRSTHDR(m); c != NULL; c = CMSG_NXTHDR((struct msghdr *)m, c)) {
        if (c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_CREDENTIALS) continue;
        struct ucred *u = (struct ucred *)CMSG_DATA(c);
        if (u->uid == (uid_t)wegc_id()) u->uid = (uid_t)syscall(SYS_getuid);
        if (u->gid == (gid_t)wegc_id()) u->gid = (gid_t)syscall(SYS_getgid);
    }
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

/* the network of the process (bindProcessToNetwork; libwegc_netd's setNetworkForProcess tells its interface): as netd's client
 * marks every new socket of the process, a new IPv4/IPv6 socket is bound to that interface (SO_BINDTOIFINDEX) */
#ifndef SO_BINDTOIFINDEX
#define SO_BINDTOIFINDEX 62
#endif
static volatile int32_t net_ifindex;
void wegc_net_process(int32_t ifindex) { net_ifindex = ifindex; }
int socket(int domain, int type, int protocol) {
    static int (*f)(int, int, int);
    if (f == NULL) f = (int (*)(int, int, int))dlsym(RTLD_NEXT, "socket");
    int fd = f(domain, type, protocol);
    int32_t i = net_ifindex;
    if (fd >= 0 && i > 0 && (domain == AF_INET || domain == AF_INET6)) setsockopt(fd, SOL_SOCKET, SO_BINDTOIFINDEX, &i, sizeof i);
    return fd;
}
