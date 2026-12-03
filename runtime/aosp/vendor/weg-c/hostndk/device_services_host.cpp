/*
 * Weg C: what android.os.Debug and android.os.Process ask of device libraries that the host does not have. Each function
 * answers as that library does on a device without the service behind it.
 */
#include <binderdebug/BinderDebug.h>
#include <bionic/malloc.h>
#include <debuggerd/client.h>
#include <errno.h>
#include <malloc.h>
#include <memtrack/memtrack.h>
#include <memunreachable/memunreachable.h>
#include <processgroup/processgroup.h>
#include <processgroup/sched_policy.h>
#include <signal.h>
#include <sys/pidfd.h>
#include <sys/resource.h>

// libmemtrack: no memtrack HAL
struct memtrack_proc {};
struct memtrack_proc* memtrack_proc_new() { return new memtrack_proc; }
void memtrack_proc_destroy(struct memtrack_proc* p) { delete p; }
int memtrack_proc_get(struct memtrack_proc*, pid_t) { return -ENODEV; }
ssize_t memtrack_proc_graphics_pss(struct memtrack_proc*) { return -EINVAL; }
ssize_t memtrack_proc_gl_pss(struct memtrack_proc*) { return -EINVAL; }
ssize_t memtrack_proc_other_pss(struct memtrack_proc*) { return -EINVAL; }

// libdebuggerd_client: no tombstoned
int dump_backtrace_to_file_timeout(pid_t, enum DebuggerdDumpType, int, int) { return -1; }

// bionic's allocator controls; libmemunreachable
extern "C" bool android_mallopt(int, void*, size_t) {
    errno = ENOTSUP;
    return false;
}
namespace android {
std::string GetUnreachableMemoryString(bool, size_t) {
    return "Failed to get unreachable memory\n";
}
// libbinderdebug: no binder driver
status_t getBinderTransactions(pid_t, std::string&) { return -ENOENT; }
} // namespace android

// libprocessgroup: scheduling groups are the desktop's business: accepted, no effect; a process alone is its group
bool SetTaskProfiles(pid_t, std::initializer_list<std::string_view>, bool) { return true; }
bool SetUserProfiles(uid_t, const std::vector<std::string>&) { return true; }
bool SetProcessProfiles(uid_t, pid_t, std::initializer_list<std::string_view>) { return true; }
bool SetProcessProfilesCached(uid_t, pid_t, const std::vector<std::string>&) { return true; }
bool CgroupGetAttributePath(const std::string&, std::string*) { return false; }
int createProcessGroup(uid_t, pid_t, bool) { return -ENOSYS; }
int killProcessGroup(uid_t, pid_t pid, int signal) { return kill(pid, signal) == 0 || errno == ESRCH ? 0 : -1; }
bool sendSignalToProcessGroup(uid_t, pid_t pid, int signal) { return kill(pid, signal) == 0; }
void removeAllEmptyProcessGroups() {}
bool cpusets_enabled() { return false; }
int get_sched_policy(int, SchedPolicy* policy) {
    *policy = SP_FOREGROUND;
    return 0;
}
const char* get_sched_policy_profile_name(SchedPolicy) { return ""; }
const char* get_cpuset_policy_profile_name(SchedPolicy) { return ""; }

// libutils (Threads.cpp has it for devices only): as there, -ENOSYS is INVALID_OPERATION; raising: jni/wegcprio.c
int androidSetThreadPriority(pid_t tid, int prio) {
    return setpriority(PRIO_PROCESS, tid, prio) == 0 ? 0 : -ENOSYS;
}
