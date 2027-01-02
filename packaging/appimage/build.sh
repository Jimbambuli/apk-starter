#!/bin/sh
# build.sh TARBALL OUTDIR (as root in a throwaway Debian 13 container, x86_64 or aarch64): the AppImage of APK Starter from
# the offline source bundle (packaging/collect-sources.sh). It runs on any Linux of the same architecture, with or
# without glibc: it brings its own C library and dynamic loader, Mesa, GTK, WebKitGTK and the sound libraries.
#   1. the native build (native/meson.build, prefix /usr/lib/apk-starter as the .deb, on x86_64 with Digitalis),
#      installed into this container; libgtk-4 built again from Debian's GTK release with
#      gtk4-linux-dmabuf-version.patch (Debian's crashes with KWin 6.8) and installed over Debian's;
#   2. quick-sharun (Anylinux-AppImages, pinned below): the starter, ATL and ART with every library they need, sharun as
#      the loader of each program, uruntime as the AppImage runtime (DwarFS) -> OUTDIR/APK_Starter-VERSION-ARCH.AppImage;
#   3. on x86_64 sharun itself built again from the same release as a static PIE (see below).
# Network: apt, the Digitalis bundle (sha256 from the manifest), the GTK release and quick-sharun with what it downloads
# (all sha256-pinned). WORK (default /build/aiwork) keeps the native build between runs (build.py rebuilds a component
# only when its commit changed).
set -eu
tar=$(realpath "$1"); out=$(realpath "$2")
work=${WORK:-/build/aiwork}; prefix=/usr/lib/apk-starter
arch=$(uname -m); digitalis=false
case $arch in x86_64) digitalis=true;; aarch64) ;; *) echo "build.sh: x86_64 and aarch64 only" >&2; exit 1;; esac
# quick-sharun of Anylinux-AppImages at a fixed commit; it pins sharun, uruntime/appimagetool and the rest by sha256
qs_commit=e32263b9be87f3d888f7d25ebe43f0563f9f1bad
qs_sha=8018db1f62c661c54be2aedef58af0573190ad6c96595ab1d48a57b49537fc87
# sharun of that quick-sharun (its SHARUN_LINK), the commit of the release, and the Rust installer for building it
sharun_ver=3.12.1; sharun_commit=34632fbc1e7b8a6bcd3f32da1eb642a7fdac68ed
rustup_ver=1.28.2; rustup_sha=20a06e644b0d9bd2fbdbfd52d42540bdde820ea7df86e92e533c073da0cdd43c   # x86_64
mkdir -p "$work" "$out"
t0=$(date +%s); stamp() { echo "== $(($(date +%s) - t0)) s: $*"; }

