#define LOG_TAG "AHAL_AppBuses"
#include <aidl/android/content/pm/IPackageManagerNative.h>
#include <android-base/logging.h>
#include <android/binder_manager.h>
#include <map>
#include <mutex>

#include "AppBuses.h"

namespace aidl::android::hardware::audio::core::ahl {

namespace {
std::mutex gLock;
std::map<std::string, int32_t> gAppOfBus;   // guarded by gLock
}  // namespace

std::string appBusAddress(int32_t index) {
    return "bus" + std::to_string(index);
}

void setAppOfBus(const std::string& bus, int32_t uid) {
    std::lock_guard l(gLock);
    gAppOfBus[bus] = uid;
}

int32_t appOfBus(const std::string& bus) {
    std::lock_guard l(gLock);
    auto it = gAppOfBus.find(bus);
    return it != gAppOfBus.end() ? it->second : -1;
}

std::string packageOfUid(int32_t uid) {
    using ::aidl::android::content::pm::IPackageManagerNative;
    std::shared_ptr<IPackageManagerNative> pm =
            IPackageManagerNative::fromBinder(ndk::SpAIBinder(AServiceManager_checkService("package_native")));
    if (pm == nullptr) {
        LOG(WARNING) << __func__ << ": no package_native";
        return "";
    }
    std::vector<std::string> names;
    if (ndk::ScopedAStatus st = pm->getNamesForUids({uid}, &names); !st.isOk() || names.empty()) {
        LOG(WARNING) << __func__ << ": getNamesForUids " << uid << ": " << st.getDescription();
        return "";
    }
    return names[0];
}

}  // namespace aidl::android::hardware::audio::core::ahl
