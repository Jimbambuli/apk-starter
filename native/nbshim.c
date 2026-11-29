/* nbshim (from digitalis-probe, reused in probe a3): glibc shim for the native bridge of ART.
 * libnativebridge opens -XX:NativeBridge=<lib> with glibc dlopen() and looks up "NativeBridgeItf".
 * Digitalis' libberberis_arm64.so is a bionic library, so it has to go through bionic_translation.
 * This shim does exactly that and re-exports a copy of the callback table.
 * Env: NB_LIB = path of libberberis_arm64.so */
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <link.h>

void *bionic_dlopen(const char *filename, int flag);
/* bionic_translation reports loaded libraries to gdb through this pointer; the main program fills it
 * (ATL does so in its main). Under the AOSP host dalvikvm nobody does, so the shim sets it (probe a3). */
extern struct r_debug *_r_debug_ptr;
void *bionic_dlsym(void *handle, const char *symbol);
const char *bionic_dlerror(void);

#define ITF_BYTES 512

/* ATL starts ART without zygote, so Runtime::Start initializes the bridge with the runtime ISA
 * ("x86_64"); on Android the zygote passes the app's ISA ("arm64"), and Berberis rejects anything
 * else. Probe only: hand the guest ISA to initialize()/getAppEnv(). */
typedef int (*init_fn)(const void *, const char *, const char *);
typedef const void *(*env_fn)(const char *);
static init_fn real_init;
static env_fn real_env;
static const char *fix_isa(const char *isa) { return (isa && !strcmp(isa, "x86_64")) ? "arm64" : isa; }
static int wrap_init(const void *cbs, const char *dir, const char *isa)
{
	fprintf(stderr, "nbshim: initialize(private_dir=%s, isa=%s -> %s)\n", dir ? dir : "(null)", isa ? isa : "(null)", fix_isa(isa));
	int r = real_init(cbs, dir, fix_isa(isa));
	fprintf(stderr, "nbshim: initialize -> %d\n", r);
	return r;
}
/* digitalis-2: SetupEnvironment() touches android.os.Build (CPU_ABI), whose <clinit> needs
 * Log.println_native. ATL registers that only later (libtranslation_layer_main), so under
 * -Xforce-nb-testing the class init fails for good. Probe only: ATL_NB_NO_APPENV=1 skips it. */
static const void *wrap_env(const char *isa)
{
	if (getenv("ATL_NB_NO_APPENV")) {
		fprintf(stderr, "nbshim: getAppEnv(%s) -> NULL (ATL_NB_NO_APPENV)\n", isa ? isa : "(null)");
		return NULL;
	}
	return real_env(fix_isa(isa));
}
__attribute__((visibility("default"))) unsigned char NativeBridgeItf[ITF_BYTES];

__attribute__((constructor)) static void nbshim_init(void)
{
	const char *lib = getenv("NB_LIB");
	if (!lib) {
		fprintf(stderr, "nbshim: NB_LIB not set\n");
		return;
	}
	if (!_r_debug_ptr)
		_r_debug_ptr = &_r_debug;
	void *h = bionic_dlopen(lib, RTLD_NOW);
	if (!h) {
		fprintf(stderr, "nbshim: bionic_dlopen(%s) failed: %s\n", lib, bionic_dlerror());
		return;
	}
	void *itf = bionic_dlsym(h, "NativeBridgeItf");
	if (!itf) {
		fprintf(stderr, "nbshim: NativeBridgeItf not found\n");
		return;
	}
	size_t n = ITF_BYTES;
	const char *sz = getenv("NB_ITF_SIZE");
	if (sz)
		n = strtoul(sz, NULL, 0);
	memcpy(NativeBridgeItf, itf, n);
	void **f = (void **)(NativeBridgeItf + 8);
	real_init = (init_fn)f[0];
	f[0] = (void *)wrap_init;
	real_env = (env_fn)f[4];
	f[4] = (void *)wrap_env;
	fprintf(stderr, "nbshim: loaded %s, NativeBridgeItf version %u\n", lib, *(uint32_t *)NativeBridgeItf);
}
