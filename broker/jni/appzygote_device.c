// LD_PRELOAD of AOSP's zygote of an app and of the app's processes forked from it (bionic, device ART; box.sh appzygote,
// AHL draft 7.2 §3, §4: one unchanged AOSP zygote per app in the app's sandbox). The sandbox has no capabilities and maps
// only the app's uid; AOSP's zygote runs as root on a device and specializes a child with calls such a sandbox refuses
// (com_android_internal_os_Zygote.cpp: UnmountStorageOnInit, SpecializeCommon). Each refused call below is a change the
// sandbox already made or one without an object here, so it reports success without effect (NAMED DEVIATION, as
// libahl_d_prio for the broker):
//   unshare(CLONE_NEWNS)            the sandbox is a mount namespace of the app already
//   mount("/", MS_REC|MS_SLAVE)     propagation of that namespace (the sandbox's choice)
//   prctl(PR_CAPBSET_DROP, cap)     a capability not in the bounding set (nothing to drop), or with no_new_privs set
//   setgroups                       no supplementary groups exist for an app here
//   setresuid/setresgid             to another uid than the sandbox's only one: the app's uid stays (one app per sandbox)
//   setpriority                     a refused niceness (RLIMIT_NICE 0) keeps the current one
//   capset                          capabilities the sandbox has none of (SetInheritable: CAP_SYS_NICE for the gid
//                                   virtualmachine, com.android.shell; AOSP masks the others itself, CalculateCapabilities)
//   chown/lchown/fchown             files stay the sandbox's uid's (app_process: /data/dalvik-cache to root)
// and one view (NAMED DEVIATION): the credentials of a peer outside the sandbox's pid namespace (SO_PEERCRED pid 0) are
// the system's (uid 1000). The sandbox's user namespace maps one uid, so the kernel reports every peer of the user as the
// app's uid; this is the inverse of that mapping for the peers the sandbox itself keeps apart: outside its pid namespace
// only the broker's side reaches the zygote's socket (ahl.SystemZygote; no other app's sandbox has the socket's
// directory). Who may connect and which uids it may ask for stays AOSP's decision, unchanged (ZygoteConnection, Zygote
// applyUidSecurityPolicy, ZygoteCommandBuffer.cpp use the credentials at several places); the app's own processes keep
// theirs and are refused, as on a device. The view is here, at the system call, and not a patch there: the kernel's
// answer is what differs from a device, and a patch would carry the sandbox's layout into the zygote's checks.
// An isolated process (a uid of the isolated ranges, Process.isIsolated: the WebView's renderers, forked for the WebView
// zygote, ahl.SystemZygote) runs under its app's uid as well. What a device gives it by uid and SELinux (isolated_app),
// it gets here at the same point, its setresuid: getuid() and geteuid() report the isolated uid (Process.myUid()); its
// service manager is its own broker socket /dev/socket/isolated/UID (box.sh appzygote; connect() to
// /dev/socket/rpc_servicemanager goes there: the broker knows the caller by the socket); and Landlock (jni/seal.h) leaves it
// the device's read-only partitions, its app's code and no other UNIX socket than that one and logd's, no TCP/UDP, no abstract socket or
// signal outside. Without the kernel's confinement of UNIX sockets (Landlock ABI 9) it could reach its app's broker
// socket, so it does not run there (it ends before any of its code).
// The sandbox of the system's packages (AHL_UIDS, box.sh appzygote with AHL_APP_SHARED: one zygote for all of them, as on a
// device) holds processes of several uids under the sandbox's one. As for an isolated process, the refused setresuid and
// setresgid are where a process gets what its uid gives it on a device: getuid()/geteuid() and getgid()/getegid() report
// them, and its service manager is the broker socket of its uid, /dev/socket/uid/UID. It cannot name another uid's:
// the broker serves a socket only to a process forked for its uid (aosp/vendor/ahl/rpc: checked sandbox). To the zygote a peer inside the
// sandbox is nobody (uid 9999), not the sandbox's uid (the system's): ZygoteConnection refuses it, as on a device.
// The zygote's init sockets (init.zygote64.rc: socket zygote, socket usap_pool_primary): made here, at their fixed paths
// (the zygote's descriptor check before each fork knows /dev/socket/ only), when AHL_ZYGOTE_SOCKETS is set; init passes
// them as ANDROID_SOCKET_<name> as well. Every first use of a deviation is logged once per process (tag ahl-appzygote).
// The Android version the app sees (the starter's setting "sdk", ahl.AppConfig), when the broker names one: AHL_SDK and
// AHL_RELEASE give ro.build.version.sdk, and ro.build.version.release and release_or_codename, to every reader in the
// zygote and its children (Build.VERSION, preloaded in the zygote: before its <clinit>); the property area stays the world's.
// Inside a Flatpak (box.sh appzygote in a portal sub-sandbox, AHL draft 7.2 §18) two more views, set by the sandbox:
//   AHL_UID     the portal maps no uid, every process has the user's: getuid()/geteuid()/getgid()/getegid() report the app's
//               uid, and a peer inside the sandbox (SO_PEERCRED pid != 0) has the app's credentials, so that
//               ZygoteConnection refuses the app's own processes as on a device (the user's uid may be 1000, the system's)
//   AHL_WORLD   the device world's real directory (/app/ahl/device): its paths are symlinks there, so readlink() of a
//               descriptor under /proc/self/fd/ gives the path below it as on a device (/system/..., /apex/...); the
//               zygote's descriptor check before each fork (fd_utils.cpp) knows only those
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <linux/capability.h>
#include <sched.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mount.h>
#include <sys/system_properties.h>
#include <sys/prctl.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <unistd.h>

