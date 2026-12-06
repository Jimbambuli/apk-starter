// __system_property_get for RenderScript on the host: the properties android.os.SystemProperties keeps (android::base of
// the host libandroid_runtime); length of the value, 0 when it is not set, as bionic's
#include <string.h>
#include <sys/system_properties.h>

#include <string>

#include <android-base/properties.h>

extern "C" __attribute__((visibility("hidden"))) int __system_property_get(const char* name, char* value) {
    std::string v = android::base::GetProperty(name, "");
    size_t n = v.size() < PROP_VALUE_MAX - 1 ? v.size() : PROP_VALUE_MAX - 1;
    memcpy(value, v.data(), n);
    value[n] = '\0';
    return static_cast<int>(n);
}
