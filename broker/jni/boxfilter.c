// boxfilter [nested]: (box.sh) writes to standard output the seccomp program (classic BPF, as bwrap --seccomp FD reads it)
// of every sandbox box.sh starts natively with bwrap. Its rules are the ones Flatpak gives every app (flatpak 1.16.6,
// common/flatpak-run.c setup_seccomp, for an app without --allow=multiarch, devel, bluetooth or canbus, as the
// manifest declares it), so that an app has the same kernel interface in both modes:
//   EPERM: syslog, uselib, acct, quotactl, add_key, keyctl, request_key, move_pages, mbind, get_mempolicy, set_mempolicy,
//          migrate_pages, unshare, setns, mount, umount, umount2, pivot_root, chroot, clone with CLONE_NEWUSER,
//          ioctl TIOCSTI and TIOCLINUX, modify_ldt, perf_event_open, personality other than PER_LINUX, ptrace
//   ENOSYS: clone3, open_tree, move_mount, fsopen, fsconfig, fsmount, fspick, mount_setattr
//   EAFNOSUPPORT: socket of any family but AF_UNSPEC, AF_UNIX, AF_INET, AF_INET6, AF_NETLINK
//   other architectures (and x32) end the thread, as libseccomp's default for a filter of the native architecture.
// nested: the broker's sandbox, which starts the apps' sandboxes with bwrap itself, keeps unshare, setns, mount, umount2,
// pivot_root, chroot and clone with CLONE_NEWUSER (in a Flatpak the portal starts them instead; there the broker has the
// whole list). Every app sandbox gets the whole list on top of it.
#define _GNU_SOURCE
#include <errno.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <sched.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/personality.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <unistd.h>

#if __BYTE_ORDER__ != __ORDER_LITTLE_ENDIAN__
#error "the low word of a 64-bit argument is assumed first"
#endif
#define ARG_LO(n) (offsetof(struct seccomp_data, args[n]))
#define ARG_HI(n) (offsetof(struct seccomp_data, args[n]) + 4)

static struct sock_filter prog[256];
static uint16_t len;

static void put(uint16_t code, uint8_t jt, uint8_t jf, uint32_t k) {
    prog[len++] = (struct sock_filter)BPF_JUMP(code, k, jt, jf);
}
static void ld(uint32_t off) { put(BPF_LD | BPF_W | BPF_ABS, 0, 0, off); }
static void ret(uint32_t action) { put(BPF_RET | BPF_K, 0, 0, action); }
static void ret_errno(uint16_t err) { ret(SECCOMP_RET_ERRNO | err); }

// nr -> errno (the syscall number is in A)
static void deny(uint32_t nr, uint16_t err) {
    put(BPF_JMP | BPF_JEQ | BPF_K, 0, 1, nr);
    ret_errno(err);
}

// nr with (low word of argument arg) & bits != 0 -> errno (libseccomp SCMP_CMP_MASKED_EQ bits, bits on a 32-bit flag word)
static void deny_flags(uint32_t nr, uint8_t arg, uint32_t bits, uint16_t err) {
    put(BPF_JMP | BPF_JEQ | BPF_K, 0, 4, nr);
    ld(ARG_LO(arg));
    put(BPF_JMP | BPF_JSET | BPF_K, 0, 1, bits);
    ret_errno(err);
    ret(SECCOMP_RET_ALLOW);
}

// nr with the low word of argument arg one of vals -> errno (SCMP_CMP_MASKED_EQ 0xFFFFFFFF: ioctl requests)
static void deny_values(uint32_t nr, uint8_t arg, const uint32_t* vals, uint8_t n, uint16_t err) {
    put(BPF_JMP | BPF_JEQ | BPF_K, 0, (uint8_t)(n + 3), nr);
    ld(ARG_LO(arg));
    for (uint8_t i = 0; i < n; i++) put(BPF_JMP | BPF_JEQ | BPF_K, (uint8_t)(n - i), 0, vals[i]);
    ret(SECCOMP_RET_ALLOW);
    ret_errno(err);
}

