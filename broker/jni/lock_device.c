/* The broker's command lock (libahl_d_lock, components/device.sh; ahl.DeviceLife): a shell command holds cmd.lock shared
 * while it runs (box.sh am, flock), the broker ends only when it gets the lock exclusively. */
#include <fcntl.h>
#include <jni.h>
#include <stdint.h>
#include <sys/file.h>
#include <unistd.h>

/* flock(LOCK_EX | LOCK_NB) on the file: its descriptor, or -1 */
JNIEXPORT jint JNICALL Java_ahl_DeviceLife_nLock(JNIEnv* env, jclass c, jstring path) {
    (void)c;
    const char* p = (*env)->GetStringUTFChars(env, path, NULL);
    if (p == NULL) return -1;
    int32_t fd = open(p, O_RDWR | O_CREAT | O_CLOEXEC, 0600);
    (*env)->ReleaseStringUTFChars(env, path, p);
    if (fd >= 0 && flock(fd, LOCK_EX | LOCK_NB) != 0) { close(fd); fd = -1; }
    return fd;
}
