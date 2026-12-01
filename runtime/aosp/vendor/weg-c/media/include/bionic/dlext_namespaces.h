#pragma once
#include <android/dlext.h>
static inline android_namespace_t* android_get_exported_namespace(const char* name) { return (android_namespace_t*)name; }
