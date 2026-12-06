// android_dlopen_ext on the host for loadAsCopy (rsCpuExecutable.cpp): glibc's dlopen returns the instance already loaded
// for the same file, so the descriptor's library is copied to FILENAME, loaded from there and the copy removed, as
// RenderScript's compatibility library does it (the same function under RS_COMPATIBILITY_LIB)
#include <android/dlext.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

extern "C" __attribute__((visibility("hidden"))) void* android_dlopen_ext(const char* filename, int flags,
                                                                           const android_dlextinfo* extinfo) {
    if (!extinfo || extinfo->flags != (ANDROID_DLEXT_USE_LIBRARY_FD | ANDROID_DLEXT_FORCE_LOAD)) return nullptr;
    int out = TEMP_FAILURE_RETRY(open(filename, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0700));
    if (out < 0) return nullptr;
    char buf[65536];
    off_t at = 0;
    bool ok = true;
    for (ssize_t n; ok && (n = TEMP_FAILURE_RETRY(pread(extinfo->library_fd, buf, sizeof buf, at))) != 0; at += n) {
        ok = n > 0;
        for (ssize_t w = 0, k; ok && w < n; w += k) ok = (k = TEMP_FAILURE_RETRY(write(out, buf + w, n - w))) > 0;
    }
    close(out);
    void* loaded = ok ? dlopen(filename, flags) : nullptr;
    unlink(filename);
    return loaded;
}
