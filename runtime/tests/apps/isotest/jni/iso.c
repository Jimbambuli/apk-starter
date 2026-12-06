// libiso: direct system calls (no libc in between) for io.github.jimbambuli.ahl.isotest: call(nr, a..f) -> result or -errno. A String
// argument is passed as its UTF-8 bytes, a byte[] as a pointer to a copy of it, a Number as it is.
#include <jni.h>
#include <stdint.h>

static int64_t sys(int64_t n, int64_t a, int64_t b, int64_t c, int64_t d, int64_t e, int64_t f) {
#if defined(__x86_64__)
    int64_t r;
    register int64_t r10 __asm__("r10") = d, r8 __asm__("r8") = e, r9 __asm__("r9") = f;
    __asm__ volatile("syscall" : "=a"(r) : "a"(n), "D"(a), "S"(b), "d"(c), "r"(r10), "r"(r8), "r"(r9) : "rcx", "r11", "memory");
    return r;
#else
    register int64_t x8 __asm__("x8") = n, x0 __asm__("x0") = a, x1 __asm__("x1") = b, x2 __asm__("x2") = c, x3 __asm__("x3") = d, x4 __asm__("x4") = e, x5 __asm__("x5") = f;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5) : "memory");
    return x0;
#endif
}

JNIEXPORT jlong JNICALL Java_io_github_jimbambuli_ahl_isotest_Try_call(JNIEnv* env, jclass c, jlong nr, jobjectArray args) {
    jclass bytes = (*env)->FindClass(env, "[B"), num = (*env)->FindClass(env, "java/lang/Number"), str = (*env)->FindClass(env, "java/lang/String");
    jmethodID lv = (*env)->GetMethodID(env, num, "longValue", "()J");
    int64_t v[6] = {0, 0, 0, 0, 0, 0};
    char buf[6][512];
    for (jint i = 0; i < (*env)->GetArrayLength(env, args) && i < 6; i++) {
        jobject o = (*env)->GetObjectArrayElement(env, args, i);
        if ((*env)->IsInstanceOf(env, o, num)) { v[i] = (*env)->CallLongMethod(env, o, lv); continue; }
        jsize n;
        if ((*env)->IsInstanceOf(env, o, str)) {
            n = (*env)->GetStringUTFLength(env, o);
            if (n > 500) return -9999;
            (*env)->GetStringUTFRegion(env, o, 0, (*env)->GetStringLength(env, o), buf[i]);
            buf[i][n] = 0;
        } else if ((*env)->IsInstanceOf(env, o, bytes)) {
            n = (*env)->GetArrayLength(env, o);
            if (n > 500) return -9999;
            (*env)->GetByteArrayRegion(env, o, 0, n, (jbyte*)buf[i]);
        }
        v[i] = (int64_t)(intptr_t)buf[i];
    }
    return sys(nr, v[0], v[1], v[2], v[3], v[4], v[5]);
}