#include "seal.h"

static uint32_t told;   // one bit per deviation already reported

// The functions this library stands in front of, resolved once while the process has one thread (its constructor, or an
// earlier library's constructor calling one of them), never later at a call: dlsym takes the linker's lock, and some of
// them are called with other locks held. Scudo names its mappings with prctl(PR_SET_VMA) under a size class' lock; a dlopen
// on another thread holds the linker's lock and allocates in a library's constructor. A dlsym in prctl deadlocked both (an
// app's RenderThread and every thread that allocated after it, before the app's first frame).
static struct {
    ssize_t (*readlink)(const char*, char*, size_t);
    int (*connect)(int, const struct sockaddr*, socklen_t);
    int (*unshare)(int);
    int (*mount)(const char*, const char*, const char*, unsigned long, const void*);
    int (*prctl)(int, ...);
    int (*chown)(const char*, uid_t, gid_t);
    int (*lchown)(const char*, uid_t, gid_t);
    int (*fchown)(int, uid_t, gid_t);
    int (*setpriority)(int, id_t, int);
    int (*getsockopt)(int, int, int, void*, socklen_t*);
    const prop_info* (*property_find)(const char*);
    void (*property_read_callback)(const prop_info*, void (*)(void*, const char*, const char*, uint32_t), void*);
    int (*property_get)(const char*, char*);
    int (*log_print)(int, const char*, const char*, ...);   // liblog's, when the program has it
} next;

static int32_t resolved;

