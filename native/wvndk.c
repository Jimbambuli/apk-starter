/* wvndk: the NDK pieces libwebviewchromium.so links against (libandroid, libjnigraphics, libmediandk, libaaudio),
 * as one glibc library that bionic_translation maps those names to. Only what the WebView start actually reaches is real:
 *  - ALooper_* (libandroid): Chromium's UI-thread message pump registers its eventfd/timerfd on the thread's Looper.
 *    On Android ALooper is android::Looper, the same object the Java MessageQueue polls. The host libandroid_runtime hides
 *    android::Looper, so this goes through the public Java API on the same Looper:
 *    MessageQueue.addOnFileDescriptorEventListener (probe.ALooperBridge).
 *  - AndroidBitmap_* (libjnigraphics): through the Java Bitmap API (lock = copy out, unlock = copy back).
 *  - AMEDIAFORMAT_KEY_* data symbols (libmediandk), values as in AOSP NdkMediaFormat.cpp.
 * Every other NDK function is left unresolved and bound by bionic_translation's LINKER_DIE_AT_RUNTIME stub, which
 * aborts with the name if it is ever called. */
#define _GNU_SOURCE
#include <jni.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static JavaVM *vm;
static jclass bridge;      /* probe.ALooperBridge */
static jmethodID m_prepare, m_add, m_remove;
static jclass c_bitmap, c_bb;
static jmethodID m_w, m_h, m_rb, m_cfg, m_to, m_from, m_cfgname;

static JNIEnv *env(void)
{
	JNIEnv *e = NULL;
	if ((*vm)->GetEnv(vm, (void **)&e, JNI_VERSION_1_6) != JNI_OK)
		(*vm)->AttachCurrentThread(vm, (void **)&e, NULL);
	return e;
}

/* ---- ALooper ---- */
typedef int (*ALooper_callbackFunc)(int fd, int events, void *data);
typedef struct ALooper { jobject queue; } ALooper; /* global ref of the thread's MessageQueue */
static __thread ALooper *tls_looper;

ALooper *ALooper_prepare(int opts)
{
	(void)opts;
	if (tls_looper)
		return tls_looper;
	JNIEnv *e = env();
	jobject q = (*e)->CallStaticObjectMethod(e, bridge, m_prepare);
	if (!q) {
		fprintf(stderr, "wvndk: ALooper_prepare on a thread without Java Looper\n");
		return NULL;
	}
	ALooper *l = calloc(1, sizeof *l);
	l->queue = (*e)->NewGlobalRef(e, q);
	(*e)->DeleteLocalRef(e, q);
	return tls_looper = l;
}
ALooper *ALooper_forThread(void) { return tls_looper; }
void ALooper_acquire(ALooper *l) { (void)l; }
void ALooper_release(ALooper *l) { (void)l; }
int ALooper_addFd(ALooper *l, int fd, int ident, int events, ALooper_callbackFunc cb, void *data)
{
	/* android::Looper::addFd: with a callback the ident is ignored (POLL_CALLBACK); without one the caller would have
	 * to poll the looper itself, which this bridge does not support */
	if (!l || !cb) {
		fprintf(stderr, "wvndk: ALooper_addFd fd=%d ident=%d without callback: not supported\n", fd, ident);
		return -1;
	}
	JNIEnv *e = env();
	(*e)->CallStaticVoidMethod(e, bridge, m_add, l->queue, fd, events, (jlong)(intptr_t)cb, (jlong)(intptr_t)data);
	return 1;
}
int ALooper_removeFd(ALooper *l, int fd)
{
	if (!l)
		return -1;
	JNIEnv *e = env();
	return (*e)->CallStaticBooleanMethod(e, bridge, m_remove, l->queue, fd) ? 1 : 0;
}
/* ALooperBridge.nCall: the Java listener calls the native callback; return value = keep (1) or unregister (0) */
static jint nCall(JNIEnv *e, jclass c, jlong cb, jlong data, jint fd, jint events)
{
	(void)e; (void)c;
	return ((ALooper_callbackFunc)(intptr_t)cb)(fd, events, (void *)(intptr_t)data);
}

