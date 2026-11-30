#!/bin/bash
# One sandbox (bwrap) running host ART + unchanged framework.jar with broker.dex. Started by smoke.sh (broker, am) and
# by the broker itself (zygote: one per app, its processes are forked from it; app/isolated: one new process each).
#   box.sh broker            registry (rw: installs) at /data/app, shared storage $WEGC_RUN/storage at /storage/emulated/0, writes sockets into $WEGC_RUN/sock, app logs/data in $WEGC_RUN/apps
#   box.sh am PACKAGE LOOPS  shell client, uid 2000, only the shell socket
#   box.sh isolated CODEPKG UID SEQ PID   isolated service process (android:isolatedProcess, e.g. Chromium's renderers):
#                            isolated uid, no data dirs, no network, no desktop; only CODEPKG's APK dir ro and its socket
#   box.sh zygote PACKAGE UID 0 PID   the app's zygote (probe.Zygote): the sandbox of "app", ART -Xzygote as process PID
#                            with the capabilities of the sandbox's user namespace (it forks the app's processes with
#                            chosen pids and the isolated ones into their own sandboxes), its directory $WEGC_RUN/zyg/UID at
#                            /run/wegc/zygote (control socket, broker sockets of isolated uids), WAYLAND_DISPLAY: the directory of
#                            the app's compositor proxies; the children drop the capabilities and cannot see that directory
#   box.sh app PACKAGE UID SEQ PID   app process: own user namespace (uid/gid UID), own ipc namespace, own pid namespace in
#                            which the app is process PID (chosen by the broker, unique as on Android; pidexec; the broker maps
#                            SO_PEERCRED pids to it, so Binder.getCallingPid() == the app's Process.myPid()), only its socket,
#                            its APK dir ro at /data/app/PACKAGE, its data dirs at /data/user/0/PACKAGE and /data/user_de/0/PACKAGE
# env: WEGC_A (art), WEGC_S (system), WEGC_B (broker component), WEGC_RUN, WEGC_REG (registry dir), WEGC_PIPEWIRE (camera), WEGC_SYSFS (tests)
#   with a desktop (WAYLAND_DISPLAY, XDG_RUNTIME_DIR): WEGC_J (java component: wegc.dex), WEGC_N (native component:
#   libwlwin); apps then get the window layer and only the Wayland socket; WEGC_HWUI_RENDERER=skiagl adds /dev/dri, /sys;
#   WEGC_OUT (optional): test-hook directory of the app (rw)
#   WEGC_BIO (bionic_translation), WEGC_DGT (Digitalis) and WEGC_N: app native libraries (bionic, x86_64 or arm64) through
#   ART's native bridge (native/nbshim.c); Digitalis at its fixed paths /system/lib64, /system/bin, /system/etc/ld.config.arm64.txt
# Inside a Flatpak (/.flatpak-info) the same roles run without bwrap: box-flatpak.sh (sourced below) puts apps and
#   isolated processes into portal sub-sandboxes; the tree is at /app/wegc, run data in the app's data dir by default
set -e
role=$1; shift; IN= FP=
if [ -f /.flatpak-info ]; then FP=1 W=/app/wegc
  export WEGC_A=${WEGC_A:-$W/art} WEGC_S=${WEGC_S:-$W/system} WEGC_B=${WEGC_B:-$W/broker} WEGC_J=${WEGC_J:-$W/java}
  export WEGC_N=${WEGC_N:-$W/own} WEGC_RUN=${WEGC_RUN:-$XDG_DATA_HOME/wegc/run} WEGC_REG=${WEGC_REG:-$XDG_DATA_HOME/wegc/reg}
  [ -d $W/bionic ] && export WEGC_BIO=${WEGC_BIO:-$W/bionic}; [ -d $W/digitalis ] && export WEGC_DGT=${WEGC_DGT:-$W/digitalis}
  # the sound socket of --socket=pulseaudio (the user's Flatpak permission)
  if [ -z "$WEGC_PULSE" ]; then p=${PULSE_SERVER#unix:}; [ -S "$p" ] || p=$XDG_RUNTIME_DIR/pulse/native; [ -S "$p" ] && export WEGC_PULSE=$p; fi
  case $role in app-in|isolated-in|am-in|zygote-in) role=${role%-in}; IN=1;; esac   # the same roles inside their sub-sandbox
