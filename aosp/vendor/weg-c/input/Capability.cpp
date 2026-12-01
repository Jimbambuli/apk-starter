// EventHub ends the process if it may not block suspend (ensureProcessCanBlockSuspend). Here it does not block it: the kernel
// ignores EPOLLWAKEUP without CAP_BLOCK_SUSPEND, the standby is the desktop's. libinputreader_wegc_host finds this function before
// libcap's (this library comes first in the scope of its dlopen).
#include <dlfcn.h>
#include <sys/capability.h>

extern "C" __attribute__((visibility("default"))) int cap_get_flag(cap_t caps, cap_value_t value, cap_flag_t flag, cap_flag_value_t* out) {
    if (value == CAP_BLOCK_SUSPEND) {
        *out = CAP_SET;
        return 0;
    }
    static const auto real = reinterpret_cast<decltype(&cap_get_flag)>(dlsym(RTLD_NEXT, "cap_get_flag"));
    return real ? real(caps, value, flag, out) : -1;
}
