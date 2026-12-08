/*
 * The audio HAL's process, as AOSP's main.cpp of the reference HAL (hardware/interfaces/audio/aidl/default/main.cpp):
 * the config service and one module per module of the audio policy configuration, the primary one on PipeWire
 * (ModulePipeWire). Different on the host: libbinder has
 * no service manager of its own there (BackendUnifiedServiceManager.cpp, hasOutOfProcessServiceManager), so the process
 * connects to the broker's service manager at /dev/socket/rpc_servicemanager itself, and the calls of audioserver come in
 * on that session instead of a kernel binder thread pool. Beside the modules, AOSP's vendor parameter adapter for them
 * (HalAdapterVendorExtension), as a vendor's HAL process would host it.
 */

#define LOG_TAG "AHAL_Main"
#include <android-base/logging.h>
#include <android/binder_manager.h>
#include <android/os/IServiceManager.h>
#include <binder/IServiceManager.h>
#include <binder/Parcel.h>
#include <binder/RpcSession.h>
#include <cstdlib>
#include <ctime>
#include <unistd.h>

#include "core-impl/AudioPolicyConfigXmlConverter.h"
#include "core-impl/ChildInterface.h"
#include "core-impl/Config.h"
#include "core-impl/Module.h"
#include "HalAdapterVendorExtension.h"
#include "ModulePipeWire.h"

namespace android {
// libs/binder/IServiceManager.cpp: the C++ service manager API on an AIDL one
extern sp<IServiceManager> getServiceManagerShimFromAidlServiceManagerForTests(const sp<os::IServiceManager>& sm);
}  // namespace android

using aidl::android::hardware::audio::core::ChildInterface;
using aidl::android::hardware::audio::core::Config;
using aidl::android::hardware::audio::core::Module;
using aidl::android::hardware::audio::core::internal::AudioPolicyConfigXmlConverter;

namespace {
// The service manager's uid (AID_SYSTEM): the identity of the calls it forwards is that of their caller.
constexpr uid_t kServiceManagerUid = 1000;

bool connectServiceManager() {
    using namespace android;
    sp<RpcSession> session = RpcSession::make();
    // AOSP's main gives its thread pool 16 threads (ABinderProcess_setThreadPoolMaxThreadCount(16)): the connections for
    // calls with a reply of every session here (RpcSession::kReplyConnections of kConnections)
    session->setMaxIncomingThreads(RpcSession::kConnections);
    session->setMaxOutgoingConnections(RpcSession::kConnections);
    session->setFileDescriptorTransportMode(RpcSession::FileDescriptorTransportMode::UNIX);
    if (status_t st = session->setupUnixDomainClient("/dev/socket/rpc_servicemanager"); st != OK) {
        LOG(ERROR) << "no service manager: " << statusToString(st);
        return false;
    }
    session->setCallerIdentity(0, kServiceManagerUid);
    session->setTrustForwardedCaller(true);
    Parcel::setDefaultRpcSession(session);
    setDefaultServiceManager(getServiceManagerShimFromAidlServiceManagerForTests(
            os::IServiceManager::asInterface(session->getRootObject())));
    return true;
}

ChildInterface<Module> createModule(const std::string& name, std::unique_ptr<Module::Configuration>&& config) {
    ChildInterface<Module> result;
    auto moduleType = Module::typeFromString(name);
    if (!moduleType.has_value()) {
        LOG(ERROR) << __func__ << ": module type \"" << name << "\" is not supported";
        return result;
    }
    // the primary module on the desktop's sound server, the others (remote submix, stub ...) as the reference HAL has them
    std::shared_ptr<Module> module = *moduleType == Module::Type::DEFAULT
            ? ndk::SharedRefBase::make<aidl::android::hardware::audio::core::ModulePipeWire>(std::move(config))
            : Module::createInstance(*moduleType, std::move(config));
    if (module == nullptr) return result;
    result = std::move(module);
    const std::string moduleFqn = std::string().append(Module::descriptor).append("/").append(name);
    if (AServiceManager_addService(result.getBinder(), moduleFqn.c_str()) != STATUS_OK) {
        LOG(ERROR) << __func__ << ": failed to register service for \"" << moduleFqn << "\"";
        return ChildInterface<Module>();
    }
    return result;
}
}  // namespace

int main() {
    std::srand(std::time(nullptr));   // random values are used in the implementation
    android::base::InitLogging(nullptr, android::base::StderrLogger);
    android::base::SetMinimumLogSeverity(android::base::DEBUG);
    if (!connectServiceManager()) return EXIT_FAILURE;
    LOG(INFO) << "Init for Audio AIDL HAL";

    AudioPolicyConfigXmlConverter audioPolicyConverter{::android::audio_get_audio_policy_config_file()};
    auto config = ndk::SharedRefBase::make<Config>(audioPolicyConverter);
    const std::string configFqn = std::string().append(Config::descriptor).append("/default");
    if (AServiceManager_addService(config->asBinder().get(), configFqn.c_str()) != STATUS_OK) {
        LOG(ERROR) << "failed to register service for \"" << configFqn << "\"";
    }
    auto vendorExtension = ndk::SharedRefBase::make<aidl::android::hardware::audio::core::ahl::HalAdapterVendorExtension>();
    const std::string vendorExtensionFqn =
            std::string().append(aidl::android::media::audio::IHalAdapterVendorExtension::descriptor).append("/default");
    if (AServiceManager_addService(vendorExtension->asBinder().get(), vendorExtensionFqn.c_str()) != STATUS_OK) {
        LOG(ERROR) << "failed to register service for \"" << vendorExtensionFqn << "\"";
    }
    std::vector<ChildInterface<Module>> moduleInstances;
    auto configs(audioPolicyConverter.releaseModuleConfigs());
    for (std::pair<std::string, std::unique_ptr<Module::Configuration>>& configPair : *configs) {
        if (auto instance = createModule(configPair.first, std::move(configPair.second)); instance) {
            moduleInstances.push_back(std::move(instance));
        }
    }
    for (;;) pause();   // the calls come in on the session's threads
}