static void resolve_next(void) {
    next.readlink = (ssize_t (*)(const char*, char*, size_t))dlsym(RTLD_NEXT, "readlink");
    next.connect = (int (*)(int, const struct sockaddr*, socklen_t))dlsym(RTLD_NEXT, "connect");
    next.unshare = (int (*)(int))dlsym(RTLD_NEXT, "unshare");
    next.mount = (int (*)(const char*, const char*, const char*, unsigned long, const void*))dlsym(RTLD_NEXT, "mount");
    next.prctl = (int (*)(int, ...))dlsym(RTLD_NEXT, "prctl");
    next.chown = (int (*)(const char*, uid_t, gid_t))dlsym(RTLD_NEXT, "chown");
    next.lchown = (int (*)(const char*, uid_t, gid_t))dlsym(RTLD_NEXT, "lchown");
    next.fchown = (int (*)(int, uid_t, gid_t))dlsym(RTLD_NEXT, "fchown");
    next.setpriority = (int (*)(int, id_t, int))dlsym(RTLD_NEXT, "setpriority");
    next.getsockopt = (int (*)(int, int, int, void*, socklen_t*))dlsym(RTLD_NEXT, "getsockopt");
    next.property_find = (const prop_info* (*)(const char*))dlsym(RTLD_NEXT, "__system_property_find");
    next.property_read_callback = (void (*)(const prop_info*, void (*)(void*, const char*, const char*, uint32_t), void*))
                                  dlsym(RTLD_NEXT, "__system_property_read_callback");
    next.property_get = (int (*)(const char*, char*))dlsym(RTLD_NEXT, "__system_property_get");
    next.log_print = (int (*)(int, const char*, const char*, ...))dlsym(RTLD_DEFAULT, "__android_log_print");
    __atomic_store_n(&resolved, 1, __ATOMIC_RELEASE);
}
#define NEXT(f) (__atomic_load_n(&resolved, __ATOMIC_ACQUIRE) != 0 ? next.f : (resolve_next(), next.f))

static void tell(uint32_t bit, const char* what) {
    if ((__atomic_fetch_or(&told, 1u << bit, __ATOMIC_RELAXED) & (1u << bit)) != 0) return;
    if (NEXT(log_print) != NULL) next.log_print(5 /* ANDROID_LOG_WARN */, "ahl-appzygote", "pid %d: %s", getpid(), what);
}

static int32_t refused(int32_t rc) { return rc != 0 && (errno == EPERM || errno == EINVAL); }

static int32_t isolated = -1;   // the isolated uid of this process, or -1
static int32_t app_uid = -1;    // AHL_UID (Flatpak), or -1
static int32_t shared;          // AHL_UIDS: the sandbox of the system's packages
static int32_t own_uid = -1;    // there: the uid this process was specialized to, or -1 (the zygote)
static int32_t own_gid = -1;
static char world[256];         // AHL_WORLD (Flatpak), or empty
static size_t world_len;

static int32_t is_isolated(uid_t u) { return u % 100000 >= 90000 && u % 100000 <= 99999; }   // AID_ISOLATED_START..END (app zygotes' and others)

// an isolated process: the uid it reports, its broker socket, Landlock (above); single-threaded (the zygote's child)
static void isolate(uid_t u) {
    char sock[64];
    snprintf(sock, sizeof(sock), "/dev/socket/isolated/%u", (uint32_t)u);
    // /data/app: the code of its app, the only one the sandbox shows (box.sh appzygote), as SELinux lets every app domain
    // read and run apk_data_file (app.te); last in the list, left out where the sandbox has none. /metadata/aconfig/maps and boot: the flag
    // storage, which every domain reads (domain.te: r_dir_file(domain, aconfig_storage_metadata_file); box.sh)
    const char* ro[] = {"/system", "/vendor", "/product", "/apex", "/linkerconfig", "/dev/__properties__", "/proc",
                        "/sys/devices/system/cpu", "/data/resource-cache", "/metadata/aconfig/maps", "/metadata/aconfig/boot", "/data/app"};
    const char* sockets[] = {sock, "/dev/socket/logdw"};
    size_t n = sizeof(ro) / sizeof(ro[0]) - (access("/data/app", F_OK) == 0 ? 0 : 1);
    if (seal_landlock_abi() < 9 || seal_landlock(ro, n, NULL, sockets, 2) != 0) {
        fprintf(stderr, "ahl-appzygote: isolated uid %u: no Landlock confinement of UNIX sockets (ABI %ld < 9) or it failed: ends\n",
                (uint32_t)u, seal_landlock_abi());
        _exit(127);
    }
    isolated = (int32_t)u;
    char m[96];
    snprintf(m, sizeof(m), "isolated uid %u: its own broker socket, under Landlock ABI %ld", (uint32_t)u, seal_landlock_abi());
    tell(10, m);
}

