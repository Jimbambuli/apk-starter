/*
 * AOSP's adapter for vendor parameters (frameworks/av/media/aidl/android/media/audio/IHalAdapterVendorExtension.aidl,
 * used by libaudiohal when ro.audio.ihaladaptervendorextension_enabled is set): turns the module's string parameters of
 * this HAL into VendorParameters for IModule::setVendorParameters. The only ones: "ahl_app_<bus>=<uid>" (AppBuses.h).
 */
#pragma once

#include <aidl/android/media/audio/BnHalAdapterVendorExtension.h>

namespace aidl::android::hardware::audio::core::ahl {

class HalAdapterVendorExtension : public ::aidl::android::media::audio::BnHalAdapterVendorExtension {
  public:
    // "ahl.app.<bus>", an Int: the parameter ModulePipeWire takes
    static constexpr char kAppParameterPrefix[] = "ahl.app.";

    ndk::ScopedAStatus parseVendorParameterIds(ParameterScope scope, const std::string& rawKeys,
                                               std::vector<std::string>* _aidl_return) override;
    ndk::ScopedAStatus parseVendorParameters(ParameterScope scope, const std::string& rawKeysAndValues,
                                             std::vector<VendorParameter>* syncParameters,
                                             std::vector<VendorParameter>* asyncParameters) override;
    ndk::ScopedAStatus parseBluetoothA2dpReconfigureOffload(const std::string& rawValue,
                                                            std::vector<VendorParameter>* _aidl_return) override;
    ndk::ScopedAStatus parseBluetoothLeReconfigureOffload(const std::string& rawValue,
                                                          std::vector<VendorParameter>* _aidl_return) override;
    ndk::ScopedAStatus processVendorParameters(ParameterScope scope, const std::vector<VendorParameter>& parameters,
                                               std::string* _aidl_return) override;
};

}  // namespace aidl::android::hardware::audio::core::ahl
