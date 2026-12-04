// libmediaparser-jni (packages/modules/Media android_media_MediaParserJNI.cpp): MediaParser.release hands its metrics to
// media.metrics; there is no such service here, so the item is dropped, as libmediametrics drops it without one
// (MediaMetrics.native_submit_bytebuffer: broker/jni/app_jni.c). Registered on load, so the method is bound before its
// first call.
#include <jni.h>
static void submit_metrics(JNIEnv *e, jobject t, jstring session, jstring parser, jboolean by_name, jstring pool,
        jstring exception, jlong bytes, jlong ms, jstring mimes, jstring codecs, jstring altered, jint w, jint h) {
    (void)e; (void)t; (void)session; (void)parser; (void)by_name; (void)pool; (void)exception; (void)bytes; (void)ms;
    (void)mimes; (void)codecs; (void)altered; (void)w; (void)h;
}
JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *r) {
    (void)r; JNIEnv *e;
    if ((*vm)->GetEnv(vm, (void **)&e, JNI_VERSION_1_6) != JNI_OK) return -1;
    static const JNINativeMethod m[] = { {"nativeSubmitMetrics",
        "(Ljava/lang/String;Ljava/lang/String;ZLjava/lang/String;Ljava/lang/String;JJLjava/lang/String;Ljava/lang/String;Ljava/lang/String;II)V",
        submit_metrics} };
    jclass c = (*e)->FindClass(e, "android/media/MediaParser");
    if (!c || (*e)->RegisterNatives(e, c, m, 1) != 0) return -1;
    return JNI_VERSION_1_6;
}
