// libstats_jni stand-in: StatsLog.writeImpl without statsd (atoms are dropped, as when statsd is not running).
#include <jni.h>
JNIEXPORT void JNICALL Java_android_util_StatsLog_writeImpl(JNIEnv *e, jclass c, jbyteArray b, jint n, jint id) {
    (void)e; (void)c; (void)b; (void)n; (void)id;
}
