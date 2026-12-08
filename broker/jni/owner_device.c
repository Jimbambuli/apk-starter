/* File owners in the device world without rights (libahl_d_owner, components/device.sh; AHL draft 7.2 §5): preloaded
 * (LD_PRELOAD, box.sh hal) in the native services whose init rc grants them "capabilities CHOWN" (ART's artd, which gives
 * an app's compiled code to system and the app's shared gid). On a device such a service may give a file to any uid; here
 * all Android uids are one Linux user and the service's sandbox maps only its own uid, so the kernel refuses an owner it
 * cannot represent (EINVAL). Apps' files are kept apart by their sandboxes (read-only binds), not by owners.
 * NAMED DEVIATION (AHL draft 7.2 §5): such a refused change of owner succeeds without effect, the file keeps the user as
 * owner. Each refused call is written once to stderr. */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

static uint32_t reported;   /* one bit per function that had a refusal */

static int32_t kept(int32_t r, uint32_t bit, const char *what, uid_t owner, gid_t group) {
    if (r == 0 || errno != EINVAL) return r;
    if ((__atomic_fetch_or(&reported, 1U << bit, __ATOMIC_RELAXED) & (1U << bit)) == 0)
        dprintf(2, "ahl: %s to %u:%u refused by the kernel (no such id in the sandbox), the file keeps its owner (AHL draft 7.2 §5)\n",
                what, (uint32_t)owner, (uint32_t)group);
    errno = 0;
    return 0;
}

int chown(const char *path, uid_t owner, gid_t group) {
    static int (*real)(const char *, uid_t, gid_t);
    if (real == NULL) real = (int (*)(const char *, uid_t, gid_t))dlsym(RTLD_NEXT, "chown");
    return kept(real(path, owner, group), 0, "chown", owner, group);
}

int lchown(const char *path, uid_t owner, gid_t group) {
    static int (*real)(const char *, uid_t, gid_t);
    if (real == NULL) real = (int (*)(const char *, uid_t, gid_t))dlsym(RTLD_NEXT, "lchown");
    return kept(real(path, owner, group), 1, "lchown", owner, group);
}

int fchown(int fd, uid_t owner, gid_t group) {
    static int (*real)(int, uid_t, gid_t);
    if (real == NULL) real = (int (*)(int, uid_t, gid_t))dlsym(RTLD_NEXT, "fchown");
    return kept(real(fd, owner, group), 2, "fchown", owner, group);
}

int fchownat(int dirfd, const char *path, uid_t owner, gid_t group, int flags) {
    static int (*real)(int, const char *, uid_t, gid_t, int);
    if (real == NULL) real = (int (*)(int, const char *, uid_t, gid_t, int))dlsym(RTLD_NEXT, "fchownat");
    return kept(real(dirfd, path, owner, group, flags), 3, "fchownat", owner, group);
}
