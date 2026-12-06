/* io.github.jimbambuli.ahl.ndktest: what is there works (Works.java); NDK functions by dlopen/dlsym, so that a missing one is a failed check */
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

#define F(lib, ret, name, ...) ret (*name)(__VA_ARGS__) = (ret (*)(__VA_ARGS__))dlsym(dlopen(lib, RTLD_NOW), #name); if (!name) return "no " #name
static char out[300];

/* libandroid system_fonts.cpp: the fonts of /system/etc/fonts.xml, and which one draws a character */
static const char *fonts(void)
{
	F("libandroid.so", void *, ASystemFontIterator_open, void);
	F("libandroid.so", void *, ASystemFontIterator_next, void *);
	F("libandroid.so", void, ASystemFontIterator_close, void *);
	F("libandroid.so", const char *, AFont_getFontFilePath, const void *);
	F("libandroid.so", uint16_t, AFont_getWeight, const void *);
	F("libandroid.so", void, AFont_close, void *);
	F("libandroid.so", void *, AFontMatcher_create, void);
	F("libandroid.so", void *, AFontMatcher_match, const void *, const char *, const uint16_t *, uint32_t, uint32_t *);
	F("libandroid.so", void, AFontMatcher_destroy, void *);
	void *it = ASystemFontIterator_open(), *f;
	uint32_t n = 0, roboto = 0, readable = 0;
	while (it && (f = ASystemFontIterator_next(it))) {
		const char *p = AFont_getFontFilePath(f);
		n++;
		roboto |= strstr(p, "Roboto") != NULL && AFont_getWeight(f) == 400;
		readable += access(p, R_OK) == 0;
		AFont_close(f);
	}
	ASystemFontIterator_close(it);
	ASystemFontIterator_close(NULL);   /* allowed */
	void *m = AFontMatcher_create();
	const uint16_t cjk[] = {0x6f22};
	uint32_t run = 0;
	f = AFontMatcher_match(m, "sans-serif", cjk, 1, &run);
	snprintf(out, sizeof out, "%u fonts, %u readable, Roboto %u, U+6F22 %s run %u", n > 50 ? 50 : n, n && readable == n, roboto,
		 f && strstr(AFont_getFontFilePath(f), "CJK") ? "CJK" : "?", run);
	if (f)
		AFont_close(f);
	AFontMatcher_destroy(m);
	return out;
}

/* libjnigraphics imagedecoder.cpp: a PNG of 2x1 pixels, red and blue */
static const char *decode(JNIEnv *e, jbyteArray png)
{
	F("libjnigraphics.so", int, AImageDecoder_createFromBuffer, const void *, size_t, void **);
	F("libjnigraphics.so", const void *, AImageDecoder_getHeaderInfo, const void *);
	F("libjnigraphics.so", int32_t, AImageDecoderHeaderInfo_getWidth, const void *);
	F("libjnigraphics.so", int32_t, AImageDecoderHeaderInfo_getHeight, const void *);
	F("libjnigraphics.so", const char *, AImageDecoderHeaderInfo_getMimeType, const void *);
	F("libjnigraphics.so", int, AImageDecoder_decodeImage, void *, void *, size_t, size_t);
	F("libjnigraphics.so", void, AImageDecoder_delete, void *);
	jsize n = (*e)->GetArrayLength(e, png);
	jbyte *b = (*e)->GetByteArrayElements(e, png, NULL);
	void *d = NULL;
	uint8_t px[8] = {0};
	int r = AImageDecoder_createFromBuffer(b, (size_t)n, &d), r2 = -1;
	const void *i = r == 0 ? AImageDecoder_getHeaderInfo(d) : NULL;
	if (i)
		r2 = AImageDecoder_decodeImage(d, px, 8, sizeof px);
	snprintf(out, sizeof out, "create %d decode %d %dx%d %s %u,%u,%u,%u %u,%u,%u,%u", r, r2, i ? AImageDecoderHeaderInfo_getWidth(i) : 0,
		 i ? AImageDecoderHeaderInfo_getHeight(i) : 0, i ? AImageDecoderHeaderInfo_getMimeType(i) : "", px[0], px[1], px[2], px[3], px[4], px[5], px[6], px[7]);
	AImageDecoder_delete(d);
	(*e)->ReleaseByteArrayElements(e, png, b, JNI_ABORT);
	return out;
}

