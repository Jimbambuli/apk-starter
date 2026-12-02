// The services AOSP's media libraries look for, in the process: the Codec2 stores (codecs/) as their AIDL service, and of
// mediaserver what has no other part here: the codec list, metadata retrievers and recorders. There are no metrics.
#define LOG_TAG "wegc-media"
#include <aidl/android/media/BnResourceManagerService.h>
#include <android_util_Binder.h>
#include <android/binder_manager.h>
#include <codec2/aidl/ComponentStore.h>
#include <media/IMediaHTTPService.h>
#include <media/IMediaMetadataRetriever.h>
#include <media/IMediaPlayer.h>
#include <media/IMediaPlayerService.h>
#include <media/IMediaRecorder.h>
#include <media/IRemoteDisplay.h>
#include <media/stagefright/MediaCodecList.h>
#include <string.h>

#include <drm/DrmManagerClient.h>

#include "MediaPlayerFactory.h"
#include "MediaRecorderClient.h"
#include "MetadataRetrieverClient.h"
#include "wegc_codecs.h"

JNIEnv* wegcJniEnv();   // Jni.cpp

namespace android {

// MetadataRetrieverClient is MediaPlayerService's friend
class MediaPlayerService : public BnMediaPlayerService {
public:
    void removeMediaRecorderClient(const wp<MediaRecorderClient>&);

private:
    // a recorder of this process: MediaRecorder calls it directly, not through mediaserver's binder, which hands
    // getMetrics' reply back at its start (BBinder::transact); android_media_MediaRecorder reads it from there
    class Recorder : public MediaRecorderClient {
    public:
        Recorder(const sp<MediaPlayerService>& s, const content::AttributionSourceState& who) : MediaRecorderClient(s, who) {}
        status_t getMetrics(Parcel* reply) override {
            const status_t r = MediaRecorderClient::getMetrics(reply);
            reply->setDataPosition(0);
            return r;
        }
    };
    sp<IMediaRecorder> createMediaRecorder(const content::AttributionSourceState& who) override { return new Recorder(this, who); }
    sp<IMediaMetadataRetriever> createMetadataRetriever() override { return new MetadataRetrieverClient(getpid()); }
    sp<IMediaPlayer> create(const sp<IMediaPlayerClient>&, audio_session_t, const content::AttributionSourceState&) override {
        return nullptr;
    }
    sp<IMediaCodecList> getCodecList() const override { return MediaCodecList::getLocalInstance(); }
    sp<IRemoteDisplay> listenForRemoteDisplay(const String16&, const sp<IRemoteDisplayClient>&, const String8&) override {
        return nullptr;
    }
    void addBatteryData(uint32_t) override {}
    status_t pullBatteryData(Parcel*) override { return INVALID_OPERATION; }
};

void MediaPlayerService::removeMediaRecorderClient(const wp<MediaRecorderClient>&) {}

sp<IBinder> wegcMediaService() {
    static sp<MediaPlayerService> service = sp<MediaPlayerService>::make();
    return IInterface::asBinder(service);
}

}  // namespace android

