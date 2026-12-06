/* What the connectivity JNI sources take from bionic and its kernel headers, for the host's glibc and its older kernel headers */
#pragma once
#include <linux/types.h>
#include <netdb.h> /* glibc's has a member named __unused: before bionic's macro */
#define __unused __attribute__((__unused__))
#define __ANDROID_API__ 36 /* bpf/KernelUtils.h: a platform of Android 16 */
/* linux/tcp.h of Linux 4.8 and later */
#define TCP_REPAIR_WINDOW 29
struct tcp_repair_window {
	__u32 snd_wl1;
	__u32 snd_wnd;
	__u32 max_window;
	__u32 rcv_wnd;
	__u32 rcv_wup;
};