static void own_uid_is(uid_t r) {   // the shared sandbox: the uid this process was specialized to, also for a program it runs (its environment)
    char v[16];
    snprintf(v, sizeof(v), "%u", (uint32_t)r);
    setenv("AHL_OWN_UID", v, 1);
    own_uid = (int32_t)r;
}

int setresuid(uid_t r, uid_t e, uid_t s) {
    int32_t rc = (int32_t)syscall(SYS_setresuid, r, e, s);   // bionic: a plain system call as well
    // the shared sandbox runs as the system's uid: a process specialized to it (an app of android.uid.system: Settings,
    // KeyChain) gets it granted, and needs the broker socket of its uid all the same (its service manager)
    if (rc == 0 && shared && own_uid < 0 && !is_isolated(r)) own_uid_is(r);
    if (!refused(rc)) return rc;
    if (is_isolated(r)) isolate(r);
    else if (shared) {
        own_uid_is(r);
        tell(0, "setresuid refused by the sandbox, the uid reported and its broker socket used");
    }
    else tell(0, "setresuid refused by the sandbox, the app's uid kept");
    errno = 0;
    return 0;
}
uid_t getuid(void) { return isolated >= 0 ? (uid_t)isolated : own_uid >= 0 ? (uid_t)own_uid : app_uid >= 0 ? (uid_t)app_uid : (uid_t)syscall(SYS_getuid); }
uid_t geteuid(void) { return isolated >= 0 ? (uid_t)isolated : own_uid >= 0 ? (uid_t)own_uid : app_uid >= 0 ? (uid_t)app_uid : (uid_t)syscall(SYS_geteuid); }
gid_t getgid(void) { return own_gid >= 0 ? (gid_t)own_gid : app_uid >= 0 ? (gid_t)app_uid : (gid_t)syscall(SYS_getgid); }
gid_t getegid(void) { return own_gid >= 0 ? (gid_t)own_gid : app_uid >= 0 ? (gid_t)app_uid : (gid_t)syscall(SYS_getegid); }

ssize_t readlink(const char* p, char* buf, size_t n) {
    ssize_t r = NEXT(readlink)(p, buf, n);
    if (r <= 0 || world_len == 0 || strncmp(p, "/proc/self/fd/", 14) != 0 || (size_t)r <= world_len ||
        strncmp(buf, world, world_len) != 0 || buf[world_len] != '/') return r;
    memmove(buf, buf + world_len, (size_t)r - world_len);
    tell(11, "readlink of a descriptor in the device world gives its device path");
    return r - (ssize_t)world_len;
}

