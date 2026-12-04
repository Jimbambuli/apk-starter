/* libwegc_c.so, the libc.so of apps' x86_64 code before bionic_translation's libc_bio (DT_NEEDED; data/bionic-wegc.cfg): functions of
 * bionic that neither it nor glibc has (or glibc under another name), those whose objects bionic keeps behind a pointer (posix_spawn), and
 * those that take a sigset_t: bionic's is 8 bytes (sigset64_t the same on 64-bit), glibc's
 * 128, so glibc's sigemptyset() would write over what follows an app's. The "bionic_" names are what the app's linker looks for first.
 * Calls with a mask go to the C library with its own type (ART's libsigchain stands before it there, as on Android). */
#define _GNU_SOURCE
#include <arpa/nameser.h>
#include <dlfcn.h>
#include <errno.h>
#include <limits.h>
#include <locale.h>
#include <poll.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <spawn.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/epoll.h>
#include <sys/ioctl.h>
#include <sys/select.h>
#include <sys/signalfd.h>
#include <time.h>
#include <wchar.h>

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
int bionic_epoll_pwait2(int fd, struct epoll_event *e, int n, const struct timespec *t, const set_t *s)
{
	sigset_t h;
	return epoll_pwait2(fd, e, n, t, to_host(s, &h));
}
int bionic_epoll_pwait2_64(int fd, struct epoll_event *e, int n, const struct timespec *t, const set_t *s) { return bionic_epoll_pwait2(fd, e, n, t, s); }
int bionic___ppoll64_chk(struct pollfd *p, nfds_t n, const struct timespec *t, const set_t *s, size_t size)   /* bionic fortify */
{
	if (size / sizeof *p < n) {
		fprintf(stderr, "FORTIFY: ppoll64: %zu-element pollfd array too small for %lu fds\n", size / sizeof *p, (unsigned long)n);
		abort();
	}
	return bionic_ppoll64(p, n, t, s);
}

/* posix_spawn: bionic's attributes and file actions are a pointer each (bionic/libc/bionic/spawn.cpp); here the pointer is to
 * glibc's object, so glibc never writes its larger structures into the app's */
static void *new_or_errno(size_t n, int *r) { void *p = calloc(1, n); *r = p ? 0 : ENOMEM; return p; }
int bionic_posix_spawnattr_init(posix_spawnattr_t **a)
{
	int r;
	posix_spawnattr_t *g = new_or_errno(sizeof *g, &r);
	if (r || (r = posix_spawnattr_init(g))) { free(g); return r; }
	*a = g;
	return 0;
}
int bionic_posix_spawnattr_destroy(posix_spawnattr_t **a) { int r = posix_spawnattr_destroy(*a); free(*a); *a = NULL; return r; }
int bionic_posix_spawnattr_setflags(posix_spawnattr_t **a, short f) { return posix_spawnattr_setflags(*a, f); }
int bionic_posix_spawnattr_getflags(posix_spawnattr_t *const *a, short *f) { return posix_spawnattr_getflags(*a, f); }
int bionic_posix_spawnattr_setpgroup(posix_spawnattr_t **a, pid_t g) { return posix_spawnattr_setpgroup(*a, g); }
int bionic_posix_spawnattr_getpgroup(posix_spawnattr_t *const *a, pid_t *g) { return posix_spawnattr_getpgroup(*a, g); }
int bionic_posix_spawnattr_setschedparam(posix_spawnattr_t **a, const struct sched_param *p) { return posix_spawnattr_setschedparam(*a, p); }
int bionic_posix_spawnattr_getschedparam(posix_spawnattr_t *const *a, struct sched_param *p) { return posix_spawnattr_getschedparam(*a, p); }
int bionic_posix_spawnattr_setschedpolicy(posix_spawnattr_t **a, int p) { return posix_spawnattr_setschedpolicy(*a, p); }
int bionic_posix_spawnattr_getschedpolicy(posix_spawnattr_t *const *a, int *p) { return posix_spawnattr_getschedpolicy(*a, p); }
BOTH(int, posix_spawnattr_setsigmask, (posix_spawnattr_t **a, const set_t *s), (a, s)) { sigset_t h; return posix_spawnattr_setsigmask(*a, to_host(s, &h)); }
BOTH(int, posix_spawnattr_setsigdefault, (posix_spawnattr_t **a, const set_t *s), (a, s)) { sigset_t h; return posix_spawnattr_setsigdefault(*a, to_host(s, &h)); }
BOTH(int, posix_spawnattr_getsigmask, (posix_spawnattr_t *const *a, set_t *s), (a, s))
{
	sigset_t h;
	int r = posix_spawnattr_getsigmask(*a, &h);
	if (!r)
		from_host(&h, s);
	return r;
}
BOTH(int, posix_spawnattr_getsigdefault, (posix_spawnattr_t *const *a, set_t *s), (a, s))
{
	sigset_t h;
	int r = posix_spawnattr_getsigdefault(*a, &h);
	if (!r)
		from_host(&h, s);
	return r;
}
int bionic_posix_spawn_file_actions_init(posix_spawn_file_actions_t **f)
{
	int r;
	posix_spawn_file_actions_t *g = new_or_errno(sizeof *g, &r);
	if (r || (r = posix_spawn_file_actions_init(g))) { free(g); return r; }
	*f = g;
	return 0;
}
int bionic_posix_spawn_file_actions_destroy(posix_spawn_file_actions_t **f) { int r = posix_spawn_file_actions_destroy(*f); free(*f); *f = NULL; return r; }
int bionic_posix_spawn_file_actions_addopen(posix_spawn_file_actions_t **f, int fd, const char *path, int flags, mode_t mode)
{
	return posix_spawn_file_actions_addopen(*f, fd, path, flags, mode);
}
int bionic_posix_spawn_file_actions_addclose(posix_spawn_file_actions_t **f, int fd) { return posix_spawn_file_actions_addclose(*f, fd); }
int bionic_posix_spawn_file_actions_adddup2(posix_spawn_file_actions_t **f, int fd, int to) { return posix_spawn_file_actions_adddup2(*f, fd, to); }
int bionic_posix_spawn_file_actions_addchdir_np(posix_spawn_file_actions_t **f, const char *path) { return posix_spawn_file_actions_addchdir_np(*f, path); }
int bionic_posix_spawn_file_actions_addfchdir_np(posix_spawn_file_actions_t **f, int fd) { return posix_spawn_file_actions_addfchdir_np(*f, fd); }
int bionic_posix_spawn(pid_t *pid, const char *path, posix_spawn_file_actions_t *const *f, posix_spawnattr_t *const *a, char *const argv[], char *const envp[])
{
	return posix_spawn(pid, path, f ? *f : NULL, a ? *a : NULL, argv, envp);
}
int bionic_posix_spawnp(pid_t *pid, const char *file, posix_spawn_file_actions_t *const *f, posix_spawnattr_t *const *a, char *const argv[], char *const envp[])
{
	return posix_spawnp(pid, file, f ? *f : NULL, a ? *a : NULL, argv, envp);
}