fi
A=$WEGC_A S=$WEGC_S B=$WEGC_B R=$WEGC_RUN
zyg=; [ "$role" = zygote ] && { zyg=1; role=app; }   # the app's sandbox
CORE=android.content.res.ApkAssets,android.content.res.AssetManager,android.content.res.StringBlock,android.content.res.XmlBlock,android.os.MessageQueue,android.os.SystemClock,android.os.SystemProperties,android.text.AndroidCharacter,android.util.EventLog,android.util.Log,android.view.KeyCharacterMap,android.view.KeyEvent,android.view.InputDevice,android.view.MotionEvent,android.view.Surface,com.android.internal.util.VirtualRefBasePtr,android.os.Parcel,android.os.Binder
XCP=$(sed "s|^|:/system/framework/bootjars/|; s|$|.jar|" $S/framework/bootjars.txt | tr -d '\n')
BCP=$(ls $A/framework/{core-oj,core-libart,core-icu4j,okhttp,bouncycastle,apache-xml,conscrypt}-hostdex.jar | tr '\n' ':')
# framework on the boot class path as on Android (app class loaders have the boot loader as parent)
FW=/system/framework/framework.jar:/system/framework/ext.jar$XCP; CP=
ex=(); gui=(); GCP=; GLD=; DEV=(--dev /dev); PX=(); PD=()
WV=com.android.webview   # the WebView provider (system package, visible to every app)
if [ -n "$WAYLAND_DISPLAY" ] && [ -n "$WEGC_J" ]; then
  gui=(--ro-bind $WEGC_J $WEGC_J --ro-bind $WEGC_N $WEGC_N)
  [ "$WEGC_HWUI_RENDERER" = skiagl ] && gui+=(--dev-bind /dev/dri /dev/dri --ro-bind ${WEGC_REALSYS:-/sys} /sys)
  [ -n "$WEGC_OUT" ] && gui+=(--bind $WEGC_OUT $WEGC_OUT)
  GCP=:$WEGC_J/wegc.dex GLD=$WEGC_N/lib:
  # app processes: the same classes as run.sh (graphics/input classes initialised with their natives)
  [ "$role" = app ] && CORE=$CORE,android.media.ImageReader,android.media.PublicFormatUtils,android.text.Hyphenator,android.view.VelocityTracker,android.animation.PropertyValuesHolder
  # GL/EGL of apps (GLSurfaceView, EGL14, GLES*; host libandroid_runtime, frameworks-base-0007); not EGL15: its
  # _nativeClassInit sets static final fields, which this ART refuses (LOG FATAL "Can't overwrite value")
  [ "$role" = app ] && CORE=$CORE,com.google.android.gles_jni.EGLImpl,com.google.android.gles_jni.GLImpl,android.opengl.EGL14,android.opengl.EGLExt,android.opengl.GLES10,android.opengl.GLES10Ext,android.opengl.GLES11,android.opengl.GLES11Ext,android.opengl.GLES20,android.opengl.GLES30,android.opengl.GLES31,android.opengl.GLES31Ext,android.opengl.GLES32
fi
# native bridge: bundle at its fixed paths in every role (the abilist follows it, D.setSystemProperties); bridge in apps
NB=(); NBO=(); BLD=
if [ -n "$WEGC_BIO" ]; then
  NB=(--ro-bind $WEGC_BIO $WEGC_BIO)
  if [ -n "$WEGC_DGT" ]; then
    NB+=(--ro-bind $WEGC_DGT $WEGC_DGT --ro-bind $WEGC_DGT/system/lib64 /system/lib64 --ro-bind $WEGC_DGT/system/bin /system/bin
         --ro-bind $WEGC_DGT/system/etc/ld.config.arm64.txt /system/etc/ld.config.arm64.txt
         --setenv NB_LIB /system/lib64/libberberis_arm64.so --setenv BERBERIS_FLAGS glibc-host-thread-id-handoff)
  fi
  if { [ "$role" = app ] || [ "$role" = isolated ]; } && [ -n "$WEGC_N" ]; then
    # XDG_DATA_DIRS: our bionic map first, then the default (the Vulkan loader finds the ICDs there)
    # LINKER_DIE_AT_RUNTIME: an NDK function we lack fails when called (with its name), not the whole library at load
    # WEGC_BIONIC: probe.D loads libwvndk (NDK pieces with JNI: ALooper, AndroidBitmap) before any bionic library
    NB+=(--ro-bind-try $WEGC_N $WEGC_N --setenv XDG_DATA_DIRS $WEGC_BIO/share:/usr/local/share:/usr/share
         --setenv BIONIC_LD_LIBRARY_PATH /system/lib64:/data/app-lib/$WV/x86_64 --setenv LINKER_DIE_AT_RUNTIME 1 --setenv WEGC_BIONIC 1)
    NBO=(-XX:NativeBridge=libnbshim.so -Xforce-nb-testing); BLD=$WEGC_N/lib:$WEGC_BIO/lib:
  fi