/* ---- AndroidBitmap (android/bitmap.h) ---- */
typedef struct { uint32_t width, height, stride; int32_t format; uint32_t flags; } AndroidBitmapInfo;
enum { FMT_NONE = 0, FMT_RGBA_8888 = 1, FMT_RGB_565 = 4, FMT_A_8 = 8 };
struct lock { struct lock *next; jobject bmp; void *buf; jobject bb; };
static struct lock *locks;

int AndroidBitmap_getInfo(JNIEnv *e, jobject bmp, AndroidBitmapInfo *info)
{
	if (!bmp || !info)
		return -1;
	info->width = (*e)->CallIntMethod(e, bmp, m_w);
	info->height = (*e)->CallIntMethod(e, bmp, m_h);
	info->stride = (*e)->CallIntMethod(e, bmp, m_rb);
	jobject cfg = (*e)->CallObjectMethod(e, bmp, m_cfg);
	jstring n = cfg ? (*e)->CallObjectMethod(e, cfg, m_cfgname) : NULL;
	const char *s = n ? (*e)->GetStringUTFChars(e, n, NULL) : "";
	info->format = !strcmp(s, "ARGB_8888") ? FMT_RGBA_8888 : !strcmp(s, "RGB_565") ? FMT_RGB_565 : !strcmp(s, "ALPHA_8") ? FMT_A_8 : FMT_NONE;
	info->flags = 0;
	if (n)
		(*e)->ReleaseStringUTFChars(e, n, s);
	return 0;
}
int AndroidBitmap_lockPixels(JNIEnv *e, jobject bmp, void **addr)
{
	if (getenv("WVNDK_TRACE"))
		fprintf(stderr, "wvndk: AndroidBitmap_lockPixels\n");
	AndroidBitmapInfo i;
	if (AndroidBitmap_getInfo(e, bmp, &i))
		return -1;
	struct lock *l = calloc(1, sizeof *l);
	size_t n = (size_t)i.stride * i.height;
	l->buf = malloc(n);
	l->bmp = (*e)->NewGlobalRef(e, bmp);
	l->bb = (*e)->NewGlobalRef(e, (*e)->NewDirectByteBuffer(e, l->buf, (jlong)n));
	(*e)->CallVoidMethod(e, bmp, m_to, l->bb);
	l->next = locks; locks = l;
	if (addr)
		*addr = l->buf;
	return 0;
}
int AndroidBitmap_unlockPixels(JNIEnv *e, jobject bmp)
{
	for (struct lock **p = &locks; *p; p = &(*p)->next) {
		struct lock *l = *p;
		if (!(*e)->IsSameObject(e, l->bmp, bmp))
			continue;
		*p = l->next;
		(*e)->CallObjectMethod(e, l->bb, (*e)->GetMethodID(e, c_bb, "rewind", "()Ljava/nio/Buffer;"));
		(*e)->CallVoidMethod(e, bmp, m_from, l->bb);
		(*e)->DeleteGlobalRef(e, l->bb); (*e)->DeleteGlobalRef(e, l->bmp);
		free(l->buf); free(l);
		return 0;
	}
	return -1;
}

/* ---- ASharedMemory (libandroid, android/sharedmem.h) ----
 * Chromium's base::SharedMemory on Android uses it (dlsym, else /dev/ashmem), once android_get_device_api_level()
 * is >= 26 (needs ro.build.version.sdk, see publish_properties). Like AOSP's ashmem with the memfd backend: a sealable memfd. */
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
int ASharedMemory_create(const char *name, size_t size)
{
	int fd = memfd_create(name && *name ? name : "ashmem", MFD_CLOEXEC | MFD_ALLOW_SEALING);
	if (fd < 0)
		return -1;
	if (ftruncate(fd, (off_t)size) < 0) {
		close(fd);
		return -1;
	}
	if (getenv("WVNDK_TRACE"))
		fprintf(stderr, "wvndk: ASharedMemory_create(%s, %zu) -> %d\n", name ? name : "", size, fd);
	return fd;
}
size_t ASharedMemory_getSize(int fd)
{
	struct stat st;
	return fstat(fd, &st) == 0 ? (size_t)st.st_size : 0;
}
/* as AOSP libcutils ashmem.cpp with the memfd backend (memfd_set_prot_region): dropping PROT_WRITE adds
 * F_SEAL_FUTURE_WRITE, so later writable shared mappings fail like on ashmem with a reduced prot mask */
