/* LD_PRELOAD for app processes in a Flatpak sub-sandbox: the portal cannot give a process its own uid (no user
 * namespace with a mapping of our choice), so getuid() & co. report the app's Android uid from WEGC_UID, as the user
 * namespace of broker/box.sh does outside Flatpak. Only what Process.myUid()/Os.getuid() read. */
#include <stdint.h>
#include <stdlib.h>
#include <sys/types.h>

static uint32_t wegc_id(void) {
    static int32_t cached = -1;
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