/* libjnigraphics bitmap.cpp: the bitmap's own pixels (no copy), RGBA */
static const char *bitmap(JNIEnv *e, jobject bmp)
{
	struct { uint32_t width, height, stride; int32_t format; uint32_t flags; } info = {0};
	F("libjnigraphics.so", int, AndroidBitmap_getInfo, JNIEnv *, jobject, void *);
	F("libjnigraphics.so", int, AndroidBitmap_lockPixels, JNIEnv *, jobject, void **);
	F("libjnigraphics.so", int, AndroidBitmap_unlockPixels, JNIEnv *, jobject);
	F("libjnigraphics.so", int32_t, AndroidBitmap_getDataSpace, JNIEnv *, jobject);
	uint8_t *a = NULL, *b = NULL;
	AndroidBitmap_getInfo(e, bmp, &info);
	AndroidBitmap_lockPixels(e, bmp, (void **)&a);
	AndroidBitmap_lockPixels(e, bmp, (void **)&b);
	if (!a)
		return "no pixels";
	snprintf(out, sizeof out, "%ux%u format %d flags %u same %d pixel %u,%u,%u,%u dataspace %d", info.width, info.height, info.format, info.flags, a == b,
		 a[0], a[1], a[2], a[3], AndroidBitmap_getDataSpace(e, bmp));
	a[4] = 1; a[5] = 2; a[6] = 3; a[7] = 255;
	AndroidBitmap_unlockPixels(e, bmp);
	AndroidBitmap_unlockPixels(e, bmp);
	return out;
}

