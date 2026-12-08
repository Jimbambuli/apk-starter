/* Child zygotes' sockets in the device world (libahl_d_prio, preloaded in the device-ART broker; ahl.SystemZygote).
 * ZygoteProcess.startChildZygote (WebViewZygote) names a child zygote's socket "CLASS/UUID" and connects to it in the
 * abstract namespace. On a device that namespace is the device's alone and SELinux (connectto) decides who reaches it; here
 * the broker shares the host's network namespace (natively and in a Flatpak), so an abstract socket would be open to every
 * process there, the apps holding INTERNET included. ahl.SystemZygote serves the child zygote on a filesystem socket
 * instead, /dev/socket/zygote_child/UUID in the world's socket directory, which no app sandbox has.
 * NAMED DEVIATION: connect() to an abstract "CLASS/UUID" for which that socket exists goes to it; every other connect is
 * the C library's. */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>

#define CHILD_DIR "/dev/socket/zygote_child/"

int connect(int fd, const struct sockaddr* a, socklen_t n) {
    static int (*real)(int, const struct sockaddr*, socklen_t);
    if (real == NULL) real = (int (*)(int, const struct sockaddr*, socklen_t))dlsym(RTLD_NEXT, "connect");
    const size_t off = offsetof(struct sockaddr_un, sun_path);
    if (a == NULL || a->sa_family != AF_UNIX || n <= off + 1) return real(fd, a, n);
    const struct sockaddr_un* u = (const struct sockaddr_un*)a;
    if (u->sun_path[0] != '\0') return real(fd, a, n);
    const char* name = u->sun_path + 1;
    const size_t len = n - off - 1;
    const char* slash = memrchr(name, '/', len);
    if (slash == NULL) return real(fd, a, n);
    const size_t key = len - (size_t)(slash + 1 - name);
    struct sockaddr_un f = {.sun_family = AF_UNIX};
    if (key == 0 || sizeof CHILD_DIR - 1 + key >= sizeof f.sun_path) return real(fd, a, n);
    memcpy(f.sun_path, CHILD_DIR, sizeof CHILD_DIR - 1);
    memcpy(f.sun_path + sizeof CHILD_DIR - 1, slash + 1, key);
    struct stat st;
    if (stat(f.sun_path, &st) != 0 || !S_ISSOCK(st.st_mode)) return real(fd, a, n);
    return real(fd, (const struct sockaddr*)&f, (socklen_t)sizeof f);
}
