/* libOpenMAXAL.so of apps: OpenMAX AL without an engine, as the standard has it for what an implementation lacks (native code from
 * before API 24; frameworks/wilhelm builds it on the media framework's native side). The interface ids only have to be there: without
 * an engine nothing takes one */
#include <stddef.h>
#include <stdint.h>
enum { RESULT_PARAMETER_INVALID = 2, RESULT_FEATURE_UNSUPPORTED = 12 };
#define IID(n) static const uint8_t n##_[16]; const void *const XA_IID_##n = n##_;
IID(ANDROIDBUFFERQUEUESOURCE) IID(AUDIODECODERCAPABILITIES) IID(AUDIOENCODER) IID(AUDIOENCODERCAPABILITIES) 
IID(AUDIOIODEVICECAPABILITIES) IID(CAMERA) IID(CAMERACAPABILITIES) IID(CONFIGEXTENSION) IID(DEVICEVOLUME) 
IID(DYNAMICINTERFACEMANAGEMENT) IID(DYNAMICSOURCE) IID(ENGINE) IID(EQUALIZER) IID(IMAGECONTROLS) 
IID(IMAGEDECODERCAPABILITIES) IID(IMAGEEFFECTS) IID(IMAGEENCODER) IID(IMAGEENCODERCAPABILITIES) IID(LED) 
IID(METADATAEXTRACTION) IID(METADATAINSERTION) IID(METADATATRAVERSAL) IID(NULL) IID(OBJECT) IID(OUTPUTMIX) IID(PLAY) 
IID(PLAYBACKRATE) IID(PREFETCHSTATUS) IID(RADIO) IID(RDS) IID(RECORD) IID(SEEK) IID(SNAPSHOT) IID(STREAMINFORMATION) 
IID(THREADSYNC) IID(VIBRA) IID(VIDEODECODERCAPABILITIES) IID(VIDEOENCODER) IID(VIDEOENCODERCAPABILITIES) 
IID(VIDEOPOSTPROCESSING) IID(VOLUME)
uint32_t xaCreateEngine(void **engine, uint32_t options, const void *option, uint32_t interfaces, const void *ids, const void *required)
{
	if (!engine)
		return RESULT_PARAMETER_INVALID;
	*engine = NULL;
	return RESULT_FEATURE_UNSUPPORTED;
}
uint32_t xaQueryNumSupportedEngineInterfaces(uint32_t *n)
{
	if (!n)
		return RESULT_PARAMETER_INVALID;
	*n = 0;
	return 0;
}
uint32_t xaQuerySupportedEngineInterfaces(uint32_t index, void **id) { return RESULT_PARAMETER_INVALID; }
