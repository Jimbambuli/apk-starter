# render-server.sh: sourced by device-world.sh (the broker) and box.sh (hal: the native services of init's group graphics).
# The GPU of the Android world (AHL draft 7.2 §11): its processes have no /dev/dri; their Vulkan (Mesa's Venus,
# ro.hardware.vulkan=virtio) goes over vtest to a render server of their own (virglrenderer, components/venus.sh), a glibc
# process of the desktop's side and the only one with the GPU. Each process has its server's socket at /dev/socket/venus
# (vendor.mesa.vtest.socket.name, device-world.sh). The shader cache is kept in the run directory (AHL_RUN/venus-cache).
# render_server DIR: the server with its socket DIR/vtest and its log DIR/server.log, in the background; it ends with the
# calling process (natively bwrap's --die-with-parent, in a Flatpak spawn's descriptor 200). 1 if no socket.
render_server() {
  local d=$1 vn=$(readlink -f $AHL_TREE/venus) vc=$AHL_RUN/venus-cache i ve
  rm -rf $d; mkdir -p $d $vc
  ve=(LD_LIBRARY_PATH=$vn/lib RENDER_SERVER_EXEC_PATH=$vn/libexec/virgl_render_server XDG_CACHE_HOME=$vc
      vk_require_etc2=${vk_require_etc2:-true} vk_require_astc=${vk_require_astc:-true})
  if [ ! -f /.flatpak-info ]; then
    bwrap --die-with-parent --new-session --unshare-all --cap-drop ALL --ro-bind /usr /usr --ro-bind-try /etc /etc \
      --symlink usr/lib /lib --symlink usr/lib64 /lib64 --symlink usr/bin /bin --proc /proc --dev /dev --dev-bind /dev/dri /dev/dri \
      --ro-bind /sys /sys --ro-bind $vn $vn --bind $d $d --bind $vc $vc --chdir $d --clearenv $(printf -- '--setenv %s ' "${ve[@]/=/ }") \
      $vn/bin/virgl_test_server --venus --socket-path=vtest > $d/server.log 2>&1 &
  else
    # it ends with the process that started it (the service's or app's spawn, the init role): spawn holds fd 200's other end
    # (jni/spawn.c --retry) and dies with its parent; the portal's --watch-bus alone misses a sandbox whose bus ends first.
    # Every process of the sub-sandbox ends with its shell (kill -1 in its own pid namespace): the portal's --watch-bus
    # signals the shell alone, and the server outlived it (FLAT2 f1)
    $AHL_TREE/broker/spawn - - --retry flatpak-spawn --sandbox --watch-bus --no-network --sandbox-flag=share-gpu --forward-fd=200 \
      --sandbox-expose-path=$d --sandbox-expose-path=$vc $(printf -- '--env=%s ' "${ve[@]}") /bin/bash -c "echo >&200; cd $d
        trap 'kill -KILL -1' EXIT INT TERM HUP; $AHL_TREE/broker/spawn - - $vn/bin/virgl_test_server --venus --socket-path=vtest 200>&- &
        read -r -u 200 & wait -n" > $d/server.log 2>&1 &
  fi
  for i in $(seq 100); do [ -S $d/vtest ] && return 0; sleep 0.05; done
  echo "render server $d: no socket: $(tail -3 $d/server.log)" >&2; return 1
}
