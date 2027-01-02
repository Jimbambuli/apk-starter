"""Start APK Starter from its AppImage (bin/apk-starter runs this with the bundled Python).

The AppImage is made with quick-sharun (build.sh): every program in it starts through sharun with the bundled dynamic
loader and libraries, so it runs on systems with an older or no glibc. Its runtime (uruntime) mounts the AppImage at a
place that stays the same for a build and user (or extracts it) and sets APPDIR; programs that still run from it
keep it mounted. Such a stable place matters to ART: its compiled files (boot image, ATL's jars, the apps) record the
real paths of the jars, with a new path on each start everything would be compiled again.

Here: the environment of a native build (as bin/apk-starter sets it for an installation by native/meson.build); data
and menu entries as a native build has them, the Flatpak's stay apart (README). sharun has set the variables of the
bundled libraries (GTK, GIO, GdkPixbuf, Mesa, PipeWire ...) already.
"""
import hashlib
import locale
import os
import platform
import sys

APP_ID = "io.github.Jimbambuli.ApkStarter"
BUILD_PREFIX = "/usr/lib/apk-starter"      # packaging/appimage/build.sh: where the native build was installed
PREFIX = "lib/apk-starter"                  # where quick-sharun puts it in the AppDir
# the PEM bundles of the system's CA certificates (with the CAs added locally), in the order Go and curl look for them
CA_FILES = ("/etc/ssl/certs/ca-certificates.crt", "/etc/pki/tls/certs/ca-bundle.crt", "/etc/ssl/ca-bundle.pem",
            "/etc/pki/tls/cacert.pem", "/etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem", "/etc/ssl/cert.pem")
# variables this file changes: their values from outside the AppImage are kept for a nested start
SAVED = ("PATH", "XDG_DATA_DIRS")


def lost_language(env) -> str | None:
    """The desktop's language where the bundled C library finds no locale for it (Alpine, postmarketOS, a locale that
    is not generated): quick-sharun's anylinux.so has set LC_ALL to one of the bundled locales then. gettext and ATL
    follow LANGUAGE all the same."""
    if env.get("LANGUAGE") or env.get("LC_ALL") not in ("C.UTF-8", "en_US.UTF-8"):
        return None
    name = env.get("LC_MESSAGES") or env.get("LANG") or ""
    try:
        locale.setlocale(locale.LC_MESSAGES, name)
        return None                         # the system has it: LC_ALL is the user's own
    except locale.Error:
        return name.split(".")[0] or None


def state_dir() -> str:
    run = os.environ.get("XDG_RUNTIME_DIR", "")
    try:
        st = os.stat(run)
        if run and st.st_uid == os.getuid() and (st.st_mode & 0o077) == 0:
            return run
    except OSError:
        pass
    d = os.path.join(os.environ.get("XDG_CACHE_HOME") or os.path.expanduser("~/.cache"), APP_ID)
    os.makedirs(d, mode=0o700, exist_ok=True)
    return d


def digitalis_root(prefix: str, base: str) -> str | None:
    """BERBERIS_SYSTEM_ROOT for ATL's native bridge: the guest linker reads <root>/system/etc/ld.config.arm64.txt,
    whose namespaces must name the real directories of the tree (in the mount). A tree of links to the bundle with
    that one file written here."""
    tree = os.path.join(prefix, "lib/digitalis/system")
    root = os.path.join(base, f"apk-starter-appimage-{hashlib.sha256(tree.encode()).hexdigest()[:12]}-digitalis")
    if platform.machine() != "x86_64" or not os.path.isdir(tree):
        return None
    if os.path.isdir(os.path.join(root, "system/etc")):
        return root
    tmp = f"{root}.{os.getpid()}"
    os.makedirs(os.path.join(tmp, "system/etc"))
    for name in os.listdir(tree):
        if name != "etc":
            os.symlink(os.path.join(tree, name), os.path.join(tmp, "system", name))
    for name in os.listdir(os.path.join(tree, "etc")):
        src, dst = os.path.join(tree, "etc", name), os.path.join(tmp, "system/etc", name)
        if name.startswith("ld.config."):
            with open(src, encoding="utf-8") as f:
                text = f.read()
            with open(dst, "w", encoding="utf-8") as f:
                f.write(text.replace(f"{BUILD_PREFIX}/lib/digitalis/system", tree))
        else:
            os.symlink(src, dst)
    try:
        os.rename(tmp, root)
    except OSError:                          # made by another start meanwhile
        pass
    return root


