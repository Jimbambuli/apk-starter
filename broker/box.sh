#!/bin/bash
# One sandbox (bwrap) running host ART + unchanged framework.jar with broker.dex. Started by smoke.sh (broker, am) and
# by the broker itself (zygote: one per app, all processes of the app are forked from it).
#   box.sh broker            registry (rw: installs) at /data/app, shared storage WEGC_STORE at /storage/emulated/0, sockets into WEGC_RUN/sock, app data in WEGC_APPS, logs in WEGC_LOG (layout.sh)
#   box.sh am PACKAGE LOOPS  shell client, uid 2000, only the shell socket
#   box.sh zygote PACKAGE UID   the sandbox of an app, for all its processes, and in it the app's zygote (probe.Zygote, ART -Xzygote):
#                            own user namespace (uid/gid UID, no capabilities), own ipc and pid namespaces, own net namespace
#                            unless the app holds INTERNET (WEGC_APP_NET=1 from the broker), its broker socket (fd 5), the
#                            zygote's control connection (fd 6; jni/spawn.c), its APK dir ro at /data/app/PACKAGE, its data dirs
#                            at /data/user/0/PACKAGE and /data/user_de/0/PACKAGE, WAYLAND_DISPLAY: the directory of the app's
#                            compositor proxies. Isolated processes (android:isolatedProcess, e.g. Chromium's renderers) are
#                            confined further inside it (jni/seal.h)
#   box.sh bootimage DIR mode N   the broker's dex2oat for the boot class path and services.jar (probe.Dexopt), and the font map: writes DIR, sees nothing else of the user
#   box.sh dexopt PACKAGE FILE FILTER mode N [FILE...]   the broker's dex2oat for one APK (FILE.apk; those before it in the
#                            class loader after N): reads the APKs and writes the .tmp- files through descriptors, has no
#                            network and no writable path (the APK is untrusted input of a C++ parser)
#                            mode: idle|now (dexrun.c), N threads; standard input is the broker's pipe
# env: WEGC_A (art), WEGC_S (system), WEGC_B (broker component), WEGC_RUN, WEGC_REG (registry dir), WEGC_PULSE (sound server), WEGC_PIPEWIRE (camera), WEGC_SYSFS (tests)
#   with a desktop (WAYLAND_DISPLAY, XDG_RUNTIME_DIR): WEGC_J (java component: wegc.dex), WEGC_N (native component:
#   libwlwin); apps then get the window layer and only the Wayland socket; WEGC_HWUI_RENDERER=skiagl adds /dev/dri, /sys;
#   WEGC_OUT (optional): test-hook directory of the app (rw)
#   WEGC_WV (webview component; optional)
#   WEGC_BIO (bionic_translation), WEGC_DGT (Digitalis) and WEGC_N: app native libraries (bionic, x86_64 or arm64) through
#   ART's native bridge (native/nbshim.c); Digitalis at its fixed paths /system/lib64, /system/bin, /system/etc/ld.config.arm64.txt
# Inside a Flatpak (/.flatpak-info) the same roles run without bwrap: box-flatpak.sh (sourced below) puts each app into a
#   portal sub-sandbox; the tree is at /app/wegc, the data in the app's data dir by default
set -e; [ -n "$WEGC_BOX_TRACE" ] && set -x   # WEGC_BOX_TRACE=1: every role traced into its log (debugging)
role=$1; shift; IN= FP= ARGS=("$@") FDS=()
if [ -f /.flatpak-info ]; then FP=1 W=/app/wegc
  export WEGC_A=${WEGC_A:-$W/art} WEGC_S=${WEGC_S:-$W/system} WEGC_B=${WEGC_B:-$W/broker} WEGC_J=${WEGC_J:-$W/java}
  export WEGC_N=${WEGC_N:-$W/own} WEGC_HOME=${WEGC_HOME:-$XDG_DATA_HOME/wegc}
  [ -d $W/bionic ] && export WEGC_BIO=${WEGC_BIO:-$W/bionic}; [ -d $W/digitalis ] && export WEGC_DGT=${WEGC_DGT:-$W/digitalis}
  [ -n "$WEGC_WL" ] && export WAYLAND_DISPLAY=$WEGC_WL   # an app's proxies; Flatpak takes the variable from a sandbox without its Wayland socket
  # the sound socket of --socket=pulseaudio (the user's Flatpak permission)
  if [ -z "$WEGC_PULSE" ]; then p=${PULSE_SERVER#unix:}; [ -S "$p" ] || p=$XDG_RUNTIME_DIR/pulse/native; [ -S "$p" ] && export WEGC_PULSE=$p; fi
  case $role in am-in|zygote-in|bootimage-in|dexopt-in) role=${role%-in}; IN=1;; esac   # the same roles inside their sub-sandbox