#include <fcntl.h>
int ASharedMemory_setProt(int fd, int prot)
{
	int r = 0;
	if (!(prot & PROT_WRITE))
		r = fcntl(fd, F_ADD_SEALS, F_SEAL_FUTURE_WRITE) < 0 ? -1 : 0;
	if (getenv("WVNDK_TRACE"))
		fprintf(stderr, "wvndk: ASharedMemory_setProt(%d, %d) -> %d\n", fd, prot, r);
	return r;
}

/* ---- android/multinetwork.h (libandroid) ----
 * Chromium resolves names with android_getaddrinfofornetwork (dlsym). One network here (the host's): bionic's
 * getaddrinfo of libc_bio (bionic struct addrinfo layout, freed by the caller with bionic freeaddrinfo). */
struct addrinfo;
int bionic_getaddrinfo(const char *node, const char *service, const struct addrinfo *hints, struct addrinfo **res);
int android_getaddrinfofornetwork(uint64_t network, const char *node, const char *service, const struct addrinfo *hints,
				  struct addrinfo **res)
{
	(void)network;
	int r = bionic_getaddrinfo(node, service, hints, res);
	if (getenv("WVNDK_TRACE"))
		fprintf(stderr, "wvndk: android_getaddrinfofornetwork(%llu, %s) -> %d\n", (unsigned long long)network, node ? node : "", r);
	return r;
}
int android_setsocknetwork(uint64_t network, int fd) { (void)network; (void)fd; return 0; }

/* ---- ASurfaceControl / ASurfaceTransaction (libandroid, android/surface_control.h) ----
 * Chromium dlsym()s them and CHECKs that they exist on SDK >= 29 (belegt: trap after its loader for
 * ASurfaceControl_createFromWindow). There is no SurfaceFlinger: surfaces cannot be created (NULL), transactions
 * are no-ops, fence getters report "no fence" (-1). The software draw path does not use them. */
#define SC_NULL(n) void *n(void) { return NULL; }
#define SC_VOID(n) void n(void) {}
SC_NULL(ASurfaceControl_create) SC_NULL(ASurfaceControl_createFromWindow) SC_VOID(ASurfaceControl_release)
SC_NULL(ASurfaceTransaction_create) SC_VOID(ASurfaceTransaction_delete) SC_VOID(ASurfaceTransaction_apply)
SC_VOID(ASurfaceTransaction_reparent) SC_VOID(ASurfaceTransaction_setBuffer) SC_VOID(ASurfaceTransaction_setBufferDataSpace)
SC_VOID(ASurfaceTransaction_setBufferTransparency) SC_VOID(ASurfaceTransaction_setDamageRegion)
SC_VOID(ASurfaceTransaction_setGeometry) SC_VOID(ASurfaceTransaction_setHdrMetadata_cta861_3)
SC_VOID(ASurfaceTransaction_setHdrMetadata_smpte2086) SC_VOID(ASurfaceTransaction_setOnComplete)
SC_VOID(ASurfaceTransaction_setVisibility) SC_VOID(ASurfaceTransaction_setZOrder)
SC_NULL(ASurfaceTransactionStats_getASurfaceControls) SC_VOID(ASurfaceTransactionStats_releaseASurfaceControls)
int64_t ASurfaceTransactionStats_getLatchTime(void) { return -1; }
int ASurfaceTransactionStats_getPresentFenceFd(void) { return -1; }
int ASurfaceTransactionStats_getPreviousReleaseFenceFd(void) { return -1; }

/* ---- libmediandk data symbols (AOSP frameworks/av/media/ndk/NdkMediaFormat.cpp) ---- */
#define KEY(n, v) const char *AMEDIAFORMAT_KEY_##n = v;
KEY(FRAME_RATE, "frame-rate") KEY(STRIDE, "stride") KEY(SLICE_HEIGHT, "slice-height") KEY(WIDTH, "width")
KEY(HEIGHT, "height") KEY(MIME, "mime") KEY(PROFILE, "profile") KEY(LEVEL, "level")
KEY(I_FRAME_INTERVAL, "i-frame-interval") KEY(COLOR_FORMAT, "color-format") KEY(LATENCY, "latency")
KEY(PRIORITY, "priority") KEY(BITRATE_MODE, "bitrate-mode") KEY(BIT_RATE, "bitrate")
KEY(TEMPORAL_LAYERING, "ts-schema") KEY(COLOR_STANDARD, "color-standard") KEY(COLOR_TRANSFER, "color-transfer")
KEY(COLOR_RANGE, "color-range") KEY(CHANNEL_COUNT, "channel-count") KEY(SAMPLE_RATE, "sample-rate")
KEY(MAX_INPUT_SIZE, "max-input-size") KEY(IS_ADTS, "is-adts")