int __system_property_get(const char *name, char *value);   /* libc_bio */
int android_get_device_api_level(void)
{
	char v[92] = "";
	int n = __system_property_get("ro.build.version.sdk", v) > 0 ? atoi(v) : 0;
	return n > 0 ? n : -1;
}

/* bionic/libc/bionic/strsignal.cpp: names without "SIG" (glibc's sigabbrev_np), real-time signals by RTMIN/RTMAX */
int bionic_sig2str(int sig, char *str)
{
	if (sig >= SIGHUP && sig <= SIGSYS && sigabbrev_np(sig)) {
		strcpy(str, sigabbrev_np(sig));
		return 0;
	}
	if (sig == SIGRTMIN || sig == SIGRTMAX) {
		strcpy(str, sig == SIGRTMIN ? "RTMIN" : "RTMAX");
		return 0;
	}
	if (sig > SIGRTMIN && sig < SIGRTMAX) {
		if (sig - SIGRTMIN <= SIGRTMAX - sig)
			sprintf(str, "RTMIN+%d", sig - SIGRTMIN);
		else
			sprintf(str, "RTMAX-%d", SIGRTMAX - sig);
		return 0;
	}
	return -1;
}
int bionic_str2sig(const char *str, int *sig)
{
	for (int i = SIGHUP; i <= SIGSYS; i++)
		if (sigabbrev_np(i) && !strcmp(str, sigabbrev_np(i))) {
			*sig = i;
			return 0;
		}
	if (!strcmp(str, "RTMIN") || !strcmp(str, "RTMAX")) {
		*sig = str[3] == 'I' ? SIGRTMIN : SIGRTMAX;
		return 0;
	}
	int base = 0;
	if (!strncmp(str, "RTMIN+", 6)) {
		base = SIGRTMIN;
		str += 5;
	} else if (!strncmp(str, "RTMAX-", 6)) {
		base = SIGRTMAX;
		str += 5;
	}
	char *end = NULL;
	errno = 0;
	int offset = strtol(str, &end, 10);
	if (errno || *end)
		return -1;
	int result = base + offset;
	bool regular = base == 0 && result >= SIGHUP && result <= SIGSYS;
	bool realtime = result >= SIGRTMIN && result <= SIGRTMAX;
	if (!regular && !realtime)
		return -1;
	*sig = result;
	return 0;
}

/* bionic/libc/bionic/libgen.cpp: what follows the last slash (glibc has it as basename) */
const char *bionic___gnu_basename(const char *p) { const char *s = strrchr(p, '/'); return s ? s + 1 : p; }

/* glibc has it in libc_nonshared.a only */
int __cxa_at_quick_exit(void (*f)(void *), void *d);
int bionic_at_quick_exit(void (*f)(void))
{
	return __cxa_at_quick_exit((void (*)(void *))f, NULL);
}
/* <resolv.h> makes res_init __res_init in glibc */
int __res_init(void);
int bionic_res_init(void) { return __res_init(); }

/* the DNS message parser of <arpa/nameser.h> (BIND's ns_*, NDK since API 22): glibc has it in libresolv, with the same
 * ns_msg and ns_rr. libresolv is opened on its own (RTLD_LOCAL), so its other names (BIND's res_* on glibc's res_state,
 * which bionic's is not) stay out of the apps' libc. */
