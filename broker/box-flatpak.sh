# box-flatpak.sh: the roles of box.sh inside a Flatpak; sourced by box.sh after its common part (CORE, class paths, native
# bridge options), ends in exec. There is no bwrap in a Flatpak: what box.sh binds becomes symlinks in the sandbox's own
# root (a writable tmpfs in every Flatpak sandbox). The broker runs in the app's main sandbox; every app and isolated
# process gets a portal sub-sandbox (flatpak-spawn --sandbox, one per process) in which box.sh runs again (role app-in,
# isolated-in, IN=1):
#   own pid namespace nested in the broker's (--expose-pids: the broker sees SO_PEERCRED pids), the app as the pid the
#   broker chose (pidburn: nobody has CAP_SYS_ADMIN for clone3 set_tid); the Android uid only as getuid() reports it
#   (libwegcuid.so; the portal cannot map uids); the broker socket as fd 5 (--forward-fd, /run/wegc/broker.sock ->
#   /proc/self/fd/5); only the process's own paths exposed; network only for apps holding INTERNET (WEGC_APP_NET=1 from
#   the broker), never for isolated processes, which also get no data dir, display, GPU or sound.
# Separation between apps rests on the mount, pid and net namespaces and Flatpak's seccomp, not on uids (all processes
# have the user's uid), as in Flatpak itself.
L=$W/lib   # libwegcuid.so, pidburn (built by the manifest)
# descriptors that bwrap leaves open in a sub-sandbox (--expose-pids: /run/.userns): not for the app
[ -n "$IN" ] && for f in /proc/$$/fd/*; do n=${f##*/}; [ $n -gt 2 ] && [ $n != 5 ] && [ $n != 6 ] && [ $n != 255 ] && [ -e $f ] && exec {n}>&-; done
ln -sfn $W/root/system /system; ln -sfn $W/root/apex /apex   # /system with Digitalis' fixed paths, AOSP CA store (manifest)
# spawn FLAG... : this role again in a portal sub-sandbox, the broker socket of uid $uid as fd 5; dies with the
# launcher thread of the broker (spawn.py: PR_SET_PDEATHSIG, as setpriv --pdeathsig in box.sh)
spawn() {
  local fs=(--sandbox --watch-bus --expose-pids --forward-fd=5 "$@") v
  for v in $(compgen -e | grep -E '^(WEGC_[A-Z0-9_]*|WAYLAND_DISPLAY|LANG)$'); do fs+=("--env=$v=${!v}"); done
  local r=$role; if [ -n "$zyg" ]; then r=zygote; fs+=(--forward-fd=6); export WEGC_CTL=$R/zyg/$uid/cmd.sock; fi   # fd 6: the zygote's control connection
  exec python3 -I $B/spawn.py ${SOCK:-$R/sock/$uid.sock} flatpak-spawn "${fs[@]}" /bin/bash $B/box.sh $r-in "${ARGV[@]}"
}
WV=com.android.webview
case $role in
  # the broker: the registry rw (PackageInstaller), desktop entries into WEGC_DESKTOP_DATA if the launcher names it
  broker) CP=/system/framework/services.jar:; GCP=; mkdir -p $R/broker $R/sock $R/apps $R/media/0 /storage/emulated   # shared storage: media/0 (Services.Storage.INTERNAL)
    [ -n "$WEGC_DESKTOP_DATA" ] && mkdir -p $WEGC_DESKTOP_DATA/applications $WEGC_DESKTOP_DATA/icons/hicolor
    ln -sfn $WEGC_REG $R/broker/app; ln -sfn $R/broker /data; ln -sfn $R/media/0 /storage/emulated/0
    args=(broker /data/app $R/sock)
    # system bus: Flatpak's proxy at the default path (--system-talk-name); camera: a PipeWire socket the launcher names
    [ -n "$WEGC_SYSTEM_BUS" ] && export DBUS_SYSTEM_BUS_ADDRESS=$WEGC_SYSTEM_BUS
    [ -n "$WEGC_PIPEWIRE" ] && export PIPEWIRE_REMOTE=$WEGC_PIPEWIRE;;
  # the shell client in its own sub-sandbox too: the broker's sandbox root (its /data) is shared by every process
  # started in the same Flatpak instance (apk-starter runs it there)
  am) GCP=
    if [ -z "$IN" ]; then ARGV=("$@"); mkdir -p $R/shell; SOCK=$R/sock/shell.sock; spawn --no-network --sandbox-expose-path=$R/shell; fi
    mkdir -p /run/wegc; ln -sfn $R/shell /data; ln -sfn /proc/self/fd/5 /run/wegc/broker.sock
    export WEGC_UID=2000 LD_PRELOAD=$L/libwegcuid.so; args=(am "$@");;
  isolated) uid=$2; GCP=; GLD=; [ -n "$WEGC_N" ] && GLD=$WEGC_N/lib:
    if [ -z "$IN" ]; then ARGV=("$@"); fs=(--no-network --sandbox-expose-path-ro=$WEGC_REG/$1)
      [ -d $R/broker/app-lib/$1 ] && fs+=(--sandbox-expose-path-ro=$R/broker/app-lib/$1)
      spawn "${fs[@]}"
    fi
    mkdir -p /data/app /data/app-lib /run/wegc; ln -sfn $WEGC_REG/$1 /data/app/$1
    [ -d $R/broker/app-lib/$1 ] && ln -sfn $R/broker/app-lib/$1 /data/app-lib/$1
    ln -sfn /proc/self/fd/5 /run/wegc/broker.sock; unset WAYLAND_DISPLAY PULSE_SERVER PIPEWIRE_REMOTE
    export WEGC_UID=$uid LD_PRELOAD=$L/libwegcuid.so; args=(app $3); PX=($L/pidburn $4);;
  app) pkg=$1 uid=$2; d=$R/apps/$pkg
    if [ -z "$IN" ]; then ARGV=("$@")
      mkdir -p $d/root/app-lib $d/root/user/0 $d/root/user_de/0 $d/ce $d/de
      ln -sfn $d/ce $d/root/user/0/$pkg; ln -sfn $d/de $d/root/user_de/0/$pkg
      # exposed: the registry and the extracted libraries as a whole (read only), the view in /data/app and
      # /data/app-lib has only the app's own and the system packages. One path per package would hit the portal's
      # limit on passed descriptors (flatpak 1.16: about 12 exposed paths with --forward-fd, then the spawn fails)
      fs=(--sandbox-expose-path=$d --sandbox-expose-path=$R/media/0 --sandbox-expose-path-ro=$WEGC_REG)
      mkdir -p $R/broker/app-lib; fs+=(--sandbox-expose-path-ro=$R/broker/app-lib)
      # /data/app: the registry for apps that see every package (WEGC_ALL_APKS from the broker: QUERY_ALL_PACKAGES),
      # else a dir with the own APK dir and the system APKs (symlinks only, replaced when the permission changes)
      if [ -n "$WEGC_ALL_APKS" ]; then [ -d $d/root/app ] && [ ! -L $d/root/app ] && find $d/root/app -maxdepth 1 -type l -delete && rmdir $d/root/app
        ln -sfn $WEGC_REG $d/root/app; apk() { :; }
      else [ -L $d/root/app ] && rm $d/root/app; mkdir -p $d/root/app
        apk() { ln -sfn $WEGC_REG/$1 $d/root/app/$1; }
      fi
      lib() { [ -d $R/broker/app-lib/$1 ] && ln -sfn $R/broker/app-lib/$1 $d/root/app-lib/$1; return 0; }
      apk $pkg; lib $pkg; gpu=; [ "$WEGC_HWUI_RENDERER" = skiagl ] && gpu=1
      # the WebView provider is readable by every app (system APK); Chromium's GPU thread needs EGL/GLES
      if [ -d $WEGC_REG/$WV ] && [ $pkg != $WV ]; then apk $WV; lib $WV; gpu=1; fi
      # the AOSP system apps' APKs (file picker, storage provider, permission dialogs), as box.sh
      for s in com.android.documentsui com.android.externalstorage com.android.permissioncontroller; do
        [ -d $WEGC_REG/$s ] && [ $pkg != $s ] && apk $s
      done
      # idmaps of the static resource overlays (/data/resource-cache)
      [ -d $R/broker/resource-cache ] && ln -sfn $R/broker/resource-cache $d/root/resource-cache && fs+=(--sandbox-expose-path-ro=$R/broker/resource-cache)
      [ -n "$gpu" ] && fs+=(--sandbox-flag=share-gpu)
      [ ${#gui[@]} -gt 0 ] && fs+=(--sandbox-flag=share-display)   # Wayland only
      [ -n "$WEGC_OUT" ] && fs+=(--sandbox-expose-path=$WEGC_OUT)
      [ -n "$WEGC_PULSE" ] && fs+=(--sandbox-flag=share-sound)
      [ "$WEGC_APP_NET" = 1 ] || fs+=(--no-network)
      spawn "${fs[@]}"
    fi
    mkdir -p /run/wegc /storage/emulated; ln -sfn $d/root /data; ln -sfn /proc/self/fd/5 /run/wegc/broker.sock
    ln -sfn $R/media/0 /storage/emulated/0; unset PIPEWIRE_REMOTE
    # sound: the PulseAudio-protocol socket of share-sound (OpenSL ES and SDL of apps: no PipeWire socket here)
    [ -n "$WEGC_PULSE" ] && export PULSE_SERVER=unix:$WEGC_PULSE SDL_AUDIODRIVER=pulseaudio SDL_AUDIO_DRIVER=pulseaudio
    # debugging (WEGC_JDWP=PACKAGE, as box.sh); in an app without network only from inside its sandbox
    [ -n "$WEGC_JDWP" ] && [ "$WEGC_JDWP" = "$pkg" ] && JDWP=(-Xplugin:libopenjdkjvmti.so
      "-agentpath:libjdwp.so=transport=dt_socket,server=y,suspend=y,address=127.0.0.1:${WEGC_JDWP_PORT:-8700}")
    # without a desktop too, apps get the native bridge here (the tree is complete): libwvndk on the library path
    [ -z "$GLD" ] && [ -n "$WEGC_BIO" ] && GLD=$WEGC_N/lib:
    export WEGC_UID=$uid LD_PRELOAD=$L/libwegcuid.so; args=(app $3); PX=($L/pidburn $4)
    [ -n "$zyg" ] && { args=(zygote $uid); PX=(); NBO+=(-Xzygote); };;
  *) echo "box.sh: role?"; exit 2;;
esac
# native bridge (box.sh NB): Digitalis' fixed paths are in /system; bionic code in apps
if [ -n "$WEGC_BIO" ]; then
  [ -n "$WEGC_DGT" ] && export NB_LIB=/system/lib64/libberberis_arm64.so BERBERIS_FLAGS=glibc-host-thread-id-handoff
  { [ "$role" = app ] || [ "$role" = isolated ]; } && [ -n "$WEGC_N" ] && export XDG_DATA_DIRS=$WEGC_BIO/share:${XDG_DATA_DIRS:-/usr/share} \
    BIONIC_LD_LIBRARY_PATH=/system/lib64:/data/app-lib/$WV/x86_64 LINKER_DIE_AT_RUNTIME=1 WEGC_BIONIC=1
fi
export ANDROID_DATA=/data LD_LIBRARY_PATH=$GLD$BLD$A/lib64:$B WLWIN_TIMER_INTERVALS=2 ANDROID_I18N_ROOT=$A/com.android.i18n \
  ANDROID_TZDATA_ROOT=$A/com.android.tzdata ANDROID_ART_ROOT=$A
vm; exec "${VM[@]}"