/* libandroid sharedmem.cpp: once read-only, always */
static const char *sharedmem(void)
{
	F("libandroid.so", int, ASharedMemory_create, const char *, size_t);
	F("libandroid.so", size_t, ASharedMemory_getSize, int);
	F("libandroid.so", int, ASharedMemory_setProt, int, int);
	int fd = ASharedMemory_create("ndktest", 8192);
	char *p = mmap(NULL, 8192, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
	p[0] = 'x';
	int prot = ASharedMemory_setProt(fd, PROT_READ);
	bool ro = mmap(NULL, 8192, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0) == MAP_FAILED;
	char *q = mmap(NULL, 8192, PROT_READ, MAP_SHARED, fd, 0);
	snprintf(out, sizeof out, "size %zu setProt %d read-only %d content %c, cut %d", ASharedMemory_getSize(fd), prot, ro, q[0], ftruncate(fd, 1));
	close(fd);
	return out;
}

/* libbinder_ndk on the process's service manager; libandroid thermal.cpp and permission_manager.cpp through it */
static const char *binder(JNIEnv *e, jobject jbinder, uid_t uid)
{
	F("libbinder_ndk.so", void *, AServiceManager_checkService, const char *);
	F("libbinder_ndk.so", void *, AServiceManager_waitForService, const char *);
	F("libbinder_ndk.so", int32_t, AIBinder_ping, void *);
	F("libbinder_ndk.so", bool, AIBinder_isRemote, const void *);
	F("libbinder_ndk.so", void, AIBinder_decStrong, void *);
	F("libbinder_ndk.so", void *, AIBinder_fromJavaBinder, JNIEnv *, jobject);
	F("libbinder_ndk.so", jobject, AIBinder_toJavaBinder, JNIEnv *, void *);
	F("libandroid.so", void *, AThermal_acquireManager, void);
	F("libandroid.so", int, AThermal_getCurrentThermalStatus, void *);
	F("libandroid.so", void, AThermal_releaseManager, void *);
	F("libandroid.so", int32_t, APermissionManager_checkPermission, const char *, pid_t, uid_t, int32_t *);
	void *a = AServiceManager_checkService("activity"), *none = AServiceManager_checkService("io.github.jimbambuli.ahl.none"), *w = AServiceManager_waitForService("package");
	void *j = AIBinder_fromJavaBinder(e, jbinder);
	jobject back = j ? AIBinder_toJavaBinder(e, j) : NULL;
	void *t = AThermal_acquireManager();
	int32_t granted = 5, denied = 5;
	int r1 = APermissionManager_checkPermission("android.permission.INTERNET", getpid(), uid, &granted);
	int r2 = APermissionManager_checkPermission("android.permission.CAMERA", getpid(), uid, &denied);
	snprintf(out, sizeof out, "activity %s ping %d, none %s, wait %s, java %s, thermal %s status %d, INTERNET %d %d CAMERA %d %d",
		 a && AIBinder_isRemote(a) ? "remote" : "?", a ? AIBinder_ping(a) : -1, none ? "?" : "null", w ? "found" : "?",
		 back && (*e)->IsSameObject(e, back, jbinder) ? "same" : "?", t ? "yes" : "no", t ? AThermal_getCurrentThermalStatus(t) : -1, r1, granted, r2, denied);
	if (a) AIBinder_decStrong(a);
	if (w) AIBinder_decStrong(w);
	if (j) AIBinder_decStrong(j);
	if (t) AThermal_releaseManager(t);
	return out;
}

/* input events as native code reads them (libandroid input.cpp) */
static const char *input(JNIEnv *e, jobject motion, jobject key)
{
	F("libandroid.so", const void *, AMotionEvent_fromJava, JNIEnv *, jobject);
	F("libandroid.so", const void *, AKeyEvent_fromJava, JNIEnv *, jobject);
	F("libandroid.so", int32_t, AInputEvent_getType, const void *);
	F("libandroid.so", void, AInputEvent_release, const void *);
	F("libandroid.so", float, AMotionEvent_getX, const void *, size_t);
	F("libandroid.so", int32_t, AKeyEvent_getKeyCode, const void *);
	const void *m = AMotionEvent_fromJava(e, motion), *k = AKeyEvent_fromJava(e, key);
	snprintf(out, sizeof out, "motion type %d x %d, key type %d code %d", AInputEvent_getType(m), (int)AMotionEvent_getX(m, 0), AInputEvent_getType(k), AKeyEvent_getKeyCode(k));
	AInputEvent_release(m); AInputEvent_release(k);
	return out;
}

/* bionic's sigset_t is 8 bytes; a mask set and read back; what libc_bio and glibc do not have */
#include <signal.h>
static const char *signals(void)
{
	F("libc.so", int, android_get_device_api_level, void);
	F("libc.so", int, sigaction64, int, const void *, void *);
	F("libc.so", int, sigemptyset64, void *);
	struct { uint64_t set, next; } s = {1, 2}, o = {1, 2};
	int r = sigemptyset((sigset_t *)&s) | sigemptyset64(&o) | sigaddset((sigset_t *)&s, SIGUSR2);
	int r2 = pthread_sigmask(SIG_BLOCK, (sigset_t *)&s, (sigset_t *)&o) | sigprocmask(SIG_BLOCK, NULL, (sigset_t *)&o);
	int blocked = sigismember((sigset_t *)&o, SIGUSR2);
	sigprocmask(SIG_UNBLOCK, (sigset_t *)&s, NULL);
	snprintf(out, sizeof out, "%d %d next %d %d blocked %d level %d sigaction64 %d", r, r2, (int)s.next, (int)o.next, blocked, android_get_device_api_level() >= 29,
		 sigaction64(SIGUSR2, NULL, &(struct { uint64_t x[8]; }){0}));
	return out;
}

/* libc: locks with a timeout on bionic's objects (a held one times out), semaphores, posix_spawn with its attributes and
 * file actions, signal names, long double (binary128), funopen64, what glibc names differently */
#include <math.h>
#include <poll.h>
#include <pthread.h>
#include <semaphore.h>
#include <spawn.h>
#include <sys/epoll.h>
#include <sys/wait.h>
#include <time.h>
static ssize_t fr_pos;
static void noop(void) {}
static int fr_read(void *c, char *b, int n) { int k = 0; for (; k < n && fr_pos < 3; k++) b[k] = "abc"[fr_pos++]; return k; }
static const char *libc(void)
{
	F("libc.so", int, pthread_mutex_timedlock_monotonic_np, pthread_mutex_t *, const struct timespec *);
	F("libc.so", int, pthread_rwlock_timedwrlock_monotonic_np, pthread_rwlock_t *, const struct timespec *);
	F("libc.so", int, sem_timedwait_monotonic_np, sem_t *, const struct timespec *);
	F("libc.so", int, sig2str, int, char *);
	F("libc.so", int, str2sig, const char *, int *);
	F("libc.so", int, isfinitel, long double);
	F("libc.so", int, isnormall, long double);
	F("libc.so", int, __isfinite, double);
	F("libc.so", void *, funopen64, const void *, int (*)(void *, char *, int), void *, void *, void *);
	F("libc.so", int, tcgetwinsize, int, void *);
	F("libc.so", int, at_quick_exit, void (*)(void));
	F("libc.so", int, epoll_pwait2, int, struct epoll_event *, int, const struct timespec *, const sigset_t *);
	F("libc.so", int, res_init, void);
	struct timespec t;
	clock_gettime(CLOCK_MONOTONIC, &t);
	t.tv_nsec += 20000000;
	if (t.tv_nsec >= 1000000000) { t.tv_sec++; t.tv_nsec -= 1000000000; }
	pthread_mutex_t m = PTHREAD_MUTEX_INITIALIZER;
	pthread_mutex_lock(&m);
	int ml = pthread_mutex_timedlock_monotonic_np(&m, &t);
	pthread_mutex_unlock(&m);
	pthread_rwlock_t l = PTHREAD_RWLOCK_INITIALIZER;
	pthread_rwlock_rdlock(&l);
	int lt = pthread_rwlock_trywrlock(&l), lw = pthread_rwlock_timedwrlock_monotonic_np(&l, &t);
	pthread_rwlock_unlock(&l);
	sem_t s;
	int v = -1;
	sem_init(&s, 0, 2);
	sem_wait(&s); sem_wait(&s);
	sem_getvalue(&s, &v);
	int sw = sem_timedwait_monotonic_np(&s, &t) == -1 ? errno : 0;
	sem_destroy(&s);
	errno = 0;
	int so = sem_open("/x", 0) == SEM_FAILED ? errno : 0;
	posix_spawnattr_t a;
	posix_spawn_file_actions_t f;
	sigset_t mask;
	short fl = 0;
	pid_t pid = 0;
	int st = -1;
	sigemptyset(&mask);
	sigaddset(&mask, SIGUSR1);
	posix_spawnattr_init(&a);
	posix_spawnattr_setsigmask(&a, &mask);
	posix_spawnattr_setflags(&a, POSIX_SPAWN_SETSIGMASK);
	posix_spawnattr_getflags(&a, &fl);
	posix_spawn_file_actions_init(&f);
	posix_spawn_file_actions_addopen(&f, 1, "/dev/null", O_WRONLY, 0);
	char *argv[] = {"sh", "-c", "exit 7", NULL};
	int sp = posix_spawnp(&pid, "sh", &f, &a, argv, NULL);
	if (!sp) waitpid(pid, &st, 0);
	posix_spawn_file_actions_destroy(&f);
	posix_spawnattr_destroy(&a);
	char n1[16] = "", n2[16] = "";
	int rt = 0, segv = 0;
	sig2str(SIGSEGV, n1); sig2str(SIGRTMIN + 2, n2); str2sig("RTMIN+2", &rt); str2sig("11", &segv);
	fr_pos = 0;
	char b[8] = "";
	FILE *fp = funopen64(NULL, fr_read, NULL, NULL, NULL);
	size_t got = fp ? fread(b, 1, sizeof b - 1, fp) : 0;
	if (fp) fclose(fp);
	int ep = epoll_create1(0), pw = epoll_pwait2(ep, &(struct epoll_event){0}, 1, &(struct timespec){0}, NULL);
	close(ep);
	snprintf(out, sizeof out, "mutex %d rwlock %d %d sem %d %d open %d spawn %d flags %d exit %d names %s %s %d %d long %d %d %d finite %d funopen %zu %s winsize %d quick %d pwait2 %d res %d",
		 ml, lt, lw, v, sw, so, sp, fl, WIFEXITED(st) ? WEXITSTATUS(st) : -1, n1, n2, rt == SIGRTMIN + 2, segv,
		 isfinitel(1e4000L), isnormall(1e-4940L), isfinitel(1.0L / 0.0L), __isfinite(1e300), got, b,
		 tcgetwinsize(-1, &(char[16]){0}) == -1 ? errno : 0, at_quick_exit(noop) == 0, pw, res_init());
	return out;
}

/* no tracing; no DRM; a missing OBB */
static const char *rest(void)
{
	F("libandroid.so", bool, ATrace_isEnabled, void);
	F("libandroid.so", void, ATrace_beginSection, const char *);
	F("libandroid.so", void, ATrace_endSection, void);
	F("libandroid.so", void *, AObbScanner_getObbInfo, const char *);
	F("libmediandk.so", bool, AMediaDrm_isCryptoSchemeSupported, const uint8_t *, const char *);
	F("libmediandk.so", void *, AMediaDrm_createByUUID, const uint8_t *);
	F("libmediandk.so", int, AMediaDrm_openSession, void *, void *);
	F("libmediandk.so", bool, AMediaCrypto_isCryptoSchemeSupported, const uint8_t *);
	F("libmediandk.so", void *, AMediaCrypto_new, const uint8_t *, const void *, size_t);
	F("libz.so", unsigned long, crc32, unsigned long, const unsigned char *, unsigned);
	F("libsync.so", int32_t, sync_merge, const char *, int32_t, int32_t);
	static const uint8_t widevine[16] = {0xed, 0xef, 0x8b, 0xa9, 0x79, 0xd6, 0x4a, 0xce, 0xa3, 0xc8, 0x27, 0xdc, 0xd5, 0x1d, 0x21, 0xed};
	ATrace_beginSection("x"); ATrace_endSection();
	snprintf(out, sizeof out, "trace %d obb %s drm %d %s %d crypto %d %s crc %lx sync %d", ATrace_isEnabled(), AObbScanner_getObbInfo("/none") ? "?" : "null",
		 AMediaDrm_isCryptoSchemeSupported(widevine, "video/mp4"), AMediaDrm_createByUUID(widevine) ? "?" : "null", AMediaDrm_openSession(NULL, NULL),
		 AMediaCrypto_isCryptoSchemeSupported(widevine), AMediaCrypto_new(widevine, NULL, 0) ? "?" : "null", crc32(0, (const unsigned char *)"123456789", 9),
		 sync_merge("x", -1, -1));
	return out;
}

/* performance hints and headroom: there, and not supported; an input transfer token from Java and back */
static const char *hints(JNIEnv *e, jobject token)
{
	F("libandroid.so", void *, APerformanceHint_getManager, void);
	F("libandroid.so", void *, APerformanceHint_createSession, void *, const int32_t *, size_t, int64_t);
	F("libandroid.so", int64_t, APerformanceHint_getPreferredUpdateRateNanos, void *);
	F("libandroid.so", int, ASystemHealth_getCpuHeadroom, const void *, float *);
	F("libandroid.so", int, ASystemHealth_getGpuHeadroomMinIntervalMillis, int64_t *);
	F("libandroid.so", void *, ACpuHeadroomParams_create, void);
	F("libandroid.so", void, ACpuHeadroomParams_setCalculationWindowMillis, void *, int);
	F("libandroid.so", int, ACpuHeadroomParams_getCalculationWindowMillis, void *);
	F("libandroid.so", void, ACpuHeadroomParams_destroy, void *);
	F("libandroid.so", void *, AInputTransferToken_fromJava, JNIEnv *, jobject);
	F("libandroid.so", jobject, AInputTransferToken_toJava, JNIEnv *, const void *);
	F("libandroid.so", void, AInputTransferToken_release, void *);
	int32_t tid = gettid();
	float f = 0;
	int64_t ms = 0;
	void *m = APerformanceHint_getManager(), *p = ACpuHeadroomParams_create(), *t = AInputTransferToken_fromJava(e, token);
	int w = ACpuHeadroomParams_getCalculationWindowMillis(p);
	ACpuHeadroomParams_setCalculationWindowMillis(p, 500);
	jobject back = AInputTransferToken_toJava(e, t);
	jboolean same = (*e)->CallBooleanMethod(e, token, (*e)->GetMethodID(e, (*e)->GetObjectClass(e, token), "equals", "(Ljava/lang/Object;)Z"), back);
	snprintf(out, sizeof out, "manager %d session %s rate %lld headroom %d %d window %d %d token %d", m != NULL, APerformanceHint_createSession(m, &tid, 1, 16666667) ? "?" : "null",
		 (long long)APerformanceHint_getPreferredUpdateRateNanos(m), ASystemHealth_getCpuHeadroom(p, &f), ASystemHealth_getGpuHeadroomMinIntervalMillis(&ms), w,
		 ACpuHeadroomParams_getCalculationWindowMillis(p), same);
	ACpuHeadroomParams_destroy(p);
	AInputTransferToken_release(t);
	return out;
}

/* hardware buffers: one goes through a socket; what another process changed in it (layout, descriptors) is refused; nobody can
 * shrink the memory under a mapping */
#include <sys/socket.h>
#include <sys/syscall.h>
struct hwdesc { uint32_t width, height, layers, format; uint64_t usage; uint32_t stride, rfu0; uint64_t rfu1; };
struct handle { int version, numFds, numInts, data[]; };
static int forged(int (*recvHandle)(int, void **), const int *ints, int n, const int *fds, int nfds)
{
	int s[2];
	if (socketpair(AF_UNIX, SOCK_STREAM, 0, s)) return -1;
	char ctl[CMSG_SPACE(sizeof(int) * 8)] = {0};
	struct iovec v = {(void *)ints, sizeof(int) * (size_t)n};
	struct msghdr m = {0};
	m.msg_iov = &v; m.msg_iovlen = 1; m.msg_control = ctl; m.msg_controllen = CMSG_SPACE(sizeof(int) * (size_t)nfds);
	struct cmsghdr *c = CMSG_FIRSTHDR(&m);
	c->cmsg_level = SOL_SOCKET; c->cmsg_type = SCM_RIGHTS; c->cmsg_len = CMSG_LEN(sizeof(int) * (size_t)nfds);
	memcpy(CMSG_DATA(c), fds, sizeof(int) * (size_t)nfds);
	void *b = NULL;
	int r = sendmsg(s[0], &m, 0) < 0 ? -2 : recvHandle(s[1], &b);
	close(s[0]); close(s[1]);
	return r == 0 && b ? 1 : 0;
}
static const char *buffers(void)
{
	F("libnativewindow.so", int, AHardwareBuffer_allocate, const struct hwdesc *, void **);
	F("libnativewindow.so", void, AHardwareBuffer_release, void *);
	F("libnativewindow.so", void, AHardwareBuffer_describe, const void *, struct hwdesc *);
	F("libnativewindow.so", int, AHardwareBuffer_lock, void *, uint64_t, int32_t, const void *, void **);
	F("libnativewindow.so", int, AHardwareBuffer_unlock, void *, int32_t *);
	F("libnativewindow.so", int, AHardwareBuffer_sendHandleToUnixSocket, const void *, int);
	F("libnativewindow.so", int, AHardwareBuffer_recvHandleFromUnixSocket, int, void **);
	F("libnativewindow.so", const struct handle *, AHardwareBuffer_getNativeHandle, const void *);
	struct hwdesc d = {64, 32, 1, 1 /* RGBA_8888 */, 3 | 3 << 4 /* CPU */, 0, 0, 0};
	void *a = NULL, *b = NULL, *px = NULL;
	int s[2], same = 0, refused = 0, tried = 0, shrunk = 0;
	if (AHardwareBuffer_allocate(&d, &a) || AHardwareBuffer_lock(a, 3 << 4, -1, NULL, &px)) return "no buffer";
	AHardwareBuffer_describe(a, &d);
	for (uint32_t i = 0; i < d.stride * d.height; i++) ((uint32_t *)px)[i] = i;
	AHardwareBuffer_unlock(a, NULL);
	socketpair(AF_UNIX, SOCK_STREAM, 0, s);
	int r1 = AHardwareBuffer_sendHandleToUnixSocket(a, s[0]), r2 = AHardwareBuffer_recvHandleFromUnixSocket(s[1], &b);
	if (!r1 && !r2 && !AHardwareBuffer_lock(b, 3, -1, NULL, &px)) { same = ((uint32_t *)px)[100] == 100; AHardwareBuffer_unlock(b, NULL); }
	/* the message as it is sent */
	int msg[256], fds[8], nfds = 0;
	char ctl[CMSG_SPACE(sizeof fds)] = {0};
	struct iovec v = {msg, sizeof msg};
	struct msghdr m = {0};
	m.msg_iov = &v; m.msg_iovlen = 1; m.msg_control = ctl; m.msg_controllen = sizeof ctl;
	AHardwareBuffer_sendHandleToUnixSocket(a, s[0]);
	ssize_t got = recvmsg(s[1], &m, 0);
	for (struct cmsghdr *c = CMSG_FIRSTHDR(&m); c; c = CMSG_NXTHDR(&m, c)) if (c->cmsg_type == SCM_RIGHTS) { nfds = (int)((c->cmsg_len - CMSG_LEN(0)) / sizeof(int)); memcpy(fds, CMSG_DATA(c), sizeof(int) * (size_t)nfds); }
	int n = (int)(got / (ssize_t)sizeof(int)), at = 0;
	while (at < n && msg[at] != 0x57434231) at++;
	int unchanged = forged(AHardwareBuffer_recvHandleFromUnixSocket, msg, n, fds, nfds);
	static const struct { int i, value; } change[] = {{2, 1 << 20}, {3, 1 << 20}, {4, 1000}, {5, 0x23}, {11, 1 << 20}, {18, 64}, {8, 1 << 24}, {1, 1}, {14, 1 << 20}};
	for (size_t k = 0; k < sizeof change / sizeof *change && at + 22 <= n; k++) {
		int x[256];
		memcpy(x, msg, sizeof x);
		x[at + change[k].i] = change[k].value;
		tried++; refused += forged(AHardwareBuffer_recvHandleFromUnixSocket, x, n, fds, nfds) == 0;
	}
	for (int k = 0; k < nfds; k++) {   /* a descriptor that can still be cut, one that is none of memory */
		int f[8];
		memcpy(f, fds, sizeof f);
#ifdef __aarch64__
		f[k] = (int)syscall(279 /* memfd_create */, "x", 2 /* MFD_ALLOW_SEALING */);
#else
		f[k] = (int)syscall(319, "x", 2);
#endif
		ftruncate(f[k], 1 << 20);
		tried++; refused += forged(AHardwareBuffer_recvHandleFromUnixSocket, msg, n, f, nfds) == 0;
		close(f[k]);
		f[k] = s[0];
		tried++; refused += forged(AHardwareBuffer_recvHandleFromUnixSocket, msg, n, f, nfds) == 0;
	}
	const struct handle *h = AHardwareBuffer_getNativeHandle(a);
	for (int k = 0; h && k < h->numFds; k++) shrunk |= ftruncate(h->data[k], 0) == 0;
	snprintf(out, sizeof out, "send %d recv %d %s unchanged %d forged %s cut %d", r1, r2, same ? "same" : "other", unchanged, tried > 10 && refused == tried ? "refused" : "ACCEPTED", shrunk);
	if (b) AHardwareBuffer_release(b);
	AHardwareBuffer_release(a);
	return out;
}

/* android/multinetwork.h: the network Java bound the process to (a: its handle), then unbound here */
static const char *procnet(JNIEnv *e, jobject a)
{
	F("libandroid.so", int, android_getprocnetwork, uint64_t *);
	F("libandroid.so", int, android_setprocnetwork, uint64_t);
	const uint64_t java = (uint64_t)(*e)->CallLongMethod(e, a, (*e)->GetMethodID(e, (*e)->FindClass(e, "java/lang/Long"), "longValue", "()J"));
	uint64_t h = 1, h2 = 1;
	const int g = android_getprocnetwork(&h), s = android_setprocnetwork(0), g2 = android_getprocnetwork(&h2);
	snprintf(out, sizeof out, "ndk %d same %d, unbound %d %d %llu", g, java != 0 && h == java, s, g2, (unsigned long long)h2);
	return out;
}

JNIEXPORT jstring JNICALL Java_io_github_jimbambuli_ahl_ndktest_Works_nativeCheck(JNIEnv *e, jclass c, jstring what, jobject a, jobject b)
{
	const char *w = (*e)->GetStringUTFChars(e, what, NULL), *r = "?";
	if (!strcmp(w, "fonts")) r = fonts();
	else if (!strcmp(w, "decode")) r = decode(e, a);
	else if (!strcmp(w, "bitmap")) r = bitmap(e, a);
	else if (!strcmp(w, "sharedmem")) r = sharedmem();
	else if (!strcmp(w, "binder")) r = binder(e, a, (uid_t)(*e)->CallIntMethod(e, b, (*e)->GetMethodID(e, (*e)->FindClass(e, "java/lang/Integer"), "intValue", "()I")));   /* arm64 code in a Flatpak sees the desktop user's as getuid() */
	else if (!strcmp(w, "input")) r = input(e, a, b);
	else if (!strcmp(w, "rest")) r = rest();
	else if (!strcmp(w, "procnet")) r = procnet(e, a);
	else if (!strcmp(w, "signals")) r = signals();
	else if (!strcmp(w, "libc")) r = libc();
	else if (!strcmp(w, "hints")) r = hints(e, a);
	else if (!strcmp(w, "buffers")) r = buffers();
	(*e)->ReleaseStringUTFChars(e, what, w);
	return (*e)->NewStringUTF(e, r);
}

/* the process's shared memory descriptors whose name contains the given one: what a writer reaches through them */
JNIEXPORT jstring JNICALL Java_io_github_jimbambuli_ahl_ndktest_Works_writable(JNIEnv *e, jclass c, jint fd)
{
	char p[64];
	snprintf(p, sizeof p, "/proc/self/fd/%d", fd);
	const char *r = "refused";
	if (mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0) != MAP_FAILED) r = "MAPPED";
	else if (pwrite(fd, "x", 1, 0) == 1) r = "WRITTEN";
	else {
		int w = open(p, 2 /* O_RDWR */);
		if (w >= 0 && mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED, w, 0) != MAP_FAILED) r = "REOPENED AND MAPPED";
		else if (w >= 0 && pwrite(w, "x", 1, 0) == 1) r = "REOPENED AND WRITTEN";
		else if (w >= 0 && ftruncate(w, 1) == 0) r = "REOPENED AND CUT";
		if (w >= 0) close(w);
	}
	return (*e)->NewStringUTF(e, r);
}
/* a read-only mapping of it: made writable, or opened again */
JNIEXPORT jstring JNICALL Java_io_github_jimbambuli_ahl_ndktest_Works_mappedWritable(JNIEnv *e, jclass c, jlong from, jlong to, jstring file)
{
	const char *f = (*e)->GetStringUTFChars(e, file, NULL), *r = "refused";
	int w = open(f, 2 /* O_RDWR */);
	if (mprotect((void *)from, (size_t)(to - from), PROT_READ | PROT_WRITE) == 0) r = "WRITABLE";
	else if (w >= 0 && mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED, w, 0) != MAP_FAILED) r = "REOPENED AND MAPPED";
	(*e)->ReleaseStringUTFChars(e, file, f);
	return (*e)->NewStringUTF(e, r);
}

