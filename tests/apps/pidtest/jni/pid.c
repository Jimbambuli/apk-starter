// libpidtest (io.github.jimbambuli.ahl.pidtest): a new process with a chosen pid of the app's pid namespace. vfork
// until the kernel hands out that pid (it counts upwards and wraps at pid_max); only the child with it runs the command.
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

static char** strings(JNIEnv* env, jobjectArray a) {
    jsize n = (*env)->GetArrayLength(env, a);
    char** r = calloc((size_t)n + 1, sizeof(char*));
    for (jsize i = 0; i < n; i++) {
        jstring s = (jstring)(*env)->GetObjectArrayElement(env, a, i);
        jsize len = (*env)->GetStringUTFLength(env, s);
        r[i] = calloc((size_t)len + 1, 1);
        (*env)->GetStringUTFRegion(env, s, 0, (*env)->GetStringLength(env, s), r[i]);
    }
    return r;
}

JNIEXPORT jint JNICALL Java_io_github_jimbambuli_ahl_pidtest_Main_spawnAt(JNIEnv* env, jclass c, jint target, jobjectArray args, jobjectArray envs) {
    (void)c;
    char** argv = strings(env, args);
    char** envp = strings(env, envs);
    for (uint32_t i = 0; i < 8000000; i++) {   // pid_max is at most 4194304
        pid_t p = vfork();
        if (p == 0) {
            if (target <= 0 || syscall(SYS_getpid) == target) { execve(argv[0], argv, envp); _exit(127); }
            _exit(0);
        }
        if (p < 0) return -2;
        int32_t status = 0;
        waitpid(p, (int*)&status, 0);
        if (target <= 0 || p == target) return WIFEXITED(status) ? WEXITSTATUS(status) : 128 + WTERMSIG(status);
    }
    return -1;
}
