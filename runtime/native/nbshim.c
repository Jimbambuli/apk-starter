/* nbshim: the native bridge of ART for app libraries built against bionic (what an APK ships in lib/<abi>/).
 * libnativebridge opens -XX:NativeBridge=libnbshim.so with glibc dlopen() and uses its "NativeBridgeItf".
 * The host libnativeloader tries glibc dlopen() first; a bionic library fails there (NEEDED libc.so, versioned LIBC
 * symbols) and comes here (NativeBridgeIsSupported -> NativeBridgeLoadLibrary):
 *   x86_64 bionic library -> bionic_translation (the bionic linker on glibc), JNI functions called directly
 *   arm64 library          -> Digitalis/Berberis (libberberis_arm64.so, itself a bionic library, opened the same way)
 * Env: NB_LIB = libberberis_arm64.so (optional; without it only x86_64 libraries), BIONIC_LD_LIBRARY_PATH (bionic_translation:
 * directories whose libraries the bionic linker links itself; the directory of every x86_64 app library is added). */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <elf.h>
#include <fcntl.h>
#include <link.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

void *bionic_dlopen(const char *filename, int flag);
void *bionic_dlsym(void *handle, const char *symbol);
const char *bionic_dlerror(void);
int bionic_dlclose(void *handle);
void dl_parse_library_path(const char *path, char *delim);
/* bionic_translation reports loaded libraries to gdb through this pointer; the main program fills it (ATL does so in its
 * main). Under the AOSP host dalvikvm nobody does, so the shim sets it (probe a3). */
extern struct r_debug *_r_debug_ptr;

/* NativeBridgeCallbacks version 8 (art/libnativebridge/include/nativebridge/native_bridge.h): version, 21 functions */
enum { INIT, LOAD, TRAMP, ISSUP, APPENV, COMPAT, SIGH, UNLOAD, ERR, PATHSUP, ANONNS, CREATENS, LINKNS, LOADEXT, VENDNS,
       EXPNS, PREFORK, TRAMPJNI, TRAMPFP, ISNBFP, NFN };
struct itf { uint32_t version; void *f[NFN]; };
#define G(i, T) ((T)guest->f[i])
static const struct itf *guest;                    /* Berberis, or NULL */
static char err[512];

/* handles of x86_64 bionic libraries (everything else came from Berberis) */
static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
static void *own[256]; static int nown;
static char ldpath[4096];
static bool is_own(void *h)
{
	bool r = false;
	pthread_mutex_lock(&mu);
	for (int i = 0; i < nown && !r; i++) r = own[i] == h;
	pthread_mutex_unlock(&mu);
	return r;
}

static int machine(const char *path)
{
	Elf64_Ehdr e;
	int fd = path ? open(path, O_RDONLY | O_CLOEXEC) : -1;
	if (fd < 0) return -1;
	ssize_t n = read(fd, &e, sizeof e);
	close(fd);
	if (n != sizeof e || memcmp(e.e_ident, ELFMAG, SELFMAG)) return -1;
	return e.e_machine;
}

/* the bionic linker links a library itself only if it lies in one of its search directories */
static void add_dir(const char *path)
{
	char d[1024]; const char *s = strrchr(path, '/');
	if (!s || (size_t)(s - path) >= sizeof d) return;
	memcpy(d, path, s - path); d[s - path] = 0;
	pthread_mutex_lock(&mu);
	char *p = ldpath; size_t l = strlen(d); bool have = false;
	while (*p && !have) { have = !strncmp(p, d, l) && (p[l] == ':' || !p[l]); p = strchrnul(p, ':'); if (*p) p++; }
	if (!have && strlen(ldpath) + l + 2 < sizeof ldpath) {
		if (*ldpath) strcat(ldpath, ":");
		strcat(ldpath, d);
		dl_parse_library_path(ldpath, ":");
	}
	pthread_mutex_unlock(&mu);
}

/* A bare file name (System.loadLibrary of the boot class path: Runtime passes System.mapLibraryName's name, and Android's
 * linker resolves it in the namespace of the caller's APEX): the first file of that name in the bionic search path, as the
 * bionic linker's own lookup of a name. */
