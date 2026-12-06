// libmediandk's DRM as on a device without a DRM plugin: no scheme is supported, so there is never an object, and every call on
// none is AMEDIA_ERROR_INVALID_OBJECT (AOSP's NdkMediaDrm.cpp, NdkMediaCrypto.cpp)
#include <stddef.h>
#include <stdint.h>
#define EXPORT extern "C" __attribute__((visibility("default")))
EXPORT bool AMediaDrm_isCryptoSchemeSupported(const uint8_t*, const char*) { return false; }
EXPORT void* AMediaDrm_createByUUID(const uint8_t*) { return nullptr; }
EXPORT void AMediaDrm_release(void*) {}
#define DRM(n) EXPORT int AMediaDrm_##n(void*) { return -10003; }
DRM(setOnEventListener) DRM(setOnExpirationUpdateListener) DRM(setOnKeysChangeListener) DRM(openSession) DRM(closeSession)
DRM(getKeyRequest) DRM(getKeyRequestWithDefaultUrlAndType) DRM(provideKeyResponse) DRM(restoreKeys) DRM(removeKeys)
DRM(queryKeyStatus) DRM(getProvisionRequest) DRM(provideProvisionResponse) DRM(getSecureStops) DRM(releaseSecureStops)
DRM(getPropertyString) DRM(getPropertyByteArray) DRM(setPropertyString) DRM(setPropertyByteArray) DRM(encrypt) DRM(decrypt)
DRM(sign) DRM(verify)
EXPORT bool AMediaCrypto_isCryptoSchemeSupported(const uint8_t*) { return false; }
EXPORT bool AMediaCrypto_requiresSecureDecoderComponent(const char*) { return false; }
EXPORT void* AMediaCrypto_new(const uint8_t*, const void*, size_t) { return nullptr; }
EXPORT void AMediaCrypto_delete(void*) {}