int connect(int fd, const struct sockaddr* a, socklen_t len) {
    int (*f)(int, const struct sockaddr*, socklen_t) = NEXT(connect);
    const struct sockaddr_un* u = (const struct sockaddr_un*)a;
    if ((isolated < 0 && own_uid < 0) || a == NULL || a->sa_family != AF_UNIX || strcmp(u->sun_path, "/dev/socket/rpc_servicemanager") != 0) return f(fd, a, len);
    struct sockaddr_un own = {.sun_family = AF_UNIX};
    if (isolated >= 0) snprintf(own.sun_path, sizeof(own.sun_path), "/dev/socket/isolated/%u", (uint32_t)isolated);
    else snprintf(own.sun_path, sizeof(own.sun_path), "/dev/socket/uid/%u", (uint32_t)own_uid);
    return f(fd, (const struct sockaddr*)&own, sizeof(own));
}
int setresgid(gid_t r, gid_t e, gid_t s) {
    int32_t rc = (int32_t)syscall(SYS_setresgid, r, e, s);
    if (rc == 0 && shared && own_gid < 0) own_gid = (int32_t)r;   // granted: the system's gid (setresuid)
    if (!refused(rc)) return rc;
    if (shared) own_gid = (int32_t)r;
    tell(1, "setresgid refused by the sandbox, the app's gid kept");
    errno = 0;
    return 0;
}
int setgroups(size_t n, const gid_t* list) {
    int32_t rc = (int32_t)syscall(SYS_setgroups, n, list);
    if (rc == 0 || errno != EPERM) return rc;
    tell(2, "setgroups refused by the sandbox, reported as done");
    errno = 0;
    return 0;
}
int unshare(int flags) {
    int32_t rc = NEXT(unshare)(flags);
    if (rc == 0 || errno != EPERM || flags != CLONE_NEWNS) return rc;
    tell(3, "unshare(CLONE_NEWNS) refused by the sandbox, reported as done");
    errno = 0;
    return 0;
}
int mount(const char* src, const char* target, const char* type, unsigned long flags, const void* data) {
    int32_t rc = NEXT(mount)(src, target, type, flags, data);
    if (rc == 0 || errno != EPERM || target == NULL || strcmp(target, "/") != 0 || flags != (MS_SLAVE | MS_REC)) return rc;
    tell(4, "mount(/, MS_SLAVE|MS_REC) refused by the sandbox, reported as done");
    errno = 0;
    return 0;
}
int prctl(int op, ...) {
    va_list ap;
    va_start(ap, op);
    unsigned long a2 = va_arg(ap, unsigned long), a3 = va_arg(ap, unsigned long), a4 = va_arg(ap, unsigned long), a5 = va_arg(ap, unsigned long);
    va_end(ap);
    int (*f)(int, ...) = NEXT(prctl);
    int32_t rc = f(op, a2, a3, a4, a5);
    if (rc == 0 || errno != EPERM || op != PR_CAPBSET_DROP) return rc;
    if (f(PR_CAPBSET_READ, a2, 0, 0, 0) == 0) tell(5, "prctl(PR_CAPBSET_DROP) of a capability not in the bounding set, reported as done");
    else if (f(PR_GET_NO_NEW_PRIVS, 0, 0, 0, 0) == 1) tell(6, "prctl(PR_CAPBSET_DROP) refused, no_new_privs set (nothing can be gained), reported as done");
    else return rc;
    errno = 0;
    return 0;
}
static int32_t owner_kept(int32_t rc) {
    if (!refused(rc)) return rc;
    tell(7, "chown refused by the sandbox, owner kept, reported as done");
    errno = 0;
    return 0;
}
int chown(const char* p, uid_t u, gid_t g) { return owner_kept(NEXT(chown)(p, u, g)); }
int lchown(const char* p, uid_t u, gid_t g) { return owner_kept(NEXT(lchown)(p, u, g)); }
int fchown(int fd, uid_t u, gid_t g) { return owner_kept(NEXT(fchown)(fd, u, g)); }
int capset(cap_user_header_t h, const cap_user_data_t d) {
    int32_t rc = (int32_t)syscall(SYS_capset, h, d);   // bionic: a plain system call as well
    if (rc == 0 || errno != EPERM) return rc;
    tell(12, "capset refused by the sandbox (it has no capabilities), reported as done");
    errno = 0;
    return 0;
}
int setpriority(int which, id_t who, int prio) {
    int32_t rc = NEXT(setpriority)(which, who, prio);
    if (rc == 0 || (errno != EACCES && errno != EPERM)) return rc;
    tell(8, "setpriority refused (RLIMIT_NICE), niceness kept, reported as done");
    errno = 0;
    return 0;
}

int getsockopt(int fd, int level, int name, void* value, socklen_t* len) {
    int32_t rc = NEXT(getsockopt)(fd, level, name, value, len);
    if (rc != 0 || level != SOL_SOCKET || name != SO_PEERCRED || len == NULL || *len < sizeof(struct ucred)) return rc;
    struct ucred* c = (struct ucred*)value;
    if (c->pid != 0) {
        if (shared && own_uid < 0) { c->uid = 9999; c->gid = 9999; return rc; }   // the shared zygote: a peer inside is AID_NOBODY
        if (app_uid < 0) return rc;
        c->uid = (uid_t)(isolated >= 0 ? isolated : app_uid);   // a process of this sandbox: the app's, not the user's uid
        c->gid = (gid_t)app_uid;
        return rc;
    }
    c->uid = 1000;   // AID_SYSTEM
    c->gid = 1000;
    tell(9, "a peer outside the sandbox (the broker) has the system's credentials");
    return rc;
}

