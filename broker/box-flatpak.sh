# box-flatpak.sh: the roles of box.sh inside a Flatpak; sourced by box.sh after its common part (CORE, class paths, native
# bridge options), ends in exec. There is no bwrap in a Flatpak: what box.sh binds becomes symlinks in the sandbox's own
# root (a writable tmpfs in every Flatpak sandbox). The broker runs in the app's main sandbox; every app (its zygote and all
# processes forked from it) and the shell client get a portal sub-sandbox (flatpak-spawn --sandbox) in which box.sh runs
# again (role zygote-in, am-in, IN=1):
#   own pid namespace nested in the broker's (--expose-pids: the broker sees SO_PEERCRED pids); the Android uid only as
#   getuid() reports it (libahluid.so; the portal cannot map uids); the broker socket as fd 5, the zygote's control
#   connection as fd 6 (--forward-fd); only the app's own paths exposed; network only for apps holding INTERNET
#   (AHL_APP_NET=1 from the broker).
# Separation between apps rests on the mount, pid and net namespaces and Flatpak's seccomp, not on uids (all processes
# have the user's uid), as in Flatpak itself.
# descriptors that bwrap leaves open in a sub-sandbox (--expose-pids: /run/.userns): not for the app
[ -z "$IN" ] || echo >&200   # it began (spawn --retry)
[ -n "$IN" ] && [ $role != dexopt ] && for f in /proc/$$/fd/*; do n=${f##*/}; [ $n -gt 2 ] && [ $n != 5 ] && [ $n != 6 ] && [ $n != 255 ] && [ -e $f ] && exec {n}>&-; done
# /system with Digitalis' fixed paths, AOSP CA store (manifest); not in the main sandbox of the device world, whose /system
# and /apex are the world's (device-world.sh): replaced there, the broker's own loads failed meanwhile (hwui's EGL from
# /system/lib64 after the shell's first command, the broker aborted; FLAT2)
[ "$(readlink /system)" = "$(readlink -f $AHL_TREE/device)/system" ] || { ln -sfn $W/root/system /system; ln -sfn $W/root/apex /apex; }
# The portal (flatpak-portal.c) numbers the descriptors it adds (exposed paths) from the highest one forwarded upwards, over
# others it has meanwhile opened there (its --env-fd: "Not an open file descriptor", depending on what else it has open);
# with a high one forwarded too, they cannot meet. It is the one on which the sandbox says that it began (jni/spawn.c --retry)
HIGH=--forward-fd=200
# spawn SOCK CTL FLAG... : this role again in a portal sub-sandbox (jni/spawn.c: fd 5, fd 6; dies with the broker)
spawn() {
  local sock=$1 ctl=$2 v; shift 2
  # not --clear-env: the portal then starts `flatpak run` itself with an empty environment (flatpak-portal.c 1.16.6, its TODO
  # at CLEAR_ENV), which fails there ("glnx_loop_write: assertion 'buf' failed", "error: write") and no sandbox begins
  local fs=(--sandbox --watch-bus --expose-pids $HIGH "$@")
  [ $sock != - ] && fs+=(--forward-fd=5)
  [ $ctl != - ] && fs+=(--forward-fd=6)
  for v in $(compgen -e | grep -E "$APP_ENV"); do fs+=("--env=$v=${!v}"); done
  exec $B/spawn $sock $ctl --retry flatpak-spawn "${fs[@]}" /bin/bash $B/box.sh $role-in "${ARGV[@]}"
}
# the portal arguments of a sub-sandbox's view of the shared storage (box.sh storage_view): full, or own PACKAGE
storage_view() {
  local d t; SV=()
  if [ $1 = full ] || [ $1 = read ]; then   # read: legacy storage without WRITE_EXTERNAL_STORAGE (box.sh)
    t=--sandbox-expose-path; [ $1 = read ] && t=--sandbox-expose-path-ro
    SV+=($t=$STORE); for d in "${SM_RW[@]}"; do SV+=("$t=$d"); done
    for d in "${SM_RO[@]}"; do SV+=("--sandbox-expose-path-ro=$d"); done
  else
    own_dirs $2; for d in "${OWN[@]}"; do SV+=(--sandbox-expose-path=$d); done
    export AHL_PATHS="/storage/emulated/0=$STORE"   # the desktop's folders only as far as below
    media_folders; for d in "${MF[@]}"; do   # media folders, read only (box.sh)
      if [ -L $STORE/$d ]; then t=$(readlink $STORE/$d); SV+=("--sandbox-expose-path-ro=$t"); export AHL_PATHS="$AHL_PATHS:/storage/emulated/0/$d=$t"
      else mkdir -p $STORE/$d; SV+=(--sandbox-expose-path-ro=$STORE/$d); fi
    done
  fi
}
# (in the sub-sandbox) /storage/emulated/0; an app with its own directories only: the portal made their parents in the
# sandbox's tmpfs, a desktop folder is at its own path (its symlink here, AHL_PATHS), and it cannot write there (as
# box.sh's skeleton)
storage_in() {
  mkdir -p /storage/emulated; ln -sfn $STORE /storage/emulated/0
  [ "$1" = own ] || return 0
  local d t; media_folders
  for d in "${MF[@]}"; do
    case ":$AHL_PATHS" in *":/storage/emulated/0/$d="*) t=${AHL_PATHS#*:/storage/emulated/0/$d=}; t=${t%%:*}; [ -e $STORE/$d ] || ln -s "$t" $STORE/$d;; esac
  done
  chmod 0555 $STORE $STORE/Android $STORE/Android/data $STORE/Android/media $STORE/Android/obb
}
WV=com.android.webview
case $role in
  # the broker: the registry rw (PackageInstaller), desktop entries into AHL_DESKTOP_DATA if the launcher names it
  broker) CP=/system/framework/services.jar:; GCP=; mkdir -p $AHL_SYS $R/sock $R/shell $AHL_APPS $AHL_LOG $STORE /storage/emulated
    [ "${AHL_DESKTOP_DATA#/}" != "$AHL_DESKTOP_DATA" ] && mkdir -p $AHL_DESKTOP_DATA/applications $AHL_DESKTOP_DATA/icons/hicolor
    # what every app reads, under one path (ro: the idmaps, the boot image)
    mkdir -p $R/ro/resource-cache; [ -L $AHL_SYS/resource-cache ] || [ ! -d $AHL_SYS/resource-cache ] || find $AHL_SYS/resource-cache -xdev -depth -delete
    ln -sfn $R/ro/resource-cache $AHL_SYS/resource-cache
    mkdir -p /run/ahl; ln -sfn $DX/$KEY $BI; ln -sfn $BI $AHL_SYS/dalvik-cache; export AHL_DEXOPT=$DX AHL_DEXKEY=$KEY AHL_ISA=$ISA AHL_NET=$R/net   # AHL_NET: the networks for its netd client (libahl_netd)
    ln -sfn $AHL_REG $AHL_SYS/app; ln -sfn $AHL_SYS /data; ln -sfn $STORE /storage/emulated/0; link_xdg   # the desktop's folders (box.sh)
    args=(broker /data/app $R/sock); export LD_PRELOAD=$B/libahlprio.so   # thread priority of its own threads (jni/prio.c)
    # system bus: Flatpak's proxy at the default path (--system-talk-name); camera: a PipeWire socket the launcher names
    [ -n "$AHL_SYSTEM_BUS" ] && export DBUS_SYSTEM_BUS_ADDRESS=$AHL_SYSTEM_BUS
    [ -n "$AHL_PIPEWIRE" ] && export PIPEWIRE_REMOTE=$AHL_PIPEWIRE;;
  # the shell client in its own sub-sandbox too: the broker's sandbox root (its /data) is shared by every process
  # started in the same Flatpak instance (apk-starter runs it there)
  am) GCP=
    if [ -z "$IN" ]; then ARGV=("$@"); mkdir -p $R/shell; storage_view full; spawn - - --no-network --sandbox-expose-path=$R/shell "${SV[@]}" ${IMG:+--sandbox-expose-path-ro=$DX/$KEY}; fi   # the shared storage, as the shell has it on Android
    mkdir -p /run/ahl; ln -sfn $DX/$KEY $BI; ln -sfn $R/shell /data; ln -sfn /data/broker.sock /run/ahl/broker.sock; storage_in full
    export AHL_UID=2000 LD_PRELOAD=$B/libahluid.so; args=(am "$@");;
  zygote) pkg=$1 uid=$2; d=$AHL_APPS/$pkg v=$R/view/$1
    if [ -z "$IN" ]; then ARGV=("$@")
      mkdir -p $d/root/user/0 $d/root/user_de/0 $d/ce $d/de $AHL_SYS/app-lib
      ln -sfn $d/ce $d/root/user/0/$pkg; ln -sfn $d/de $d/root/user_de/0/$pkg
      storage_view ${AHL_STORAGE:-own} $pkg; fs=(--sandbox-expose-path=$d "${SV[@]}")
      gpu=; [ "$AHL_HWUI_RENDERER" = skiagl ] && gpu=1
      [ -d $AHL_REG/$WV ] && gpu=1   # Chromium's GPU thread needs EGL/GLES
      # /data/app and /data/app-lib, read only: a directory with the app's own and the system packages (WebView provider,
      # AOSP system apps, as box.sh binds them), or every package for apps that see them all (AHL_ALL_APKS from the
      # broker: QUERY_ALL_PACKAGES), as hard links, one path: a portal call passes a descriptor per path, the standard
      # session bus takes 16 per message (with stdin/out/err and the forwarded ones: 10 paths). The boot image and the
      # overlays' idmaps (ro) join that view as hard links too, so that the media folders an app may read still fit.
      app=$v/app lib=$v/app-lib dirs=(); cd $AHL_REG
      if [ -n "$AHL_ALL_APKS" ]; then list=$(find . -mindepth 1 -maxdepth 1 -type d -printf '%f\n')
      else list="$pkg $WV com.android.documentsui com.android.externalstorage com.android.permissioncontroller com.android.providers.media.module com.android.providers.downloads io.github.jimbambuli.apkstarter.desktop"; fi
      for s in $(printf '%s\n' $list | sort -u); do
        [ -d $s ] && dirs+=($s); [ -d $AHL_SYS/app-lib/$s ] && dirs+=($AHL_SYS/app-lib/$s); done
      ro=($R/ro/resource-cache); [ -d $DX/$KEY ] && ro+=($DX/$KEY)
      stamp=$(find "${dirs[@]}" "${ro[@]}" -printf '%i %s %T@ '); old=
      [ -f $v/stamp ] && IFS= read -r old < $v/stamp || true
      if [ "$stamp" != "$old" ]; then   # first start, or a package changed
        [ -d $v ] && find $v -xdev -depth -delete
        mkdir -p $app $lib $v/ro; for s in "${dirs[@]}"; do case $s in /*) cp -al $s $lib/;; *) cp -al $s $app/;; esac; done
        cp -al $R/ro/resource-cache $v/ro/; [ -d $DX/$KEY ] && { cp -al $DX/$KEY $v/ro/boot 2>/dev/null || cp -a $DX/$KEY $v/ro/boot; }
        printf '%s\n' "$stamp" > $v/stamp
      fi
      cd /
      for s in app app-lib; do [ -d $d/root/$s ] && [ ! -L $d/root/$s ] && find $d/root/$s -depth -delete; done   # an earlier version's
      ln -sfn $app $d/root/app; ln -sfn $lib $d/root/app-lib
      if [ $app = $v/app ]; then fs+=(--sandbox-expose-path-ro=$v); else fs+=(--sandbox-expose-path-ro=$app --sandbox-expose-path-ro=$lib); fi
      ln -sfn $v/ro/resource-cache $d/root/resource-cache   # idmaps of the static resource overlays
      [ -n "$gpu" ] && fs+=(--sandbox-flag=share-gpu)
      # the broker's proxies (ahl.WlFocus), not the compositor's socket; in its data directory (exposed above)
      [ ${#gui[@]} -gt 0 ] && [ "${WAYLAND_DISPLAY#$d/}" = "$WAYLAND_DISPLAY" ] && fs+=(--sandbox-expose-path=$WAYLAND_DISPLAY)
      [ -n "$AHL_OUT" ] && fs+=(--sandbox-expose-path=$AHL_OUT)
      [ -n "$AHL_APP_PULSE" ] && fs+=(--sandbox-expose-path=$AHL_APP_PULSE); unset AHL_PULSE   # not share-sound: the server's own socket knows no permissions
      [ "$AHL_APP_NET" = 1 ] || [ "$AHL_JDWP" = "$pkg" ] || fs+=(--no-network)
      # the host's networks for the netd client (libahl_netd: a socket or process on one network), as the broker lists them
      [ "$AHL_APP_NET" = 1 ] && mkdir -p $R/net && fs+=(--sandbox-expose-path-ro=$R/net "--env=AHL_NET=$R/net")
      spawn $R/sock/$uid.sock $R/zyg/$uid/cmd.sock "${fs[@]}"
    fi
    mkdir -p /run/ahl /storage/emulated; ln -sfn $v/ro/boot $BI; ln -sfn $d/root /data; ln -sfn /proc/self/fd/5 /run/ahl/broker.sock
    # /data and the app's data directories are symlinks here, bind mounts natively and on Android: canonical paths under
    # them as there (StorageManager.getUuidForPath: under /data, else no volume). After store_map, which set AHL_PATHS anew
    export AHL_PATHS="$AHL_PATHS:/data=$d/root:/data/user/0/$pkg=$d/ce:/data/user_de/0/$pkg=$d/de"
    storage_in ${AHL_STORAGE:-own}; unset PIPEWIRE_REMOTE; cd /   # the working directory / as on Android
    # sound: the app's own socket (ahl.Pulse; OpenSL ES and SDL of apps: no PipeWire socket here)
    [ -n "$AHL_APP_PULSE" ] && export PULSE_SERVER=unix:$AHL_APP_PULSE/native SDL_AUDIODRIVER=pulseaudio SDL_AUDIO_DRIVER=pulseaudio
    # without a desktop too, apps get the native bridge here (the tree is complete): libwvndk on the library path
    [ -z "$GLD" ] && [ -n "$AHL_BIO" ] && GLD=$AHL_N/lib:
    export AHL_UID=$uid LD_PRELOAD=$B/libahluid.so; args=(zygote $pkg $uid); NBO+=(-Xzygote);;
  # dex2oat in a sub-sandbox that has nothing of the user: the boot image (written: its directory), descriptors
  bootimage|dexopt)
    if [ $role = bootimage ]; then t=$1 fs=(--sandbox-expose-path=$1); else t=$DX/$KEY fs=(--sandbox-expose-path-ro=$DX/$KEY); fi
    if [ -z "$IN" ]; then
      for i in "${FDS[@]}"; do fs+=(--forward-fd=$i); done
      for v in $(compgen -e | grep '^AHL_'); do fs+=("--env=$v=${!v}"); done
      exec $B/spawn - - --retry flatpak-spawn --sandbox --watch-bus --no-network $HIGH "${fs[@]}" /bin/bash $B/box.sh $role-in "${ARGS[@]}"
    fi
    mkdir -p /run/ahl; ln -sfn $t $BI; exec 200<&-
    exec env -i "${DENV[@]}" $B/dexrun $mode "${DEX[@]}";;
  *) echo "box.sh: role?"; exit 2;;
esac
# native bridge (box.sh NB): Digitalis' fixed paths are in /system; bionic code in apps
if [ -n "$AHL_BIO" ]; then
  [ -n "$AHL_DGT" ] && [ "$AHL_APP_ABI" = arm64-v8a ] && export NB_LIB=/system/lib64/libberberis_arm64.so BERBERIS_FLAGS=glibc-host-thread-id-handoff
  [ "$role" = zygote ] && [ -n "$AHL_N" ] && export XDG_DATA_DIRS=$AHL_BIO/share:${XDG_DATA_DIRS:-/usr/share} \
    BIONIC_LD_LIBRARY_PATH=/system/lib64:/data/app-lib/$WV/x86_64 LINKER_DIE_AT_RUNTIME=1 AHL_BIONIC=1
fi
export ART_APEX_DATA=$BI ANDROID_ROOT=/system ANDROID_DATA=/data LD_LIBRARY_PATH=$GLD$BLD$A/lib64:$B ANDROID_I18N_ROOT=$A/com.android.i18n \
  ANDROID_TZDATA_ROOT=$A/com.android.tzdata ANDROID_ART_ROOT=$A
vm; exec "${VM[@]}"
