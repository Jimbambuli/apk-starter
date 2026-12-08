// ahl_resolv SOCKET NETDIR: the host of AOSP's DnsResolver module (APEX com.android.resolv, libnetd_resolv.so, unchanged) as
// netd hosts it on a device (system/netd/server/main.cpp: initDnsResolver), for the device world (AHL draft 7.2 §4 Netz;
// data/ahl_resolv.rc, started by the broker as a native service, ahl.Hals). netd itself is not run: it programs the
// kernel's routing, firewall and BPF, which a desktop's network belongs to (NetworkManager; netd is a stand-in in the
// broker). What the module asks of netd here:
//   init's part of netd.rc "socket dnsproxyd": a listening socket at SOCKET, its descriptor in ANDROID_SOCKET_dnsproxyd
//     (DnsProxyListener: the resolver of every bionic process, getaddrinfo, gethostbyname, res_nsend over libnetd_client)
//   get_network_context    netd's NetworkController::getNetworkContext without fwmarks: a lookup without a network
//     (NETID_UNSET) goes to the default network, whose netId the broker writes as netd would know it from
//     ConnectivityService (networkSetDefault): NETDIR/networks, first line "default NETID" (ahl.NetworkAgents). No marks:
//     Linux routes by the desktop's tables, the sockets stay unmarked (MARK_UNSET, res_send.cpp sets none then)
//   check_calling_permission  the caller's uid instead of IPermissionController: system uids (below the first app uid)
//     hold NETWORK_STACK, MAINLINE_NETWORK_STACK and CONNECTIVITY_USE_RESTRICTED_NETWORKS on a device, apps do not
//   tagSocket              no traffic accounting (no BPF cookie tag map): the socket stays untagged
//   evaluate_domain_name   netd's: a uid may use the network (no per-uid network restrictions here)
#define _GNU_SOURCE
#include <android/binder_ibinder.h>
#include <android/log.h>
#include <dlfcn.h>
#include <errno.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

#define TAG "ahl_resolv"
#define NETID_UNSET 0u
#define MARK_UNSET 0u
#define FIRST_APPLICATION_UID 10000u

// packages/modules/DnsResolver/include/netd_resolv/resolv.h (the members; the C++ struct's initializers and its non-virtual
// toString do not change the layout)
struct android_net_context {
    uint32_t app_netid;
    uint32_t app_mark;
    uint32_t dns_netid;
    uint32_t dns_mark;
    uid_t uid;
    uint32_t flags;
    pid_t pid;
};
struct ResolverNetdCallbacks {
    bool (*check_calling_permission)(const char* permission);
    void (*get_network_context)(uint32_t netid, uid_t uid, struct android_net_context* netcontext);
    void (*log)(const char* msg);
    int (*tagSocket)(int sockFd, uint32_t tag, uid_t uid, pid_t pid);
    bool (*evaluate_domain_name)(const struct android_net_context* netcontext, const char* host);   // a C++ reference
};

static char networks[256];

// "default NETID" of NETDIR/networks, else NETID_UNSET (no default network: the module answers as netd's would)
static uint32_t default_netid(void) {
    FILE* f = fopen(networks, "re");
    if (f == NULL) return NETID_UNSET;
    uint32_t id = NETID_UNSET;
    char line[512];
    if (fgets(line, sizeof(line), f) != NULL && sscanf(line, "default %u", &id) != 1) id = NETID_UNSET;
    fclose(f);
    return id;
}

static void get_network_context(uint32_t netid, uid_t uid, struct android_net_context* c) {
    const uint32_t id = netid != NETID_UNSET ? netid : default_netid();
    *c = (struct android_net_context){.app_netid = id, .app_mark = MARK_UNSET, .dns_netid = id, .dns_mark = MARK_UNSET,
                                      .uid = uid, .flags = 0, .pid = -1};
}

static bool check_calling_permission(const char* permission) {
    (void)permission;
    return (uint32_t)AIBinder_getCallingUid() < FIRST_APPLICATION_UID;
}

static void log_line(const char* msg) { __android_log_write(ANDROID_LOG_INFO, TAG, msg); }

static int tag_socket(int fd, uint32_t tag, uid_t uid, pid_t pid) {
    (void)fd; (void)tag; (void)uid; (void)pid;
    return 0;
}

static bool evaluate_domain_name(const struct android_net_context* c, const char* host) {
    (void)c; (void)host;
    return true;
}

int main(int argc, char** argv) {
    if (argc != 3) { fprintf(stderr, "usage: ahl_resolv SOCKET NETDIR\n"); return 2; }
    snprintf(networks, sizeof(networks), "%s/networks", argv[2]);
    int32_t fd = socket(AF_UNIX, SOCK_STREAM, 0);   // not close-on-exec, as init hands it on
    struct sockaddr_un a = {.sun_family = AF_UNIX};
    if (strlen(argv[1]) >= sizeof(a.sun_path)) { fprintf(stderr, "ahl_resolv: socket path too long\n"); return 1; }
    strcpy(a.sun_path, argv[1]);
    unlink(a.sun_path);
    if (fd < 0 || bind(fd, (struct sockaddr*)&a, sizeof(a)) != 0 || chmod(a.sun_path, 0666) != 0) {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "socket %s: %s", a.sun_path, strerror(errno));
        return 1;
    }
    char v[16];
    snprintf(v, sizeof(v), "%d", fd);
    setenv("ANDROID_SOCKET_dnsproxyd", v, 1);
    // the module's library through the linker namespace of the APEX (the system's default namespace links it)
    void* lib = dlopen("libnetd_resolv.so", RTLD_NOW);
    bool (*init)(const struct ResolverNetdCallbacks*) = lib != NULL ? (bool (*)(const struct ResolverNetdCallbacks*))dlsym(lib, "resolv_init") : NULL;
    if (init == NULL) { __android_log_print(ANDROID_LOG_ERROR, TAG, "libnetd_resolv.so: %s", dlerror()); return 1; }
    const struct ResolverNetdCallbacks callbacks = {
        .check_calling_permission = check_calling_permission,
        .get_network_context = get_network_context,
        .log = log_line,
        .tagSocket = tag_socket,
        .evaluate_domain_name = evaluate_domain_name,
    };
    if (!init(&callbacks)) { __android_log_write(ANDROID_LOG_ERROR, TAG, "resolv_init failed"); return 1; }
    __android_log_print(ANDROID_LOG_INFO, TAG, "DnsResolver up: dnsresolver, %s", a.sun_path);
    // the module started the binder thread pool (DnsResolverService::start); this thread joins it as netd's main does
    // (libbinder_ndk's ABinderProcess_joinThreadPool: not in the NDK's stubs, so looked up)
    void (*join)(void) = (void (*)(void))dlsym(RTLD_DEFAULT, "ABinderProcess_joinThreadPool");
    if (join != NULL) join(); else pause();
    return 1;
}
