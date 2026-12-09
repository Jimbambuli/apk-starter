# Our own C code outside the AOSP tree (Meson): the audio HAL's PipeWire library libahl_pipewire, the Codec2 HAL's VA-API helper ahl_vaapi and the test tools. ccache via Meson.
DEPS=""
MESON_ARGS=""
# PipeWire's headers where the machine has none (libahl_pipewire): the Flatpak SDK's (architecture independent)
PW_INC=${AHL_PW_INC:-$C/flatpak-sdk/runtime/org.freedesktop.Sdk/aarch64/26.08/active/files/include}
[ $ARCH = x86_64 ] && [ -f $PW_INC/pipewire-0.3/pipewire/version.h ] && MESON_ARGS="-Dpw_include=$PW_INC"
[ $ARCH = x86_64 ] || MESON_ARGS="--cross-file $BUILD/sysroot-$ARCH.ini --cross-file $R/cross/$ARCH.ini"
keytext() {
  hashfiles native aosp/vendor/ahl/hal/audio/pipewire.h aosp/vendor/ahl/hal/codec2/ahl_vaapi.h; [ $ARCH = x86_64 ] || { hashfiles cross; echo "sysroot $SYSROOT_ID"; }
  echo "args $MESON_ARGS" | sed "s|$C|C|g"
  cc --version | head -1; clang --version | head -1; meson --version; ninja --version; wayland-scanner --version 2>&1
  pkg-config --modversion wayland-client wayland-protocols
  pkg-config --modversion libpipewire-0.3 2>/dev/null || echo "no libpipewire-0.3.pc"
  pkg-config --modversion libavcodec libavutil libva 2>/dev/null || echo "no FFmpeg or libva .pc"
  if [ -f $PW_INC/pipewire-0.3/pipewire/version.h ]; then sha256sum < $PW_INC/pipewire-0.3/pipewire/version.h; fi
}
build() {
  local B=$BUILD/native-$ARCH
  take_slots 1
  [ $ARCH = x86_64 ] || printf "[constants]\nsysroot = '%s'\n" $SYSROOT > $BUILD/sysroot-$ARCH.ini
  if [ -d $B ]; then meson setup --reconfigure $B $R/native $MESON_ARGS --prefix=/ --libdir=lib > $LOG.setup
  else meson setup $B $R/native $MESON_ARGS --prefix=/ --libdir=lib > $LOG.setup; fi
  nice -n 19 ionice -c3 meson compile -C $B -j 4
  DESTDIR=$OUT meson install -C $B --no-rebuild --quiet
  # the VA-API helper's source for the Flatpak, which builds it against the runtime's FFmpeg (flatpak/src/hostlibs.sh)
  mkdir -p $OUT/flatpak-src; cp $R/native/vaapi.c $R/aosp/vendor/ahl/hal/codec2/ahl_vaapi.h $OUT/flatpak-src/
  release_slots
}