/* AChoreographer on this thread's looper: frame time and wake-up of n frames, then the period of its refresh rate callback */
#include <time.h>
static int64_t vsyncs[2000];
static int32_t vsyncN, vsyncMax;
static int64_t vsyncPeriod;
static void (*postFrame)(void *, void (*)(int64_t, void *), void *);
static void on_frame(int64_t t, void *chor)
{
	struct timespec now;
	clock_gettime(CLOCK_MONOTONIC, &now);
	vsyncs[2 * vsyncN] = t;
	vsyncs[2 * vsyncN + 1] = now.tv_sec * 1000000000LL + now.tv_nsec;
	if (++vsyncN < vsyncMax)
		postFrame(chor, on_frame, chor);
}
static void on_rate(int64_t period, void *d) { vsyncPeriod = period; }
JNIEXPORT jlongArray JNICALL Java_io_github_jimbambuli_ahl_ndktest_Vsync_frames(JNIEnv *e, jclass c, jint n)
{
	void *lib = dlopen("libandroid.so", RTLD_NOW);
	void *(*prepare)(int) = (void *(*)(int))dlsym(lib, "ALooper_prepare");
	int (*poll)(int, int *, int *, void **) = (int (*)(int, int *, int *, void **))dlsym(lib, "ALooper_pollOnce");
	void *(*get)(void) = (void *(*)(void))dlsym(lib, "AChoreographer_getInstance");
	void (*reg)(void *, void (*)(int64_t, void *), void *) = (void (*)(void *, void (*)(int64_t, void *), void *))dlsym(lib, "AChoreographer_registerRefreshRateCallback");
	postFrame = (void (*)(void *, void (*)(int64_t, void *), void *))dlsym(lib, "AChoreographer_postFrameCallback64");
	prepare(0);
	void *chor = get();
	vsyncN = 0;
	vsyncMax = n;
	reg(chor, on_rate, NULL);
	postFrame(chor, on_frame, chor);
	for (int i = 0; i < 5000 && vsyncN < vsyncMax; i++)
		poll(1000, NULL, NULL, NULL);
	vsyncs[2 * n] = vsyncPeriod;
	jlongArray a = (*e)->NewLongArray(e, 2 * n + 1);
	(*e)->SetLongArrayRegion(e, a, 0, 2 * n + 1, vsyncs);
	return a;
}
