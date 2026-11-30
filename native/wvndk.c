/* wvndk: the NDK pieces libwebviewchromium.so links against (libandroid, libjnigraphics, libmediandk, libaaudio),
 * as one glibc library that bionic_translation maps those names to. Only what the WebView start actually reaches is real:
 *  - ALooper_* and most of libandroid come from AOSP's own sources in the host libandroid_runtime (DT_NEEDED,
 *    frameworks-base-0010): ALooper is the android::Looper the Java MessageQueue polls, as on Android.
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
static jclass c_bitmap, c_bb;
static jmethodID m_w, m_h, m_rb, m_cfg, m_to, m_from, m_cfgname;

static JNIEnv *env(void)
{
	JNIEnv *e = NULL;
	if ((*vm)->GetEnv(vm, (void **)&e, JNI_VERSION_1_6) != JNI_OK)
		(*vm)->AttachCurrentThread(vm, (void **)&e, NULL);
	return e;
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

/* ---- ASensorManager (libandroid, android/sensor.h) ----
 * On the broker's SensorService through probe.SensorClient (broker/src/probe; frameworks/base/native/android/sensor.cpp and
 * libsensor on a device). Takes precedence over the stubs of the host libandroid_runtime (frameworks-base-0010): this library
 * is searched first. Events are ASensorEvents on a SOCK_SEQPACKET socket. Without SensorClient (no broker): no sensors. */
#include <errno.h>
#include <poll.h>
#include <pthread.h>
#include <sys/socket.h>
typedef struct ALooper ALooper;
int ALooper_addFd(ALooper *looper, int fd, int ident, int events, int (*cb)(int, int, void *), void *data);
int ALooper_removeFd(ALooper *looper, int fd);
struct ASensor { int handle, type, min_delay, flags; float resolution; char *name, *vendor, *string_type; };
struct ASensorEventQueue { jlong id; int fd; ALooper *looper; };
typedef struct ASensor ASensor;
typedef struct ASensorEventQueue ASensorEventQueue;
static jclass c_sc;
static ASensor *sensors;
static ASensor const **sensor_list;
static int nsensors;
static pthread_once_t sensors_once = PTHREAD_ONCE_INIT;

