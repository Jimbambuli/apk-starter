# Our own C code (Meson): window layer libwlwin, stand-in libraries, native bridge shim, test tools. ccache via Meson.
DEPS=""; [ $ARCH = x86_64 ] && DEPS="bionic aosp"   # libdl_bio for the native bridge shim; libandroid_runtime for libwvndk
MESON_ARGS="-Djdk_include=$JDK/include"
# PipeWire's headers where the machine has none (libahl_pipewire): the Flatpak SDK's (architecture independent), as components/broker.sh
PW_INC=${AHL_PW_INC:-$C/flatpak-sdk/runtime/org.freedesktop.Sdk/aarch64/26.08/active/files/include}
[ $ARCH = x86_64 ] && [ -f $PW_INC/pipewire-0.3/pipewire/version.h ] && MESON_ARGS="$MESON_ARGS -Dpw_include=$PW_INC"
[ $ARCH = x86_64 ] || MESON_ARGS="$MESON_ARGS --cross-file $BUILD/sysroot-$ARCH.ini --cross-file $R/cross/$ARCH.ini"
keytext() {
  hashfiles native aosp/vendor/ahl/gralloc/include aosp/vendor/ahl/composer/include; [ $ARCH = x86_64 ] || { hashfiles cross; echo "sysroot $SYSROOT_ID"; }
  echo "args $MESON_ARGS" | sed "s|$C|C|g"
  cc --version | head -1; clang --version | head -1; meson --version; ninja --version; wayland-scanner --version 2>&1
  pkg-config --modversion wayland-client xkbcommon wayland-protocols vulkan; head -2 $JDK/release
  pkg-config --modversion libpipewire-0.3 2>/dev/null || echo "no libpipewire-0.3.pc"
  if [ -f $PW_INC/pipewire-0.3/pipewire/version.h ]; then sha256sum < $PW_INC/pipewire-0.3/pipewire/version.h; fi
  # ANativeWindow headers of the AOSP tree (Vulkan layer)
  [ $ARCH = x86_64 ] && (cd $X && find frameworks/native/libs/nativewindow/include frameworks/native/libs/nativebase/include \
    frameworks/native/libs/arect/include system/core/libcutils/include system/core/libsystem/include -name '*.h' | LC_ALL=C sort | xargs sha256sum) || true
  [ $ARCH = x86_64 ] && (cd $X && sha256sum frameworks/base/native/android/net.c frameworks/native/include/android/multinetwork.h) || true   # libwvndk's net.c
}
build() {
  local B=$BUILD/native-$ARCH
  take_slots 1
  [ $ARCH = x86_64 ] && MESON_ARGS="$MESON_ARGS -Dbiolib=$D_bionic/lib -Daosp=$X -Dandroid_runtime=$D_aosp/art/lib64"
  [ $ARCH = x86_64 ] || printf "[constants]\nsysroot = '%s'\n" $SYSROOT > $BUILD/sysroot-$ARCH.ini
  if [ -d $B ]; then meson setup --reconfigure $B $R/native $MESON_ARGS --prefix=/ --libdir=lib > $LOG.setup
  else meson setup $B $R/native $MESON_ARGS --prefix=/ --libdir=lib > $LOG.setup; fi
  nice -n 19 ionice -c3 meson compile -C $B -j 4
  DESTDIR=$OUT meson install -C $B --no-rebuild --quiet
  release_slots
}
