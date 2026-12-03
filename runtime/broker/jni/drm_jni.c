/* libdrmframework_jni for android.drm.DrmManagerClient (System.loadLibrary in its static block): the answers of AOSP's
 * DrmManager (frameworks/av/drm/drmserver) on a device with no DRM plug-in, as there is no DRM scheme here
 * (data/jni-exceptions.txt: MediaDrm). Nothing can handle a file, there is no support info, no rights, no conversion.
 * MediaProvider's scanner (ModernMediaScanner) makes a DrmManagerClient and asks it for its support info. */
#include <jni.h>
#include <stdint.h>

#define DRM_ERROR_UNKNOWN (-2000)          /* drm_framework_common.h */
#define RIGHTS_INVALID 1                   /* RightsStatus::RIGHTS_INVALID */
#define OBJECT_UNKNOWN 0                   /* DrmObjectType::UNKNOWN */

static int32_t next_id = 1;
/* DrmManagerClientImpl::addUniqueId: an id per client (the Java object releases it) */
static jint initialize(JNIEnv* e, jobject o) { return __atomic_fetch_add(&next_id, 1, __ATOMIC_RELAXED); }
static void nothing_i(JNIEnv* e, jobject o, jint id) {}
static void set_listeners(JNIEnv* e, jobject o, jint id, jobject w) {}
static void install_engine(JNIEnv* e, jobject o, jint id, jstring path) {}
static jobject null_is(JNIEnv* e, jobject o, jint id, jstring path, jint usage) { return NULL; }
static jobject null_s(JNIEnv* e, jobject o, jint id, jstring path) { return NULL; }
static jboolean can_handle(JNIEnv* e, jobject o, jint id, jstring path, jstring mime) { return JNI_FALSE; }
static jobject null_o(JNIEnv* e, jobject o, jint id, jobject info) { return NULL; }
static jint save_rights(JNIEnv* e, jobject o, jint id, jobject rights, jstring path, jstring cpath) { return DRM_ERROR_UNKNOWN; }
static jint object_type(JNIEnv* e, jobject o, jint id, jstring path, jstring mime) { return OBJECT_UNKNOWN; }
/* DrmManager::getOriginalMimeType without a plug-in for the path: the empty string */
static jstring original_mime(JNIEnv* e, jobject o, jint id, jstring path, jobject fd) { return (*e)->NewStringUTF(e, ""); }
static jint rights_status(JNIEnv* e, jobject o, jint id, jstring path, jint action) { return RIGHTS_INVALID; }
static jint remove_rights(JNIEnv* e, jobject o, jint id, jstring path) { return DRM_ERROR_UNKNOWN; }
static jint remove_all(JNIEnv* e, jobject o, jint id) { return DRM_ERROR_UNKNOWN; }
/* DrmManager::openConvertSession without a plug-in for the type: convert id -1 */
static jint open_convert(JNIEnv* e, jobject o, jint id, jstring mime) { return -1; }
static jobject convert(JNIEnv* e, jobject o, jint id, jint cid, jbyteArray in) { return NULL; }
static jobject close_convert(JNIEnv* e, jobject o, jint id, jint cid) { return NULL; }
static jobjectArray support_info(JNIEnv* e, jobject o, jint id) {
    jclass c = (*e)->FindClass(e, "android/drm/DrmSupportInfo");
    return c ? (*e)->NewObjectArray(e, 0, c, NULL) : NULL;
}

static const JNINativeMethod M[] = {
    {"_initialize", "()I", (void*) initialize},
    {"_setListeners", "(ILjava/lang/Object;)V", (void*) set_listeners},
    {"_release", "(I)V", (void*) nothing_i},
    {"_installDrmEngine", "(ILjava/lang/String;)V", (void*) install_engine},
    {"_getConstraints", "(ILjava/lang/String;I)Landroid/content/ContentValues;", (void*) null_is},
    {"_getMetadata", "(ILjava/lang/String;)Landroid/content/ContentValues;", (void*) null_s},
    {"_canHandle", "(ILjava/lang/String;Ljava/lang/String;)Z", (void*) can_handle},
    {"_processDrmInfo", "(ILandroid/drm/DrmInfo;)Landroid/drm/DrmInfoStatus;", (void*) null_o},
    {"_acquireDrmInfo", "(ILandroid/drm/DrmInfoRequest;)Landroid/drm/DrmInfo;", (void*) null_o},
    {"_saveRights", "(ILandroid/drm/DrmRights;Ljava/lang/String;Ljava/lang/String;)I", (void*) save_rights},
    {"_getDrmObjectType", "(ILjava/lang/String;Ljava/lang/String;)I", (void*) object_type},
    {"_getOriginalMimeType", "(ILjava/lang/String;Ljava/io/FileDescriptor;)Ljava/lang/String;", (void*) original_mime},
    {"_checkRightsStatus", "(ILjava/lang/String;I)I", (void*) rights_status},
    {"_removeRights", "(ILjava/lang/String;)I", (void*) remove_rights},
    {"_removeAllRights", "(I)I", (void*) remove_all},
    {"_openConvertSession", "(ILjava/lang/String;)I", (void*) open_convert},
    {"_convertData", "(II[B)Landroid/drm/DrmConvertedStatus;", (void*) convert},
    {"_closeConvertSession", "(II)Landroid/drm/DrmConvertedStatus;", (void*) close_convert},
    {"_getAllSupportInfo", "(I)[Landroid/drm/DrmSupportInfo;", (void*) support_info},
};

JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void* r) {
    JNIEnv* e;
    if ((*vm)->GetEnv(vm, (void**) &e, JNI_VERSION_1_6) != JNI_OK) return -1;
    jclass c = (*e)->FindClass(e, "android/drm/DrmManagerClient");
    if (!c || (*e)->RegisterNatives(e, c, M, sizeof M / sizeof M[0]) != 0) return -1;
    return JNI_VERSION_1_6;
}
