/*
 * Weg C: the parts of the NDK's libandroid whose AOSP implementation needs a device service (the power HAL), for apps
 * on the host. The rest of libandroid (ALooper, AAsset*, AConfiguration, ASensorManager on the broker's SensorService)
 * is AOSP's own frameworks/base/native/android, built into this library.
 * - APerformanceHint: as AOSP without a power HAL (no sessions, preferred rate -1, features unsupported), also for
 *   android.os.PerformanceHintManager; ASystemHealth: headroom not supported (ENOTSUP).
 */
#ifndef __INTRODUCED_IN
#define __INTRODUCED_IN(x)
#endif
#include <android/performance_hint.h>
#include <android/system_health.h>
#include <errno.h>
#include <jni.h>
#include <unistd.h>

// ---- performance hints: no power HAL ----
struct APerformanceHintManager { int unused; };
struct AWorkDuration { int64_t start, total, cpu, gpu; };
struct ASessionCreationConfig { int unused; };
static APerformanceHintManager sHint;
APerformanceHintManager* APerformanceHint_getManager() { return &sHint; }
APerformanceHintSession* APerformanceHint_createSession(APerformanceHintManager*, const int32_t*, size_t, int64_t) { return nullptr; }
int APerformanceHint_createSessionUsingConfig(APerformanceHintManager*, ASessionCreationConfig*, APerformanceHintSession** out) {
    if (out) *out = nullptr;
    return ENOTSUP;
}
APerformanceHintSession* APerformanceHint_borrowSessionFromJava(JNIEnv*, jobject) { return nullptr; }
int64_t APerformanceHint_getPreferredUpdateRateNanos(APerformanceHintManager*) { return -1; }
int APerformanceHint_getMaxGraphicsPipelineThreadsCount(APerformanceHintManager*) { return 0; }
bool APerformanceHint_isFeatureSupported(APerformanceHintFeature) { return false; }
int APerformanceHint_updateTargetWorkDuration(APerformanceHintSession*, int64_t) { return EINVAL; }
int APerformanceHint_reportActualWorkDuration(APerformanceHintSession*, int64_t) { return EINVAL; }
int APerformanceHint_reportActualWorkDuration2(APerformanceHintSession*, AWorkDuration*) { return EINVAL; }
void APerformanceHint_closeSession(APerformanceHintSession*) {}
int APerformanceHint_setThreads(APerformanceHintSession*, const pid_t*, size_t) { return EINVAL; }
int APerformanceHint_setPreferPowerEfficiency(APerformanceHintSession*, bool) { return EINVAL; }
int APerformanceHint_notifyWorkloadIncrease(APerformanceHintSession*, bool, bool, const char*) { return EINVAL; }
int APerformanceHint_notifyWorkloadReset(APerformanceHintSession*, bool, bool, const char*) { return EINVAL; }
int APerformanceHint_notifyWorkloadSpike(APerformanceHintSession*, bool, bool, const char*) { return EINVAL; }
int APerformanceHint_setNativeSurfaces(APerformanceHintSession*, ANativeWindow**, size_t, ASurfaceControl**, size_t) { return EINVAL; }
AWorkDuration* AWorkDuration_create() { return new AWorkDuration{}; }
void AWorkDuration_release(AWorkDuration* w) { delete w; }
void AWorkDuration_setWorkPeriodStartTimestampNanos(AWorkDuration* w, int64_t v) { w->start = v; }
void AWorkDuration_setActualTotalDurationNanos(AWorkDuration* w, int64_t v) { w->total = v; }
void AWorkDuration_setActualCpuDurationNanos(AWorkDuration* w, int64_t v) { w->cpu = v; }
void AWorkDuration_setActualGpuDurationNanos(AWorkDuration* w, int64_t v) { w->gpu = v; }
ASessionCreationConfig* ASessionCreationConfig_create() { return new ASessionCreationConfig{}; }
void ASessionCreationConfig_release(ASessionCreationConfig* c) { delete c; }
void ASessionCreationConfig_setTids(ASessionCreationConfig*, const pid_t*, size_t) {}
void ASessionCreationConfig_setTargetWorkDurationNanos(ASessionCreationConfig*, int64_t) {}
void ASessionCreationConfig_setPreferPowerEfficiency(ASessionCreationConfig*, bool) {}
void ASessionCreationConfig_setGraphicsPipeline(ASessionCreationConfig*, bool) {}
void ASessionCreationConfig_setNativeSurfaces(ASessionCreationConfig*, ANativeWindow**, size_t, ASurfaceControl**, size_t) {}
void ASessionCreationConfig_setUseAutoTiming(ASessionCreationConfig*, bool, bool) {}
// ... the Java manager's (performance_hint_private.h)
extern "C" {
APerformanceHintSession* APerformanceHint_createSessionFromJava(APerformanceHintManager*, const int32_t*, size_t, int64_t) { return nullptr; }
void APerformanceHint_closeSessionFromJava(APerformanceHintSession*) {}
int APerformanceHint_sendHint(APerformanceHintSession*, int32_t) { return EINVAL; }
int APerformanceHint_getThreadIds(APerformanceHintSession*, int32_t* const, size_t* const) { return EINVAL; }
}

