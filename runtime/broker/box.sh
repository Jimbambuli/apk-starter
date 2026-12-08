#!/bin/bash
# One sandbox (bwrap) running host ART + unchanged framework.jar with broker.dex. Started by smoke.sh (broker, am) and
# by the broker itself (zygote: one per app, all processes of the app are forked from it).
#   box.sh broker            registry (rw: installs) at /data/app, shared storage AHL_STORE at /storage/emulated/0, sockets into AHL_RUN/sock, app data in AHL_APPS, logs in AHL_LOG (layout.sh)
#   box.sh am PACKAGE LOOPS  shell client, uid 2000, only the shell socket
#   box.sh zygote PACKAGE UID   the sandbox of an app, for all its processes, and in it the app's zygote (ahl.Zygote, ART -Xzygote):
#                            own user namespace (uid/gid UID, no capabilities), own ipc and pid namespaces, own net namespace
#                            unless the app holds INTERNET (AHL_APP_NET=1 from the broker), its broker socket (fd 5), the
#                            zygote's control connection (fd 6; jni/spawn.c), its APK dir ro at /data/app/PACKAGE, its data dirs
#                            at /data/user/0/PACKAGE and /data/user_de/0/PACKAGE, WAYLAND_DISPLAY: the directory of the app's
#                            compositor proxies. Isolated processes (android:isolatedProcess, e.g. Chromium's renderers) are
#                            confined further inside it (jni/seal.h)
#   box.sh bootimage DIR mode N   the broker's dex2oat for the boot class path and services.jar (ahl.Dexopt), and the font map: writes DIR, sees nothing else of the user
#   box.sh hal SOCK UID PROGRAM ARG...   a native process of the Android world (ahl.Hals), see below; box.sh properties: their property area
#   box.sh appzygote PACKAGE UID SOCK   an app's sandbox with AOSP's zygote (device-ART path, ahl.SystemZygote), see below
#   box.sh dexopt PACKAGE FILE FILTER mode N [FILE...]   the broker's dex2oat for one APK (FILE.apk; those before it in the
#                            class loader after N): reads the APKs and writes the .tmp- files through descriptors, has no
#                            network and no writable path (the APK is untrusted input of a C++ parser)
#                            mode: idle|now (dexrun.c), N threads; standard input is the broker's pipe
# env: AHL_A (art), AHL_S (system), AHL_B (broker component), AHL_RUN, AHL_REG (registry dir), AHL_PULSE (sound server), AHL_PIPEWIRE (camera), AHL_SYSFS (tests)
#   with a desktop (WAYLAND_DISPLAY, XDG_RUNTIME_DIR): AHL_J (java component: ahl.dex), AHL_N (native component:
#   libwlwin); apps then get the window layer and only the Wayland socket; AHL_HWUI_RENDERER=skiagl adds /dev/dri, /sys;
#   AHL_OUT (optional): test-hook directory of the app (rw)
#   AHL_WV (webview component; optional)
#   AHL_BIO (bionic_translation), AHL_DGT (Digitalis) and AHL_N: app native libraries (bionic, x86_64 or arm64) through
#   ART's native bridge (native/nbshim.c); Digitalis at its fixed paths /system/lib64, /system/bin, /system/etc/ld.config.arm64.txt
# Inside a Flatpak (/.flatpak-info) the same roles run without bwrap: box-flatpak.sh (sourced below) puts each app into a
#   portal sub-sandbox; the tree is at /app/ahl, the data in the app's data dir by default
set -e; [ -n "$AHL_BOX_TRACE" ] && set -x   # AHL_BOX_TRACE=1: every role traced into its log (debugging)
role=$1; shift; IN= FP= ARGS=("$@") FDS=()
if [ -f /.flatpak-info ]; then FP=1 W=/app/ahl
  export AHL_A=${AHL_A:-$W/art} AHL_S=${AHL_S:-$W/system} AHL_B=${AHL_B:-$W/broker} AHL_J=${AHL_J:-$W/java}
  export AHL_N=${AHL_N:-$W/own} AHL_HOME=${AHL_HOME:-$XDG_DATA_HOME/ahl}
  [ -d $W/bionic ] && export AHL_BIO=${AHL_BIO:-$W/bionic}; [ -d $W/digitalis ] && export AHL_DGT=${AHL_DGT:-$W/digitalis}
  [ -n "$AHL_WL" ] && export WAYLAND_DISPLAY=$AHL_WL   # an app's proxies; Flatpak takes the variable from a sandbox without its Wayland socket
  # the sound socket of --socket=pulseaudio (the user's Flatpak permission)
  if [ -z "$AHL_PULSE" ]; then p=${PULSE_SERVER#unix:}; [ -S "$p" ] || p=$XDG_RUNTIME_DIR/pulse/native; [ -S "$p" ] && export AHL_PULSE=$p; fi
  case $role in am-in|zygote-in|bootimage-in|dexopt-in|hal-in|properties-in|appzygote-in) role=${role%-in}; IN=1;; esac   # the same roles inside their sub-sandbox
