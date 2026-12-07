/* The device-ART broker (libahl_d_zygote, components/device.sh): zygote.c's log hooks. The device build's liblog writes
 * to logd, there is no stderr copy as app_jni.c keeps it in the host ART. */
#include <stdint.h>
int32_t ahl_log_fd(void) { return -1; }
void ahl_log_redirect(int32_t fd) { (void)fd; }
