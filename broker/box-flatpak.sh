# box-flatpak.sh: the roles of box.sh inside a Flatpak; sourced by box.sh after its common part (CORE, class paths, native
# bridge options), ends in exec. There is no bwrap in a Flatpak: what box.sh binds becomes symlinks in the sandbox's own
# root (a writable tmpfs in every Flatpak sandbox). The broker runs in the app's main sandbox; every app (its zygote and all
# processes forked from it) and the shell client get a portal sub-sandbox (flatpak-spawn --sandbox) in which box.sh runs
# again (role zygote-in, am-in, IN=1):
#   own pid namespace nested in the broker's (--expose-pids: the broker sees SO_PEERCRED pids); the Android uid only as
#   getuid() reports it (libwegcuid.so; the portal cannot map uids); the broker socket as fd 5, the zygote's control
#   connection as fd 6 (--forward-fd); only the app's own paths exposed; network only for apps holding INTERNET
#   (WEGC_APP_NET=1 from the broker).
# Separation between apps rests on the mount, pid and net namespaces and Flatpak's seccomp, not on uids (all processes
# have the user's uid), as in Flatpak itself.
# descriptors that bwrap leaves open in a sub-sandbox (--expose-pids: /run/.userns): not for the app
[ -z "$IN" ] || echo >&200   # it began (spawn --retry)
[ -n "$IN" ] && [ $role != dexopt ] && for f in /proc/$$/fd/*; do n=${f##*/}; [ $n -gt 2 ] && [ $n != 5 ] && [ $n != 6 ] && [ $n != 255 ] && [ -e $f ] && exec {n}>&-; done
ln -sfn $W/root/system /system; ln -sfn $W/root/apex /apex   # /system with Digitalis' fixed paths, AOSP CA store (manifest)
# The portal (flatpak-portal.c) numbers the descriptors it adds (exposed paths) from the highest one forwarded upwards, over
# others it has meanwhile opened there (its --env-fd: "Not an open file descriptor", depending on what else it has open);
# with a high one forwarded too, they cannot meet. It is the one on which the sandbox says that it began (jni/spawn.c --retry)
HIGH=--forward-fd=200
# spawn SOCK CTL FLAG... : this role again in a portal sub-sandbox (jni/spawn.c: fd 5, fd 6; dies with the broker)
spawn() {
  local sock=$1 ctl=$2 v; shift 2
  local fs=(--sandbox --watch-bus --expose-pids $HIGH "$@")
  [ $sock != - ] && fs+=(--forward-fd=5)
  [ $ctl != - ] && fs+=(--forward-fd=6)
  for v in $(compgen -e | grep -E '^(WEGC_[A-Z0-9_]*|WAYLAND_DISPLAY|LANG)$'); do fs+=("--env=$v=${!v}"); done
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
    export WEGC_PATHS="/storage/emulated/0=$STORE"   # the desktop's folders only as far as below
    media_folders; for d in "${MF[@]}"; do   # media folders, read only (box.sh)
      if [ -L $STORE/$d ]; then t=$(readlink $STORE/$d); SV+=("--sandbox-expose-path-ro=$t"); export WEGC_PATHS="$WEGC_PATHS:/storage/emulated/0/$d=$t"
      else mkdir -p $STORE/$d; SV+=(--sandbox-expose-path-ro=$STORE/$d); fi
    done
  fi
}
# (in the sub-sandbox) /storage/emulated/0; an app with its own directories only: the portal made their parents in the
# sandbox's tmpfs, a desktop folder is at its own path (its symlink here, WEGC_PATHS), and it cannot write there (as
# box.sh's skeleton)
storage_in() {
  mkdir -p /storage/emulated; ln -sfn $STORE /storage/emulated/0
  [ "$1" = own ] || return 0
  local d t; media_folders
  for d in "${MF[@]}"; do
    case ":$WEGC_PATHS" in *":/storage/emulated/0/$d="*) t=${WEGC_PATHS#*:/storage/emulated/0/$d=}; t=${t%%:*}; [ -e $STORE/$d ] || ln -s "$t" $STORE/$d;; esac
  done
  chmod 0555 $STORE $STORE/Android $STORE/Android/data $STORE/Android/media $STORE/Android/obb
}
WV=com.android.webview
case $role in
  # the broker: the registry rw (PackageInstaller), desktop entries into WEGC_DESKTOP_DATA if the launcher names it
  broker) CP=/system/framework/services.jar:; GCP=; mkdir -p $WEGC_SYS $R/sock $R/shell $WEGC_APPS $WEGC_LOG $STORE /storage/emulated
    [ "${WEGC_DESKTOP_DATA#/}" != "$WEGC_DESKTOP_DATA" ] && mkdir -p $WEGC_DESKTOP_DATA/applications $WEGC_DESKTOP_DATA/icons/hicolor
    # what every app reads, under one path (ro: the idmaps, the boot image)
    mkdir -p $R/ro/resource-cache; [ -L $WEGC_SYS/resource-cache ] || [ ! -d $WEGC_SYS/resource-cache ] || find $WEGC_SYS/resource-cache -xdev -depth -delete
    ln -sfn $R/ro/resource-cache $WEGC_SYS/resource-cache
    mkdir -p /run/wegc; ln -sfn $DX/$KEY $BI; ln -sfn $BI $WEGC_SYS/dalvik-cache; export WEGC_DEXOPT=$DX WEGC_DEXKEY=$KEY WEGC_ISA=$ISA WEGC_NET=$R/net   # WEGC_NET: the networks for its netd client (libwegc_netd)
    ln -sfn $WEGC_REG $WEGC_SYS/app; ln -sfn $WEGC_SYS /data; ln -sfn $STORE /storage/emulated/0; link_xdg   # the desktop's folders (box.sh)
    args=(broker /data/app $R/sock); export LD_PRELOAD=$B/libwegcprio.so   # thread priority of its own threads (jni/prio.c)
    # system bus: Flatpak's proxy at the default path (--system-talk-name); camera: a PipeWire socket the launcher names
    [ -n "$WEGC_SYSTEM_BUS" ] && export DBUS_SYSTEM_BUS_ADDRESS=$WEGC_SYSTEM_BUS
    [ -n "$WEGC_PIPEWIRE" ] && export PIPEWIRE_REMOTE=$WEGC_PIPEWIRE;;
  # the shell client in its own sub-sandbox too: the broker's sandbox root (its /data) is shared by every process
  # started in the same Flatpak instance (apk-starter runs it there)
  am) GCP=
    if [ -z "$IN" ]; then ARGV=("$@"); mkdir -p $R/shell; storage_view full; spawn - - --no-network --sandbox-expose-path=$R/shell "${SV[@]}" ${IMG:+--sandbox-expose-path-ro=$DX/$KEY}; fi   # the shared storage, as the shell has it on Android
    mkdir -p /run/wegc; ln -sfn $DX/$KEY $BI; ln -sfn $R/shell /data; ln -sfn /data/broker.sock /run/wegc/broker.sock; storage_in full
    export WEGC_UID=2000 LD_PRELOAD=$B/libwegcuid.so; args=(am "$@");;
  zygote) pkg=$1 uid=$2; d=$WEGC_APPS/$pkg v=$R/view/$1
    if [ -z "$IN" ]; then ARGV=("$@")
      mkdir -p $d/root/user/0 $d/root/user_de/0 $d/ce $d/de $WEGC_SYS/app-lib
      ln -sfn $d/ce $d/root/user/0/$pkg; ln -sfn $d/de $d/root/user_de/0/$pkg
      storage_view ${WEGC_STORAGE:-own} $pkg; fs=(--sandbox-expose-path=$d "${SV[@]}" --sandbox-expose-path-ro=$R/ro);
      [ -n "$IMG" ] && [ $DX != $R/ro/dexopt ] && fs+=(--sandbox-expose-path-ro=$DX/$KEY)   # tests
      gpu=; [ "$WEGC_HWUI_RENDERER" = skiagl ] && gpu=1
      [ -d $WEGC_REG/$WV ] && gpu=1   # Chromium's GPU thread needs EGL/GLES
      # /data/app and /data/app-lib, read only: a directory with the app's own and the system packages (WebView provider,
      # AOSP system apps, as box.sh binds them), or every package for apps that see them all (WEGC_ALL_APKS from the
      # broker: QUERY_ALL_PACKAGES), as hard links, one path: a portal call passes a descriptor per path, the standard
      # session bus takes 16 per message (with stdin/out/err and the forwarded ones: about 10 paths)
      app=$v/app lib=$v/app-lib dirs=(); cd $WEGC_REG
      if [ -n "$WEGC_ALL_APKS" ]; then list=$(find . -mindepth 1 -maxdepth 1 -type d -printf '%f\n')
      else list="$pkg $WV com.android.documentsui com.android.externalstorage com.android.permissioncontroller com.android.providers.media.module com.android.providers.downloads io.github.jimbambuli.apkstarter.desktop"; fi
      for s in $(printf '%s\n' $list | sort -u); do
        [ -d $s ] && dirs+=($s); [ -d $WEGC_SYS/app-lib/$s ] && dirs+=($WEGC_SYS/app-lib/$s); done
      stamp=$(find "${dirs[@]}" -printf '%i %s %T@ '); old=
      [ -f $v/stamp ] && IFS= read -r old < $v/stamp || true
      if [ "$stamp" != "$old" ]; then   # first start, or a package changed
        [ -d $v ] && find $v -xdev -depth -delete
        mkdir -p $app $lib; for s in "${dirs[@]}"; do case $s in /*) cp -al $s $lib/;; *) cp -al $s $app/;; esac; done
        printf '%s\n' "$stamp" > $v/stamp
      fi
      cd /
      for s in app app-lib; do [ -d $d/root/$s ] && [ ! -L $d/root/$s ] && find $d/root/$s -depth -delete; done   # an earlier version's
      ln -sfn $app $d/root/app; ln -sfn $lib $d/root/app-lib
      if [ $app = $v/app ]; then fs+=(--sandbox-expose-path-ro=$v); else fs+=(--sandbox-expose-path-ro=$app --sandbox-expose-path-ro=$lib); fi
      ln -sfn $R/ro/resource-cache $d/root/resource-cache   # idmaps of the static resource overlays
      [ -n "$gpu" ] && fs+=(--sandbox-flag=share-gpu)
      # the broker's proxies (probe.WlFocus), not the compositor's socket; in its data directory (exposed above)
      [ ${#gui[@]} -gt 0 ] && [ "${WAYLAND_DISPLAY#$d/}" = "$WAYLAND_DISPLAY" ] && fs+=(--sandbox-expose-path=$WAYLAND_DISPLAY)
      [ -n "$WEGC_OUT" ] && fs+=(--sandbox-expose-path=$WEGC_OUT)
      [ -n "$WEGC_APP_PULSE" ] && fs+=(--sandbox-expose-path=$WEGC_APP_PULSE); unset WEGC_PULSE   # not share-sound: the server's own socket knows no permissions
      [ "$WEGC_APP_NET" = 1 ] || [ "$WEGC_JDWP" = "$pkg" ] || fs+=(--no-network)
      # the host's networks for the netd client (libwegc_netd: a socket or process on one network), as the broker lists them
      [ "$WEGC_APP_NET" = 1 ] && mkdir -p $R/net && fs+=(--sandbox-expose-path-ro=$R/net "--env=WEGC_NET=$R/net")
      spawn $R/sock/$uid.sock $R/zyg/$uid/cmd.sock "${fs[@]}"
    fi
    mkdir -p /run/wegc /storage/emulated; ln -sfn $DX/$KEY $BI; ln -sfn $d/root /data; ln -sfn /proc/self/fd/5 /run/wegc/broker.sock
    # /data and the app's data directories are symlinks here, bind mounts natively and on Android: canonical paths under
    # them as there (StorageManager.getUuidForPath: under /data, else no volume). After store_map, which set WEGC_PATHS anew
    export WEGC_PATHS="$WEGC_PATHS:/data=$d/root:/data/user/0/$pkg=$d/ce:/data/user_de/0/$pkg=$d/de"
    storage_in ${WEGC_STORAGE:-own}; unset PIPEWIRE_REMOTE; cd /   # the working directory / as on Android
    # sound: the app's own socket (probe.Pulse; OpenSL ES and SDL of apps: no PipeWire socket here)
    [ -n "$WEGC_APP_PULSE" ] && export PULSE_SERVER=unix:$WEGC_APP_PULSE/native SDL_AUDIODRIVER=pulseaudio SDL_AUDIO_DRIVER=pulseaudio
    # without a desktop too, apps get the native bridge here (the tree is complete): libwvndk on the library path
    [ -z "$GLD" ] && [ -n "$WEGC_BIO" ] && GLD=$WEGC_N/lib:
    export WEGC_UID=$uid LD_PRELOAD=$B/libwegcuid.so; args=(zygote $pkg $uid); NBO+=(-Xzygote);;
  # dex2oat in a sub-sandbox that has nothing of the user: the boot image (written: its directory), descriptors
  bootimage|dexopt)
    if [ $role = bootimage ]; then t=$1 fs=(--sandbox-expose-path=$1); else t=$DX/$KEY fs=(--sandbox-expose-path-ro=$DX/$KEY); fi
    if [ -z "$IN" ]; then
      for i in "${FDS[@]}"; do fs+=(--forward-fd=$i); done
      for v in $(compgen -e | grep '^WEGC_'); do fs+=("--env=$v=${!v}"); done
      exec $B/spawn - - --retry flatpak-spawn --sandbox --watch-bus --no-network $HIGH "${fs[@]}" /bin/bash $B/box.sh $role-in "${ARGS[@]}"
    fi
    mkdir -p /run/wegc; ln -sfn $t $BI; exec 200<&-
    exec env -i "${DENV[@]}" $B/dexrun $mode "${DEX[@]}";;
  *) echo "box.sh: role?"; exit 2;;
esac
# native bridge (box.sh NB): Digitalis' fixed paths are in /system; bionic code in apps
if [ -n "$WEGC_BIO" ]; then
  [ -n "$WEGC_DGT" ] && [ "$WEGC_APP_ABI" = arm64-v8a ] && export NB_LIB=/system/lib64/libberberis_arm64.so BERBERIS_FLAGS=glibc-host-thread-id-handoff
  [ "$role" = zygote ] && [ -n "$WEGC_N" ] && export XDG_DATA_DIRS=$WEGC_BIO/share:${XDG_DATA_DIRS:-/usr/share} \
    BIONIC_LD_LIBRARY_PATH=/system/lib64:/data/app-lib/$WV/x86_64 LINKER_DIE_AT_RUNTIME=1 WEGC_BIONIC=1
fi
export ART_APEX_DATA=$BI ANDROID_ROOT=/system ANDROID_DATA=/data LD_LIBRARY_PATH=$GLD$BLD$A/lib64:$B ANDROID_I18N_ROOT=$A/com.android.i18n \
  ANDROID_TZDATA_ROOT=$A/com.android.tzdata ANDROID_ART_ROOT=$A
vm; exec "${VM[@]}"
