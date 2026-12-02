# Digitalis: Berberis (arm64 -> x86_64 native bridge) for arm64-only app libraries, a bundle built from DigitalisX64's public sources
# (cross/digitalis-names.diff: NDK names the translation lacked; BUILD-INFO in the bundle). Apps see it as on an x86_64 Android with native bridge: system/lib64 (host side + arm64 guest libraries), system/bin,
# system/etc/ld.config.arm64.txt (box.sh binds them at those fixed paths).
DEPS=""
TGZ=${WEGC_DIGITALIS:-$C/digitalis-bundle-dsync-3adc783.tar.gz}
SHA=$(cat $R/data/digitalis.sha256)
keytext() { echo "bundle $SHA"; }   # DigitalisX64 android16 (binary_translation 246557a + the glibc-host commits of the fork branch weg-c-android16 = 3adc783, digitalis 8c47635) with cross/digitalis-names.diff; how: its BUILD-INFO
build() {
  echo "$SHA  $TGZ" | sha256sum -c
  tar -xzf $TGZ -C $OUT --strip-components=1   # digitalis-prebuilts/...
  (cd $OUT && sha256sum -c --quiet SHA256SUMS)
  test -f $OUT/system/lib64/libberberis_arm64.so
}