stamp apt
export DEBIAN_FRONTEND=noninteractive LC_ALL=C.UTF-8 LANG=C.UTF-8
apt-get update -qq
apt-get install -y -qq --no-install-recommends xz-utils ca-certificates >/dev/null
rm -rf "$work/src"; mkdir -p "$work/src"
tar -xf "$tar" -C "$work/src"
src=$(echo "$work"/src/apk-starter-*); version=${src##*/apk-starter-}
# a fixed folder name: the kept native build remembers its source path, a new version must not change it
mv "$src" "$work/src/apk-starter"; src=$work/src/apk-starter
here=$src/packaging/appimage
# what the AppImage brings besides the libraries the programs link: Mesa (GL, EGL, GBM, Vulkan), the sound modules,
# GTK's icons, GIO's TLS module, GdkPixbuf's loaders; pipewire-alsa: many systems make PipeWire the default of ALSA,
# without its module ATL's sound fails there
# shellcheck disable=SC2046
apt-get install -y -qq --no-install-recommends $(grep -v '^#' "$src/native/packages-debian.txt") \
  glib-networking libgdk-pixbuf2.0-bin librsvg2-common webp-pixbuf-loader libglib2.0-bin adwaita-icon-theme \
  libgl1-mesa-dri libegl-mesa0 libglx-mesa0 mesa-vulkan-drivers libgbm1 libasound2-plugins pipewire-alsa \
  libpipewire-0.3-modules libspa-0.2-modules libpulse0 p11-kit p11-kit-modules fontconfig-config fonts-dejavu-core \
  file curl binutils git >/dev/null
multiarch=$(dpkg-architecture -qDEB_HOST_MULTIARCH)

stamp "native build $version"
[ -f "$work/obj/build.ninja" ] || meson setup "$work/obj" "$src/native" --prefix=$prefix -Ddownload=false -Ddigitalis=$digitalis >/dev/null
meson configure "$work/obj" -Ddigitalis=$digitalis >/dev/null   # the source directory may have moved: setup keeps it
nice meson compile -C "$work/obj" > "$out/native-build.log" 2>&1 || { tail -40 "$out/native-build.log"; exit 1; }
rm -rf $prefix
meson install -C "$work/obj" --no-rebuild >/dev/null

# libgtk-4 of Debian's GTK release with one change (gtk4-linux-dmabuf-version.patch); the rest of GTK (typelib, data)
# stays Debian's, which is why the release must be the same
gtkv=4.18.6; gtksha=e1817c650ddc3261f9a8345b3b22a26a5d80af154630dedc03cc7becefffd0fa
have=$(dpkg-query -W -f '${Version}' libgtk-4-1); case $have in $gtkv+*|$gtkv-*) ;; *)
  echo "build.sh: Debian's GTK is $have, the patch is for $gtkv: update gtkv/gtksha" >&2; exit 1;; esac