// the app's view of the build's version (above): name -> value, and the prop_info the world's area has for each name
static const char* own_name[3] = {"ro.build.version.sdk", "ro.build.version.release", "ro.build.version.release_or_codename"};
static char own_value[3][PROP_VALUE_MAX];
static const prop_info* own_info[3];
static int32_t own(const char* name) {
    for (uint32_t i = 0; i < 3; i++) if (own_value[i][0] != '\0' && strcmp(name, own_name[i]) == 0) return (int32_t)i;
    return -1;
}
const prop_info* __system_property_find(const char* name) {
    const prop_info* pi = NEXT(property_find)(name);
    int32_t i = own(name);
    if (i >= 0) own_info[i] = pi;
    return pi;
}
void __system_property_read_callback(const prop_info* pi, void (*cb)(void*, const char*, const char*, uint32_t), void* cookie) {
    for (uint32_t i = 0; i < 3; i++) if (pi != NULL && pi == own_info[i]) { cb(cookie, own_name[i], own_value[i], 0); return; }
    NEXT(property_read_callback)(pi, cb, cookie);
}
int __system_property_get(const char* name, char* value) {
    int32_t i = own(name);
    if (i >= 0) { strcpy(value, own_value[i]); return (int)strlen(value); }
    return NEXT(property_get)(name, value);
}

// init's part of init.zygote64.rc: a listening socket NAME at /dev/socket/NAME, its descriptor in ANDROID_SOCKET_NAME
static void init_socket(const char* name) {
    int32_t fd = socket(AF_UNIX, SOCK_STREAM, 0);   // not close-on-exec, as init hands it on
    struct sockaddr_un a = {.sun_family = AF_UNIX};
    snprintf(a.sun_path, sizeof(a.sun_path), "/dev/socket/%s", name);
    unlink(a.sun_path);
    if (fd < 0 || bind(fd, (struct sockaddr*)&a, sizeof(a)) != 0 || listen(fd, 8) != 0) {
        fprintf(stderr, "ahl-appzygote: socket %s: %s\n", a.sun_path, strerror(errno));
        _exit(1);
    }
    char k[64], v[16];
    snprintf(k, sizeof(k), "ANDROID_SOCKET_%s", name);
    snprintf(v, sizeof(v), "%d", fd);
    setenv(k, v, 1);
}
__attribute__((constructor)) static void zygote_sockets(void) {
    resolve_next();
    const char* v = getenv("AHL_UID");   // the zygote's views (Flatpak, above), kept by its children (forks), not in their environment
    if (v != NULL) { app_uid = (int32_t)strtol(v, NULL, 10); unsetenv("AHL_UID"); }
    if (getenv("AHL_UIDS") != NULL) { shared = 1; unsetenv("AHL_UIDS"); }
    v = getenv("AHL_OWN_UID");   // a program run by a process of the shared sandbox: that process' uid
    if (v != NULL) { shared = 1; own_uid = own_gid = (int32_t)strtol(v, NULL, 10); }
    v = getenv("AHL_WORLD");
    if (v != NULL && strlen(v) < sizeof(world)) { strcpy(world, v); world_len = strlen(world); unsetenv("AHL_WORLD"); }
    const char* sdk = getenv("AHL_SDK");
    const char* release = getenv("AHL_RELEASE");
    if (sdk != NULL && release != NULL && strlen(sdk) < PROP_VALUE_MAX && strlen(release) < PROP_VALUE_MAX) {
        strcpy(own_value[0], sdk); strcpy(own_value[1], release); strcpy(own_value[2], release);
    }
    unsetenv("AHL_SDK"); unsetenv("AHL_RELEASE");
    if (getenv("AHL_ZYGOTE_SOCKETS") == NULL) return;
    unsetenv("AHL_ZYGOTE_SOCKETS");   // the zygote's own, not its children's (they do not exec anyway)
    init_socket("zygote");
    init_socket("usap_pool_primary");
}