fi
# Vulkan with the texture formats of Android's levels (CTS VulkanFeaturesTest: ETC2 for vulkan.level 0, ASTC LDR for 1):
# Mesa's own emulation where the GPU has none (driconf vk_require_etc2/_astc; other drivers ignore them), for the broker's
# features (HostHardware) and the apps alike
export vk_require_etc2=${vk_require_etc2:-true} vk_require_astc=${vk_require_astc:-true}
# ART at one path in every role and installation (a boot image, and the code compiled against it, hold the boot class path's
# locations; ANDROID_ART_ROOT decides the hidden API domain)
. $WEGC_B/layout.sh; wegc_layout ${WEGC_RUN:+${WEGC_RUN%/*}} $WEGC_RUN; [ -n "$WEGC_RUN" ] || wegc_layout $WEGC_HOME   # the data directory (layout.sh)
A=/apex/com.android.art S=$WEGC_S B=$WEGC_B R=$WEGC_RUN
[ "$role" = am ] && [ -z "$IN" ] && { exec 9> $R/cmd.lock; flock -s 9; }   # the broker does not end meanwhile (probe.Life)
CORE=android.view.DisplayEventReceiver,android.content.res.ApkAssets,android.content.res.AssetManager,android.content.res.StringBlock,android.content.res.XmlBlock,android.os.MessageQueue,android.os.SystemClock,android.os.SystemProperties,android.text.AndroidCharacter,android.util.EventLog,android.util.Log,android.view.KeyCharacterMap,android.view.KeyEvent,android.view.InputDevice,android.view.MotionEvent,android.view.Surface,com.android.internal.util.VirtualRefBasePtr,android.os.Parcel,android.os.Binder,android.os.Process,android.os.SharedMemory,android.os.MemoryFile,android.os.Debug,android.os.Trace,android.content.res.Configuration,android.util.CharsetUtils,com.android.internal.os.ApplicationSharedMemory,com.android.internal.util.ArrayUtils
XCP=$(sed "s|^|:/system/framework/bootjars/|; s|$|.jar|" $S/framework/bootjars.txt | tr -d '\n')
BCP=$(printf %s: $A/framework/{core-oj,core-libart,core-icu4j,okhttp,bouncycastle,apache-xml,conscrypt}-hostdex.jar)
# framework on the boot class path as on Android (app class loaders have the boot loader as parent)
FW=/system/framework/framework.jar:/system/framework/ext.jar$XCP; CP=
ex=(); gui=(); GCP=; GLD=; DEV=(--dev /dev); PD=()
WV=com.android.webview   # the WebView provider (system package, visible to every app)
# The shared storage (Android's /storage/emulated/0, StorageManager "mount"): STORE, the data directory's storage/
# (WEGC_STORE, layout.sh). In it the desktop's folders as 0.9.5 had them (user-dirs.dirs): Download read and
# written, Pictures, Music, Movies read only, as symlinks the broker makes. A sandbox shows STORE and those folders at their
# own paths (bwrap natively, the portal in a Flatpak: neither can show a folder elsewhere there) and /storage/emulated/0
# as a symlink to STORE; WEGC_PATHS (jni/wegcpath.c, LD_PRELOAD) makes the symlinks look like the mount points they are on
# Android (MediaProvider takes only paths under /storage, ExternalStorageProvider compares canonical paths).
# Who sees what, as with scoped storage: the shell and apps holding WRITE_MEDIA_STORAGE or MANAGE_EXTERNAL_STORAGE
# (WEGC_STORAGE=full from the broker: MediaProvider, ExternalStorageProvider) all of it; any other app only its own
# Android/data, Android/media and Android/obb directory (the rest through MediaStore and the file picker), in a skeleton
# it cannot write to.
STORE=$WEGC_STORE
store_map() {   # the desktop folders STORE has (symlinks the broker made): SM_RW, SM_RO, WEGC_PATHS
  local a t; SM_RW=() SM_RO=(); WEGC_PATHS="/storage/emulated/0=$STORE"
  for a in Download Pictures Music Movies; do
    [ -L $STORE/$a ] && t=$(readlink $STORE/$a) && [ -d "$t" ] || continue
    if [ $a = Download ]; then SM_RW+=("$t"); else SM_RO+=("$t"); fi
    WEGC_PATHS="$WEGC_PATHS:/storage/emulated/0/$a=$t"
  done
  export WEGC_PATHS
}
store_map
# (broker) STORE/NAME -> the desktop's folder of user-dirs.dirs; none for one that is unset, the home directory or not
# there (in a Flatpak: not shared), nor where STORE/NAME is a folder with files in it (kept as it is)
link_xdg() {
  local f=${XDG_CONFIG_HOME:-$HOME/.config}/user-dirs.dirs x a n d
  [ -f "$f" ] || f=$HOME/.config/user-dirs.dirs
  mkdir -p $STORE
  for x in Download:DOWNLOAD Pictures:PICTURES Music:MUSIC Movies:VIDEOS; do
    a=${x%:*} n=${x#*:}
    d=$(sed -n "s/^XDG_${n}_DIR=\"\(.*\)\"$/\1/p" "$f" 2>/dev/null | tail -1); d=${d/\$HOME/$HOME}
    if [ -n "$d" ] && [ "$d" != "$HOME" ] && [ "${d#*:}" = "$d" ] && [ -d "$d" ]; then
      [ -d $STORE/$a ] && [ ! -L $STORE/$a ] && { rmdir $STORE/$a 2> /dev/null || true; }
      [ -e $STORE/$a ] && [ ! -L $STORE/$a ] || ln -sfn "$d" $STORE/$a
    elif [ -L $STORE/$a ]; then rm -f $STORE/$a; fi
  done
  store_map
}
# the bwrap arguments (natively) of a sandbox's view of the shared storage: full, or own PACKAGE
storage_view() {
  local d t; SV=()
  if [ $1 = full ] || [ $1 = read ]; then   # read: legacy storage without WRITE_EXTERNAL_STORAGE
    t=--bind; [ $1 = read ] && t=--ro-bind
    SV+=($t $STORE $STORE); for d in "${SM_RW[@]}"; do SV+=($t "$d" "$d"); done; for d in "${SM_RO[@]}"; do SV+=(--ro-bind "$d" "$d"); done
  else
    own_dirs $2; SV+=(--perms 0555 --dir $STORE --perms 0555 --dir $STORE/Android)
    for d in data media obb; do SV+=(--perms 0555 --dir $STORE/Android/$d); done
    for d in "${OWN[@]}"; do SV+=(--bind $d $d); done
    WEGC_PATHS="/storage/emulated/0=$STORE"   # the desktop's folders only as far as below
    # media folders, read only, for READ_MEDIA_* (WEGC_MEDIA from the broker); a desktop folder at its own path
    media_folders; for d in "${MF[@]}"; do
      if [ -L $STORE/$d ]; then t=$(readlink $STORE/$d); SV+=(--ro-bind "$t" "$t" --symlink "$t" $STORE/$d); WEGC_PATHS="$WEGC_PATHS:/storage/emulated/0/$d=$t"
      else mkdir -p $STORE/$d; SV+=(--ro-bind $STORE/$d $STORE/$d); fi
    done
  fi
  SV+=(--symlink $STORE /storage/emulated/0 --setenv WEGC_PATHS "$WEGC_PATHS")
}
# an app's own directories in the shared storage (made before its sandbox shows them)
own_dirs() { local s; OWN=(); for s in data media obb; do mkdir -p $STORE/Android/$s/$1; OWN+=($STORE/Android/$s/$1); done; }
# the media folders an app reads by path (WEGC_MEDIA: images DCIM, Pictures; video DCIM, Movies; audio Music)
media_folders() {
  MF=(); local m=" $WEGC_MEDIA "
  [[ $m = *" images "* || $m = *" video "* ]] && MF+=(DCIM)
  [[ $m = *" images "* ]] && MF+=(Pictures)
  [[ $m = *" video "* ]] && MF+=(Movies)
  [[ $m = *" audio "* ]] && MF+=(Music)
  true
}
if [ -n "$WAYLAND_DISPLAY" ] && [ -n "$WEGC_J" ]; then
  gui=(--ro-bind $WEGC_J $WEGC_J --ro-bind $WEGC_N $WEGC_N)
  [ "$WEGC_HWUI_RENDERER" = skiagl ] && gui+=(--dev-bind /dev/dri /dev/dri --ro-bind ${WEGC_REALSYS:-/sys} /sys)
  [ -n "$WEGC_OUT" ] && gui+=(--bind $WEGC_OUT $WEGC_OUT)
  GCP=:$WEGC_J/wegc.dex GLD=$WEGC_N/lib:
  # app processes: the same classes as run.sh (graphics/input classes initialised with their natives)
  [ "$role" = zygote ] && CORE=$CORE,android.hardware.camera2.utils.SurfaceUtils,android.hardware.HardwareBuffer,android.graphics.GraphicBuffer,android.media.ImageReader,android.media.ImageWriter,android.media.PublicFormatUtils,android.text.Hyphenator,android.view.VelocityTracker,android.animation.PropertyValuesHolder
  # GL/EGL of apps (GLSurfaceView, EGL14, GLES*; host libandroid_runtime, frameworks-base-0007)
  [ "$role" = zygote ] && CORE=$CORE,com.google.android.gles_jni.EGLImpl,com.google.android.gles_jni.GLImpl,android.opengl.EGL14,android.opengl.EGL15,android.opengl.EGLExt,android.opengl.GLUtils,android.opengl.GLES10,android.opengl.GLES10Ext,android.opengl.GLES11,android.opengl.GLES11Ext,android.opengl.GLES20,android.opengl.GLES30,android.opengl.GLES31,android.opengl.GLES31Ext,android.opengl.GLES32
fi
# native bridge: bundle at its fixed paths in every role (the abilist follows it, D.setSystemProperties); bridge in apps
NB=(); NBO=(); BLD=
if [ -n "$WEGC_BIO" ]; then
  NB=(--ro-bind $WEGC_BIO $WEGC_BIO)
  if [ -n "$WEGC_DGT" ]; then
    NB+=(--ro-bind $WEGC_DGT $WEGC_DGT --ro-bind $WEGC_DGT/system/lib64 /system/lib64 --ro-bind $WEGC_DGT/system/bin /system/bin
         --ro-bind $WEGC_DGT/system/etc/ld.config.arm64.txt /system/etc/ld.config.arm64.txt)
    # only for an app with arm64 libraries (from the broker), as Android's zygote starts the bridge only for those
    [ "$WEGC_APP_ABI" = arm64-v8a ] && NB+=(--setenv NB_LIB /system/lib64/libberberis_arm64.so --setenv BERBERIS_FLAGS glibc-host-thread-id-handoff)
  fi
  if [ "$role" = zygote ] && [ -n "$WEGC_N" ]; then
    # XDG_DATA_DIRS: our bionic map first, then the default (the Vulkan loader finds the ICDs there)
    # LINKER_DIE_AT_RUNTIME: an NDK function we lack fails when called (with its name), not the whole library at load
    # BIONIC_LD_LIBRARY_PATH: also the Tethering APEX's bionic libraries (Cronet; HttpEngine loads it by name, nbshim)
    # WEGC_BIONIC: probe.D loads libwvndk (NDK pieces with JNI: ALooper, AndroidBitmap) before any bionic library
    NB+=(--ro-bind-try $WEGC_N $WEGC_N --setenv XDG_DATA_DIRS $WEGC_BIO/share:/usr/local/share:/usr/share
         --setenv BIONIC_LD_LIBRARY_PATH /system/lib64:/data/app-lib/$WV/x86_64:/system/apex/com.android.tethering/lib64 --setenv LINKER_DIE_AT_RUNTIME 1 --setenv WEGC_BIONIC 1)
    NBO=(-XX:NativeBridge=libnbshim.so -Xforce-nb-testing); BLD=$WEGC_N/lib:$WEGC_BIO/lib:
    GLD=$WEGC_N/lib:   # java.library.path: libwvndk (probe.D) also without a desktop (a process started headless)
  fi
  # the broker's sandbox has them too, else its zygotes' --ro-bind-try finds nothing without a desktop (no gui binds)
  [ "$role" = broker ] && [ -n "$WEGC_N" ] && NB+=(--ro-bind-try $WEGC_N $WEGC_N)
fi
# SQLite, CursorWindow and FileObserver (inotify; DocumentsProviders) (compiled into the host libandroid_runtime; registered only for listed classes): apps, and the
# broker for cursors of its providers (settings)
[ "$role" = zygote ] && CORE=$CORE,android.hardware.display.DisplayManagerGlobal,android.hardware.SystemSensorManager,android.app.NativeActivity,android.view.InputQueue,android.view.MotionPredictor,android.window.InputTransferToken,android.os.PerformanceHintManager,android.view.PointerIcon,android.content.res.ObbScanner,android.hardware.SerialPort,android.hardware.SyncFence,android.net.LocalSocketImpl,android.graphics.SurfaceTexture,android.view.TextureView,android.hardware.OverlayProperties,android.util.Size,android.view.CompositionSamplingListener,android.view.SurfaceControl,android.graphics.BLASTBufferQueue,android.view.InputApplicationHandle,android.view.InputWindowHandle,android.view.SurfaceControlActivePictureListener,android.view.SurfaceControlHdrLayerInfoListener,android.view.SurfaceSession,android.view.TunnelModeEnabledListener,android.window.ScreenCapture,android.window.WindowInfosListener,android.view.InputChannel,android.view.InputEventReceiver,android.view.InputEventSender,android.view.WindowManagerGlobal,com.android.internal.content.om.OverlayManagerImpl
# HIDL as on a device without hwservicemanager (MediaCas looks for it)
[ "$role" = zygote ] && CORE=$CORE,android.os.HwBinder,android.os.HwParcel,android.os.HwBlob,android.os.HwRemoteBinder,android.os.HidlSupport,android.os.HidlMemory
[ "$role" = zygote ] || [ "$role" = broker ] && CORE=$CORE,android.os.FileObserver,android.database.CursorWindow,android.database.sqlite.SQLiteConnection,android.database.sqlite.SQLiteGlobal,android.database.sqlite.SQLiteDebug,android.database.sqlite.SQLiteRawStatement
# am instrument: UiAutomation's screenshots, the cursors of the shell's `content query` (probe.Instrument)
[[ $role = am && " ${ARGS[*]} " = *" instrument "* ]] && CORE=$CORE,android.hardware.HardwareBuffer,android.graphics.GraphicBuffer,android.util.Size,android.view.SurfaceControl,android.window.ScreenCapture,android.database.CursorWindow
[ "$role" = zygote ] && ulimit -Sn 32768 2>/dev/null   # as init gives apps: surfaces and buffers are descriptors
# the WebView provider's APK, not copied into the registry (apk-starter seed)
[ -n "$WEGC_WV" ] && wv=(--ro-bind $WEGC_WV /system/webview --setenv WEGC_WV /system/webview) || wv=()
# the VM command line of every role (CP, args, NBO: per role)
vm() { VM=($A/bin/dalvikvm64 -Xmx512m $IMG "${NBO[@]}" -Xbootclasspath:$BCP$FW -cp $CP$B/broker.dex$GCP -Djava.library.path=$GLD$A/lib64:$B \
  -Dcore_native_classes=$CORE -Dgraphics_native_classes=$(cat $B/graphics_classes.txt) -Duse_base_native_hostruntime=false \
  -Dicu.data.path=/system/icu/icudt.dat -Dicu.locale.default=en-US probe.D "${args[@]}"); }
# compiled code (probe.Dexopt): the boot image with services.jar's code in DX/KEY, one for each version: KEY changes with
# ART, the jars and how they are compiled; the apps' code is kept with their APKs, made for a KEY. Relocated (ASLR) in every process
ISA=x86_64; [ "$(uname -m)" = aarch64 ] && ISA=arm64
DX=${WEGC_DEXOPT:-$R/ro/dexopt} BI=/run/wegc/boot IMG=
D2O=(--runtime-arg -Xms64m --runtime-arg -Xmx512m --runtime-arg -Xbootclasspath:$BCP$FW --runtime-arg -Xbootclasspath-locations:$BCP$FW --instruction-set=$ISA --avoid-storing-invocation)
# the classes every app uses in the image (data/boot-image-classes.txt), Android's methods compiled
BOOT=(--image=$BI/$ISA/boot.art --oat-file=$BI/$ISA/boot.oat --base=0x70000000 --host --image-format=uncompressed --force-determinism
  --abort-on-hard-verifier-error --compiler-filter=speed-profile --profile-file=$A/boot.prof)
SERV=(--dex-file=/system/framework/services.jar --dex-location=/system/framework/services.jar --class-loader-context='PCL[]' --compiler-filter=verify
  --boot-image=$BI/boot.art --oat-file=$BI/$ISA/system@framework@services.jar@classes.dex)
KEY=${WEGC_DEXKEY:-$(sha256sum <<< "$(cat $WEGC_A/key) ${D2O[*]} ${BOOT[*]} ${SERV[*]} fonts 1" | cut -c1-32)}
[ -d $DX/$KEY ] && IMG=-Ximage:$BI/boot.art && ex=(--ro-bind $DX/$KEY $BI)
if [ "$role" = dexopt ]; then   # DEX: the dex2oat of this APK, its files as descriptors 10...
  # ARGS after these: the splits before it, "--", the shared libraries' part of the class loader context and their jars
  pkg=$1 f=$2 filter=$3 mode=$4 n=$5 d=$WEGC_REG/$1 ctx= cfd= FDS=(10 11 12) cp=(); shift 5
  while [ "$1" != -- ]; do ctx+=${ctx:+:}$1.apk cp+=("$d/$1.apk"); shift; done
  ctx="PCL[$ctx]$2"; shift 2
  if [ -z "$IN" ]; then exec 10< $d/$f.apk 11<> $d/oat/$ISA/.tmp-$f.odex 12<> $d/oat/$ISA/.tmp-$f.vdex; fi
  for c in "${cp[@]}" "$@"; do i=$((10 + ${#FDS[@]})); [ -n "$IN" ] || eval "exec $i< $(printf %q "$c")"; FDS+=($i) cfd+=:$i; done
  DEX=($A/bin/dex2oat64 "${D2O[@]}" -j$n --boot-image=$BI/boot.art --zip-fd=10 --zip-location=/data/app/$pkg/$f.apk
    --oat-fd=11 --oat-location=/data/app/$pkg/oat/$ISA/$f.odex --output-vdex-fd=12 --class-loader-context="$ctx" --classpath-dir=/data/app/$pkg
    ${cfd:+--class-loader-context-fds=${cfd#:}} --compiler-filter=$filter)
elif [ "$role" = bootimage ]; then mode=$2 n=$3 d=()
  for j in ${BCP//:/ } ${FW//:/ }; do d+=(--dex-file=$j --dex-location=$j); done
  # then the system font map (probe.FontMap): without it apps load the fonts themselves
  GCP= GLD= NBO=() IMG=-Ximage:$BI/boot.art args=(fonts $BI/fontmap); vm
  DEX=($A/bin/dex2oat64 "${D2O[@]}" -j$n "${d[@]}" "${BOOT[@]}" --then $A/bin/dex2oat64 "${D2O[@]}" -j$n "${SERV[@]}"
    --try /usr/bin/env LD_LIBRARY_PATH=$A/lib64:$B "${VM[@]}")
fi
DENV=(ANDROID_ROOT=/system ANDROID_DATA=/run ANDROID_ART_ROOT=$A ANDROID_I18N_ROOT=$A/com.android.i18n ANDROID_TZDATA_ROOT=$A/com.android.tzdata LD_LIBRARY_PATH=$A/lib64 PATH=/usr/bin)
[ -n "$FP" ] && . $B/box-flatpak.sh   # Flatpak: ends in exec
case $role in
  broker) CP=/system/framework/services.jar:; mkdir -p $WEGC_SYS/data/app $WEGC_SYS/resource-cache $R/sock $R/shell $WEGC_APPS $WEGC_LOG $STORE $DX
    # the registry rw: the PackageInstaller (probe.Installs) installs and removes packages there
    ex+=(--bind $R $R --bind $WEGC_SYS $WEGC_SYS --bind $WEGC_APPS $WEGC_APPS --bind $WEGC_LOG $WEGC_LOG --bind $STORE $STORE --bind $DX $DX --setenv WEGC_DEXOPT $DX --setenv WEGC_DEXKEY $KEY --setenv WEGC_ISA $ISA --setenv WEGC_NET $R/net --bind $WEGC_REG $WEGC_REG --bind $WEGC_SYS /data --bind $WEGC_REG /data/app --symlink $STORE /storage/emulated/0)
    # the shared storage with the desktop's folders (above); the apps' sandboxes are made in here: the folders too
    link_xdg; ex+=(--setenv WEGC_PATHS "$WEGC_PATHS"); for x in "${SM_RW[@]}"; do ex+=(--bind "$x" "$x"); done; for x in "${SM_RO[@]}"; do ex+=(--ro-bind "$x" "$x"); done
    # desktop entries of installed apps (probe.DesktopEntries): only the desktop data dir the launcher names
    [ "${WEGC_DESKTOP_DATA#/}" != "$WEGC_DESKTOP_DATA" ] && mkdir -p $WEGC_DESKTOP_DATA/applications $WEGC_DESKTOP_DATA/icons/hicolor && ex+=(--bind $WEGC_DESKTOP_DATA/applications $WEGC_DESKTOP_DATA/applications --bind $WEGC_DESKTOP_DATA/icons/hicolor $WEGC_DESKTOP_DATA/icons/hicolor)
    # the desktop's autostart directory (probe.Autostart), likewise
    [ -d "$WEGC_AUTOSTART" ] && ex+=(--bind $WEGC_AUTOSTART $WEGC_AUTOSTART)
    ln -sfn $BI $WEGC_SYS/dalvik-cache   # services.jar's code
    ex+=(--ro-bind $S/apex/com.android.tethering /apex/com.android.tethering)   # the apps of the APEX (probe.Pm: NsdService's resources)
    args=(broker /data/app $R/sock)
    ex+=(--setenv LD_PRELOAD $B/libwegcprio.so)   # thread priority of its own threads (jni/prio.c)
    [ ${#gui[@]} -gt 0 ] && gui+=(--bind $XDG_RUNTIME_DIR $XDG_RUNTIME_DIR)   # the broker passes the socket on to apps
    # the system bus (NetworkManager: ConnectivityService), only for the broker; WEGC_SYSTEM_BUS overrides it (tests)
    sb=${WEGC_SYSTEM_BUS:-unix:path=/run/dbus/system_bus_socket}; sp=${sb#unix:path=}; sp=${sp%%,*}
    [ -S "$sp" ] && ex+=(--bind $sp /run/wegc/system_bus_socket --setenv DBUS_SYSTEM_BUS_ADDRESS unix:path=/run/wegc/system_bus_socket)
    # /sys: the kernel's IIO devices (probe.Sensors), batteries and lights of input devices (EventHub; lights only where the
    # desktop user may write them); WEGC_SYSFS (tests): a directory in its place (the apps' /sys, the GPU, stays the real one)
    if [ -n "$WEGC_SYSFS" ]; then gui+=(--bind $WEGC_SYSFS /sys --ro-bind /sys /run/wegc/sys --setenv WEGC_REALSYS /run/wegc/sys); else gui+=(--bind /sys /sys); fi
    # what box.sh zygote binds into apps has to exist in here too (apps are started from inside this sandbox)
    [ "$WEGC_HWUI_RENDERER" != skiagl ] && ex+=(--dev-bind-try /dev/dri /dev/dri)   # the WebView provider's GPU thread (zygote)
    rc=$(readlink -f /etc/resolv.conf); [ "${rc#/run/}" != "$rc" ] && ex+=(--ro-bind $(dirname $rc) $(dirname $rc))
    [ -n "$WEGC_PULSE" ] && ex+=(--bind $WEGC_PULSE $WEGC_PULSE)
    # camera: the desktop's PipeWire socket, only for the broker (CameraService) and only when the launcher names it
    # (WEGC_PIPEWIRE); apps get a connection restricted to the camera node from the broker (probe.Camera), not this socket
    [ -n "$WEGC_PIPEWIRE" ] && ex+=(--bind $WEGC_PIPEWIRE /run/wegc/pipewire-0 --setenv PIPEWIRE_REMOTE /run/wegc/pipewire-0)
    # input devices (EventHub, InputManagerService): only for the broker, only the directory the launcher names
    # (WEGC_INPUT: /dev/input, or a test directory), never guessed; WEGC_INPUT_NODES (tests): evdev nodes the test made
    # (uinput) at /run/wegc/evdev/NAME, the targets of the symlinks in its WEGC_INPUT directory
    [ -n "$WEGC_INPUT" ] && ex+=(--dev-bind $WEGC_INPUT /dev/input)
    for n in $WEGC_INPUT_NODES; do ex+=(--dev-bind $n /run/wegc/evdev/${n##*/}); done
    # MIDI (probe.AlsaMidi): the ALSA sequencer, only for the broker, only when the launcher names it (WEGC_MIDI)
    [ -n "$WEGC_MIDI" ] && ex+=(--dev-bind $WEGC_MIDI /dev/snd/seq)
    # test networks (probe.TestNetworks): the TUN/TAP device node, only in the CTS setup that made persistent devices for
    # the broker in a network namespace of its own (WEGC_TEST_TAPS, tests/cts/cts.sh); attaching to them needs no capability
    [ -n "$WEGC_TEST_TAPS" ] && ex+=(--dev-bind /dev/net/tun /dev/net/tun)
    # the session bus (desktop notifications), only for the broker; a socket path outside XDG_RUNTIME_DIR is bound too
    b=${DBUS_SESSION_BUS_ADDRESS#unix:path=}; b=${b%%,*}
    [ "$b" != "$DBUS_SESSION_BUS_ADDRESS" ] && [ -S "$b" ] && ex+=(--bind $b $b)
    GCP=;;
  am) gui=(); GCP=; mkdir -p $R/shell $STORE; storage_view full
    ex+=(--unshare-user --uid 2000 --gid 2000 --unshare-ipc --bind $R/shell /data --symlink /data/broker.sock /run/wegc/broker.sock
        "${SV[@]}")   # the socket may come later (D.await); the shared storage, as the shell has it on Android
    args=(am "$@");;
  zygote) pkg=$1 uid=$2; d=$WEGC_APPS/$pkg; mkdir -p $d/root/app/$pkg $d/root/user/0/$pkg $d/root/user_de/0/$pkg $d/ce $d/de; storage_view ${WEGC_STORAGE:-own} $pkg
    ex+=(--unshare-user --uid $uid --gid $uid --unshare-ipc --bind $d/root /data --ro-bind $WEGC_REG/$pkg /data/app/$pkg
        --bind $d/ce /data/user/0/$pkg --bind $d/de /data/user_de/0/$pkg --symlink /proc/self/fd/5 /run/wegc/broker.sock
        "${SV[@]}" --chdir /)   # the shared storage: all of it or the own directories (above); the working directory / as on Android
    # apps that see every package (the broker sets WEGC_ALL_APKS for QUERY_ALL_PACKAGES): all installed APKs read-only
    [ -n "$WEGC_ALL_APKS" ] && ex+=(--ro-bind $WEGC_REG /data/app)
    # native libraries the broker extracted at install (Pm.installNativeLibraries)
    [ -d $WEGC_SYS/app-lib/$pkg ] && ex+=(--ro-bind $WEGC_SYS/app-lib/$pkg /data/app-lib/$pkg)
    # idmaps of the static resource overlays (Pm.staticOverlays) and the fabricated ones (DesktopAccent: written after an app
    # may have started, so the directory is always there), as /data/resource-cache on Android
    [ -d $WEGC_SYS/resource-cache ] && ex+=(--ro-bind $WEGC_SYS/resource-cache /data/resource-cache)
    # the AOSP system apps' APKs (file picker, storage provider, permission dialogs) are readable by every app, as
    # system APKs on Android (DocumentsUI loads a provider's label and icon from its APK)
    for s in com.android.documentsui com.android.externalstorage com.android.permissioncontroller com.android.providers.media.module com.android.providers.downloads io.github.jimbambuli.apkstarter.desktop; do
      [ -d $WEGC_REG/$s ] && [ $pkg != $s ] && ex+=(--ro-bind $WEGC_REG/$s /data/app/$s)
    done
    # the WebView provider's APK and libraries are readable by every app, as system APKs on Android
    if [ -d $WEGC_REG/$WV ] && [ $pkg != $WV ]; then
      ex+=(--ro-bind $WEGC_REG/$WV /data/app/$WV)
      [ -d $WEGC_SYS/app-lib/$WV ] && ex+=(--ro-bind $WEGC_SYS/app-lib/$WV /data/app-lib/$WV)
      # Chromium's GPU thread in the app process needs EGL/GLES (Mesa) also in software draw mode
      [ "$WEGC_HWUI_RENDERER" != skiagl ] && ex+=(--dev-bind /dev/dri /dev/dri --ro-bind ${WEGC_REALSYS:-/sys} /sys)
    fi
    args=(zygote $pkg $uid); NBO+=(-Xzygote)
    # getuid() of isolated processes (wegc_set_uid; the app's own uid is the one of the user namespace)
    ex+=(--setenv WEGC_UID $uid --setenv LD_PRELOAD $B/libwegcuid.so)
    [ "$WEGC_APP_NET" = 1 ] || [ "$WEGC_JDWP" = "$pkg" ] || ex+=(--unshare-net)
    # the host's networks for the netd client (libwegc_netd: a socket or process on one network), as the broker lists them
    [ "$WEGC_APP_NET" = 1 ] && mkdir -p $R/net && ex+=(--ro-bind $R/net /run/wegc/net --setenv WEGC_NET /run/wegc/net)
    ex+=(--unsetenv PIPEWIRE_REMOTE)
    # own pid namespace; a /dev without devpts (an app has no terminals)
    DEV=(--tmpfs /dev --tmpfs /dev/shm); for n in null zero full random urandom tty; do DEV+=(--dev-bind /dev/$n /dev/$n); done
    ex+=(--unshare-pid)
    # fd 5, fd 6; the app dies with the broker and has none of its capabilities
    PD=($B/spawn $R/sock/$uid.sock $R/zyg/$uid/cmd.sock)
    # name resolution as for any desktop program: /etc/resolv.conf often points into /run (systemd-resolved; that
    # directory also holds its varlink socket for nss-resolve)
    rc=$(readlink -f /etc/resolv.conf); [ "${rc#/run/}" != "$rc" ] && ex+=(--ro-bind $(dirname $rc) $(dirname $rc))
    # CA certificates of the AOSP tree where conscrypt and the network security config look first (updatable apex dir)
    ex+=(--ro-bind $B/cacerts /apex/com.android.conscrypt/cacerts)
    # sound: the app's own socket to the desktop's PulseAudio-protocol server (PipeWire: pipewire-pulse), kept by the broker
    # (probe.Pulse: RECORD_AUDIO, no server administration); only when the launcher names a server (WEGC_PULSE), never guessed
    [ -n "$WEGC_APP_PULSE" ] && ex+=(--bind $WEGC_APP_PULSE /run/wegc/pulse --setenv PULSE_SERVER unix:/run/wegc/pulse/native
      --setenv SDL_AUDIODRIVER pulseaudio --setenv SDL_AUDIO_DRIVER pulseaudio)   # OpenSL ES (SDL), SDL of apps: no PipeWire socket here
    ex+=(--unsetenv WEGC_PULSE)
    # only the compositor socket of the desktop
    [ ${#gui[@]} -gt 0 ] && gui+=(--bind $XDG_RUNTIME_DIR/$WAYLAND_DISPLAY /run/wegc/xdg/$WAYLAND_DISPLAY --setenv XDG_RUNTIME_DIR /run/wegc/xdg);;
  bootimage|dexopt)
    if [ $role = bootimage ]; then ex=(--bind $1 $BI --ro-bind $B $B); else ex=(--ro-bind $DX/$KEY $BI); fi
    for n in null zero random urandom; do DEV+=(--dev-bind /dev/$n /dev/$n); done
    exec $B/spawn - - bwrap --die-with-parent --unshare-all --new-session --cap-drop ALL --uid 65534 --gid 65534 --ro-bind /usr /usr --symlink usr/lib64 /lib64 \
      --symlink usr/lib /lib --symlink usr/bin /bin --proc /proc --tmpfs /dev "${DEV[@]:2}" --ro-bind $WEGC_A $A --ro-bind $S /system \
      --ro-bind $B/dexrun /run/wegc/dexrun "${ex[@]}" --remount-ro /dev --remount-ro / \
      /usr/bin/env -i "${DENV[@]}" /run/wegc/dexrun $mode "${DEX[@]}";;
  *) echo "box.sh: role?"; exit 2;;
esac
vm; exec "${PD[@]}" bwrap --die-with-parent --ro-bind /usr /usr --symlink usr/lib64 /lib64 --symlink usr/lib /lib --symlink usr/bin /bin \
  --ro-bind /etc /etc --proc /proc "${DEV[@]}" --tmpfs /tmp --ro-bind $WEGC_A $A --symlink /system /apex/system --setenv WEGC_A $A --setenv ART_APEX_DATA $BI --ro-bind $B $B --ro-bind $S $S --ro-bind $S /system --symlink /system/vendor /vendor \
  "${wv[@]}" "${ex[@]}" "${gui[@]}" "${NB[@]}" --setenv ANDROID_ROOT /system --setenv ANDROID_DATA /data --setenv LD_LIBRARY_PATH $GLD$BLD$A/lib64:$B \
  --setenv ANDROID_I18N_ROOT $A/com.android.i18n --setenv ANDROID_TZDATA_ROOT $A/com.android.tzdata --setenv ANDROID_ART_ROOT $A "${VM[@]}"