static const char *resolve(const char *path, char *buf, size_t n)
{
	const char *r = path;
	if (!path || strchr(path, '/')) return r;
	pthread_mutex_lock(&mu);
	for (const char *p = ldpath; *p && r == path; ) {
		const char *e = strchrnul(p, ':');
		snprintf(buf, n, "%.*s/%s", (int)(e - p), p, path);
		if (e > p && !access(buf, R_OK)) r = buf;
		p = *e ? e + 1 : e;
	}
	pthread_mutex_unlock(&mu);
	return r;
}

static void *own_load(const char *path, int flag)
{
	add_dir(path);
	void *h = bionic_dlopen(path, flag);
	if (!h) { snprintf(err, sizeof err, "%s", bionic_dlerror()); return NULL; }
	pthread_mutex_lock(&mu);
	if (nown < (int)(sizeof own / sizeof *own)) own[nown++] = h;
	pthread_mutex_unlock(&mu);
	fprintf(stderr, "nbshim: loaded x86_64 bionic library %s\n", path);
	return h;
}

/* Without zygote, Runtime::Start initializes the bridge with the runtime ISA ("x86_64"); on Android the zygote passes the
 * app's ISA ("arm64"), and Berberis rejects anything else. */
static const char *guest_isa(const char *isa) { return (isa && !strcmp(isa, "x86_64")) ? "arm64" : isa; }

static bool initialize(const void *cbs, const char *dir, const char *isa)
{
	if (!guest) return true;
	bool r = G(INIT, bool (*)(const void *, const char *, const char *))(cbs, dir, guest_isa(isa));
	fprintf(stderr, "nbshim: Berberis initialize(isa %s -> %s) = %d\n", isa ? isa : "(null)", guest_isa(isa), r);
	if (!r) guest = NULL;   /* x86_64 libraries still work */
	return true;
}
static void *exported_ns(const char *n);
/* The host libnativeloader has no class loader namespaces and passes none (NativeBridgeLoadLibrary). An arm64 library goes
 * into a namespace for its directory instead, as on Android into its class loader's: library path the directory, type
 * shared with Berberis' default namespace (its paths and libraries, as libnativeloader's shared namespaces), so the guest
 * linker finds the app's other libraries there (NEEDED, dlopen by name). */
