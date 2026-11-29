# Our own C code (Meson): window layer libwlwin, stand-in libraries, native bridge shim, test tools. ccache via Meson.
DEPS=""
MESON_ARGS="-Djdk_include=$JDK/include"
if [ $ARCH = x86_64 ]; then MESON_ARGS="$MESON_ARGS -Dbiolib=$C/nb/biolib"
else MESON_ARGS="$MESON_ARGS --cross-file $C/build/sysroot-$ARCH.ini --cross-file $R/cross/$ARCH.ini"; fi
keytext() {
  hashfiles native; [ $ARCH = x86_64 ] || { hashfiles cross; echo "sysroot $SYSROOT_ID"; }
  echo "args $MESON_ARGS" | sed "s|$C|C|g"
  cc --version | head -1; clang --version | head -1; meson --version; ninja --version; wayland-scanner --version 2>&1
  pkg-config --modversion wayland-client xkbcommon wayland-protocols; head -2 $JDK/release
  if [ $ARCH = x86_64 ]; then sha256sum < $C/nb/biolib/libdl_bio.so; fi
}
build() {
  local B=$C/build/native-$ARCH
  take_slots 1
  [ $ARCH = x86_64 ] || printf "[constants]\nsysroot = '%s'\n" $SYSROOT > $C/build/sysroot-$ARCH.ini
  if [ -d $B ]; then meson setup --reconfigure $B $R/native $MESON_ARGS --prefix=/ --libdir=lib > $LOG.setup
  else meson setup $B $R/native $MESON_ARGS --prefix=/ --libdir=lib > $LOG.setup; fi
  nice -n 19 ionice -c3 meson compile -C $B -j 4
  DESTDIR=$OUT meson install -C $B --no-rebuild --quiet
  release_slots
}