#undef ns_msg_getflag
static void *resolv_sym(const char *name)
{
	static void *lib;
	if (!lib) lib = dlopen("libresolv.so.2", RTLD_NOW | RTLD_LOCAL);
	void *f = lib ? dlsym(lib, name) : NULL;
	if (!f) { fprintf(stderr, "libwegc_c: %s not in libresolv: %s\n", name, dlerror()); abort(); }
	return f;
}
#define RESOLV(ret, name, params, args) \
	ret bionic_##name params { static __typeof__(name) *f; if (!f) f = resolv_sym(#name); return f args; }
RESOLV(int, ns_format_ttl, (unsigned long t, char *d, size_t n), (t, d, n))
RESOLV(unsigned int, ns_get16, (const unsigned char *p), (p))
RESOLV(unsigned long, ns_get32, (const unsigned char *p), (p))
RESOLV(int, ns_initparse, (const unsigned char *m, int n, ns_msg *h), (m, n, h))
RESOLV(int, ns_makecanon, (const char *s, char *d, size_t n), (s, d, n))
RESOLV(int, ns_msg_getflag, (ns_msg h, int flag), (h, flag))
RESOLV(int, ns_name_ntol, (const unsigned char *s, unsigned char *d, size_t n), (s, d, n))
RESOLV(void, ns_name_rollback, (const unsigned char *s, const unsigned char **dn, const unsigned char **last), (s, dn, last))
RESOLV(int, ns_parserr, (ns_msg *h, ns_sect s, int i, ns_rr *rr), (h, s, i, rr))
RESOLV(void, ns_put16, (unsigned int v, unsigned char *p), (v, p))
RESOLV(void, ns_put32, (unsigned long v, unsigned char *p), (v, p))
RESOLV(int, ns_samename, (const char *a, const char *b), (a, b))
RESOLV(int, ns_skiprr, (const unsigned char *p, const unsigned char *e, ns_sect s, int n), (p, e, s, n))
RESOLV(int, ns_sprintrr, (const ns_msg *h, const ns_rr *rr, const char *o, const char *z, char *b, size_t n), (h, rr, o, z, b, n))
RESOLV(int, ns_sprintrrf, (const unsigned char *m, size_t ml, const char *name, ns_class c, ns_type t, unsigned long ttl,
	const unsigned char *rd, size_t rl, const char *o, const char *z, char *b, size_t n), (m, ml, name, c, t, ttl, rd, rl, o, z, b, n))

int bionic_tcgetwinsize(int fd, struct winsize *w) { return ioctl(fd, TIOCGWINSZ, w); }
int bionic_tcsetwinsize(int fd, const struct winsize *w) { return ioctl(fd, TIOCSWINSZ, w); }

/* bionic's _l functions ignore the locale (only C and C.UTF-8) */
size_t bionic_mbsrtowcs_l(wchar_t *d, const char **s, size_t n, mbstate_t *ps, locale_t l) { return mbsrtowcs(d, s, n, ps); }
size_t bionic_wcsrtombs_l(char *d, const wchar_t **s, size_t n, mbstate_t *ps, locale_t l) { return wcsrtombs(d, s, n, ps); }

/* funopen64 (bionic/libc/stdio/stdio.cpp): funopen with a 64-bit seek, on glibc's fopencookie */
struct cookie64 {
	void *cookie;
	int (*rd)(void *, char *, int);
	int (*wr)(void *, const char *, int);
	off64_t (*sk)(void *, off64_t, int);
	int (*cl)(void *);
};
static ssize_t c64_read(void *c, char *b, size_t n) { struct cookie64 *k = c; return k->rd(k->cookie, b, n > INT_MAX ? INT_MAX : (int)n); }
static ssize_t c64_write(void *c, const char *b, size_t n) { struct cookie64 *k = c; return k->wr(k->cookie, b, n > INT_MAX ? INT_MAX : (int)n); }
static int c64_seek(void *c, off64_t *o, int w)
{
	struct cookie64 *k = c;
	off64_t r = k->sk(k->cookie, *o, w);
	if (r < 0)
		return -1;
	*o = r;
	return 0;
}
static int c64_close(void *c) { struct cookie64 *k = c; int r = k->cl ? k->cl(k->cookie) : 0; free(k); return r; }
FILE *bionic_funopen64(const void *cookie, int (*rd)(void *, char *, int), int (*wr)(void *, const char *, int), off64_t (*sk)(void *, off64_t, int), int (*cl)(void *))
{
	if (!rd && !wr) {
		errno = EINVAL;
		return NULL;
	}
	struct cookie64 *k = malloc(sizeof *k);
	if (!k)
		return NULL;
	*k = (struct cookie64){(void *)cookie, rd, wr, sk, cl};
	cookie_io_functions_t f = {rd ? c64_read : NULL, wr ? c64_write : NULL, sk ? c64_seek : NULL, c64_close};
	FILE *r = fopencookie(k, rd && wr ? "r+" : rd ? "r" : "w", f);
	if (!r)
		free(k);
	return r;
}