static void *dir_ns(const char *path)
{
	static struct { char dir[1024]; void *ns; } nss[16]; static int nns;
	char d[1024]; const char *s = strrchr(path, '/'); void *ns = NULL;
	if (!s || (size_t)(s - path) >= sizeof d) return NULL;
	memcpy(d, path, s - path); d[s - path] = 0;
	pthread_mutex_lock(&mu);
	for (int i = 0; i < nns && !ns; i++) if (!strcmp(nss[i].dir, d)) ns = nss[i].ns;
	if (!ns && nns < (int)(sizeof nss / sizeof *nss)) {
		ns = G(CREATENS, void *(*)(const char *, const char *, const char *, uint64_t, const char *, void *))(
			"classloader-namespace", d, d, 2 /* ANDROID_NAMESPACE_TYPE_SHARED */, d, exported_ns("default"));
		if (ns) { snprintf(nss[nns].dir, sizeof nss[nns].dir, "%s", d); nss[nns++].ns = ns; }
	}
	pthread_mutex_unlock(&mu);
	return ns;
}
static void *load(const char *path, int flag)
{
	char b[4096]; path = resolve(path, b, sizeof b);
	if (machine(path) == EM_X86_64) return own_load(path, flag);
	void *ns = guest ? dir_ns(path) : NULL;
	void *h = !guest ? NULL : ns ? G(LOADEXT, void *(*)(const char *, int, void *))(path, flag, ns)
	                             : G(LOAD, void *(*)(const char *, int))(path, flag);
	fprintf(stderr, "nbshim: arm64 library %s through Berberis: %s\n", path, h ? "loaded" : guest ? G(ERR, const char *(*)(void))() : "failed");
	return h;
}
static void *load_ext(const char *path, int flag, void *ns)
{
	if (machine(path) == EM_X86_64) return own_load(path, flag);
	void *h = guest ? G(LOADEXT, void *(*)(const char *, int, void *))(path, flag, ns) : NULL;
	fprintf(stderr, "nbshim: arm64 library %s through Berberis: %s\n", path, h ? "loaded" : "failed");
	return h;
}
static void *tramp(void *h, const char *name, const char *shorty, uint32_t len)
{
	if (is_own(h)) return bionic_dlsym(h, name);
	return guest ? G(TRAMP, void *(*)(void *, const char *, const char *, uint32_t))(h, name, shorty, len) : NULL;
}
static void *tramp_jni(void *h, const char *name, const char *shorty, uint32_t len, int type)
{
	if (is_own(h)) return bionic_dlsym(h, name);
	return guest ? G(TRAMPJNI, void *(*)(void *, const char *, const char *, uint32_t, int))(h, name, shorty, len, type) : NULL;
}
static bool is_supported(const char *path)
{
	char b[4096]; path = resolve(path, b, sizeof b);
	int m = machine(path);
	if (m == EM_X86_64) return true;
	if (m != EM_AARCH64) return false;
	if (!guest) { snprintf(err, sizeof err, "%s: arm64 library, no native bridge for arm64 (NB_LIB)", path); return false; }
	return G(ISSUP, bool (*)(const char *))(path);
}
static const void *app_env(const char *isa) { return guest ? G(APPENV, const void *(*)(const char *))(guest_isa(isa)) : NULL; }
static bool compatible(uint32_t v) { return v <= 8 && (!guest || G(COMPAT, bool (*)(uint32_t))(v)); }
static void *sig_handler(int sig) { return guest ? G(SIGH, void *(*)(int))(sig) : NULL; }
static int unload(void *h)
{
	if (is_own(h)) return 0;   /* as bionic's dlclose for libraries with JNI code: stays mapped */
	return guest ? G(UNLOAD, int (*)(void *))(h) : -1;
}
static const char *error(void) { return *err ? err : guest ? G(ERR, const char *(*)(void))() : "nbshim: error"; }
static bool path_supported(const char *p) { return guest ? G(PATHSUP, bool (*)(const char *))(p) : true; }
static void *create_ns(const char *name, const char *ld, const char *def, uint64_t type, const char *perm, void *parent)
{
	return guest ? G(CREATENS, void *(*)(const char *, const char *, const char *, uint64_t, const char *, void *))(name, ld, def, type, perm, parent) : NULL;
}
static bool link_ns(void *from, void *to, const char *libs) { return guest ? G(LINKNS, bool (*)(void *, void *, const char *))(from, to, libs) : false; }
static void *vendor_ns(void) { return guest ? G(VENDNS, void *(*)(void))() : NULL; }
static void *exported_ns(const char *n) { return guest ? G(EXPNS, void *(*)(const char *))(n) : NULL; }
static void pre_fork(void) { if (guest) G(PREFORK, void (*)(void))(); }
static void *tramp_fp(const void *m, const char *shorty, uint32_t len, int type)
{
	return guest ? G(TRAMPFP, void *(*)(const void *, const char *, uint32_t, int))(m, shorty, len, type) : (void *)m;
}
static bool is_nb_fp(const void *m) { return guest && G(ISNBFP, bool (*)(const void *))(m); }

__attribute__((visibility("default"))) struct itf NativeBridgeItf = {8, {
	initialize, load, tramp, is_supported, app_env, compatible, sig_handler, unload, error, path_supported, NULL, create_ns,
	link_ns, load_ext, vendor_ns, exported_ns, pre_fork, tramp_jni, tramp_fp, is_nb_fp}};

__attribute__((constructor)) static void nbshim_init(void)
{
	if (!_r_debug_ptr) _r_debug_ptr = &_r_debug;
	const char *p = getenv("BIONIC_LD_LIBRARY_PATH");
	if (p) snprintf(ldpath, sizeof ldpath, "%s", p);
	const char *lib = getenv("NB_LIB");
	if (!lib) return;
	void *h = bionic_dlopen(lib, RTLD_NOW);
	const struct itf *g = h ? bionic_dlsym(h, "NativeBridgeItf") : NULL;
	if (!g) { fprintf(stderr, "nbshim: %s: %s\n", lib, h ? "no NativeBridgeItf" : bionic_dlerror()); return; }
	if (g->version < 8) { fprintf(stderr, "nbshim: %s: NativeBridgeItf version %u < 8\n", lib, g->version); return; }
	guest = g;
	fprintf(stderr, "nbshim: loaded %s, NativeBridgeItf version %u\n", lib, g->version);
}