// ---- headroom: not supported ----
struct ACpuHeadroomParams { int32_t type = ACPU_HEADROOM_CALCULATION_TYPE_MIN, window = 1000; };
struct AGpuHeadroomParams { int32_t type = AGPU_HEADROOM_CALCULATION_TYPE_MIN, window = 1000; };
ACpuHeadroomParams* ACpuHeadroomParams_create() { return new ACpuHeadroomParams; }
AGpuHeadroomParams* AGpuHeadroomParams_create() { return new AGpuHeadroomParams; }
void ACpuHeadroomParams_destroy(ACpuHeadroomParams* p) { delete p; }
void AGpuHeadroomParams_destroy(AGpuHeadroomParams* p) { delete p; }
void ACpuHeadroomParams_setCalculationWindowMillis(ACpuHeadroomParams* p, int ms) { p->window = ms; }
void AGpuHeadroomParams_setCalculationWindowMillis(AGpuHeadroomParams* p, int ms) { p->window = ms; }
int ACpuHeadroomParams_getCalculationWindowMillis(ACpuHeadroomParams* p) { return p->window; }
int AGpuHeadroomParams_getCalculationWindowMillis(AGpuHeadroomParams* p) { return p->window; }
void ACpuHeadroomParams_setCalculationType(ACpuHeadroomParams* p, ACpuHeadroomCalculationType t) { p->type = t; }
void AGpuHeadroomParams_setCalculationType(AGpuHeadroomParams* p, AGpuHeadroomCalculationType t) { p->type = t; }
ACpuHeadroomCalculationType ACpuHeadroomParams_getCalculationType(ACpuHeadroomParams* p) { return static_cast<ACpuHeadroomCalculationType>(p->type); }
AGpuHeadroomCalculationType AGpuHeadroomParams_getCalculationType(AGpuHeadroomParams* p) { return static_cast<AGpuHeadroomCalculationType>(p->type); }
void ACpuHeadroomParams_setTids(ACpuHeadroomParams*, const int*, size_t) {}
int ASystemHealth_getMaxCpuHeadroomTidsSize(size_t*) { return ENOTSUP; }
int ASystemHealth_getCpuHeadroomCalculationWindowRange(int32_t*, int32_t*) { return ENOTSUP; }
int ASystemHealth_getGpuHeadroomCalculationWindowRange(int32_t*, int32_t*) { return ENOTSUP; }
int ASystemHealth_getCpuHeadroom(const ACpuHeadroomParams*, float*) { return ENOTSUP; }
int ASystemHealth_getGpuHeadroom(const AGpuHeadroomParams*, float*) { return ENOTSUP; }
int ASystemHealth_getCpuHeadroomMinIntervalMillis(int64_t*) { return ENOTSUP; }
int ASystemHealth_getGpuHeadroomMinIntervalMillis(int64_t*) { return ENOTSUP; }