namespace {

using C2Service = ::aidl::android::hardware::media::c2::utils::ComponentStore;
constexpr char kC2Prefix[] = "android.hardware.media.c2.IComponentStore/";

// "software": FFmpeg's codecs (MediaCodecInfo.isSoftwareOnly); "default": VA-API
AIBinder* c2Service(const char* name) {
    static std::shared_ptr<C2Service> software =
            ::ndk::SharedRefBase::make<C2Service>(wegc::createCodecStore(false /* hardware */));
    static std::shared_ptr<C2Service> hardware =
            ::ndk::SharedRefBase::make<C2Service>(wegc::createCodecStore(true));
    const std::shared_ptr<C2Service>& service = strcmp(name, "software") == 0 ? software : hardware;
    const ::ndk::SpAIBinder binder = service->asBinder();
    AIBinder_incStrong(binder.get());
    return binder.get();
}

// the codecs are of this process only: nothing to share out between processes, nothing to reclaim
using namespace ::aidl::android::media;
class Resources : public BnResourceManagerService {
    using Ok = ::ndk::ScopedAStatus;
    Ok config(const std::vector<MediaResourcePolicyParcel>&) override { return Ok::ok(); }
    Ok addResource(const ClientInfoParcel&, const std::shared_ptr<IResourceManagerClient>&, const std::vector<MediaResourceParcel>&) override {
        return Ok::ok();
    }
    Ok updateResource(const ClientInfoParcel&, const std::vector<MediaResourceParcel>&) override { return Ok::ok(); }
    Ok removeResource(const ClientInfoParcel&, const std::vector<MediaResourceParcel>&) override { return Ok::ok(); }
    Ok removeClient(const ClientInfoParcel&) override { return Ok::ok(); }
    Ok reclaimResource(const ClientInfoParcel&, const std::vector<MediaResourceParcel>&, bool* ok) override {
        *ok = false;
        return Ok::ok();
    }
    Ok overridePid(int, int) override { return Ok::ok(); }
    Ok overrideProcessInfo(const std::shared_ptr<IResourceManagerClient>&, int, int, int) override { return Ok::ok(); }
    Ok markClientForPendingRemoval(const ClientInfoParcel&) override { return Ok::ok(); }
    Ok reclaimResourcesFromClientsPendingRemoval(int) override { return Ok::ok(); }
    Ok notifyClientCreated(const ClientInfoParcel&) override { return Ok::ok(); }
    Ok notifyClientStarted(const ClientConfigParcel&) override { return Ok::ok(); }
    Ok notifyClientStopped(const ClientConfigParcel&) override { return Ok::ok(); }
    Ok notifyClientConfigChanged(const ClientConfigParcel&) override { return Ok::ok(); }
    Ok getMediaResourceUsageReport(std::vector<MediaResourceParcel>*) override { return Ok::ok(); }
};
AIBinder* resources() {
    static std::shared_ptr<Resources> service = ::ndk::SharedRefBase::make<Resources>();
    static const ::ndk::SpAIBinder binder = service->asBinder();
    AIBinder_incStrong(binder.get());
    return binder.get();
}

}  // namespace

// instead of AServiceManager_* in these libraries (Android.bp)
extern "C" AIBinder* wegcMedia_waitForService(const char* name) {
    if (strncmp(name, kC2Prefix, sizeof kC2Prefix - 1) == 0) return c2Service(name + sizeof kC2Prefix - 1);
    if (strcmp(name, "media.resource_manager") == 0) return resources();
    return nullptr;
}

extern "C" bool wegcMedia_isDeclared(const char* name) { return strncmp(name, kC2Prefix, sizeof kC2Prefix - 1) == 0; }

extern "C" void wegcMedia_forEachDeclaredInstance(const char* interface, void* context, void (*callback)(const char*, void*)) {
    if (strcmp(interface, "android.hardware.media.c2.IComponentStore") != 0) return;
    callback("default", context);
    callback("software", context);
}

namespace android {

// instead of IServiceManager (Android.bp)
sp<IBinder> wegcCameraService() {
    JNIEnv* env = wegcJniEnv();
    jclass c = env->FindClass("android/os/ServiceManager");
    jstring name = env->NewStringUTF("media.camera");
    jobject b = env->CallStaticObjectMethod(c, env->GetStaticMethodID(c, "getService", "(Ljava/lang/String;)Landroid/os/IBinder;"), name);
    sp<IBinder> service;
    if (env->ExceptionCheck()) env->ExceptionClear();
    else if (b != nullptr) service = ibinderForJavaObject(env, b);
    env->DeleteLocalRef(b);
    env->DeleteLocalRef(name);
    env->DeleteLocalRef(c);
    return service;
}

// what plays a file here, as far as metadata retrievers ask
player_type MediaPlayerFactory::getPlayerType(const sp<IMediaPlayer>&, const char*) { return NU_PLAYER; }
player_type MediaPlayerFactory::getPlayerType(const sp<IMediaPlayer>&, int, int64_t, int64_t) { return NU_PLAYER; }
player_type MediaPlayerFactory::getPlayerType(const sp<IMediaPlayer>&, const sp<DataSource>&) { return NU_PLAYER; }

// no DRM manager
class DrmManagerClientImpl : public RefBase {};
DrmManagerClient::DrmManagerClient() : mUniqueId(0), mDrmManagerClientImpl(nullptr) {}
DrmManagerClient::~DrmManagerClient() {}
sp<DecryptHandle> DrmManagerClient::openDecryptSession(int, off64_t, off64_t, const char*) { return nullptr; }
sp<DecryptHandle> DrmManagerClient::openDecryptSession(const char*, const char*) { return nullptr; }
sp<DecryptHandle> DrmManagerClient::openDecryptSession(const DrmBuffer&, const String8&) { return nullptr; }
status_t DrmManagerClient::closeDecryptSession(sp<DecryptHandle>&) { return INVALID_OPERATION; }
ssize_t DrmManagerClient::pread(sp<DecryptHandle>&, void*, ssize_t, off64_t) { return -1; }

}  // namespace android