def ca_file(env) -> str | None:
    """The system's CA bundle: SSL_CERT_FILE (sharun sets it where Debian's place is missing), else the first one."""
    if os.path.isfile(env.get("SSL_CERT_FILE", "")):
        return env["SSL_CERT_FILE"]
    return next((f for f in CA_FILES if os.path.isfile(f)), None)


def main() -> None:
    here = os.path.dirname(os.path.realpath(__file__))
    prefix = os.path.join(here, PREFIX)
    env = os.environ
    # menu entries and ATL's call-backs start the AppImage file again (or AppRun of an extracted tree)
    env["APK_STARTER_PROGRAM"] = env.get("APPIMAGE") or os.path.join(here, "AppRun")
    for var in SAVED:                        # the values from outside, also for a start from inside the AppImage
        key = f"APK_STARTER_APPIMAGE_OUTSIDE_{var}"
        if key not in env:
            env[key] = env.get(var, "")
    outside = {var: env[f"APK_STARTER_APPIMAGE_OUTSIDE_{var}"] for var in SAVED}
    if env.get("APK_STARTER_NATIVE") != "1":
        # the native build's folders (bin/apk-starter): the Flatpak has ~/.var/app/<id>, so the two never meet
        home = os.path.expanduser("~")
        data = env.get("XDG_DATA_HOME") or os.path.join(home, ".local/share")
        cache = env.get("XDG_CACHE_HOME") or os.path.join(home, ".cache")
        env["APK_STARTER_NATIVE"] = "1"
        env["APK_STARTER_MENU_DIR"] = os.path.join(data, "applications")
        env["XDG_DATA_HOME"] = os.path.join(data, APP_ID)
        env["XDG_CACHE_HOME"] = os.path.join(cache, APP_ID)
    env["APK_STARTER_PREFIX"] = prefix
    # own menu entry names (io.github.Jimbambuli.ApkStarter.AppImage.<pkg>.desktop), not those of the Flatpak
    env["APK_STARTER_ENTRY_SUFFIX"] = "AppImage"
    env["PATH"] = ":".join(filter(None, [os.path.join(prefix, "bin"), os.path.join(here, "bin"), outside["PATH"]]))
    # <prefix>/share as in the Flatpak (/app/share): bionic_translation reads its library overrides from
    # <data dir>/bionic_translation/cfg.d (libc.so of the native bridge, libmediandk.so)
    data_dirs = outside["XDG_DATA_DIRS"] or "/usr/local/share:/usr/share"
    env["XDG_DATA_DIRS"] = ":".join([os.path.join(prefix, "share"), os.path.join(here, "share"), data_dirs])
    # WebKit's bubblewrap sandbox cannot bind the AppImage's paths (README, «AppImage»)
    env["WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS"] = "1"
    # the system's CA bundle for OpenSSL (Python) and ATL's Java side (launch.py); GnuTLS finds it itself (build.sh)
    if ca := ca_file(env):
        env["SSL_CERT_FILE"] = env["APK_STARTER_TRUST_STORE"] = ca
    if bridge_root := digitalis_root(prefix, state_dir()):
        env["BERBERIS_SYSTEM_ROOT"] = bridge_root
    if language := lost_language(env):
        env["LANGUAGE"] = language
    for k in ("PYTHONHOME", "PYTHONPATH"):
        env.pop(k, None)
    python = os.path.join(here, "bin/python3")        # a link to sharun (sys.executable may be the bare program)
    os.execv(python, [python, os.path.join(prefix, "bin/apk-starter"), *sys.argv[1:]])


if __name__ == "__main__":
    main()
