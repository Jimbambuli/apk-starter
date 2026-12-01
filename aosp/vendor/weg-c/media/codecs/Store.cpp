// The codecs of the codec layer as Codec2 component stores
#define LOG_TAG "wegc-codecs"
#include <C2Component.h>
#include <dlfcn.h>
#include <log/log.h>
#include <util/C2InterfaceHelper.h>

#include <atomic>

#include "Component.h"
#include "wegc_codecs.h"

namespace wegc {

const Codecs& codecs() {
    static const Codecs* c = [] {
        auto* c = new Codecs;
        void* h = dlopen("libwegc_media.so", RTLD_NOW);
        if (h == nullptr) {
            ALOGE("no codecs: %s", dlerror());
            return c;
        }
        auto get = [h](auto& f, const char* name) { f = reinterpret_cast<std::remove_reference_t<decltype(f)>>(dlsym(h, name)); };
        get(c->open, "wegc_codec_open");
        get(c->process, "wegc_codec_process");
        get(c->encode, "wegc_codec_encode");
        get(c->drain, "wegc_codec_drain");
        get(c->flush, "wegc_codec_flush");
        get(c->close, "wegc_codec_close");
        get(c->requestKey, "wegc_codec_request_key");
        get(c->setBitrate, "wegc_codec_set_bitrate");
        get(c->copy, "wegc_frame_copy");
        get(c->blit, "wegc_frame_blit");
        decltype(&wegc_codec_list) list = nullptr;
        get(list, "wegc_codec_list");
        const wegc_codec_desc* d = nullptr;
        const int n = list ? list(&d) : 0;
        c->list.assign(d, d + n);
        return c;
    }();
    return *c;
}

namespace {

class Store : public C2ComponentStore {
public:
    explicit Store(bool hardware) : mHardware(hardware), mReflector(std::make_shared<C2ReflectorHelper>()) {}

    C2String getName() const override { return mHardware ? "wegc.vaapi" : "wegc.software"; }

    std::vector<std::shared_ptr<const C2Component::Traits>> listComponents() override {
        std::vector<std::shared_ptr<const C2Component::Traits>> out;
        uint32_t i = 0;
        for (const wegc_codec_desc& d : codecs().list) {
            i++;
            if (!!d.hw != mHardware) continue;
            auto t = std::make_shared<C2Component::Traits>();
            t->name = d.name;
            t->domain = d.video ? C2Component::DOMAIN_VIDEO : C2Component::DOMAIN_AUDIO;
            t->kind = d.encoder ? C2Component::KIND_ENCODER : C2Component::KIND_DECODER;
            t->rank = (mHardware ? 0x80 : 0x200) + i;
            t->mediaType = d.mime;
            out.push_back(t);
        }
        return out;
    }

    c2_status_t createComponent(C2String name, std::shared_ptr<C2Component>* const component) override {
        const wegc_codec_desc* d = find(name);
        if (d == nullptr) return C2_NOT_FOUND;
        *component = wegc::createComponent(sNextId++, std::make_shared<Interface>(mReflector, *d));
        return C2_OK;
    }
    c2_status_t createInterface(C2String name, std::shared_ptr<C2ComponentInterface>* const interface) override {
        const wegc_codec_desc* d = find(name);
        if (d == nullptr) return C2_NOT_FOUND;
        *interface = std::make_shared<android::SimpleInterface<Interface>>(d->name, sNextId++, std::make_shared<Interface>(mReflector, *d));
        return C2_OK;
    }

    c2_status_t copyBuffer(std::shared_ptr<C2GraphicBuffer>, std::shared_ptr<C2GraphicBuffer>) override { return C2_OMITTED; }
    c2_status_t query_sm(const std::vector<C2Param*>& stack, const std::vector<C2Param::Index>& heap, std::vector<std::unique_ptr<C2Param>>* const) const override {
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
    const bool mHardware;
    const std::shared_ptr<C2ReflectorHelper> mReflector;
    inline static std::atomic<c2_node_id_t> sNextId{1};

    const wegc_codec_desc* find(const C2String& name) const {
        for (const wegc_codec_desc& d : codecs().list)
            if (!!d.hw == mHardware && name == d.name) return &d;
        return nullptr;
    }
};

}  // namespace

std::shared_ptr<C2ComponentStore> createCodecStore(bool hardware) { return std::make_shared<Store>(hardware); }

}  // namespace wegc