static char *jdup(JNIEnv *e, jobjectArray a, int i)
{
	jstring s = (*e)->GetObjectArrayElement(e, a, i);
	const char *c = (*e)->GetStringUTFChars(e, s, NULL);
	char *r = strdup(c);
	(*e)->ReleaseStringUTFChars(e, s, c);
	(*e)->DeleteLocalRef(e, s);
	return r;
}
static void load_sensors(void)
{
	JNIEnv *e = env();
	if (c_sc) {
		jintArray ji = (*e)->CallStaticObjectMethod(e, c_sc, (*e)->GetStaticMethodID(e, c_sc, "ndkInts", "()[I"));
		jobjectArray jn = (*e)->CallStaticObjectMethod(e, c_sc, (*e)->GetStaticMethodID(e, c_sc, "ndkNames", "()[Ljava/lang/String;"));
		nsensors = (*e)->GetArrayLength(e, ji) / 5;
		sensors = calloc(nsensors + 1, sizeof *sensors);
		jint *v = (*e)->GetIntArrayElements(e, ji, NULL);
		for (int i = 0; i < nsensors; i++) {
			ASensor *s = &sensors[i];
			s->handle = v[5 * i]; s->type = v[5 * i + 1]; s->min_delay = v[5 * i + 2]; s->flags = v[5 * i + 3];
			memcpy(&s->resolution, &v[5 * i + 4], 4);
			s->name = jdup(e, jn, 3 * i); s->vendor = jdup(e, jn, 3 * i + 1); s->string_type = jdup(e, jn, 3 * i + 2);
		}
		(*e)->ReleaseIntArrayElements(e, ji, v, JNI_ABORT);
		(*e)->DeleteLocalRef(e, ji); (*e)->DeleteLocalRef(e, jn);
	}
	sensor_list = calloc(nsensors + 1, sizeof *sensor_list);
	for (int i = 0; i < nsensors; i++)
		sensor_list[i] = &sensors[i];
}
static int sensor_call(const char *m, const char *sig, jlong a, jint b, jint c)
{
	JNIEnv *e = env();
	return (*e)->CallStaticIntMethod(e, c_sc, (*e)->GetStaticMethodID(e, c_sc, m, sig), a, b, c);
}
void *ASensorManager_getInstanceForPackage(const char *pkg) { static int instance; return &instance; }
void *ASensorManager_getInstance(void) { return ASensorManager_getInstanceForPackage(NULL); }
int ASensorManager_getSensorList(void *m, ASensor const *const **list)
{
	if (!m)
		return -EINVAL;
	pthread_once(&sensors_once, load_sensors);
	if (list)
		*list = sensor_list;
	return nsensors;
}
ssize_t ASensorManager_getDynamicSensorList(void *m, ASensor const *const **list)
{
	static ASensor const *none[1];
	if (!m)
		return -EINVAL;
	if (list)
		*list = none;
	return 0;
}
ASensor const *ASensorManager_getDefaultSensorEx(void *m, int type, _Bool wakeup)
{
	pthread_once(&sensors_once, load_sensors);
	for (int i = 0; m && i < nsensors; i++)
		if (sensors[i].type == type && (sensors[i].flags & 1) == wakeup)
			return &sensors[i];
	return NULL;
}
/* SensorManager::getDefaultSensor: the wake-up one for proximity (and the types there are none of), else the other */
ASensor const *ASensorManager_getDefaultSensor(void *m, int type) { return ASensorManager_getDefaultSensorEx(m, type, type == 8); }
ASensorEventQueue *ASensorManager_createEventQueue(void *m, ALooper *looper, int ident, int (*cb)(int, int, void *), void *data)
{
	JNIEnv *e = env();
	if (!m || !looper || !c_sc)
		return NULL;
	jstring pkg = (*e)->NewStringUTF(e, "");
	jlong id = (*e)->CallStaticLongMethod(e, c_sc, (*e)->GetStaticMethodID(e, c_sc, "open", "(Ljava/lang/String;)J"), pkg);
	(*e)->DeleteLocalRef(e, pkg);
	if (!id)
		return NULL;
	ASensorEventQueue *q = calloc(1, sizeof *q);
	q->id = id; q->looper = looper;
	q->fd = sensor_call("ndkFd", "(J)I", id, 0, 0);
	ALooper_addFd(looper, q->fd, ident, 1 /* ALOOPER_EVENT_INPUT */, cb, data);
	return q;
}
int ASensorManager_destroyEventQueue(void *m, ASensorEventQueue *q)
{
	if (!m || !q)
		return -EINVAL;
	JNIEnv *e = env();
	ALooper_removeFd(q->looper, q->fd);
	(*e)->CallStaticVoidMethod(e, c_sc, (*e)->GetStaticMethodID(e, c_sc, "close", "(J)V"), q->id);
	free(q);
	return 0;
}
int ASensorEventQueue_registerSensor(ASensorEventQueue *q, ASensor const *s, int32_t us, int64_t latency)
{
	if (!q || !s || us < 0 || latency < 0)
		return -EINVAL;
	return sensor_call("enable", "(JII)I", q->id, s->handle, us);
}
int ASensorEventQueue_enableSensor(ASensorEventQueue *q, ASensor const *s)
{
	return ASensorEventQueue_registerSensor(q, s, 200000 /* SENSOR_DELAY_NORMAL, as SensorEventQueue::enableSensor */, 0);
}
int ASensorEventQueue_setEventRate(ASensorEventQueue *q, ASensor const *s, int32_t us) { return ASensorEventQueue_registerSensor(q, s, us, 0); }
int ASensorEventQueue_disableSensor(ASensorEventQueue *q, ASensor const *s)
{
	return !q || !s ? -EINVAL : sensor_call("disable", "(JI)I", q->id, s->handle, 0);
}
int ASensorEventQueue_hasEvents(ASensorEventQueue *q)
{
	if (!q)
		return -EINVAL;
	struct pollfd p = {q->fd, POLLIN, 0};
	int n = poll(&p, 1, 0);
	return n < 0 ? -errno : n && !(p.revents & POLLIN) ? -1 : n;
}
ssize_t ASensorEventQueue_getEvents(ASensorEventQueue *q, void *events, size_t count)
{
	size_t n = 0;
	if (!q || !events)
		return -EINVAL;
	while (n < count && recv(q->fd, (char *)events + n * 104, 104 /* sizeof(ASensorEvent) */, MSG_DONTWAIT) == 104)
		n++;
	return n ? (ssize_t)n : -EAGAIN;
}
int ASensorEventQueue_requestAdditionalInfoEvents(ASensorEventQueue *q, _Bool enable) { return q ? 0 : -EINVAL; }
const char *ASensor_getName(ASensor const *s) { return s ? s->name : NULL; }
const char *ASensor_getVendor(ASensor const *s) { return s ? s->vendor : NULL; }
int ASensor_getType(ASensor const *s) { return s ? s->type : -1 /* ASENSOR_TYPE_INVALID */; }
float ASensor_getResolution(ASensor const *s) { return s ? s->resolution : __builtin_nanf(""); }
int ASensor_getMinDelay(ASensor const *s) { return s ? s->min_delay : (int)0x80000000 /* ASENSOR_DELAY_INVALID */; }
int ASensor_getFifoMaxEventCount(ASensor const *s) { return s ? 0 : -1; }
int ASensor_getFifoReservedEventCount(ASensor const *s) { return s ? 0 : -1; }
const char *ASensor_getStringType(ASensor const *s) { return s ? s->string_type : NULL; }
int ASensor_getReportingMode(ASensor const *s) { return s ? s->flags >> 1 & 7 : -1; }
_Bool ASensor_isWakeUpSensor(ASensor const *s) { return s && (s->flags & 1); }
int ASensor_getHandle(ASensor const *s) { return s ? s->handle : -1; }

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
/* loaded by probe.D (System.loadLibrary) before the app starts */
JNIEXPORT jint JNI_OnLoad(JavaVM *v, void *r)
{
	(void)r;
	vm = v;
	publish_properties();
	JNIEnv *e = env();
	c_bitmap = (*e)->NewGlobalRef(e, (*e)->FindClass(e, "android/graphics/Bitmap"));
	c_bb = (*e)->NewGlobalRef(e, (*e)->FindClass(e, "java/nio/ByteBuffer"));
	m_w = (*e)->GetMethodID(e, c_bitmap, "getWidth", "()I");
	m_h = (*e)->GetMethodID(e, c_bitmap, "getHeight", "()I");
	m_rb = (*e)->GetMethodID(e, c_bitmap, "getRowBytes", "()I");
	m_cfg = (*e)->GetMethodID(e, c_bitmap, "getConfig", "()Landroid/graphics/Bitmap$Config;");
	m_to = (*e)->GetMethodID(e, c_bitmap, "copyPixelsToBuffer", "(Ljava/nio/Buffer;)V");
	m_from = (*e)->GetMethodID(e, c_bitmap, "copyPixelsFromBuffer", "(Ljava/nio/Buffer;)V");
	m_cfgname = (*e)->GetMethodID(e, (*e)->FindClass(e, "java/lang/Enum"), "name", "()Ljava/lang/String;");
	jclass sc = (*e)->FindClass(e, "probe/SensorClient");
	if (sc)
		c_sc = (*e)->NewGlobalRef(e, sc);
	else
		(*e)->ExceptionClear(e);
	fprintf(stderr, "wvndk: loaded\n");
	return JNI_VERSION_1_6;
}