fi
# SQLite, CursorWindow and FileObserver (inotify; DocumentsProviders) (compiled into the host libandroid_runtime; registered only for listed classes): apps, and the
# broker for cursors of its providers (settings)
[ "$role" = app ] || [ "$role" = broker ] && CORE=$CORE,android.os.FileObserver,android.database.CursorWindow,android.database.sqlite.SQLiteConnection,android.database.sqlite.SQLiteGlobal,android.database.sqlite.SQLiteDebug,android.database.sqlite.SQLiteRawStatement
# the VM command line of every role (CP, args, NBO, JDWP, PX: per role)
vm() { VM=("${PX[@]}" $A/bin/dalvikvm64 -Xmx512m "${NBO[@]}" "${JDWP[@]}" -Xbootclasspath:$BCP$FW -cp $CP$B/broker.dex$GCP -Djava.library.path=$GLD$A/lib64:$B \
  -Dcore_native_classes=$CORE -Dgraphics_native_classes=$(cat $B/graphics_classes.txt) -Duse_base_native_hostruntime=false \
  -Dicu.data.path=/system/icu/icudt.dat -Dicu.locale.default=en-US probe.D "${args[@]}"); }
[ -n "$FP" ] && . $B/box-flatpak.sh   # Flatpak: ends in exec
case $role in
  broker) CP=/system/framework/services.jar:; mkdir -p $R/broker/data/app $R/sock $R/apps $R/storage
    # the registry rw: the PackageInstaller (probe.Installs) installs and removes packages there
    ex=(--bind $R $R --bind $WEGC_REG $WEGC_REG --bind $R/broker /data --bind $WEGC_REG /data/app --bind $R/storage /storage/emulated/0)
    # desktop entries of installed apps (probe.DesktopEntries): only the desktop data dir the launcher names
    [ -n "$WEGC_DESKTOP_DATA" ] && mkdir -p $WEGC_DESKTOP_DATA/applications $WEGC_DESKTOP_DATA/icons/hicolor && ex+=(--bind $WEGC_DESKTOP_DATA/applications $WEGC_DESKTOP_DATA/applications --bind $WEGC_DESKTOP_DATA/icons/hicolor $WEGC_DESKTOP_DATA/icons/hicolor)
    args=(broker /data/app $R/sock)
    [ ${#gui[@]} -gt 0 ] && gui+=(--bind $XDG_RUNTIME_DIR $XDG_RUNTIME_DIR)   # the broker passes the socket on to apps
    # the system bus (NetworkManager: ConnectivityService), only for the broker; WEGC_SYSTEM_BUS overrides it (tests)
    sb=${WEGC_SYSTEM_BUS:-unix:path=/run/dbus/system_bus_socket}; sp=${sb#unix:path=}; sp=${sp%%,*}
    [ -S "$sp" ] && ex+=(--bind $sp /run/wegc/system_bus_socket --setenv DBUS_SYSTEM_BUS_ADDRESS unix:path=/run/wegc/system_bus_socket)
    # /sys: the kernel's IIO devices (probe.Sensors), batteries and lights of input devices (EventHub; lights only where the
    # desktop user may write them); WEGC_SYSFS (tests): a directory in its place (the apps' /sys, the GPU, stays the real one)
    if [ -n "$WEGC_SYSFS" ]; then gui+=(--bind $WEGC_SYSFS /sys --ro-bind /sys /run/wegc/sys --setenv WEGC_REALSYS /run/wegc/sys); else gui+=(--bind /sys /sys); fi
    # what box.sh app binds into apps has to exist in here too (apps are started from inside this sandbox)
    rc=$(readlink -f /etc/resolv.conf); [ "${rc#/run/}" != "$rc" ] && ex+=(--ro-bind $(dirname $rc) $(dirname $rc))
    [ -n "$WEGC_PULSE" ] && ex+=(--bind $WEGC_PULSE $WEGC_PULSE)
    # camera: the desktop's PipeWire socket, only for the broker (CameraService) and only when the launcher names it
    # (WEGC_PIPEWIRE); apps get a connection restricted to the camera node from the broker (probe.Camera), not this socket
    [ -n "$WEGC_PIPEWIRE" ] && ex+=(--bind $WEGC_PIPEWIRE /run/wegc/pipewire-0 --setenv PIPEWIRE_REMOTE /run/wegc/pipewire-0)
    # input devices (EventHub, InputManagerService): only for the broker, only the directory the launcher names
    # (WEGC_INPUT: /dev/input, or a test directory), never guessed; WEGC_INPUT_NODES (tests): evdev nodes the test made
    # (uinput) at /run/wegc/evdev/NAME, the targets of the symlinks in its WEGC_INPUT directory
    # EventHub insists on CAP_BLOCK_SUSPEND (system_server has it; EPOLLWAKEUP): here only in the sandbox's user namespace,
    # so the kernel ignores EPOLLWAKEUP and nothing can block the desktop's suspend
    [ -n "$WEGC_INPUT" ] && ex+=(--dev-bind $WEGC_INPUT /dev/input --cap-add CAP_BLOCK_SUSPEND)
    for n in $WEGC_INPUT_NODES; do ex+=(--dev-bind $n /run/wegc/evdev/${n##*/}); done
    # the session bus (desktop notifications), only for the broker; a socket path outside XDG_RUNTIME_DIR is bound too
    b=${DBUS_SESSION_BUS_ADDRESS#unix:path=}; b=${b%%,*}
    [ "$b" != "$DBUS_SESSION_BUS_ADDRESS" ] && [ -S "$b" ] && ex+=(--bind $b $b)
    GCP=;;
  am) gui=(); GCP=; mkdir -p $R/shell
    ex=(--unshare-user --uid 2000 --gid 2000 --unshare-ipc --bind $R/shell /data --bind $R/sock/shell.sock /run/wegc/broker.sock)
    args=(am "$@");;
  isolated) pkg=$1 uid=$2; gui=(); GCP=; GLD=; [ -n "$WEGC_N" ] && GLD=$WEGC_N/lib:   # libwvndk (java.library.path)
    ex=(--unshare-user --uid $uid --gid $uid --unshare-ipc --unshare-net --tmpfs /data --ro-bind $WEGC_REG/$pkg /data/app/$pkg
        --bind $R/sock/$uid.sock /run/wegc/broker.sock --unsetenv WAYLAND_DISPLAY)
    [ -d $R/broker/app-lib/$pkg ] && ex+=(--ro-bind $R/broker/app-lib/$pkg /data/app-lib/$pkg)
    args=(app $3)
    DEV=(--tmpfs /dev --tmpfs /dev/shm); for n in null zero full random urandom; do DEV+=(--dev-bind /dev/$n /dev/$n); done
    ex+=(--unshare-pid --cap-add CAP_SYS_ADMIN); PX=($B/pidexec $4); PD=(setpriv --pdeathsig KILL);;
  app) pkg=$1 uid=$2; d=$R/apps/$pkg; mkdir -p $d/root/app/$pkg $d/root/user/0/$pkg $d/root/user_de/0/$pkg $d/ce $d/de
    ex=(--unshare-user --uid $uid --gid $uid --unshare-ipc --bind $d/root /data --ro-bind $WEGC_REG/$pkg /data/app/$pkg
        --bind $d/ce /data/user/0/$pkg --bind $d/de /data/user_de/0/$pkg --bind $R/sock/$uid.sock /run/wegc/broker.sock
        --bind $R/storage /storage/emulated/0)   # shared storage (StorageManager "mount"), all apps
    # apps that see every package (the broker sets WEGC_ALL_APKS for QUERY_ALL_PACKAGES): all installed APKs read-only
    [ -n "$WEGC_ALL_APKS" ] && ex+=(--ro-bind $WEGC_REG /data/app)
    # native libraries the broker extracted at install (Pm.installNativeLibraries)
    [ -d $R/broker/app-lib/$pkg ] && ex+=(--ro-bind $R/broker/app-lib/$pkg /data/app-lib/$pkg)
    # idmaps of the static resource overlays (Pm.staticOverlays), as /data/resource-cache on Android
    [ -d $R/broker/resource-cache ] && ex+=(--ro-bind $R/broker/resource-cache /data/resource-cache)
    # the AOSP system apps' APKs (file picker, storage provider, permission dialogs) are readable by every app, as
    # system APKs on Android (DocumentsUI loads a provider's label and icon from its APK)
    for s in com.android.documentsui com.android.externalstorage com.android.permissioncontroller; do
      [ -d $WEGC_REG/$s ] && [ $pkg != $s ] && ex+=(--ro-bind $WEGC_REG/$s /data/app/$s)
    done
    # the WebView provider's APK and libraries are readable by every app, as system APKs on Android
    if [ -d $WEGC_REG/$WV ] && [ $pkg != $WV ]; then
      ex+=(--ro-bind $WEGC_REG/$WV /data/app/$WV)
      [ -d $R/broker/app-lib/$WV ] && ex+=(--ro-bind $R/broker/app-lib/$WV /data/app-lib/$WV)
      # Chromium's GPU thread in the app process needs EGL/GLES (Mesa) also in software draw mode
      [ "$WEGC_HWUI_RENDERER" != skiagl ] && ex+=(--dev-bind /dev/dri /dev/dri --ro-bind ${WEGC_REALSYS:-/sys} /sys)
    fi
    args=(app $3)
    [ -n "$zyg" ] && { args=(zygote $uid); mkdir -p $R/zyg/$uid; ex+=(--bind $R/zyg/$uid /run/wegc/zygote); NBO+=(-Xzygote); }
    ex+=(--unsetenv PIPEWIRE_REMOTE)
    # debugging (WEGC_JDWP=PACKAGE): that app waits for a Java debugger (jdb -attach 127.0.0.1:WEGC_JDWP_PORT, default 8700)
    [ -n "$WEGC_JDWP" ] && [ "$WEGC_JDWP" = "$pkg" ] && JDWP=(-Xplugin:libopenjdkjvmti.so
      "-agentpath:libjdwp.so=transport=dt_socket,server=y,suspend=y,address=127.0.0.1:${WEGC_JDWP_PORT:-8700}")
    # own pid namespace: bwrap without devpts (--dev would need a nested user namespace, which does not own the pid
    # namespace, and clone3 set_tid needs CAP_SYS_ADMIN there); pidexec drops the capability before the app starts
    DEV=(--tmpfs /dev --tmpfs /dev/shm); for n in null zero full random urandom tty; do DEV+=(--dev-bind /dev/$n /dev/$n); done
    ex+=(--unshare-pid --cap-add CAP_SYS_ADMIN); PX=($B/pidexec $4)
    [ -n "$zyg" ] && PX=($B/pidexec -k $4)
    # the app dies with the broker (as apps with system_server): bwrap's --die-with-parent does not reach this outer
    # bwrap here (its sandbox dies with it); the broker starts apps from one long-lived thread (signal on thread exit)
    # and without the broker's capabilities (CAP_BLOCK_SUSPEND for EventHub, ambient), as zygote drops system_server's
    PD=(setpriv --pdeathsig KILL --inh-caps -all --ambient-caps -all)
    # name resolution as for any desktop program: /etc/resolv.conf often points into /run (systemd-resolved; that
    # directory also holds its varlink socket for nss-resolve)
    rc=$(readlink -f /etc/resolv.conf); [ "${rc#/run/}" != "$rc" ] && ex+=(--ro-bind $(dirname $rc) $(dirname $rc))
    # CA certificates of the AOSP tree where conscrypt and the network security config look first (updatable apex dir)
    ex+=(--ro-bind $B/cacerts /apex/com.android.conscrypt/cacerts)
    # sound: the desktop's PulseAudio-protocol socket (PipeWire: pipewire-pulse), as Flatpak's --socket=pulseaudio;
    # only when the launcher names it (WEGC_PULSE), never guessed from the environment
    [ -n "$WEGC_PULSE" ] && ex+=(--bind $WEGC_PULSE /run/wegc/pulse/native --setenv PULSE_SERVER unix:/run/wegc/pulse/native
      --setenv SDL_AUDIODRIVER pulseaudio --setenv SDL_AUDIO_DRIVER pulseaudio)   # OpenSL ES (SDL), SDL of apps: no PipeWire socket here
    # only the compositor socket of the desktop
    [ ${#gui[@]} -gt 0 ] && gui+=(--bind $XDG_RUNTIME_DIR/$WAYLAND_DISPLAY /run/wegc/xdg/$WAYLAND_DISPLAY --setenv XDG_RUNTIME_DIR /run/wegc/xdg);;
  *) echo "box.sh: role?"; exit 2;;
esac
vm; exec "${PD[@]}" bwrap --die-with-parent --ro-bind /usr /usr --symlink usr/lib64 /lib64 --symlink usr/lib /lib --symlink usr/bin /bin \
  --ro-bind /etc /etc --proc /proc "${DEV[@]}" --tmpfs /tmp --ro-bind $A $A --ro-bind $B $B --ro-bind $S $S --ro-bind $S /system \
  "${ex[@]}" "${gui[@]}" "${NB[@]}" --setenv ANDROID_DATA /data --setenv LD_LIBRARY_PATH $GLD$BLD$A/lib64:$B --setenv WLWIN_TIMER_INTERVALS 2 \
  --setenv ANDROID_I18N_ROOT $A/com.android.i18n --setenv ANDROID_TZDATA_ROOT $A/com.android.tzdata --setenv ANDROID_ART_ROOT $A "${VM[@]}"