fi
# Vulkan with the texture formats of Android's levels (CTS VulkanFeaturesTest: ETC2 for vulkan.level 0, ASTC LDR for 1):
# Mesa's own emulation where the GPU has none (driconf vk_require_etc2/_astc; other drivers ignore them), for the broker's
# features (HostHardware) and the apps alike
export vk_require_etc2=${vk_require_etc2:-true} vk_require_astc=${vk_require_astc:-true}
# ART at one path in every role and installation (a boot image, and the code compiled against it, hold the boot class path's
# locations; ANDROID_ART_ROOT decides the hidden API domain)
. $AHL_B/layout.sh; ahl_layout ${AHL_RUN:+${AHL_RUN%/*}} $AHL_RUN; [ -n "$AHL_RUN" ] || ahl_layout $AHL_HOME   # the data directory (layout.sh)
A=/apex/com.android.art S=$AHL_S B=$AHL_B R=$AHL_RUN
# The Android world's native processes (ahl.Hals): unchanged programs of the x86_64 device build (bionic), each in a sandbox
# of its own with the device's layout: /system and /vendor of S/device, the property area at /dev/__properties__, the
# broker's service manager socket for the process at /dev/socket/rpc_servicemanager; no network, nothing of the user.
# On the device-ART path (AHL_DEVICE_ART, broker/device-world.sh) the device world (AHL_TREE/device) with its /apex, its
# linker configuration, its property area and its log daemon; there the property area exists already (no role properties).
#   box.sh properties                     the property area into R/properties (ahl_property_area: its lines on stdin)
#   box.sh hal SOCK UID PROGRAM ARG...    PROGRAM as uid UID (in a Flatpak: the user's) with the broker socket SOCK
if [ "$role" = properties ] || [ "$role" = hal ]; then
  DV=$S/device P=$R/properties DW=
  [ -n "$AHL_DEVICE_ART" ] && DV=$(readlink -f $AHL_TREE/device) P=$R/device/props DW=$R/device
  if [ $role = properties ]; then mkdir -p $P; sock=-; set -- /system/bin/ahl_property_area; else sock=$1 uid=$2; shift 2; fi
  # A glibc program of the device world's host/ part (/host/...: the audio HAL on PipeWire, AHL draft 7.1 §7): a process of
  # the desktop's side as the bridges are, in this (the main) sandbox (§18), with the runtime's /usr and the world's host
  # libraries (its RUNPATH), AHL's own libraries for what it loads (libahl_pipewire), the desktop's PipeWire only where the
  # launcher names it (AHL_PIPEWIRE, never guessed), thread priorities through rtkit or the Realtime portal (libahlprio.so,
  # jni/prio.c); none of the device world's environment and no bionic preload. Its identity is the socket's (UID).
  if [ $role = hal ] && [ -n "$DW" ] && [ "${1#/host/}" != "$1" ]; then
    he=(PATH=/usr/bin LD_PRELOAD=$B/libahlprio.so LD_LIBRARY_PATH=$AHL_N/lib)
    [ -n "$AHL_PIPEWIRE" ] && he+=(PIPEWIRE_REMOTE=$AHL_PIPEWIRE)
    for v in DBUS_SYSTEM_BUS_ADDRESS DBUS_SESSION_BUS_ADDRESS; do [ -n "${!v}" ] && he+=("$v=${!v}"); done
    p=$DV$1; shift
    exec $B/spawn $sock - env -i "${he[@]}" $p "$@"
  fi
  # the GPU (render-server.sh): a native service of init's group graphics (AHL_HAL_GPU from ahl.Hals: SurfaceFlinger, the
  # composer, the allocator) gets a render server of its own instead of /dev/dri; natively it ends with this process, which
  # becomes the service's bwrap
  VS=; if [ $role = hal ] && [ -n "$DW" ] && [ -n "$AHL_HAL_GPU" ] && [ -z "$IN" ]; then
    . $B/render-server.sh; VS=$DW/venus/$(basename $sock .sock); render_server $VS || exit 1; export AHL_VENUS_SOCK=$VS/vtest
  fi
  # a native service's directory under /data that init.rc makes for it and that its command line names (keystore2's
  # /data/misc/keystore): its own, kept in the world's /data
  hd=(); [ $role = hal ] && [ -n "$DW" ] && for a in "$@"; do [ "${a#/data/}" != "$a" ] && mkdir -p $AHL_SYS${a#/data} && hd+=($a); done
  # a service init lets reach all of /data (capabilities DAC_OVERRIDE: artd, AHL_HAL_ALL_DATA from ahl.Hals): the world's /data
  # and the registry its /data/app points to
  ad=(); [ $role = hal ] && [ -n "$DW" ] && [ -n "$AHL_HAL_ALL_DATA" ] && ad=($(readlink -f $AHL_SYS) $(readlink -f $AHL_REG))
  # init's sockets of a service (rc "socket NAME", AHL_HAL_SOCKETS from ahl.Hals: netd.rc's dnsproxyd for ahl_resolv): it makes
  # them itself at /dev/socket/NAME (android_get_control_socket compares that path), so its /dev/socket is a directory of
  # the world's (DW/socket/init-SERVICE), and the world's /dev/socket/NAME points there; a service of init's group inet
  # (AHL_HAL_NET) has the network
  sd=; if [ $role = hal ] && [ -n "$DW" ] && [ -n "$AHL_HAL_SOCKETS" ]; then sv=$(basename $sock .sock); sd=$DW/socket/init-${sv#hal-}
    [ -z "$IN" ] && { mkdir -p $sd; for n in $AHL_HAL_SOCKETS; do ln -sfn ${sd##*/}/$n $DW/socket/$n; done; }; fi
  hn=(); [ $role = hal ] && [ -n "$AHL_HAL_NET" ] && hn=(--share-net)
  # init's environment of its services (device-world.sh: init.environ.rc's exports and derive_classpath's, init.rc load_exports):
  # artd and the dex2oat it runs read BOOTCLASSPATH and DEX2OATBOOTCLASSPATH from it
  ie=(); [ $role = hal ] && [ -n "$DW" ] && mapfile -t ie < $DW/environ
  # thread priorities without rights as in the broker (jni/prio_device.c, AHL draft 7.2 §5); with "capabilities CHOWN" (ahl.Hals)
  # also a change of owner the sandbox cannot represent succeeds without effect (jni/owner_device.c). System programs only: a
  # vendor process' linker namespace does not reach /system/lib64
  [ $role = hal ] && [ -n "$DW" ] && [ "${1#/vendor/}" = "$1" ] && ie+=(LD_PRELOAD=/system/lib64/libahl_d_prio.so${AHL_HAL_CHOWN:+:/system/lib64/libahl_d_owner.so})
  # the composer (AHL_HAL_DISPLAY from ahl.Hals): its display is the desktop (AHL draft 7.2 §8), the Wayland socket the broker
  # has (absent: no windows, as a display that is not connected), and the broker's sockets for the seat's input and the
  # desktop's actions on tasks (/dev/socket/desktop, device-world.sh)
  wl=; if [ $role = hal ] && [ -n "$DW" ] && [ -n "$AHL_HAL_DISPLAY" ]; then
    wl=$WAYLAND_DISPLAY; [ -n "$wl" ] && [ "${wl#/}" = "$wl" ] && wl=$XDG_RUNTIME_DIR/$wl
    if [ -S "$wl" ]; then [ -z "$FP" ] && ie+=(WAYLAND_DISPLAY=/run/ahl/wayland) || ie+=(WAYLAND_DISPLAY=$wl); else wl=; fi
  fi
  if [ -z "$FP" ]; then
    hb=(--ro-bind $DV/system /system --ro-bind $DV/vendor /vendor --proc /proc --dev /dev); [ -n "$sd" ] && hb+=(--bind $sd /dev/socket)
    for a in "${hd[@]}"; do hb+=(--bind $AHL_SYS${a#/data} $a); done
    [ -n "${ad[*]}" ] && hb+=(--bind ${ad[0]} /data --bind ${ad[1]} ${ad[1]})
    # /dev/hwbinder as on a device without HIDL services (hwservicemanager.disabled): libhidl only checks it is there and
    # then answers with no HIDL instances (ServiceManagement.cpp defaultServiceManager1_2: without it a null manager,
    # keystore2's get_hidl_instances dereferences it); nothing opens it
    [ -n "$DW" ] && hb+=(--ro-bind $DV/apex /apex --ro-bind $DW/linkerconfig /linkerconfig --bind-try $DW/socket/logdw /dev/socket/logdw --dev-bind /dev/null /dev/hwbinder)
    if [ $role = properties ]; then hb+=(--bind $P /dev/__properties__)
    else hb+=(--ro-bind $P /dev/__properties__ --bind $sock /dev/socket/rpc_servicemanager --dev-bind-try /dev/udmabuf /dev/udmabuf --unshare-user --uid $uid --gid $uid); fi
    [ -n "$VS" ] && hb+=(--bind $VS/vtest /dev/socket/venus)
    [ $role = hal ] && [ -n "$DW" ] && [ -n "$AHL_HAL_DISPLAY" ] && hb+=(--bind $DW/socket/desktop /dev/socket/desktop)
    [ -n "$wl" ] && hb+=(--bind $wl /run/ahl/wayland)
    he=(); for v in "${ie[@]}"; do he+=(--setenv "${v%%=*}" "${v#*=}"); done   # after --clearenv (bwrap applies them in order)
    exec bwrap --die-with-parent --new-session --unshare-all "${hn[@]}" --cap-drop ALL "${hb[@]}" --clearenv --setenv PATH /system/bin:/vendor/bin "${he[@]}" "$@"
  elif [ -z "$IN" ]; then   # a portal sub-sandbox (box-flatpak.sh), in which this role runs again
    fs=(--sandbox --watch-bus --forward-fd=200); [ -n "${hn[*]}" ] || fs+=(--no-network); [ -n "$sd" ] && fs+=(--sandbox-expose-path=$sd)
    if [ $role = properties ]; then fs+=(--sandbox-expose-path=$P); else fs+=(--sandbox-expose-path-ro=$P --forward-fd=5); fi
    # /dev/udmabuf (natively bound into each service): a portal sub-sandbox has no device but /dev/dri's with share-gpu, so
    # its descriptor, opened here (--device=dri gives the main sandbox the device), at /dev/udmabuf there (minigbm's buffers)
    [ $role = hal ] && [ -c /dev/udmabuf ] && exec 7<>/dev/udmabuf && fs+=(--forward-fd=7)
    [ -n "$DW" ] && fs+=(--sandbox-expose-path-ro=$DW/linkerconfig --sandbox-expose-path-ro=$DW/environ)
    # logd's socket: a hard link in a directory of its own (the world's /dev/socket has the init sockets of every service)
    [ -n "$DW" ] && [ -S $DW/socket/logdw ] && mkdir -p $DW/logdw && { [ -S $DW/logdw/logdw ] || ln -L $DW/socket/logdw $DW/logdw/logdw; } && fs+=(--sandbox-expose-path=$DW/logdw)
    [ -n "$VS" ] && fs+=(--sandbox-expose-path=$VS)
    [ -n "$AHL_HAL_DISPLAY" ] && [ -n "$DW" ] && fs+=(--sandbox-expose-path=$DW/socket/desktop)
    [ -n "$wl" ] && fs+=(--sandbox-flag=share-display "--env=WAYLAND_DISPLAY=$wl")
    for a in "${hd[@]}"; do fs+=(--sandbox-expose-path=$AHL_SYS${a#/data}); done
    for a in "${ad[@]}"; do fs+=(--sandbox-expose-path=$a); done
    for v in $(compgen -e | grep '^AHL_'); do fs+=("--env=$v=${!v}"); done
    exec $B/spawn $sock - --retry flatpak-spawn "${fs[@]}" /bin/bash $B/box.sh $role-in "${ARGS[@]}"
  fi
  echo >&200   # it began (spawn --retry); the device's paths as symlinks in the sub-sandbox's own root and /dev
  ulimit -Sn $(h=$(ulimit -Hn); [ "$h" = unlimited ] || [ $h -gt 32768 ] && echo 32768 || echo $h)   # init.rc's, as device-world.sh (the portal's limits, not the broker's)
  ln -sfn $DV/system /system; ln -sfn $DV/vendor /vendor; ln -sfn $P /dev/__properties__
  [ -n "$DW" ] && ln -sfn $DV/apex /apex && ln -sfn $DW/linkerconfig /linkerconfig
  for a in "${hd[@]}"; do mkdir -p ${a%/*} && ln -sfn $AHL_SYS${a#/data} $a; done
  [ -n "${ad[*]}" ] && ln -sfn ${ad[0]} /data
  [ $role = properties ] && exec 200>&- && exec env -i PATH=/system/bin:/vendor/bin "$@"
  # the HAL dies with the broker, as natively (--die-with-parent): fd 200 ends once the broker's spawn is gone; this
  # shell then ends the HAL (and, if the HAL ended first, the read). The shell's end alone does not: the sandbox's init
  # (bwrap) stays while any process of it is left. The portal's --watch-bus does not do it either: it misses a spawn whose
  # bus ends first, a sub-sandbox outlives the portal, and where it acts it kills only this shell: spawn's parent-death
  # signal takes the HAL along then.
  [ -n "$sd" ] && ln -sfn $sd /dev/socket   # its sockets (above)
  mkdir -p /dev/socket && ln -sfn /proc/self/fd/5 /dev/socket/rpc_servicemanager
  [ -n "$DW" ] && ln -sfn /dev/null /dev/hwbinder && { [ -S $DW/logdw/logdw ] && ln -sfn $DW/logdw/logdw /dev/socket/logdw; }   # as above (no HIDL services); logd
  [ -e /proc/self/fd/7 ] && ln -sfn /proc/self/fd/7 /dev/udmabuf   # its descriptor (above)
  [ -n "$AHL_VENUS_SOCK" ] && ln -sfn $AHL_VENUS_SOCK /dev/socket/venus   # its render server (above)
  [ -n "$AHL_HAL_DISPLAY" ] && [ -n "$DW" ] && ln -sfn $DW/socket/desktop /dev/socket/desktop   # the composer's (above)
  # Every process of the sub-sandbox ends with this shell (kill -1 in its own pid namespace), also when the portal's
  # --watch-bus signals the shell alone (FLAT2)
  trap 'kill -KILL -1 2> /dev/null' EXIT INT TERM HUP
  $B/spawn - - env -i PATH=/system/bin:/vendor/bin "${ie[@]}" "$@" 200>&- &
  read -r -u 200 &
  wait -n; exit
fi
# box.sh appzygote PACKAGE UID SOCK   on the device-ART path (ahl.SystemZygote): the app's sandbox with AOSP's zygote in
# the device ART (app_process64 -Xzygote, AHL draft 7.2 §3, §4), unchanged; every process of the app is forked from it on
# ActivityManagerService's requests, which ahl.SystemZygote hands on to /dev/socket/zygote of this sandbox. The device's
# layout as for a native service (/system, /vendor, /apex, the linker configuration, the property area read only, logd),
# the app's broker socket SOCK as its service manager, its data at /data (code as the PackageManagerService installed it:
# AHL_APP_CODE), the world's app partition /product (the WebView provider, the starter app: device-world.sh), its own render server at /dev/socket/venus
# (graphics: Venus, §11), only the app's uid mapped, no capabilities. The broker sockets of the app's isolated processes,
# one per isolated uid, at /dev/socket/isolated/UID (ahl.SystemZygote: SOCK without .sock, .iso). libahl_d_appzygote: what
# the sandbox refuses of the zygote's specialization, init's sockets, and an isolated process' confinement.
# The network only for an app of init's group inet (INTERNET, AHL_APP_NET=1 from ahl.SystemZygote), as on a device: the
# machine's network and the resolver of bionic's processes, DnsResolver's /dev/socket/dnsproxyd (ahl_resolv; netd.rc
# makes it for group inet only).
# Inside a Flatpak (AHL draft 7.2 §18) the sandbox is a portal sub-sandbox (flatpak-spawn --sandbox --expose-pids: its pid
# namespace inside the broker's), in which this role runs again (appzygote-in): the device's paths are symlinks in its own root
# and /dev, /data is the app's root directory with its data and code as symlinks in it. Its /dev/socket is the directory
# SOCK.dev (without .sock), exposed alone: hard links of the app's broker socket, logd's, its render server's and
# dnsproxyd (group inet), the isolated processes' directory as a symlink; the zygote makes its sockets there, where the broker
# connects (ahl.SystemZygote). The portal maps no uid: libahl_d_appzygote reports the app's (AHL_UID) and the device paths of
# descriptors in the world (AHL_WORLD) for the zygote's descriptor check.
if [ "$role" = appzygote ]; then
  pkg=$1 uid=$2 sock=$3; DV=$(readlink -f $AHL_TREE/device) DW=$R/device; d=$AHL_APPS/$pkg; S=${sock%.sock}.dev
  ENV=(); while read -r k n v; do [ "$k" = export ] && ENV+=("$n=$v"); done < $DV/init.environ.rc
  while read -r k n v; do [ "$k" = export ] && ENV+=("$n=$v"); done < $DW/classpath.env
  SDKV=(); [ -n "$AHL_SDK" ] && SDKV=(AHL_SDK=$AHL_SDK AHL_RELEASE=$AHL_RELEASE)   # the Android version the app sees (ahl.SystemZygote)
  if [ -n "$IN" ]; then   # the portal sub-sandbox (below): its paths, then the zygote as natively
    echo >&200   # it began (spawn --retry)
    ulimit -Sn $(h=$(ulimit -Hn); [ "$h" = unlimited ] || [ $h -gt 32768 ] && echo 32768 || echo $h)   # init.rc's, as device-world.sh (the portal's limits, not the broker's)
    ln -sfn $DV/system /system; ln -sfn $DV/vendor /vendor; ln -sfn $DW/product /product; ln -sfn $DV/apex /apex
    ln -sfn $DW/linkerconfig /linkerconfig; ln -sfn $DW/props /dev/__properties__; ln -sfn /dev/null /dev/hwbinder
    ln -sfn $S /dev/socket; ln -sfn $d/root /data; cd /
    for f in /proc/$$/fd/*; do n=${f##*/}; [ $n -gt 2 ] && [ $n != 200 ] && [ $n != 255 ] && [ -e $f ] && exec {n}>&-; done   # nothing inherited reaches the zygote
    $B/spawn - - env -i PATH=/system/bin:/vendor/bin "${ENV[@]}" "${SDKV[@]}" LD_PRELOAD=/system/lib64/libahl_d_appzygote.so AHL_ZYGOTE_SOCKETS=1 \
      AHL_UID=$uid AHL_WORLD=$DV /system/bin/app_process64 -Xzygote /system/bin --zygote --socket-name=zygote < /dev/null > /dev/null 2>&1 200>&- &
    read -r -u 200 &   # it ends with the broker (box.sh hal)
    # then the app's processes as well: forked by the zygote, they would keep the sub-sandbox (its bwrap) alive; this
    # sandbox's pid namespace is the app's alone. Also when the portal's --watch-bus signals this shell alone (FLAT2)
    trap 'kill -KILL -1 2> /dev/null' EXIT INT TERM HUP
    wait -n; exit
  fi
  mkdir -p $d/root/app $d/root/user/0 $d/root/user_de/0 $d/root/dalvik-cache $d/root/misc $d/ce $d/de
  . $B/render-server.sh; render_server $DW/venus/app-$uid || exit 1
  if [ -n "$FP" ]; then
    for l in user/0 user_de/0; do t=$d/ce; [ $l = user_de/0 ] && t=$d/de; [ -d $d/root/$l/$pkg ] && [ ! -L $d/root/$l/$pkg ] && rmdir $d/root/$l/$pkg; ln -sfn $t $d/root/$l/$pkg; done
    fs=(--sandbox --watch-bus --expose-pids --forward-fd=200 --sandbox-expose-path=$S --sandbox-expose-path=$d
        --sandbox-expose-path-ro=$DW/props --sandbox-expose-path-ro=$DW/linkerconfig --sandbox-expose-path-ro=$DW/product --sandbox-expose-path-ro=$DW/classpath.env)
    rm -rf $S; mkdir -p $S; ln $sock $S/rpc_servicemanager; ln $DW/venus/app-$uid/vtest $S/venus; [ -S $DW/socket/logdw ] && ln -L $DW/socket/logdw $S/logdw
    if [ -n "$AHL_APP_CODE" ]; then mkdir -p $d/root/app/${AHL_APP_CODE%/*}; ln -sfn $AHL_REG/$AHL_APP_CODE $d/root/app/$AHL_APP_CODE; fs+=(--sandbox-expose-path-ro=$AHL_REG/$AHL_APP_CODE); fi
    if [ -d ${sock%.sock}.iso ]; then ln -s ${sock%.sock}.iso $S/isolated; fs+=(--sandbox-expose-path=${sock%.sock}.iso); fi
    if [ "$AHL_APP_NET" = 1 ]; then [ -S $DW/socket/dnsproxyd ] && ln -L $DW/socket/dnsproxyd $S/dnsproxyd; else fs+=(--no-network); fi
    for v in $(compgen -e | grep '^AHL_'); do fs+=("--env=$v=${!v}"); done
    exec $B/spawn - - --retry flatpak-spawn "${fs[@]}" /bin/bash $B/box.sh appzygote-in "${ARGS[@]}"
  fi
  mkdir -p $d/root/user/0/$pkg $d/root/user_de/0/$pkg
  net=() dns=(); [ "$AHL_APP_NET" = 1 ] && net=(--share-net) dns=(--bind-try $DW/socket/dnsproxyd /dev/socket/dnsproxyd)
  code=(); [ -n "$AHL_APP_CODE" ] && { mkdir -p $d/root/app/$AHL_APP_CODE; code=(--ro-bind $AHL_REG/$AHL_APP_CODE /data/app/$AHL_APP_CODE); }
  iso=(); [ -d ${sock%.sock}.iso ] && iso=(--bind ${sock%.sock}.iso /dev/socket/isolated)
  NE=(); for v in "${ENV[@]}"; do NE+=(--setenv "${v%%=*}" "${v#*=}"); done
  exec bwrap --die-with-parent --new-session --unshare-all --cap-drop ALL --unshare-user --uid $uid --gid $uid "${net[@]}" \
    --ro-bind $DV/system /system --ro-bind $DV/vendor /vendor --ro-bind $DW/product /product --ro-bind $DV/apex /apex --ro-bind $DW/linkerconfig /linkerconfig \
    --proc /proc --dev /dev --dev-bind /dev/null /dev/hwbinder --dev-bind-try /dev/udmabuf /dev/udmabuf --ro-bind $DW/props /dev/__properties__ \
    --bind $d/root /data "${code[@]}" --bind $d/ce /data/user/0/$pkg --bind $d/de /data/user_de/0/$pkg \
    --bind $sock /dev/socket/rpc_servicemanager --bind-try $DW/socket/logdw /dev/socket/logdw --bind $DW/venus/app-$uid/vtest /dev/socket/venus "${dns[@]}" "${iso[@]}" \
    --chdir / --clearenv --setenv PATH /system/bin:/vendor/bin "${NE[@]}" --setenv LD_PRELOAD /system/lib64/libahl_d_appzygote.so \
    --setenv AHL_ZYGOTE_SOCKETS 1 ${AHL_SDK:+--setenv AHL_SDK $AHL_SDK --setenv AHL_RELEASE $AHL_RELEASE} /system/bin/app_process64 -Xzygote /system/bin --zygote --socket-name=zygote < /dev/null > /dev/null 2>&1
fi
[ "$role" = am ] && [ -z "$IN" ] && { exec 9> $R/cmd.lock; flock -s 9; }   # the broker does not end meanwhile (ahl.Life)
CORE=android.view.DisplayEventReceiver,android.content.res.ApkAssets,android.content.res.AssetManager,android.content.res.StringBlock,android.content.res.XmlBlock,android.os.MessageQueue,android.os.SystemClock,android.os.SystemProperties,android.text.AndroidCharacter,android.util.EventLog,android.util.Log,android.view.KeyCharacterMap,android.view.KeyEvent,android.view.InputDevice,android.view.MotionEvent,android.view.Surface,com.android.internal.util.VirtualRefBasePtr,android.os.Parcel,android.os.Binder,android.os.Process,android.os.SharedMemory,android.os.MemoryFile,android.os.Debug,android.os.Trace,android.content.res.Configuration,android.util.CharsetUtils,com.android.internal.os.ApplicationSharedMemory,com.android.internal.util.ArrayUtils
XCP=$(sed "s|^|:/system/framework/bootjars/|; s|$|.jar|" $S/framework/bootjars.txt | tr -d '\n')
BCP=$(printf %s: $A/framework/{core-oj,core-libart,core-icu4j,okhttp,bouncycastle,apache-xml,conscrypt}-hostdex.jar)
# framework on the boot class path as on Android (app class loaders have the boot loader as parent)
FW=/system/framework/framework.jar:/system/framework/ext.jar$XCP; CP=
ex=(); gui=(); GCP=; GLD=; DEV=(--dev /dev); PD=()
WV=com.android.webview   # the WebView provider (system package, visible to every app)
# The shared storage (Android's /storage/emulated/0, StorageManager "mount"): STORE, the data directory's storage/
# (AHL_STORE, layout.sh). In it the desktop's folders as 0.9.5 had them (user-dirs.dirs): Download read and
# written, Pictures, Music, Movies read only, as symlinks the broker makes. A sandbox shows STORE and those folders at their
# own paths (bwrap natively, the portal in a Flatpak: neither can show a folder elsewhere there) and /storage/emulated/0
# as a symlink to STORE; AHL_PATHS (jni/ahlpath.c, LD_PRELOAD) makes the symlinks look like the mount points they are on
# Android (MediaProvider takes only paths under /storage, ExternalStorageProvider compares canonical paths).
# Who sees what, as with scoped storage: the shell and apps holding WRITE_MEDIA_STORAGE or MANAGE_EXTERNAL_STORAGE
# (AHL_STORAGE=full from the broker: MediaProvider, ExternalStorageProvider) all of it; any other app only its own
# Android/data, Android/media and Android/obb directory (the rest through MediaStore and the file picker), in a skeleton
# it cannot write to.
STORE=$AHL_STORE
store_map() {   # the desktop folders STORE has (symlinks the broker made): SM_RW, SM_RO, AHL_PATHS
  local a t; SM_RW=() SM_RO=(); AHL_PATHS="/storage/emulated/0=$STORE"
  for a in Download Pictures Music Movies; do
    [ -L $STORE/$a ] && t=$(readlink $STORE/$a) && [ -d "$t" ] || continue
    if [ $a = Download ]; then SM_RW+=("$t"); else SM_RO+=("$t"); fi
    AHL_PATHS="$AHL_PATHS:/storage/emulated/0/$a=$t"
  done
  export AHL_PATHS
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
    AHL_PATHS="/storage/emulated/0=$STORE"   # the desktop's folders only as far as below
    # media folders, read only, for READ_MEDIA_* (AHL_MEDIA from the broker); a desktop folder at its own path
    media_folders; for d in "${MF[@]}"; do
      if [ -L $STORE/$d ]; then t=$(readlink $STORE/$d); SV+=(--ro-bind "$t" "$t" --symlink "$t" $STORE/$d); AHL_PATHS="$AHL_PATHS:/storage/emulated/0/$d=$t"
      else mkdir -p $STORE/$d; SV+=(--ro-bind $STORE/$d $STORE/$d); fi
    done
  fi
  SV+=(--symlink $STORE /storage/emulated/0 --setenv AHL_PATHS "$AHL_PATHS")
}
# an app's own directories in the shared storage (made before its sandbox shows them)
own_dirs() { local s; OWN=(); for s in data media obb; do mkdir -p $STORE/Android/$s/$1; OWN+=($STORE/Android/$s/$1); done; }
# the media folders an app reads by path (AHL_MEDIA: images DCIM, Pictures; video DCIM, Movies; audio Music)
media_folders() {
  MF=(); local m=" $AHL_MEDIA "
  [[ $m = *" images "* || $m = *" video "* ]] && MF+=(DCIM)
  [[ $m = *" images "* ]] && MF+=(Pictures)
  [[ $m = *" video "* ]] && MF+=(Movies)
  [[ $m = *" audio "* ]] && MF+=(Music)
  true
}
if [ -n "$WAYLAND_DISPLAY" ] && [ -n "$AHL_J" ]; then
  gui=(--ro-bind $AHL_J $AHL_J --ro-bind $AHL_N $AHL_N)
  [ "$AHL_HWUI_RENDERER" = skiagl ] && gui+=(--dev-bind /dev/dri /dev/dri --ro-bind ${AHL_REALSYS:-/sys} /sys)
  [ -n "$AHL_OUT" ] && gui+=(--bind $AHL_OUT $AHL_OUT)
  GCP=:$AHL_J/ahl.dex GLD=$AHL_N/lib:
  # app processes: the same classes as run.sh (graphics/input classes initialised with their natives)
  [ "$role" = zygote ] && CORE=$CORE,android.hardware.camera2.utils.SurfaceUtils,android.hardware.HardwareBuffer,android.graphics.GraphicBuffer,android.media.ImageReader,android.media.ImageWriter,android.media.PublicFormatUtils,android.text.Hyphenator,android.view.VelocityTracker,android.animation.PropertyValuesHolder
  # GL/EGL of apps (GLSurfaceView, EGL14, GLES*; host libandroid_runtime, frameworks-base-0007)
  [ "$role" = zygote ] && CORE=$CORE,com.google.android.gles_jni.EGLImpl,com.google.android.gles_jni.GLImpl,android.opengl.EGL14,android.opengl.EGL15,android.opengl.EGLExt,android.opengl.GLUtils,android.opengl.GLES10,android.opengl.GLES10Ext,android.opengl.GLES11,android.opengl.GLES11Ext,android.opengl.GLES20,android.opengl.GLES30,android.opengl.GLES31,android.opengl.GLES31Ext,android.opengl.GLES32
fi
# native bridge: bundle at its fixed paths in every role (the abilist follows it, D.setSystemProperties); bridge in apps
NB=(); NBO=(); BLD=
if [ -n "$AHL_BIO" ]; then
  NB=(--ro-bind $AHL_BIO $AHL_BIO)
  if [ -n "$AHL_DGT" ]; then
    NB+=(--ro-bind $AHL_DGT $AHL_DGT --ro-bind $AHL_DGT/system/lib64 /system/lib64 --ro-bind $AHL_DGT/system/bin /system/bin
         --ro-bind $AHL_DGT/system/etc/ld.config.arm64.txt /system/etc/ld.config.arm64.txt)
    # only for an app with arm64 libraries (from the broker), as Android's zygote starts the bridge only for those
    [ "$AHL_APP_ABI" = arm64-v8a ] && NB+=(--setenv NB_LIB /system/lib64/libberberis_arm64.so --setenv BERBERIS_FLAGS glibc-host-thread-id-handoff)
  fi
  if [ "$role" = zygote ] && [ -n "$AHL_N" ]; then
    # XDG_DATA_DIRS: our bionic map first, then the default (the Vulkan loader finds the ICDs there)
    # LINKER_DIE_AT_RUNTIME: an NDK function we lack fails when called (with its name), not the whole library at load
    # BIONIC_LD_LIBRARY_PATH: also the Tethering APEX's bionic libraries (Cronet; HttpEngine loads it by name, nbshim)
    # AHL_BIONIC: ahl.D loads libwvndk (NDK pieces with JNI: ALooper, AndroidBitmap) before any bionic library
    NB+=(--ro-bind-try $AHL_N $AHL_N --setenv XDG_DATA_DIRS $AHL_BIO/share:/usr/local/share:/usr/share
         --setenv BIONIC_LD_LIBRARY_PATH /system/lib64:/data/app-lib/$WV/x86_64:/system/apex/com.android.tethering/lib64 --setenv LINKER_DIE_AT_RUNTIME 1 --setenv AHL_BIONIC 1)
    NBO=(-XX:NativeBridge=libnbshim.so -Xforce-nb-testing); BLD=$AHL_N/lib:$AHL_BIO/lib:
    GLD=$AHL_N/lib:   # java.library.path: libwvndk (ahl.D) also without a desktop (a process started headless)
  fi
  # the broker's sandbox has them too, else its zygotes' --ro-bind-try finds nothing without a desktop (no gui binds)
  [ "$role" = broker ] && [ -n "$AHL_N" ] && NB+=(--ro-bind-try $AHL_N $AHL_N)
fi
# SQLite, CursorWindow and FileObserver (inotify; DocumentsProviders) (compiled into the host libandroid_runtime; registered only for listed classes): apps, and the
# broker for cursors of its providers (settings)
[ "$role" = zygote ] && CORE=$CORE,android.animation.PropertyValuesHolder,android.hardware.display.DisplayManagerGlobal,android.hardware.SystemSensorManager,android.app.NativeActivity,android.view.InputQueue,android.view.MotionPredictor,android.window.InputTransferToken,android.os.PerformanceHintManager,android.view.PointerIcon,android.content.res.ObbScanner,android.hardware.SerialPort,android.hardware.SyncFence,android.net.LocalSocketImpl,android.graphics.SurfaceTexture,android.view.TextureView,android.hardware.OverlayProperties,android.util.Size,android.view.CompositionSamplingListener,android.view.SurfaceControl,android.graphics.BLASTBufferQueue,android.view.InputApplicationHandle,android.view.InputWindowHandle,android.view.SurfaceControlActivePictureListener,android.view.SurfaceControlHdrLayerInfoListener,android.view.SurfaceSession,android.view.TunnelModeEnabledListener,android.window.ScreenCapture,android.window.WindowInfosListener,android.view.InputChannel,android.view.InputEventReceiver,android.view.InputEventSender,android.view.WindowManagerGlobal,com.android.internal.content.om.OverlayManagerImpl
# HIDL as on a device without hwservicemanager (MediaCas looks for it)
[ "$role" = zygote ] && CORE=$CORE,android.os.HwBinder,android.os.HwParcel,android.os.HwBlob,android.os.HwRemoteBinder,android.os.HidlSupport,android.os.HidlMemory
[ "$role" = zygote ] || [ "$role" = broker ] && CORE=$CORE,android.os.FileObserver,android.util.MemoryIntArray,android.database.CursorWindow,android.database.sqlite.SQLiteConnection,android.database.sqlite.SQLiteGlobal,android.database.sqlite.SQLiteDebug,android.database.sqlite.SQLiteRawStatement
# the broker: its system windows' ViewRootImpls (ahl.SystemWindows: autofill's dropdown and dialogs) make SurfaceControls
[ "$role" = broker ] && CORE=$CORE,android.hardware.HardwareBuffer,android.graphics.GraphicBuffer,android.util.Size,android.view.SurfaceControl,android.window.ScreenCapture,android.text.Hyphenator,android.view.VelocityTracker,android.animation.PropertyValuesHolder,android.window.InputTransferToken,android.view.PointerIcon,android.hardware.SyncFence,android.hardware.OverlayProperties,android.view.CompositionSamplingListener,android.graphics.BLASTBufferQueue,android.view.InputApplicationHandle,android.view.InputWindowHandle,android.view.SurfaceSession,android.view.InputChannel,android.view.InputEventReceiver,android.view.InputEventSender,android.view.WindowManagerGlobal,android.view.MotionPredictor
# am instrument: UiAutomation's screenshots, the cursors of the shell's `content query` (ahl.Instrument)
[[ $role = am && " ${ARGS[*]} " = *" instrument "* ]] && CORE=$CORE,android.hardware.HardwareBuffer,android.graphics.GraphicBuffer,android.util.Size,android.view.SurfaceControl,android.window.ScreenCapture,android.database.CursorWindow
[ "$role" = zygote ] && ulimit -Sn 32768 2>/dev/null   # as init gives apps: surfaces and buffers are descriptors
# and system_server: the broker has the sessions of all its processes (RPC binder: 2 x RpcSession::kConnections descriptors each)
[ "$role" = broker ] && ulimit -Sn 32768 2>/dev/null
# the WebView provider's APK, not copied into the registry (apk-starter seed)
[ -n "$AHL_WV" ] && wv=(--ro-bind $AHL_WV /system/webview --setenv AHL_WV /system/webview) || wv=()
# the VM command line of every role (CP, args, NBO: per role)
vm() { VM=($A/bin/dalvikvm64 -Xmx512m $IMG "${NBO[@]}" -Xbootclasspath:$BCP$FW -cp $CP$B/broker.dex$GCP -Djava.library.path=$GLD$A/lib64:$B \
  -Dcore_native_classes=$CORE -Dgraphics_native_classes=$(cat $B/graphics_classes.txt) -Duse_base_native_hostruntime=false \
  -Dicu.data.path=/system/icu/icudt.dat -Dicu.locale.default=en-US ahl.D "${args[@]}"); }
# compiled code (ahl.Dexopt): the boot image with services.jar's code in DX/KEY, one for each version: KEY changes with
# ART, the jars and how they are compiled; the apps' code is kept with their APKs, made for a KEY. Relocated (ASLR) in every process
ISA=x86_64; [ "$(uname -m)" = aarch64 ] && ISA=arm64
DX=${AHL_DEXOPT:-$R/ro/dexopt} BI=/run/ahl/boot IMG=
D2O=(--runtime-arg -Xms64m --runtime-arg -Xmx512m --runtime-arg -Xbootclasspath:$BCP$FW --runtime-arg -Xbootclasspath-locations:$BCP$FW --instruction-set=$ISA --avoid-storing-invocation)
# the classes every app uses in the image (data/boot-image-classes.txt), Android's methods compiled
BOOT=(--image=$BI/$ISA/boot.art --oat-file=$BI/$ISA/boot.oat --base=0x70000000 --host --image-format=uncompressed --force-determinism
  --abort-on-hard-verifier-error --compiler-filter=speed-profile --profile-file=$A/boot.prof)
SERV=(--dex-file=/system/framework/services.jar --dex-location=/system/framework/services.jar --class-loader-context='PCL[]' --compiler-filter=verify
  --boot-image=$BI/boot.art --oat-file=$BI/$ISA/system@framework@services.jar@classes.dex)
KEY=${AHL_DEXKEY:-$(sha256sum <<< "$(cat $AHL_A/key) ${D2O[*]} ${BOOT[*]} ${SERV[*]} fonts 1" | cut -c1-32)}
[ -d $DX/$KEY ] && IMG=-Ximage:$BI/boot.art && ex=(--ro-bind $DX/$KEY $BI)
if [ "$role" = dexopt ]; then   # DEX: the dex2oat of this APK, its files as descriptors 10...
  # ARGS after these: the splits before it, "--", the shared libraries' part of the class loader context and their jars
  pkg=$1 f=$2 filter=$3 mode=$4 n=$5 d=$AHL_REG/$1 ctx= cfd= FDS=(10 11 12) cp=(); shift 5
  while [ "$1" != -- ]; do ctx+=${ctx:+:}$1.apk cp+=("$d/$1.apk"); shift; done
  ctx="PCL[$ctx]$2"; shift 2
  if [ -z "$IN" ]; then exec 10< $d/$f.apk 11<> $d/oat/$ISA/.tmp-$f.odex 12<> $d/oat/$ISA/.tmp-$f.vdex; fi
  for c in "${cp[@]}" "$@"; do i=$((10 + ${#FDS[@]})); [ -n "$IN" ] || eval "exec $i< $(printf %q "$c")"; FDS+=($i) cfd+=:$i; done
  DEX=($A/bin/dex2oat64 "${D2O[@]}" -j$n --boot-image=$BI/boot.art --zip-fd=10 --zip-location=/data/app/$pkg/$f.apk
    --oat-fd=11 --oat-location=/data/app/$pkg/oat/$ISA/$f.odex --output-vdex-fd=12 --class-loader-context="$ctx" --classpath-dir=/data/app/$pkg
    ${cfd:+--class-loader-context-fds=${cfd#:}} --compiler-filter=$filter)
elif [ "$role" = bootimage ]; then mode=$2 n=$3 d=()
  for j in ${BCP//:/ } ${FW//:/ }; do d+=(--dex-file=$j --dex-location=$j); done
  # then the system font map (ahl.FontMap): without it apps load the fonts themselves
  GCP= GLD= NBO=() IMG=-Ximage:$BI/boot.art args=(fonts $BI/fontmap); vm
  DEX=($A/bin/dex2oat64 "${D2O[@]}" -j$n "${d[@]}" "${BOOT[@]}" --then $A/bin/dex2oat64 "${D2O[@]}" -j$n "${SERV[@]}"
    --try /usr/bin/env LD_LIBRARY_PATH=$A/lib64:$B "${VM[@]}")
fi
# what the environment of an app's sandbox (and the shell client's) keeps of the launcher's: the runtime's own variables, the
# locale and time zone, the GPU drivers' settings; not the desktop session's (its paths, sockets, tokens), as an app on
# Android has zygote's fixed environment, not the user's. box.sh adds what the sandbox needs (ANDROID_*, LD_LIBRARY_PATH ...)
APP_ENV='^(AHL_[A-Z0-9_]*|LANG|LANGUAGE|LC_[A-Z]*|TZ|WAYLAND_DISPLAY|vk_require_[a-z0-9]*|MESA_[A-Z0-9_]*|LIBGL_[A-Z0-9_]*|GALLIUM_[A-Z0-9_]*|VK_[A-Z0-9_]*|DRI_PRIME|__EGL_[A-Z0-9_]*|__GLX_[A-Z0-9_]*)$'
# what bwrap reads from descriptors: 210 the seccomp program (jni/boxfilter.c; ARG: nested for the broker), 211/212 passwd
# and group of the sandbox (the user and nobody, as Flatpak's); from files deleted right away, so that no other descriptor
# (a pipe of process substitution) reaches the sandbox, where zygote would refuse to fork with it
box_data() {
  local t; t=$(mktemp); $B/boxfilter $1 > $t; getent passwd $(id -u) 65534 > $t.p; getent group $(id -g) 65534 > $t.g
  exec 210< $t 211< $t.p 212< $t.g; rm -f $t $t.p $t.g
}
DENV=(ANDROID_ROOT=/system ANDROID_DATA=/run ANDROID_ART_ROOT=$A ANDROID_I18N_ROOT=$A/com.android.i18n ANDROID_TZDATA_ROOT=$A/com.android.tzdata LD_LIBRARY_PATH=$A/lib64 PATH=/usr/bin)
[ -n "$FP" ] && . $B/box-flatpak.sh   # Flatpak: ends in exec
case $role in
  broker) CP=/system/framework/services.jar:; mkdir -p $AHL_SYS/data/app $AHL_SYS/resource-cache $R/sock $R/shell $AHL_APPS $AHL_LOG $STORE $DX
    # the registry rw: the PackageInstaller (ahl.Installs) installs and removes packages there
    ex+=(--bind $R $R --bind $AHL_SYS $AHL_SYS --bind $AHL_APPS $AHL_APPS --bind $AHL_LOG $AHL_LOG --bind $STORE $STORE --bind $DX $DX --setenv AHL_DEXOPT $DX --setenv AHL_DEXKEY $KEY --setenv AHL_ISA $ISA --setenv AHL_NET $R/net --bind $AHL_REG $AHL_REG --bind $AHL_SYS /data --bind $AHL_REG /data/app --symlink $STORE /storage/emulated/0)
    # the shared storage with the desktop's folders (above); the apps' sandboxes are made in here: the folders too
    link_xdg; ex+=(--setenv AHL_PATHS "$AHL_PATHS"); for x in "${SM_RW[@]}"; do ex+=(--bind "$x" "$x"); done; for x in "${SM_RO[@]}"; do ex+=(--ro-bind "$x" "$x"); done
    # desktop entries of installed apps (ahl.DesktopEntries): only the desktop data dir the launcher names
    [ "${AHL_DESKTOP_DATA#/}" != "$AHL_DESKTOP_DATA" ] && mkdir -p $AHL_DESKTOP_DATA/applications $AHL_DESKTOP_DATA/icons/hicolor && ex+=(--bind $AHL_DESKTOP_DATA/applications $AHL_DESKTOP_DATA/applications --bind $AHL_DESKTOP_DATA/icons/hicolor $AHL_DESKTOP_DATA/icons/hicolor)
    # the desktop's autostart directory (ahl.Autostart), likewise
    [ -d "$AHL_AUTOSTART" ] && ex+=(--bind $AHL_AUTOSTART $AHL_AUTOSTART)
    ln -sfn $BI $AHL_SYS/dalvik-cache   # services.jar's code
    ex+=(--ro-bind $S/apex/com.android.tethering /apex/com.android.tethering)   # the apps of the APEX (ahl.Pm: NsdService's resources)
    args=(broker /data/app $R/sock)
    ex+=(--setenv LD_PRELOAD $B/libahlprio.so)   # thread priority of its own threads (jni/prio.c)
    [ ${#gui[@]} -gt 0 ] && gui+=(--bind $XDG_RUNTIME_DIR $XDG_RUNTIME_DIR)   # the broker passes the socket on to apps
    # the system bus (NetworkManager: ConnectivityService), only for the broker; AHL_SYSTEM_BUS overrides it (tests)
    sb=${AHL_SYSTEM_BUS:-unix:path=/run/dbus/system_bus_socket}; sp=${sb#unix:path=}; sp=${sp%%,*}
    [ -S "$sp" ] && ex+=(--bind $sp /run/ahl/system_bus_socket --setenv DBUS_SYSTEM_BUS_ADDRESS unix:path=/run/ahl/system_bus_socket)
    # /sys: the kernel's IIO devices (ahl.Sensors), batteries and lights of input devices (EventHub; lights only where the
    # desktop user may write them); AHL_SYSFS (tests): a directory in its place (the apps' /sys, the GPU, stays the real one)
    if [ -n "$AHL_SYSFS" ]; then gui+=(--bind $AHL_SYSFS /sys --ro-bind /sys /run/ahl/sys --setenv AHL_REALSYS /run/ahl/sys); else gui+=(--bind /sys /sys); fi
    # what box.sh zygote binds into apps has to exist in here too (apps are started from inside this sandbox)
    [ "$AHL_HWUI_RENDERER" != skiagl ] && ex+=(--dev-bind-try /dev/dri /dev/dri)   # the WebView provider's GPU thread (zygote)
    rc=$(readlink -f /etc/resolv.conf) || rc=; [ "${rc#/run/}" != "$rc" ] && ex+=(--ro-bind $(dirname $rc) $(dirname $rc))
    [ -n "$AHL_PULSE" ] && ex+=(--bind $AHL_PULSE $AHL_PULSE)
    # camera: the desktop's PipeWire socket, only for the broker (CameraService) and only when the launcher names it
    # (AHL_PIPEWIRE); apps get a connection restricted to the camera node from the broker (ahl.Camera), not this socket
    [ -n "$AHL_PIPEWIRE" ] && ex+=(--bind $AHL_PIPEWIRE /run/ahl/pipewire-0 --setenv PIPEWIRE_REMOTE /run/ahl/pipewire-0)
    # input devices (EventHub, InputManagerService): only for the broker, only the directory the launcher names
    # (AHL_INPUT: /dev/input, or a test directory), never guessed, at /run/ahl/input; the reader's /dev/input is the
    # broker's own directory with links to just the game controllers among them (ahl.Input: the desktop's keyboards and
    # pointers are not opened); AHL_INPUT_NODES (tests): evdev nodes the test made (uinput) at /run/ahl/evdev/NAME, the
    # targets of the symlinks in its AHL_INPUT directory
    [ -n "$AHL_INPUT" ] && ex+=(--dev-bind $AHL_INPUT /run/ahl/input --dir /dev/input)
    for n in $AHL_INPUT_NODES; do ex+=(--dev-bind $n /run/ahl/evdev/${n##*/}); done
    # MIDI (ahl.AlsaMidi): the ALSA sequencer, only for the broker, only when the launcher names it (AHL_MIDI)
    [ -n "$AHL_MIDI" ] && ex+=(--dev-bind $AHL_MIDI /dev/snd/seq)
    # test networks (ahl.TestNetworks): the TUN/TAP device node, only in the CTS setup that made persistent devices for
    # the broker in a network namespace of its own (AHL_TEST_TAPS, tests/cts/cts.sh); attaching to them needs no capability
    [ -n "$AHL_TEST_TAPS" ] && ex+=(--dev-bind /dev/net/tun /dev/net/tun)
    # the session bus (desktop notifications), only for the broker; a socket path outside XDG_RUNTIME_DIR is bound too
    b=${DBUS_SESSION_BUS_ADDRESS#unix:path=}; b=${b%%,*}
    [ "$b" != "$DBUS_SESSION_BUS_ADDRESS" ] && [ -S "$b" ] && ex+=(--bind $b $b)
    GCP=;;
  am) gui=(); GCP=; mkdir -p $R/shell $STORE; storage_view full
    ex+=(--unshare-user --uid 2000 --gid 2000 --unshare-ipc --bind $R/shell /data --symlink /data/broker.sock /run/ahl/broker.sock
        "${SV[@]}")   # the socket may come later (D.await); the shared storage, as the shell has it on Android
    args=(am "$@");;
  zygote) pkg=$1 uid=$2; d=$AHL_APPS/$pkg; mkdir -p $d/root/app/$pkg $d/root/user/0/$pkg $d/root/user_de/0/$pkg $d/ce $d/de; storage_view ${AHL_STORAGE:-own} $pkg
    # the code path: AHL's registry, or on the device-ART path the one AOSP's PackageManagerService installed to
    # (/data/app/~~X/PKG-Y, AHL_APP_CODE: ahl.SystemZygote), at the same path
    code=(--ro-bind $AHL_REG/$pkg /data/app/$pkg)
    [ -n "$AHL_APP_CODE" ] && { mkdir -p $d/root/app/$AHL_APP_CODE; code=(--ro-bind $AHL_REG/$AHL_APP_CODE /data/app/$AHL_APP_CODE); }
    ex+=(--unshare-user --uid $uid --gid $uid --unshare-ipc --bind $d/root /data "${code[@]}"
        --bind $d/ce /data/user/0/$pkg --bind $d/de /data/user_de/0/$pkg --symlink /proc/self/fd/5 /run/ahl/broker.sock
        "${SV[@]}" --chdir /)   # the shared storage: all of it or the own directories (above); the working directory / as on Android
    # the other packages of its shared user (android.uid.shared: ContactsProvider and BlockedNumberProvider in the process
    # android.process.acore): their APKs and data directories, as a process of that uid has them on Android
    while read -r o u _; do
      [ "$u" = "$uid" ] && [ "$o" != "$pkg" ] && [ -d $AHL_REG/$o ] || continue
      mkdir -p $AHL_APPS/$o/ce $AHL_APPS/$o/de $d/root/app/$o $d/root/user/0/$o $d/root/user_de/0/$o
      ex+=(--ro-bind $AHL_REG/$o /data/app/$o --bind $AHL_APPS/$o/ce /data/user/0/$o --bind $AHL_APPS/$o/de /data/user_de/0/$o)
    done < $AHL_REG/packages.conf
    # apps that see every package (the broker sets AHL_ALL_APKS for QUERY_ALL_PACKAGES): all installed APKs read-only
    [ -n "$AHL_ALL_APKS" ] && ex+=(--ro-bind $AHL_REG /data/app)
    # native libraries the broker extracted at install (Pm.installNativeLibraries)
    [ -d $AHL_SYS/app-lib/$pkg ] && ex+=(--ro-bind $AHL_SYS/app-lib/$pkg /data/app-lib/$pkg)
    # idmaps of the static resource overlays (Pm.staticOverlays) and the fabricated ones (DesktopAccent: written after an app
    # may have started, so the directory is always there), as /data/resource-cache on Android
    [ -d $AHL_SYS/resource-cache ] && ex+=(--ro-bind $AHL_SYS/resource-cache /data/resource-cache)
    # the AOSP system apps' APKs (file picker, storage provider, permission dialogs) are readable by every app, as
    # system APKs on Android (DocumentsUI loads a provider's label and icon from its APK)
    for s in com.android.documentsui com.android.externalstorage com.android.permissioncontroller com.android.providers.media.module com.android.providers.downloads io.github.jimbambuli.apkstarter.desktop; do
      [ -d $AHL_REG/$s ] && [ $pkg != $s ] && ex+=(--ro-bind $AHL_REG/$s /data/app/$s)
    done
    # the WebView provider's APK and libraries are readable by every app, as system APKs on Android
    if [ -d $AHL_REG/$WV ] && [ $pkg != $WV ]; then
      ex+=(--ro-bind $AHL_REG/$WV /data/app/$WV)
      [ -d $AHL_SYS/app-lib/$WV ] && ex+=(--ro-bind $AHL_SYS/app-lib/$WV /data/app-lib/$WV)
      # Chromium's GPU thread in the app process needs EGL/GLES (Mesa) also in software draw mode
      [ "$AHL_HWUI_RENDERER" != skiagl ] && ex+=(--dev-bind /dev/dri /dev/dri --ro-bind ${AHL_REALSYS:-/sys} /sys)
    fi
    args=(zygote $pkg $uid); NBO+=(-Xzygote)
    # getuid() of isolated processes (ahl_set_uid; the app's own uid is the one of the user namespace)
    ex+=(--setenv AHL_UID $uid --setenv LD_PRELOAD $B/libahluid.so)
    [ "$AHL_APP_NET" = 1 ] || [ "$AHL_JDWP" = "$pkg" ] || ex+=(--unshare-net)
    # the host's networks for the netd client (libahl_netd: a socket or process on one network), as the broker lists them
    [ "$AHL_APP_NET" = 1 ] && mkdir -p $R/net && ex+=(--ro-bind $R/net /run/ahl/net --setenv AHL_NET /run/ahl/net)
    ex+=(--unsetenv PIPEWIRE_REMOTE)
    # own pid namespace; a /dev without devpts (an app has no terminals)
    DEV=(--tmpfs /dev --tmpfs /dev/shm); for n in null zero full random urandom tty; do DEV+=(--dev-bind /dev/$n /dev/$n); done
    ex+=(--unshare-pid)
    # fd 5, fd 6; the app dies with the broker and has none of its capabilities
    PD=($B/spawn $R/sock/$uid.sock $R/zyg/$uid/cmd.sock)
    # name resolution as for any desktop program: /etc/resolv.conf often points into /run (systemd-resolved; that
    # directory also holds its varlink socket for nss-resolve); a link into a directory that is not there: none
    rc=$(readlink -f /etc/resolv.conf) || rc=; [ "${rc#/run/}" != "$rc" ] && ex+=(--ro-bind $(dirname $rc) $(dirname $rc))
    # CA certificates of the AOSP tree where conscrypt and the network security config look first (updatable apex dir)
    ex+=(--ro-bind $B/cacerts /apex/com.android.conscrypt/cacerts)
    # sound: the app's own socket to the desktop's PulseAudio-protocol server (PipeWire: pipewire-pulse), kept by the broker
    # (ahl.Pulse: RECORD_AUDIO, no server administration); only when the launcher names a server (AHL_PULSE), never guessed
    [ -n "$AHL_APP_PULSE" ] && ex+=(--bind $AHL_APP_PULSE /run/ahl/pulse --setenv PULSE_SERVER unix:/run/ahl/pulse/native
      --setenv SDL_AUDIODRIVER pulseaudio --setenv SDL_AUDIO_DRIVER pulseaudio)   # OpenSL ES (SDL), SDL of apps: no PipeWire socket here
    ex+=(--unsetenv AHL_PULSE)
    # only the compositor socket of the desktop
    [ ${#gui[@]} -gt 0 ] && gui+=(--bind $XDG_RUNTIME_DIR/$WAYLAND_DISPLAY /run/ahl/xdg/$WAYLAND_DISPLAY --setenv XDG_RUNTIME_DIR /run/ahl/xdg);;
  bootimage|dexopt)
    if [ $role = bootimage ]; then ex=(--bind $1 $BI --ro-bind $B $B); else ex=(--ro-bind $DX/$KEY $BI); fi
    for n in null zero random urandom; do DEV+=(--dev-bind /dev/$n /dev/$n); done
    box_data; exec 211<&- 212<&-   # no passwd/group here (no /etc)
    exec $B/spawn - - bwrap --die-with-parent --unshare-all --new-session --cap-drop ALL --uid 65534 --gid 65534 --seccomp 210 --ro-bind /usr /usr --symlink usr/lib64 /lib64 \
      --symlink usr/lib /lib --symlink usr/bin /bin --proc /proc --tmpfs /dev "${DEV[@]:2}" --ro-bind $AHL_A $A --ro-bind $S /system \
      --ro-bind $B/dexrun /run/ahl/dexrun "${ex[@]}" --remount-ro /dev --remount-ro / \
      /usr/bin/env -i "${DENV[@]}" /run/ahl/dexrun $mode "${DEX[@]}";;
  *) echo "box.sh: role?"; exit 2;;
esac
# /etc: not the host's whole one but, as in a Flatpak (the runtime's /etc, from the host resolv.conf, host.conf, hosts,
# gai.conf, localtime, timezone, machine-id, passwd and group with only the user and nobody: flatpak-run.c), what the host's
# /usr reads: the dynamic linker's cache, name service, time zone (a link: D.java reads its name), SELinux's switch
# (libselinux), fontconfig, PulseAudio's and the Vulkan loader's and Mesa's settings
ETC=(); for n in ld.so.cache nsswitch.conf hosts host.conf gai.conf resolv.conf localtime timezone machine-id selinux/config fonts pulse vulkan drirc; do
  if [ -L /etc/$n ]; then ETC+=(--symlink "$(readlink /etc/$n)" /etc/$n); elif [ -e /etc/$n ]; then ETC+=(--ro-bind /etc/$n /etc/$n); fi
done
ETC+=(--ro-bind-data 211 /etc/passwd --ro-bind-data 212 /etc/group)
# seccomp (jni/boxfilter.c): the system calls Flatpak's filter takes from apps, in every sandbox; the broker's keeps those
# it needs to start the apps' sandboxes (bwrap), the apps' sandboxes then have the whole filter on top of it
[ "$role" = broker ] && SF=nested || SF=
box_data $SF
CE=(); if [ "$role" != broker ]; then CE=(--clearenv --setenv PATH /usr/bin); for v in $(compgen -e | grep -E "$APP_ENV"); do CE+=(--setenv $v "${!v}"); done; fi
vm; exec "${PD[@]}" bwrap --die-with-parent "${CE[@]}" --seccomp 210 --ro-bind /usr /usr --symlink usr/lib64 /lib64 --symlink usr/lib /lib --symlink usr/bin /bin \
  "${ETC[@]}" --proc /proc "${DEV[@]}" --tmpfs /tmp --ro-bind $AHL_A $A --symlink /system /apex/system --setenv AHL_A $A --setenv ART_APEX_DATA $BI --ro-bind $B $B --ro-bind $S $S --ro-bind $S /system --symlink /system/vendor /vendor \
  "${wv[@]}" "${ex[@]}" "${gui[@]}" "${NB[@]}" --setenv ANDROID_ROOT /system --setenv ANDROID_DATA /data --setenv LD_LIBRARY_PATH $GLD$BLD$A/lib64:$B \
  --setenv ANDROID_I18N_ROOT $A/com.android.i18n --setenv ANDROID_TZDATA_ROOT $A/com.android.tzdata --setenv ANDROID_ART_ROOT $A "${VM[@]}"
