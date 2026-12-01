/* libwegc_c.so, the libc.so of apps' x86_64 code before bionic_translation's libc_bio (DT_NEEDED; data/bionic-wegc.cfg): functions of
 * bionic that neither it nor glibc has, and those that take a sigset_t: bionic's is 8 bytes (sigset64_t the same on 64-bit), glibc's
 * 128, so glibc's sigemptyset() would write over what follows an app's. The "bionic_" names are what the app's linker looks for first.
 * Calls with a mask go to the C library with its own type (ART's libsigchain stands before it there, as on Android). */
#define _GNU_SOURCE
#include <errno.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/epoll.h>
#include <sys/select.h>
#include <sys/signalfd.h>
#include <time.h>

typedef uint64_t set_t;
static sigset_t *to_host(const set_t *s, sigset_t *h)
{
	if (!s)
		return NULL;
	sigemptyset(h);
	memcpy(h, s, sizeof *s);
	return h;
}
static void from_host(const sigset_t *h, set_t *s)
{
	if (s)
		memcpy(s, h, sizeof *s);
}
#define BOTH(ret, name, params, args) ret bionic_##name params; ret bionic_##name##64 params { return bionic_##name args; } ret bionic_##name params

BOTH(int, sigemptyset, (set_t *s), (s)) { if (!s) { errno = EINVAL; return -1; } *s = 0; return 0; }
BOTH(int, sigfillset, (set_t *s), (s)) { if (!s) { errno = EINVAL; return -1; } *s = ~0ull; return 0; }
static int bit(const set_t *s, int sig) { if (s && sig >= 1 && sig <= 64) return 1; errno = EINVAL; return 0; }
int bionic_sigaddset64(set_t *s, int sig) { if (!bit(s, sig)) return -1; *s |= 1ull << (sig - 1); return 0; }
BOTH(int, sigdelset, (set_t *s, int sig), (s, sig)) { if (!bit(s, sig)) return -1; *s &= ~(1ull << (sig - 1)); return 0; }
int bionic_sigismember64(const set_t *s, int sig) { return bit(s, sig) ? (int)(*s >> (sig - 1) & 1) : -1; }
int bionic_sigaction(int sig, const void *act, void *old);   /* libc_bio */
int bionic_sigaction64(int sig, const void *act, void *old) { return bionic_sigaction(sig, act, old); }
BOTH(int, sigprocmask, (int how, const set_t *s, set_t *old), (how, s, old))
{
	sigset_t h, o;
	int r = sigprocmask(how, to_host(s, &h), &o);
	if (!r)
		from_host(&o, old);
	return r;
}
BOTH(int, pthread_sigmask, (int how, const set_t *s, set_t *old), (how, s, old))
{
	sigset_t h, o;
	int r = pthread_sigmask(how, to_host(s, &h), &o);
	if (!r)
		from_host(&o, old);
	return r;
}
BOTH(int, sigpending, (set_t *s), (s)) { sigset_t h; int r = sigpending(&h); if (!r) from_host(&h, s); return r; }
BOTH(int, sigsuspend, (const set_t *s), (s)) { sigset_t h; return sigsuspend(to_host(s, &h)); }
BOTH(int, sigwait, (const set_t *s, int *sig), (s, sig)) { sigset_t h; return sigwait(to_host(s, &h), sig); }
BOTH(int, sigwaitinfo, (const set_t *s, siginfo_t *i), (s, i)) { sigset_t h; return sigwaitinfo(to_host(s, &h), i); }
BOTH(int, sigtimedwait, (const set_t *s, siginfo_t *i, const struct timespec *t), (s, i, t)) { sigset_t h; return sigtimedwait(to_host(s, &h), i, t); }
BOTH(int, signalfd, (int fd, const set_t *s, int flags), (fd, s, flags)) { sigset_t h; return signalfd(fd, to_host(s, &h), flags); }
BOTH(int, ppoll, (struct pollfd *p, nfds_t n, const struct timespec *t, const set_t *s), (p, n, t, s)) { sigset_t h; return ppoll(p, n, t, to_host(s, &h)); }
BOTH(int, pselect, (int n, fd_set *r, fd_set *w, fd_set *e, const struct timespec *t, const set_t *s), (n, r, w, e, t, s))
{
	sigset_t h;
	return pselect(n, r, w, e, t, to_host(s, &h));
}
BOTH(int, epoll_pwait, (int fd, struct epoll_event *e, int n, int t, const set_t *s), (fd, e, n, t, s)) { sigset_t h; return epoll_pwait(fd, e, n, t, to_host(s, &h)); }

int __system_property_get(const char *name, char *value);   /* libc_bio */
int android_get_device_api_level(void)
{
	char v[92] = "";
	int n = __system_property_get("ro.build.version.sdk", v) > 0 ? atoi(v) : 0;
	return n > 0 ? n : -1;
}
