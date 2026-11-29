// Stand-ins for the connectivity module JNI libraries: libframework-connectivity-tiramisu-jni (android.net.TrafficStats)
// Socket tagging is an Android eBPF accounting feature; on the desktop it is accepted without effect.
#include <jni.h>
JNIEXPORT jint JNICALL Java_android_net_TrafficStats_native_1tagSocketFd(JNIEnv* env, jclass c, jobject fd, jint tag, jint uid) { return 0; }
JNIEXPORT jint JNICALL Java_android_net_TrafficStats_native_1untagSocketFd(JNIEnv* env, jclass c, jobject fd) { return 0; }

// Stand-in for libframework-connectivity-jni (android.net.NetworkUtils): no network is bound to the process (handle 0,
// NETID_UNSET), binding to a network that does not exist fails, as netd answers on a device without networks.
#include <errno.h>
#include <sys/utsname.h>
#include <string.h>
JNIEXPORT jlong JNICALL Java_android_net_NetworkUtils_getBoundNetworkHandleForProcess(JNIEnv* env, jclass c) { return 0; }
JNIEXPORT jboolean JNICALL Java_android_net_NetworkUtils_bindProcessToNetworkHandle(JNIEnv* env, jclass c, jlong h) { return h == 0; }
JNIEXPORT jboolean JNICALL Java_android_net_NetworkUtils_bindProcessToNetworkForHostResolution(JNIEnv* env, jclass c, jint netId) { return netId == 0; }
JNIEXPORT jint JNICALL Java_android_net_NetworkUtils_bindSocketToNetworkHandle(JNIEnv* env, jclass c, jobject fd, jlong h) { return h == 0 ? 0 : -ENONET; }
JNIEXPORT jboolean JNICALL Java_android_net_NetworkUtils_isKernel64Bit(JNIEnv* env, jclass c) {
    struct utsname u; return uname(&u) == 0 && (strstr(u.machine, "64") != NULL);
}
JNIEXPORT jboolean JNICALL Java_android_net_NetworkUtils_isKernelX86(JNIEnv* env, jclass c) {
    struct utsname u; return uname(&u) == 0 && (strcmp(u.machine, "x86_64") == 0 || strncmp(u.machine, "i", 1) == 0);
}
