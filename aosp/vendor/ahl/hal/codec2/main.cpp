/*
 * AHL's Codec2 HAL: a vendor process of the device build as a device's codec HAL is (AOSP's example: frameworks/av/media/
 * codec2/hal/services/vendor.cpp), AOSP's AIDL ComponentStore unchanged as android.hardware.media.c2.IComponentStore/default
 * over a C2ComponentStore of the c2.ahl.* decoders and encoders. Decoding and encoding is on the GPU through the VA-API
 * helper (native/vaapi.c), which started this process with its control socket (box.sh hal); the store lists the codecs the
 * helper has on this GPU, MediaCodec chooses them by the ranks of /vendor/etc/media_codecs.xml before the c2.android.*
 * ones of media.swcodec.
 *
 * NAMED DEVIATION (AHL draft 7.3 §11, §12.3): the GPU's side of this HAL is a glibc process outside its sandbox, the VA-API
 * helper, which starts it; a device's codec HAL reaches its hardware itself.
 */
#define LOG_TAG "ahl-c2-hal"
#include <android-base/logging.h>
#include <android/binder_manager.h>
#include <android/binder_process.h>
#include <codec2/aidl/ComponentStore.h>
#include <log/log.h>

#include <atomic>

#include "Decoder.h"
#include "Encoder.h"
#include "Vaapi.h"

namespace ahl::codec2 {
namespace {

class Store : public C2ComponentStore {
public:
    Store() : mReflector(std::make_shared<C2ReflectorHelper>()) {
        const uint32_t kinds = VaapiControl::get().kinds();
        for (const DecoderKind& d : decoderKinds())
            if (kinds & (1u << d.kind)) mDecoders.push_back(&d);
        for (const EncoderKind& e : encoderKinds())
            if (kinds & (1u << (AHL_VAAPI_ENCODES + e.kind))) mEncoders.push_back(&e);
    }

    C2String getName() const override { return "ahl.vaapi"; }

    std::vector<std::shared_ptr<const C2Component::Traits>> listComponents() override {
        std::vector<std::shared_ptr<const C2Component::Traits>> out;
        for (const DecoderKind* d : mDecoders) {
            auto t = std::make_shared<C2Component::Traits>();
            t->name = d->name;
            t->domain = C2Component::DOMAIN_VIDEO;
            t->kind = C2Component::KIND_DECODER;
            t->rank = 0x80;   // the hardware's: before the software components (0x200); media_codecs.xml gives the same
            t->mediaType = d->mediaType;
            out.push_back(t);
        }
        for (const EncoderKind* e : mEncoders) {
            auto t = std::make_shared<C2Component::Traits>();
            t->name = e->name;
            t->domain = C2Component::DOMAIN_VIDEO;
            t->kind = C2Component::KIND_ENCODER;
            t->rank = 0x80;
            t->mediaType = e->mediaType;
            out.push_back(t);
        }
        return out;
    }

    c2_status_t createComponent(C2String name, std::shared_ptr<C2Component>* const component) override {
        if (const DecoderKind* d = find(name, mDecoders)) *component = createDecoder(*d, mNextId++, mReflector);
        else if (const EncoderKind* e = find(name, mEncoders)) *component = createEncoder(*e, mNextId++, mReflector);
        else return C2_NOT_FOUND;
        return C2_OK;
    }
    c2_status_t createInterface(C2String name, std::shared_ptr<C2ComponentInterface>* const interface) override {
        if (const DecoderKind* d = find(name, mDecoders)) *interface = createDecoderInterface(*d, mNextId++, mReflector);
        else if (const EncoderKind* e = find(name, mEncoders)) *interface = createEncoderInterface(*e, mNextId++, mReflector);
        else return C2_NOT_FOUND;
        return C2_OK;
    }

    c2_status_t copyBuffer(std::shared_ptr<C2GraphicBuffer>, std::shared_ptr<C2GraphicBuffer>) override { return C2_OMITTED; }
    c2_status_t query_sm(const std::vector<C2Param*>& stack, const std::vector<C2Param::Index>& heap,
                         std::vector<std::unique_ptr<C2Param>>* const) const override {
        return stack.empty() && heap.empty() ? C2_OK : C2_BAD_INDEX;
    }
    c2_status_t config_sm(const std::vector<C2Param*>& params, std::vector<std::unique_ptr<C2SettingResult>>* const) override {
        return params.empty() ? C2_OK : C2_BAD_INDEX;
    }
    std::shared_ptr<C2ParamReflector> getParamReflector() const override { return mReflector; }
    c2_status_t querySupportedParams_nb(std::vector<std::shared_ptr<C2ParamDescriptor>>* const) const override { return C2_OK; }
    c2_status_t querySupportedValues_sm(std::vector<C2FieldSupportedValuesQuery>& fields) const override {
        return fields.empty() ? C2_OK : C2_BAD_INDEX;
    }

private:
    template <typename K>
    static const K* find(const C2String& name, const std::vector<const K*>& kinds) {
        for (const K* k : kinds)
            if (name == k->name) return k;
        return nullptr;
    }

    const std::shared_ptr<C2ReflectorHelper> mReflector;
    std::vector<const DecoderKind*> mDecoders;
    std::vector<const EncoderKind*> mEncoders;
    std::atomic<c2_node_id_t> mNextId{1};
};

}  // namespace
}  // namespace ahl::codec2

int main() {
    android::base::InitLogging(nullptr, android::base::LogdLogger());
    ABinderProcess_setThreadPoolMaxThreadCount(8);   // as vendor.cpp (kThreadCount)
    ABinderProcess_startThreadPool();
    using aidl::android::hardware::media::c2::IComponentStore;
    std::shared_ptr<IComponentStore> store = ndk::SharedRefBase::make<aidl::android::hardware::media::c2::utils::ComponentStore>(
            std::make_shared<ahl::codec2::Store>());
    const std::string name = std::string(IComponentStore::descriptor) + "/default";
    if (AServiceManager_addService(store->asBinder().get(), name.c_str()) != EX_NONE) {
        LOG(ERROR) << "cannot register " << name;
        return 1;
    }
    LOG(INFO) << name << " registered";
    ABinderProcess_joinThreadPool();
    return 1;
}
