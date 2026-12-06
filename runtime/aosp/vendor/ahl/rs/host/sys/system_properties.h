// The host has no bionic property area: RenderScript's property_get (rsCppUtils.cpp) reads the process's properties
// through __system_property_get of host/properties.cpp
#pragma once

#define PROP_VALUE_MAX 92

#ifdef __cplusplus
extern "C"
#endif
int __system_property_get(const char* name, char* value);
