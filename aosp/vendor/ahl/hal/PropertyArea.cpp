// ahl_property_area: makes the system property area of the Android world's native processes at PROP_DIRNAME
// (/dev/__properties__; in its sandbox a directory of the broker, box.sh hal) the way init does at boot
// (system/core/init/property_service.cpp): the property info trie first, then the areas, then the properties. The
// properties come as NAME=VALUE lines on stdin (build.prop syntax: comments, blank lines and import lines skipped; a
// later value of a name replaces an earlier one, as init's load order does).
// Without SELinux there is one property context.
// With the argument "serve" it then stays and is init's property service: it sets properties at run time for the
// processes that share the area, on /dev/socket/PROP_SERVICE_NAME (bionic's PROP_MSG_SETPROP2 protocol,
// system/core/init/property_service.cpp): ro. properties are set once, ctl. messages are only logged (no init here).
// sys.powerctl (PowerManagerService.lowLevelShutdown/lowLevelReboot, at the end of ShutdownThread) is init's shutdown: the
// property service sets it, answers and ends; the init role (broker/device-world.sh) then ends the world.
#include <dirent.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>
#include <sys/system_properties.h>
#include <sys/_system_properties.h>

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
bool readFully(int32_t fd, void* buf, size_t n) {
    char* p = static_cast<char*>(buf);
    while (n > 0) {
        const ssize_t r = TEMP_FAILURE_RETRY(read(fd, p, n));
        if (r <= 0) return false;
        p += r;
        n -= static_cast<size_t>(r);
    }
    return true;
}

bool readString(int32_t fd, std::string* s) {
    uint32_t len = 0;
    if (!readFully(fd, &len, sizeof(len)) || len > 64 * 1024) return false;
    s->resize(len);
    return readFully(fd, s->data(), len);
}

// init's PropertySet: ro. properties only once, others updated or added
uint32_t setProperty(const std::string& name, const std::string& value) {
    if (name.empty() || (value.size() >= PROP_VALUE_MAX && !android::base::StartsWith(name, "ro."))) return PROP_ERROR_INVALID_VALUE;
    if (android::base::StartsWith(name, "ctl.")) {
        std::cerr << "ahl_property_area: control message " << name << "=" << value << " not handled" << std::endl;
        return PROP_SUCCESS;
    }
    const prop_info* pi = __system_property_find(name.c_str());
    if (pi != nullptr) {
        if (android::base::StartsWith(name, "ro.")) return PROP_ERROR_READ_ONLY_PROPERTY;
        __system_property_update(const_cast<prop_info*>(pi), value.c_str(), value.size());
    } else if (__system_property_add(name.c_str(), name.size(), value.c_str(), value.size()) != 0) {
        return PROP_ERROR_SET_FAILED;
    }
    return PROP_SUCCESS;
}

int32_t serve(const std::string& path) {
    const int32_t s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    if (s < 0 || path.size() >= sizeof(addr.sun_path)) return fail("cannot make the socket " + path);
    path.copy(addr.sun_path, path.size());
    unlink(path.c_str());
    if (bind(s, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0 || chmod(path.c_str(), 0666) != 0 || listen(s, 8) != 0)
        return fail("cannot listen on " + path);
    std::cerr << "ahl_property_area: serving " << path << std::endl;
    for (;;) {
        const int32_t c = TEMP_FAILURE_RETRY(accept4(s, nullptr, nullptr, SOCK_CLOEXEC));
        if (c < 0) continue;
        uint32_t cmd = 0, result = PROP_ERROR_INVALID_CMD;
        std::string name, value;
        if (readFully(c, &cmd, sizeof(cmd)) && cmd == PROP_MSG_SETPROP2 && readString(c, &name) && readString(c, &value))
            result = setProperty(name, value);
        if (result != PROP_SUCCESS) std::cerr << "ahl_property_area: " << name << " not set: " << result << std::endl;
        TEMP_FAILURE_RETRY(write(c, &result, sizeof(result)));
        close(c);
        if (result == PROP_SUCCESS && name == "sys.powerctl") {
            std::cerr << "ahl_property_area: sys.powerctl=" << value << ", ends (init's shutdown)" << std::endl;
            return 0;
        }
    }
}
}  // namespace

int main(int argc, char** argv) {
    std::string trie, error;
    if (!android::properties::BuildTrie({}, kContext, "string", &trie, &error)) return fail("property info: " + error);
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
    if (argc > 1 && std::string(argv[1]) == "serve") return serve(std::string("/dev/socket/") + PROP_SERVICE_NAME);
    return 0;
}
