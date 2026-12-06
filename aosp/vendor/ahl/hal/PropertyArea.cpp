// ahl_property_area: makes the system property area of the Android world's native processes at PROP_DIRNAME
// (/dev/__properties__; in its sandbox a directory of the broker, box.sh hal) the way init does at boot
// (system/core/init/property_service.cpp): the property info trie first, then the areas, then the properties. The
// properties come as NAME=VALUE lines on stdin (build.prop syntax: comments, blank lines and import lines skipped; a
// later value of a name replaces an earlier one, as init's load order does).
// Without SELinux there is one property context; property_service (setting properties at run time) is not part of it.
#include <dirent.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>
#include <sys/system_properties.h>

#include <cstdint>
#include <iostream>
#include <string>

#include <android-base/file.h>
#include <android-base/strings.h>
#include <property_info_serializer/property_info_serializer.h>

namespace {
constexpr const char* kContext = "u:object_r:default_prop:s0";

int32_t fail(const std::string& what) {
    std::cerr << "ahl_property_area: " << what << std::endl;
    return 1;
}
}  // namespace

int main() {
    std::string trie, error;
    // one prefix entry, so that the trie names the context (with no entry it has none: the area is not made, run h4)
    if (!android::properties::BuildTrie({{"ro.", kContext, "string", false}}, kContext, "string", &trie, &error))
        return fail("property info: " + error);
    // anew each time: the area files are made exclusively (prop_area.cpp: O_EXCL)
    if (DIR* d = opendir(PROP_DIRNAME)) {
        while (const dirent* e = readdir(d)) if (e->d_name[0] != '.') unlinkat(dirfd(d), e->d_name, 0);
        closedir(d);
    }
    mkdir(PROP_DIRNAME, 0711);
    const std::string info = std::string(PROP_DIRNAME) + "/property_info";
    if (!android::base::WriteStringToFile(trie, info) || chmod(info.c_str(), 0444) != 0) return fail("cannot write " + info);
    // its result is also -1 when only the SELinux labels of the files could not be set (system_property_api.cpp); without
    // SELinux that is always so. Whether the area is there shows the first property added below.
    __system_property_area_init();

    uint32_t added = 0;
    for (std::string line; std::getline(std::cin, line);) {
        line = android::base::Trim(line);
        if (line.empty() || line[0] == '#' || android::base::StartsWith(line, "import ")) continue;
        const size_t eq = line.find('=');
        if (eq == std::string::npos) continue;
        const std::string name = android::base::Trim(line.substr(0, eq)), value = android::base::Trim(line.substr(eq + 1));
        const prop_info* pi = __system_property_find(name.c_str());
        const int32_t r = pi != nullptr
                ? __system_property_update(const_cast<prop_info*>(pi), value.c_str(), value.size())
                : __system_property_add(name.c_str(), name.size(), value.c_str(), value.size());
        if (r != 0) return fail("cannot set " + name);
        added++;
    }
    std::cerr << "ahl_property_area: " << added << " properties in " << PROP_DIRNAME << std::endl;
    return 0;
}