// nr with the 64-bit argument arg other than one of vals -> errno (SCMP_CMP_NE, or SCMP_CMP_EQ/GE rules that leave only vals)
static void allow_only(uint32_t nr, uint8_t arg, const uint32_t* vals, uint8_t n, uint16_t err) {
    put(BPF_JMP | BPF_JEQ | BPF_K, 0, (uint8_t)(n + 5), nr);
    ld(ARG_HI(arg));
    put(BPF_JMP | BPF_JEQ | BPF_K, 0, (uint8_t)(n + 1), 0);
    ld(ARG_LO(arg));
    for (uint8_t i = 0; i < n; i++) put(BPF_JMP | BPF_JEQ | BPF_K, (uint8_t)(n - i), 0, vals[i]);
    ret_errno(err);
    ret(SECCOMP_RET_ALLOW);
}

int main(int argc, char** argv) {
    uint8_t nested = argc > 1 && strcmp(argv[1], "nested") == 0;
    ld(offsetof(struct seccomp_data, arch));
#if defined(__x86_64__)
    put(BPF_JMP | BPF_JEQ | BPF_K, 1, 0, AUDIT_ARCH_X86_64);
#elif defined(__aarch64__)
    put(BPF_JMP | BPF_JEQ | BPF_K, 1, 0, AUDIT_ARCH_AARCH64);
#else
#error "architecture?"
#endif
    ret(SECCOMP_RET_KILL_THREAD);
    ld(offsetof(struct seccomp_data, nr));
#if defined(__x86_64__)
    put(BPF_JMP | BPF_JGE | BPF_K, 0, 1, 0x40000000);   // x32
    ret(SECCOMP_RET_KILL_THREAD);
#endif
    const uint32_t eperm[] = {
        SYS_syslog, SYS_acct, SYS_quotactl, SYS_add_key, SYS_keyctl, SYS_request_key, SYS_move_pages, SYS_mbind,
        SYS_get_mempolicy, SYS_set_mempolicy, SYS_migrate_pages, SYS_perf_event_open, SYS_ptrace,
#if defined(SYS_uselib)
        SYS_uselib,
#endif
#if defined(SYS_modify_ldt)
        SYS_modify_ldt,
#endif
    };
    for (size_t i = 0; i < sizeof eperm / sizeof eperm[0]; i++) deny(eperm[i], EPERM);
    if (!nested) {
        const uint32_t ns[] = {
            SYS_unshare, SYS_setns, SYS_mount, SYS_umount2, SYS_pivot_root, SYS_chroot,
#if defined(SYS_umount)
            SYS_umount,
#endif
        };
        for (size_t i = 0; i < sizeof ns / sizeof ns[0]; i++) deny(ns[i], EPERM);
        deny_flags(SYS_clone, 0, CLONE_NEWUSER, EPERM);
    }
    const uint32_t enosys[] = {SYS_clone3, SYS_open_tree, SYS_move_mount, SYS_fsopen, SYS_fsconfig, SYS_fsmount, SYS_fspick, SYS_mount_setattr};
    for (size_t i = 0; i < sizeof enosys / sizeof enosys[0]; i++) deny(enosys[i], ENOSYS);
    const uint32_t tty[] = {TIOCSTI, TIOCLINUX};
    deny_values(SYS_ioctl, 1, tty, 2, EPERM);
    const uint32_t pers[] = {PER_LINUX};
    allow_only(SYS_personality, 0, pers, 1, EPERM);
    const uint32_t families[] = {AF_UNSPEC, AF_UNIX, AF_INET, AF_INET6, AF_NETLINK};
    allow_only(SYS_socket, 0, families, 5, EAFNOSUPPORT);
    ret(SECCOMP_RET_ALLOW);
    size_t size = len * sizeof prog[0];
    return write(STDOUT_FILENO, prog, size) == (ssize_t)size ? 0 : 1;
}
