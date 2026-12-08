/* Mount points for processes that cannot bind (LD_PRELOAD in libahluid.so and libahlprio.so, libahl_d_prio.so on the
 * device-ART path). Android's shared storage is /storage/emulated/0 with its folders; here it is a directory of the runtime
 * and, in it, the desktop's folders (Download, Pictures, ...), which the sandboxes (bwrap natively, the portal in a Flatpak)
 * can only show at their own paths. /storage/emulated/0 and those folders are therefore symlinks (box.sh), as are the device
 * world's partitions and /data in the broker's sandbox (device-world.sh: /system, /vendor, /product, /apex, ...). AOSP code
 * that checks paths (MediaProvider: only /storage/...; ExternalStorageProvider, StorageManager, the PackageManager:
 * canonical paths) expects mount points: AHL_PATHS ("ANDROID=REAL:..."; set by box.sh and device-world.sh, at most MAXMAP,
 * more are reported on stderr and ignored) makes them look like that to this process:
 *   - realpath() of a path under REAL names it under ANDROID (the longest REAL that matches),
 *   - lstat()/fstatat(AT_SYMLINK_NOFOLLOW)/statx(AT_SYMLINK_NOFOLLOW) of ANDROID itself report the directory,
 *   - readlink() of ANDROID itself: EINVAL (not a symlink).
 * Everything else is the C library's. Only absolute paths; a process without AHL_PATHS is not affected. */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

#define MAXMAP 16
static struct { char* android; size_t al; char* real; size_t rl; } map[MAXMAP];
static int32_t nmap = 0;

/* at load time, before any thread of the process (LD_PRELOAD): no locking needed later */
__attribute__((constructor)) static void load(void) {
    int32_t n = 0;
    const char* e = getenv("AHL_PATHS");
    if (e != NULL) {
        char* s = strdup(e);
        char* save = NULL;
        for (char* tok = strtok_r(s, ":", &save); tok != NULL; tok = strtok_r(NULL, ":", &save)) {
            char* eq = strchr(tok, '=');
            if (eq == NULL || tok[0] != '/' || eq[1] != '/') continue;
            if (n == MAXMAP) {
                static const char m[] = "ahlpath: AHL_PATHS has more mount points than the table's 16, ignored: ";
                (void) !write(2, m, sizeof m - 1); (void) !write(2, tok, strlen(tok)); (void) !write(2, "\n", 1);
                continue;
            }
            *eq = 0;
            map[n].android = tok; map[n].al = strlen(tok); map[n].real = eq + 1; map[n].rl = strlen(eq + 1);
            n++;
        }
    }
    nmap = n;
}

/* is p (absolute) exactly one of the mount points (trailing slashes ignored)? */
static int32_t is_mount_point(const char* p) {
    if (p == NULL || p[0] != '/') return 0;
    size_t l = strlen(p);
    while (l > 1 && p[l - 1] == '/') l--;
    for (int32_t i = 0; i < nmap; i++) if (l == map[i].al && memcmp(p, map[i].android, l) == 0) return 1;
    return 0;
}

/* a resolved path under a REAL: the same under its ANDROID (r has room for PATH_MAX bytes) */
static void to_android(char* r) {
    int32_t best = -1;
    for (int32_t i = 0; i < nmap; i++) {
        size_t l = map[i].rl;
        if (strncmp(r, map[i].real, l) == 0 && (r[l] == 0 || r[l] == '/') && (best < 0 || l > map[best].rl)) best = i;
    }
    if (best < 0) return;
    size_t rest = strlen(r + map[best].rl);
    if (map[best].al + rest + 1 > PATH_MAX) return;
    memmove(r + map[best].al, r + map[best].rl, rest + 1);
    memcpy(r, map[best].android, map[best].al);
}

char* realpath(const char* path, char* resolved) {
    static char* (*real)(const char*, char*);
    if (real == NULL) real = (char* (*)(const char*, char*)) dlsym(RTLD_NEXT, "realpath");
    char* r = real(path, resolved);
    if (r == NULL) return NULL;
    if (resolved == NULL) {   /* the C library's buffer is as long as the path: room for the longer name */
        char* b = malloc(PATH_MAX);
        if (b == NULL) return r;
        strncpy(b, r, PATH_MAX - 1); b[PATH_MAX - 1] = 0; free(r); r = b;
    }
    to_android(r);
    return r;
}
char* __realpath_chk(const char* path, char* resolved, size_t len) {
    (void) len;
    return realpath(path, resolved);
}
char* canonicalize_file_name(const char* path) { return realpath(path, NULL); }

static int32_t at(int dirfd, const char* p, struct stat* b, int flags) {
    if ((flags & AT_SYMLINK_NOFOLLOW) && (dirfd == AT_FDCWD || p[0] == '/') && is_mount_point(p)) flags &= ~AT_SYMLINK_NOFOLLOW;
    return (int32_t) syscall(SYS_newfstatat, dirfd, p, b, flags);
}
int lstat(const char* p, struct stat* b) { return at(AT_FDCWD, p, b, AT_SYMLINK_NOFOLLOW); }
int lstat64(const char* p, struct stat64* b) { return at(AT_FDCWD, p, (struct stat*) b, AT_SYMLINK_NOFOLLOW); }
int fstatat(int d, const char* p, struct stat* b, int f) { return at(d, p, b, f); }
int fstatat64(int d, const char* p, struct stat64* b, int f) { return at(d, p, (struct stat*) b, f); }
/* the C library's old entry points (the AOSP host libraries are built against glibc 2.17: lstat64 -> __lxstat64);
 * on x86_64 the version argument changes nothing, struct stat is the kernel's */
int __lxstat(int v, const char* p, struct stat* b) { (void) v; return at(AT_FDCWD, p, b, AT_SYMLINK_NOFOLLOW); }
int __lxstat64(int v, const char* p, struct stat64* b) { (void) v; return at(AT_FDCWD, p, (struct stat*) b, AT_SYMLINK_NOFOLLOW); }
int __fxstatat(int v, int d, const char* p, struct stat* b, int f) { (void) v; return at(d, p, b, f); }
int __fxstatat64(int v, int d, const char* p, struct stat64* b, int f) { (void) v; return at(d, p, (struct stat*) b, f); }
int statx(int d, const char* p, int f, unsigned int mask, struct statx* b) {
    if ((f & AT_SYMLINK_NOFOLLOW) && (d == AT_FDCWD || p[0] == '/') && is_mount_point(p)) f &= ~AT_SYMLINK_NOFOLLOW;
    return (int) syscall(SYS_statx, d, p, f, mask, b);
}
ssize_t readlink(const char* p, char* buf, size_t n) {
    if (is_mount_point(p)) { errno = EINVAL; return -1; }
    return syscall(SYS_readlinkat, AT_FDCWD, p, buf, n);
}
ssize_t readlinkat(int d, const char* p, char* buf, size_t n) {
    if ((d == AT_FDCWD || p[0] == '/') && is_mount_point(p)) { errno = EINVAL; return -1; }
    return syscall(SYS_readlinkat, d, p, buf, n);
}
