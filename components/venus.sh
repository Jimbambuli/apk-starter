# Venus render server (AHL draft 7.2 §11): virglrenderer with Venus, the desktop side of the Android world's GPU. A bionic
# process of the world (SurfaceFlinger) has no /dev/dri; Mesa's Venus driver in it (vulkan.virtio, components/device.sh) sends
# Vulkan over vtest to a render server of its own, a glibc process with the GPU and the desktop's (natively) or the runtime's
# (Flatpak) Vulkan driver (broker/box.sh hal). Upstream release 1.3.0 plus components/venus/virglrenderer-0001 (vtest
# protocol 5: a client's dmabuf imported as a blob resource, a submit's fence exported as a sync_file; the counterpart of
# aosp/patches/external-mesa3d-0001).
# Source: $C/src/virglrenderer (git checkout of https://gitlab.freedesktop.org/virgl/virglrenderer.git), the tag's commit
# checked. Result: bin/virgl_test_server, libexec/virgl_render_server, lib/libvirglrenderer.so.1.
DEPS=""
VR=${AHL_VIRGL_SRC:-$C/src/virglrenderer}
VR_TAG=1.3.0 VR_COMMIT=ca50e008863837e094747a69974dde3ae148aeaa
keytext() {
  echo "virglrenderer $VR_TAG $VR_COMMIT"; hashfiles components/venus
  cc --version | head -1; meson --version; ninja --version; pkg-config --modversion vulkan libdrm epoxy gbm
}
build() {
  local B=$BUILD/venus-$ARCH S=$BUILD/venus-src-$ARCH
  [ "$(git -C $VR rev-parse $VR_TAG^{commit})" = $VR_COMMIT ] || { echo "venus: $VR: tag $VR_TAG is not $VR_COMMIT"; return 1; }
  rm -rf $S; mkdir -p $S; git -C $VR archive $VR_COMMIT | tar -x -C $S
  (cd $S && for p in $R/components/venus/*.diff; do patch -p1 --quiet < $p; done)
  take_slots 1
  rm -rf $B; meson setup $B $S --buildtype=release --prefix=/ --libdir=lib -Dvenus=true -Dtests=false > $LOG.setup
  nice -n 19 ionice -c3 meson compile -C $B -j 4
  DESTDIR=$OUT meson install -C $B --no-rebuild --quiet
  release_slots
  rm -rf $OUT/include $OUT/lib/pkgconfig
  test -x $OUT/bin/virgl_test_server && test -x $OUT/libexec/virgl_render_server
}