/* System properties for bionic code: libc_bio keeps them in-process and only knows what the host side publishes
 * (btl_system_property_set, as ATL's SystemProperties does). On a device init loads build.prop for every process;
 * here the same file (/system/build.prop of our sysroot), limited to what native code asks for (libc_bio holds 64):
 * ro.build.version.* (android_get_device_api_level), build type, product/ABI. */
#include <string.h>
bool btl_system_property_set(const char *name, const char *value);
static void publish_properties(void)
{
	FILE *f = fopen("/system/build.prop", "r");
	char l[512];
	int n = 0;
	if (!f)
		return;
	while (fgets(l, sizeof l, f)) {
		char *e = strchr(l, '='), *nl = strchr(l, '\n');
		if (l[0] == '#' || !e)
			continue;
		if (nl)
			*nl = 0;
		*e = 0;
		if (strncmp(l, "ro.build.version.", 17) && strcmp(l, "ro.build.type") && strcmp(l, "ro.debuggable") &&
		    strncmp(l, "ro.product.cpu.", 15) && strcmp(l, "ro.product.model") && strcmp(l, "ro.product.manufacturer") &&
		    strcmp(l, "ro.product.brand") && strcmp(l, "ro.product.device") && strcmp(l, "ro.product.name"))
			continue;
		if (btl_system_property_set(l, e + 1))
			n++;
	}
	fclose(f);
	fprintf(stderr, "wvndk: %d system properties published for bionic code\n", n);
}
/* loaded by probe.D
 (System.loadLibrary) before the app starts, so probe.ALooperBridge (broker.dex) is found */
JNIEXPORT jint JNI_OnLoad(JavaVM *v, void *r)
{
	(void)r;
	vm = v;
	publish_properties();
	JNIEnv *e = env();
	bridge = (*e)->NewGlobalRef(e, (*e)->FindClass(e, "probe/ALooperBridge"));
	m_prepare = (*e)->GetStaticMethodID(e, bridge, "queue", "()Landroid/os/MessageQueue;");
	m_add = (*e)->GetStaticMethodID(e, bridge, "add", "(Landroid/os/MessageQueue;IIJJ)V");
	m_remove = (*e)->GetStaticMethodID(e, bridge, "remove", "(Landroid/os/MessageQueue;I)Z");
	JNINativeMethod nm[] = { { "nCall", "(JJII)I", (void *)nCall } };
	(*e)->RegisterNatives(e, bridge, nm, 1);
	c_bitmap = (*e)->NewGlobalRef(e, (*e)->FindClass(e, "android/graphics/Bitmap"));
	c_bb = (*e)->NewGlobalRef(e, (*e)->FindClass(e, "java/nio/ByteBuffer"));
	m_w = (*e)->GetMethodID(e, c_bitmap, "getWidth", "()I");
	m_h = (*e)->GetMethodID(e, c_bitmap, "getHeight", "()I");
	m_rb = (*e)->GetMethodID(e, c_bitmap, "getRowBytes", "()I");
	m_cfg = (*e)->GetMethodID(e, c_bitmap, "getConfig", "()Landroid/graphics/Bitmap$Config;");
	m_to = (*e)->GetMethodID(e, c_bitmap, "copyPixelsToBuffer", "(Ljava/nio/Buffer;)V");
	m_from = (*e)->GetMethodID(e, c_bitmap, "copyPixelsFromBuffer", "(Ljava/nio/Buffer;)V");
	m_cfgname = (*e)->GetMethodID(e, (*e)->FindClass(e, "java/lang/Enum"), "name", "()Ljava/lang/String;");
	fprintf(stderr, "wvndk: loaded\n");
	return JNI_VERSION_1_6;
}