gtk=$work/gtk-$gtkv; m=${gtkv#4.}; gtkso=libgtk-4.so.1.${m%.*}00.${m#*.}
if [ ! -f "$gtk/stamp" ] || [ "$(cat "$gtk/stamp")" != "$(sha256sum "$here/gtk4-linux-dmabuf-version.patch")" ]; then
  stamp "GTK $gtkv"
  apt-get install -y -qq --no-install-recommends libpng-dev libjpeg-dev libtiff-dev glslc sassc >/dev/null
  mkdir -p "$gtk"; curl -fsSL -o "$gtk.tar.xz" "https://download.gnome.org/sources/gtk/${gtkv%.*}/gtk-$gtkv.tar.xz"
  echo "$gtksha  $gtk.tar.xz" | sha256sum -c --quiet
  tar -xJf "$gtk.tar.xz" -C "$gtk" --strip-components=1 && patch -d "$gtk" -p1 < "$here/gtk4-linux-dmabuf-version.patch"
  meson setup "$gtk/b" "$gtk" --prefix=/usr "--libdir=lib/$multiarch" --buildtype=release -Dintrospection=disabled \
    -Ddocumentation=false -Dman-pages=false -Dbuild-demos=false -Dbuild-examples=false -Dbuild-tests=false \
    -Dbuild-testsuite=false -Dmedia-gstreamer=disabled -Dprint-cups=disabled -Dprint-cpdb=disabled \
    -Dcloudproviders=disabled -Dsysprof=disabled -Dtracker=disabled -Dcolord=disabled -Daccesskit=disabled >/dev/null
  nice ninja -C "$gtk/b" gtk/$gtkso > "$out/gtk-build.log" 2>&1 || { tail -20 "$out/gtk-build.log"; exit 1; }
  sha256sum "$here/gtk4-linux-dmabuf-version.patch" > "$gtk/stamp"
fi
install -m 644 "$gtk/b/gtk/$gtkso" "/usr/lib/$multiarch/$gtkso"

stamp quick-sharun
qs=$work/quick-sharun-$qs_commit.sh
[ -f "$qs" ] || curl -fsSL -o "$qs" "https://raw.githubusercontent.com/pkgforge-dev/Anylinux-AppImages/$qs_commit/useful-tools/quick-sharun.sh"
echo "$qs_sha  $qs" | sha256sum -c --quiet; chmod +x "$qs"
appdir=$work/AppDir; rm -rf "$appdir" "$work/tmp"; mkdir -p "$appdir/bin" "$work/tmp"
# the starter: quick-sharun's AppRun.sh runs bin/apk-starter (MAIN_BIN), which runs apprun.py with the bundled Python
install -m 755 "$here/apk-starter.sh" "$appdir/bin/apk-starter"
py=$(readlink -f /usr/bin/python3); id=$(sha256sum "$tar" | cut -c1-16)
APP_ID=io.github.Jimbambuli.ApkStarter
sed -e 's/^Exec=.*/Exec=apk-starter %f/' -e "s/^Icon=.*/Icon=$APP_ID/" "$prefix/share/applications/$APP_ID.desktop" > "$work/$APP_ID.desktop"
# CROSS_LIBC_DLOPEN=0: its preloaded dlopen() takes the libraries of ATL's native bridge (bionic) for host libraries
# of another C library and aborts (sigsetjmp); the AppImage loads no driver of the host through it.
# Debian's Mesa with LLVM (llvmpipe, the fallback without a usable GPU: containers, VMs, old kernels for radeonsi);
# quick-sharun warns about its size (I_WANT_FAT_APPIMAGE), its own Mesa builds without LLVM are Arch packages.
# The programs, and the directories copied whole (their programs and libraries are deployed as well); Digitalis
# (arm64 code for ATL's native bridge, not run by this system's loader) is copied afterwards as it is
progs=$(find $prefix -path $prefix/lib/digitalis -prune -o -type f -perm -u+x -exec sh -c \
  'for f; do case $(head -c 4 "$f") in *ELF*) case $f in *.so|*.so.*) ;; *) echo "$f";; esac;; esac; done' sh {} +)
digi=$work/digitalis; rm -rf "$digi"
[ ! -d $prefix/lib/digitalis ] || mv $prefix/lib/digitalis "$digi"
# quick-sharun moves paths compiled into programs (WebKit's helpers, p11-kit's modules) to /tmp/<name> and links
# /tmp/<name> to the mount at each start. Such a link belongs to the first user: on a computer with several users the
# others get a link they cannot replace and that leads into a mount they cannot read (WebView and TLS fail). The
# names are chosen here and mapped per process to the own mount (PATH_MAPPING, sharun's path-mapping.so):
# each user and each AppImage sees its own files, whatever is in /tmp.
name() { tr -dc A-Za-z0-9 < /dev/urandom | head -c "$1"; }
_tmp_bin=$(name 3); _tmp_lib=$(name 3); _tmp_share=$(name 5)   # as long as usr/bin, usr/lib, usr/share (binary patches)
export _tmp_bin _tmp_lib _tmp_share PATH_MAPPING="/tmp/$_tmp_bin:\${SHARUN_DIR}/bin
/tmp/$_tmp_lib:\${SHARUN_DIR}/lib
/tmp/$_tmp_share:\${SHARUN_DIR}/share"
# VERSION: appimagetool writes it to the desktop entry (X-AppImage-Version), where AppImage managers read it
export VERSION="$version" APPDIR="$appdir" OUTPATH="$out" OUTNAME="APK_Starter-$version-$arch.AppImage" TMPDIR="$work/tmp" \
  DESKTOP="$work/$APP_ID.desktop" ICON="$prefix/share/icons/hicolor/scalable/apps/$APP_ID.svg" MAIN_BIN=apk-starter \
  DEPLOY_GTK=1 DEPLOY_GDK=1 DEPLOY_OPENGL=1 DEPLOY_VULKAN=1 DEPLOY_PIPEWIRE=1 DEPLOY_PULSE=1 DEPLOY_LOCALE=1 \
  DEPLOY_P11KIT=1 CROSS_LIBC_DLOPEN=0 \
  STRACE_MODE=0 UPINFO= I_WANT_FAT_APPIMAGE=1 \
  ADD_DIR="$prefix
/usr/lib/${py##*/}
/usr/lib/python3/dist-packages/gi
/usr/lib/$multiarch/girepository-1.0
/usr/lib/$multiarch/gio/modules
/usr/lib/$multiarch/gdk-pixbuf-2.0
/usr/share/icons/Adwaita
/usr/share/glib-2.0/schemas"
# the private libraries ART and ATL find with LD_LIBRARY_PATH in a native build (sharun's library path in the AppImage)
# shellcheck disable=SC2086
LD_LIBRARY_PATH=$prefix/lib:$prefix/lib/art:$prefix/lib/java/dex/android_translation_layer/natives "$qs" "$py" $progs > "$out/quick-sharun.log" 2>&1 || { tail -40 "$out/quick-sharun.log"; exit 1; }
[ ! -d "$digi" ] || { cp -a "$digi" "$appdir/lib/apk-starter/lib/digitalis"; mv "$digi" $prefix/lib/digitalis; }
ln -sf "${py##*/}" "$appdir/bin/python3"
install -m 644 "$here/apprun.py" "$appdir/apprun.py"
rm -f "$appdir"/bin/*.py                 # the standard library's scripts, deployed as programs by ADD_DIR
# The system's CA certificates for GnuTLS (GIO, WebKit): Debian's GnuTLS reads only its fixed
# /etc/ssl/certs/ca-certificates.crt (missing on Fedora/RHEL/SUSE). It is rewritten to the PKCS#11 URL of the trusted
# modules (as Fedora's and Arch's GnuTLS are built), so p11-kit's trust module answers. Its compiled-in path is
# rewritten to share/anylinux-ca of the AppImage (/tmp/<name of share>, mapped to the mount, see above), whose
# anchors/ hold links to the CA bundles of the distributions, in the order Go and curl look for them: the one the
# system has is read, with the CAs added locally. Nothing is written at run time.
patch_path() {  # FILE OLD NEW: OLD (with its NUL) once in FILE, NEW padded with NULs to the same length
  python3 -I - "$@" <<'PY'
import sys
f, old, new = sys.argv[1], sys.argv[2].encode() + b"\0", sys.argv[3].encode()
data = open(f, "rb").read()
if data.count(old) != 1 or len(new) >= len(old):
    sys.exit(f"build.sh: {old!r} is {data.count(old)} times in {f}")
open(f, "wb").write(data.replace(old, new.ljust(len(old), b"\0")))
PY
}
patch_path "$(readlink -f "$appdir/lib/libgnutls.so.30")" /etc/ssl/certs/ca-certificates.crt pkcs11:
mkdir -p "$appdir/share/anylinux-ca/anchors"; i=0
for ca in /etc/ssl/certs/ca-certificates.crt /etc/pki/tls/certs/ca-bundle.crt /etc/ssl/ca-bundle.pem \
    /etc/pki/tls/cacert.pem /etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem /etc/ssl/cert.pem; do
  i=$((i + 1)); ln -sfn "$ca" "$appdir/share/anylinux-ca/anchors/$i.pem"
done
patch_path "$appdir/lib/pkcs11/p11-kit-trust.so" /etc/ssl/certs/ca-certificates.crt "/tmp/$_tmp_share/anylinux-ca"

# Every library an ELF file of the AppImage needs (DT_NEEDED) must be a file of the AppImage: it takes nothing from the
# host (the libraries of ATL's guest, Digitalis, are not loaded by this loader). A library quick-sharun missed would
# otherwise show only on a computer without it ("error while loading shared libraries" at the start).
python3 -I - "$appdir" <<'PY' || { echo "build.sh: libraries missing in the AppImage (see above)" >&2; exit 1; }
import os, subprocess, sys
root, names, elfs = sys.argv[1], set(), []
for d, _, fs in os.walk(root):
    for f in fs:
        p = os.path.join(d, f)
        if os.path.exists(p):               # a link to a missing file is no library
            names.add(f)
        if os.path.isfile(p) and "/digitalis/" not in p and open(p, "rb").read(4) == b"\x7fELF":
            elfs.append(p)
missing = {}
for p in elfs:
    for line in subprocess.run(["readelf", "-d", p], capture_output=True, text=True).stdout.splitlines():
        if "(NEEDED)" in line and (n := line.split("[")[1].rstrip("]")) not in names:
            missing.setdefault(n, []).append(os.path.relpath(p, root))
for n, fs in sorted(missing.items()):
    print(f"needed but not in the AppImage: {n} ({len(fs)} files, e.g. {fs[0]})", file=sys.stderr)
sys.exit(1 if missing else 0)
PY

# sharun again from its release's sources, as a static PIE. The released sharun is a static program at a fixed low
# address; the kernel puts the break (malloc's heap) after it, since Linux 6.9 anywhere in the first GiB, and it stays
# there for the program sharun starts. ART wants that range for its heap (2 x 512 MiB from 300 MiB, below 4 GiB)
# and aborts ("heap.cc: Check failed: main_mem_map_1.IsValid() ... Cannot allocate memory"). A PIE is loaded high, and
# the break with it. Only on x86_64: Rust builds aarch64-unknown-linux-musl programs as static PIE only by hand (the
# result crashed at its start); on aarch64 ART finds its heap by scanning the low 4 GiB (no MAP_32BIT window), and
# the released sharun stays.
if [ "$arch" = x86_64 ]; then
  stamp "sharun $sharun_ver as static PIE"
  [ "$("$appdir/sharun" --version)" = "Anylinux-sharun $sharun_ver" ] || { echo "build.sh: quick-sharun's sharun is not $sharun_ver" >&2; exit 1; }
  export RUSTUP_HOME="$work/rust" CARGO_HOME="$work/rust"
  if [ ! -x "$work/rust/bin/cargo" ]; then
    curl -fsSL -o "$work/rustup-init" "https://static.rust-lang.org/rustup/archive/$rustup_ver/$arch-unknown-linux-gnu/rustup-init"
    echo "$rustup_sha  $work/rustup-init" | sha256sum -c --quiet; chmod +x "$work/rustup-init"
    "$work/rustup-init" -y -q --profile minimal --default-toolchain none --no-modify-path >/dev/null
  fi
  rm -rf "$work/sharun-src"
  git -c advice.detachedHead=false clone -q --depth 1 --branch "$sharun_ver" https://github.com/pkgforge-dev/Anylinux-sharun.git "$work/sharun-src"
  [ "$(git -C "$work/sharun-src" rev-parse HEAD)" = "$sharun_commit" ] || { echo "build.sh: sharun $sharun_ver is not $sharun_commit" >&2; exit 1; }
  toolchain=$(sed -n 's/^channel *= *"\(.*\)"/\1/p' "$work/sharun-src/rust-toolchain.toml")
  "$work/rust/bin/rustup" toolchain install --no-self-update "$toolchain" --profile minimal -c rust-src -t "$arch-unknown-linux-musl" >/dev/null
  (cd "$work/sharun-src" && RUSTFLAGS="-C target-feature=+crt-static" nice "$work/rust/bin/cargo" build -q --locked --release \
    --target "$arch-unknown-linux-musl") > "$out/sharun-build.log" 2>&1 || { tail -20 "$out/sharun-build.log"; exit 1; }
  spie=$work/sharun-src/target/$arch-unknown-linux-musl/release/sharun
  file "$spie" | grep -q 'static-pie linked' || { echo "build.sh: $spie is no static PIE" >&2; exit 1; }
  cat "$spie" > "$appdir/sharun"            # the same inode: the hard links of every program get it too
  cat "$spie" > "$appdir/AppRun"
fi
"$qs" --make-appimage >> "$out/quick-sharun.log" 2>&1 || { tail -40 "$out/quick-sharun.log"; exit 1; }
img="$out/$OUTNAME"
(cd "$out" && sha256sum "${img##*/}" > "${img##*/}.sha256")
du -sh "$appdir" "$appdir/lib/apk-starter" > "$out/appdir-du.txt"
ls -l "$img"; cat "$out/appdir-du.txt"
stamp done
