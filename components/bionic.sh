# bionic_translation: the bionic linker on glibc (+ libc/pthread/libstdc++ shims). Loads the bionic libraries of apps
# (lib/x86_64 of an APK) and Digitalis' libberberis_arm64.so for the native bridge shim (native/nbshim.c).
# Source: $C/src/bionic_translation (git checkout, revision and local changes in the key). Our name map: data/bionic-wegc.cfg.
DEPS=""
BT=${WEGC_BIONIC_SRC:-$C/src/bionic_translation}
keytext() {
  git -C $BT rev-parse HEAD; git -C $BT diff HEAD; hashfiles data/bionic-wegc.cfg
  cc --version | head -1; meson --version; pkg-config --modversion libelf libbsd libunwind egl
}
build() {
  local B=$BUILD/bionic-$ARCH
  take_slots 1
  if [ -d $B ]; then meson setup --reconfigure $B $BT --prefix=/ --libdir=lib > $LOG.setup
  else meson setup $B $BT --buildtype=release --prefix=/ --libdir=lib > $LOG.setup; fi
  nice -n 19 ionice -c3 meson compile -C $B -j 4
  DESTDIR=$OUT meson install -C $B --no-rebuild --quiet
  release_slots
  # only our map (the upstream cfg names ATL's libraries)
  rm -f $OUT/share/bionic_translation/cfg.d/*.cfg
  mkdir -p $OUT/share/bionic_translation/cfg.d; cp $R/data/bionic-wegc.cfg $OUT/share/bionic_translation/cfg.d/
}
