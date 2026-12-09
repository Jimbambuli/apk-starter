#!/bin/bash
# The sandboxes of the Android world's processes beside the broker (broker/device-world.sh), started by the broker
# (ahl.Hals, ahl.SystemZygote) and by the command line (apk-starter). Natively each is a bwrap sandbox with the device's
# layout; inside a Flatpak (/.flatpak-info) a portal sub-sandbox, in which the same role runs again (ROLE-in) and makes
# the device's paths as symlinks in its own root (a writable tmpfs); the tree is at /app/ahl there.
#   box.sh hal SOCK UID PROGRAM ARG...   a native process of the Android world (ahl.Hals), see below
#   box.sh appzygote PACKAGE UID SOCK    an app's sandbox with AOSP's zygote (ahl.SystemZygote), see below
#   box.sh am [cmd] COMMAND...           the shell client (ahl.Shell), uid 2000, only the shell's socket, see below
# env: AHL_TREE (the tree, default: the directory above this script), AHL_B (broker component, default: this script's), AHL_N (native component: libahl_pipewire),
#   AHL_RUN or AHL_HOME (the data directory, layout.sh), AHL_PIPEWIRE (the desktop's PipeWire for the audio HAL)
set -e; [ -n "$AHL_BOX_TRACE" ] && set -x   # AHL_BOX_TRACE=1: every role traced into its log (debugging)
role=$1; shift; IN= FP= ARGS=("$@")
if [ -f /.flatpak-info ]; then FP=1 W=/app/ahl
  export AHL_TREE=${AHL_TREE:-$W} AHL_B=${AHL_B:-$W/broker} AHL_N=${AHL_N:-$W/own} AHL_HOME=${AHL_HOME:-$XDG_DATA_HOME/ahl}
  case $role in am-in|hal-in|appzygote-in) role=${role%-in}; IN=1;; esac   # the same roles inside their sub-sandbox
fi
export AHL_B=${AHL_B:-$(cd "$(dirname "$0")" && pwd)}
. $AHL_B/layout.sh; ahl_layout ${AHL_RUN:+${AHL_RUN%/*}} $AHL_RUN; [ -n "$AHL_RUN" ] || ahl_layout $AHL_HOME   # the data directory (layout.sh)
B=$AHL_B R=$AHL_RUN
# the device world (components/device.sh) of the tree (AHL_TREE, else the directory above this script) and its run-time
# part (device-world.sh)
DV=$(readlink -f ${AHL_TREE:-$(cd "$(dirname "$0")/.." && pwd)}/device) DW=$R/device
# the flag storage aconfigd made for the world (device-world.sh), read only at /metadata/aconfig/maps and boot in every
# process, as on a device (all domains may map these files; aconfigd's own directory of overrides, flags, stays its): without
# it an app's process reads no flag of the new storage (AconfigPackage: "package ... cannot be found on the device")
AC=$DW/metadata/aconfig
acb=(--ro-bind-try $AC/maps /metadata/aconfig/maps --ro-bind-try $AC/boot /metadata/aconfig/boot)   # natively (bwrap)
acf=(--sandbox-expose-path-ro=$AC/maps --sandbox-expose-path-ro=$AC/boot)                           # a portal sub-sandbox ...
acl() { mkdir -p /metadata/aconfig; ln -sfn $AC/maps /metadata/aconfig/maps; ln -sfn $AC/boot /metadata/aconfig/boot; }   # ... and its paths
# box.sh hal SOCK UID PROGRAM ARG...   a native process of the Android world (ahl.Hals): an unchanged program of the
# x86_64 device build (bionic) as uid UID (in a Flatpak: the user's), in a sandbox of its own with the device's layout:
# /system, /vendor and /apex of the device world, its linker configuration, its property area read only at
# /dev/__properties__, its log daemon, the broker's service manager socket SOCK for the process at
# /dev/socket/rpc_servicemanager; no network, nothing of the user.
if [ "$role" = hal ]; then
  P=$DW/props sock=$1 uid=$2; shift 2
  # A glibc program of the device world's host/ part (/host/...: the audio HAL on PipeWire, AHL draft 7.1 §7): a process of
  # the desktop's side as the bridges are, in this (the main) sandbox (§18), with the runtime's /usr and the world's host
  # libraries (its RUNPATH), AHL's own libraries for what it loads (libahl_pipewire), the desktop's PipeWire only where the
  # launcher names it (AHL_PIPEWIRE, never guessed), thread priorities through rtkit or the Realtime portal (libahlprio.so,
  # jni/prio.c); none of the device world's environment and no bionic preload. Its identity is the socket's (UID).
  if [ "${1#/host/}" != "$1" ]; then
    he=(PATH=/usr/bin LD_PRELOAD=$B/libahlprio.so LD_LIBRARY_PATH=$AHL_N/lib)
    [ -n "$AHL_PIPEWIRE" ] && he+=(PIPEWIRE_REMOTE=$AHL_PIPEWIRE)
    for v in DBUS_SYSTEM_BUS_ADDRESS DBUS_SESSION_BUS_ADDRESS; do [ -n "${!v}" ] && he+=("$v=${!v}"); done
    p=$DV$1; shift
    exec $B/spawn $sock - env -i "${he[@]}" $p "$@"
  fi
  # the GPU (render-server.sh): a native service of init's group graphics (AHL_HAL_GPU from ahl.Hals: SurfaceFlinger, the
  # composer, the allocator) gets a render server of its own instead of /dev/dri; natively it ends with this process, which
  # becomes the service's bwrap
  VS=; if [ -n "$AHL_HAL_GPU" ] && [ -z "$IN" ]; then
    . $B/render-server.sh; VS=$DW/venus/$(basename $sock .sock); render_server $VS || exit 1; export AHL_VENUS_SOCK=$VS/vtest
  fi
  # a native service's directory under /data that init.rc makes for it and that its command line names (keystore2's
  # /data/misc/keystore): its own, kept in the world's /data
  hd=(); for a in "$@"; do [ "${a#/data/}" != "$a" ] && mkdir -p $AHL_SYS${a#/data} && hd+=($a); done
  # a service init lets reach all of /data (capabilities DAC_OVERRIDE: artd, AHL_HAL_ALL_DATA from ahl.Hals): the world's /data
  # and the registry its /data/app points to
  ad=(); [ -n "$AHL_HAL_ALL_DATA" ] && ad=($(readlink -f $AHL_SYS) $(readlink -f $AHL_REG))
  # init's sockets of a service (rc "socket NAME", AHL_HAL_SOCKETS from ahl.Hals: netd.rc's dnsproxyd for ahl_resolv): it makes
  # them itself at /dev/socket/NAME (android_get_control_socket compares that path), so its /dev/socket is a directory of
  # the world's (DW/socket/init-SERVICE), and the world's /dev/socket/NAME points there; a service of init's group inet
  # (AHL_HAL_NET) has the network
  sd=; if [ -n "$AHL_HAL_SOCKETS" ]; then sv=$(basename $sock .sock); sd=$DW/socket/init-${sv#hal-}
    [ -z "$IN" ] && { mkdir -p $sd; for n in $AHL_HAL_SOCKETS; do ln -sfn ${sd##*/}/$n $DW/socket/$n; done; }; fi
  hn=(); [ -n "$AHL_HAL_NET" ] && hn=(--share-net)
  # the Codec2 HAL (AHL_HAL_VAAPI from ahl.Hals): its VA-API helper (native/vaapi.c, glibc, outside the HAL's sandbox with this
  # one's /dev/dri) is the GPU's side; it starts the HAL with the control socket at fd 9 (AHL_VAAPI_FD, aosp/vendor/ahl/hal/
  # codec2/ahl_vaapi.h) and ends with it. Without the variables of the device world (a bionic preload in a glibc process);
  # without the helper (AHL built without FFmpeg or libva) the HAL lists no decoders.
  va=(); [ -n "$AHL_HAL_VAAPI" ] && [ -z "$IN" ] && [ -x $AHL_N/bin/ahl_vaapi ] && va=(env -u LD_PRELOAD -u LD_LIBRARY_PATH $AHL_N/bin/ahl_vaapi 9)
  # init's environment of its services (device-world.sh: init.environ.rc's exports and derive_classpath's, init.rc load_exports):
  # artd and the dex2oat it runs read BOOTCLASSPATH and DEX2OATBOOTCLASSPATH from it
  ie=(); mapfile -t ie < $DW/environ
  # thread priorities without rights as in the broker (jni/prio_device.c, AHL draft 7.2 §5); with "capabilities CHOWN" (ahl.Hals)
  # also a change of owner the sandbox cannot represent succeeds without effect (jni/owner_device.c). System programs only: a
  # vendor process' linker namespace does not reach /system/lib64
  [ "${1#/vendor/}" = "$1" ] && ie+=(LD_PRELOAD=/system/lib64/libahl_d_prio.so${AHL_HAL_CHOWN:+:/system/lib64/libahl_d_owner.so})
  # the composer (AHL_HAL_DISPLAY from ahl.Hals): its display is the desktop (AHL draft 7.2 §8), the Wayland socket the broker
  # has (absent: no windows, as a display that is not connected), and the broker's sockets for the seat's input and the
  # desktop's actions on tasks (/dev/socket/desktop, device-world.sh)
  wl=; if [ -n "$AHL_HAL_DISPLAY" ]; then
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
    hb+=(--ro-bind $DV/apex /apex --ro-bind $DW/linkerconfig /linkerconfig --bind-try $DW/socket/logdw /dev/socket/logdw --dev-bind /dev/null /dev/hwbinder)
    hb+=("${acb[@]}" --ro-bind $P /dev/__properties__ --bind $sock /dev/socket/rpc_servicemanager --dev-bind-try /dev/udmabuf /dev/udmabuf --unshare-user --uid $uid --gid $uid)
    [ -n "$VS" ] && hb+=(--bind $VS/vtest /dev/socket/venus)
    [ -n "$AHL_HAL_DISPLAY" ] && hb+=(--bind $DW/socket/desktop /dev/socket/desktop)
    [ -n "$wl" ] && hb+=(--bind $wl /run/ahl/wayland)
    he=(); for v in "${ie[@]}"; do he+=(--setenv "${v%%=*}" "${v#*=}"); done   # after --clearenv (bwrap applies them in order)
    exec "${va[@]}" bwrap --die-with-parent --new-session --unshare-all "${hn[@]}" --cap-drop ALL "${hb[@]}" --clearenv --setenv PATH /system/bin:/vendor/bin "${he[@]}" "$@"
  elif [ -z "$IN" ]; then   # a portal sub-sandbox, in which this role runs again
    fs=(--sandbox --watch-bus --forward-fd=200); [ -n "${hn[*]}" ] || fs+=(--no-network); [ -n "$sd" ] && fs+=(--sandbox-expose-path=$sd)
    fs+=(--sandbox-expose-path-ro=$P "${acf[@]}" --forward-fd=5)
    # /dev/udmabuf (natively bound into each service): a portal sub-sandbox has no device but /dev/dri's with share-gpu, so
    # its descriptor, opened here (--device=dri gives the main sandbox the device), at /dev/udmabuf there (minigbm's buffers)
    [ -c /dev/udmabuf ] && exec 7<>/dev/udmabuf && fs+=(--forward-fd=7)
    fs+=(--sandbox-expose-path-ro=$DW/linkerconfig --sandbox-expose-path-ro=$DW/environ)
    # logd's socket: a hard link in a directory of its own (the world's /dev/socket has the init sockets of every service)
    [ -S $DW/socket/logdw ] && mkdir -p $DW/logdw && { [ -S $DW/logdw/logdw ] || ln -L $DW/socket/logdw $DW/logdw/logdw; } && fs+=(--sandbox-expose-path=$DW/logdw)
    [ -n "$VS" ] && fs+=(--sandbox-expose-path=$VS)
    [ -n "$AHL_HAL_DISPLAY" ] && fs+=(--sandbox-expose-path=$DW/socket/desktop)
    [ -n "$wl" ] && fs+=(--sandbox-flag=share-display "--env=WAYLAND_DISPLAY=$wl")
    for a in "${hd[@]}"; do fs+=(--sandbox-expose-path=$AHL_SYS${a#/data}); done
    for a in "${ad[@]}"; do fs+=(--sandbox-expose-path=$a); done
    for v in $(compgen -e | grep '^AHL_'); do fs+=("--env=$v=${!v}"); done
    [ -n "${va[*]}" ] && fs+=(--forward-fd=9)
    exec "${va[@]}" $B/spawn $sock - --retry flatpak-spawn "${fs[@]}" /bin/bash $B/box.sh $role-in "${ARGS[@]}"
  fi
  echo >&200   # it began (spawn --retry); the device's paths as symlinks in the sub-sandbox's own root and /dev
  ulimit -Sn $(h=$(ulimit -Hn); [ "$h" = unlimited ] || [ $h -gt 32768 ] && echo 32768 || echo $h)   # init.rc's, as device-world.sh (the portal's limits, not the broker's)
  ln -sfn $DV/system /system; ln -sfn $DV/vendor /vendor; ln -sfn $P /dev/__properties__; acl
  ln -sfn $DV/apex /apex; ln -sfn $DW/linkerconfig /linkerconfig
  for a in "${hd[@]}"; do mkdir -p ${a%/*} && ln -sfn $AHL_SYS${a#/data} $a; done
  [ -n "${ad[*]}" ] && ln -sfn ${ad[0]} /data
  # the HAL dies with the broker, as natively (--die-with-parent): fd 200 ends once the broker's spawn is gone; this
  # shell then ends the HAL (and, if the HAL ended first, the read). The shell's end alone does not: the sandbox's init
  # (bwrap) stays while any process of it is left. The portal's --watch-bus does not do it either: it misses a spawn whose
  # bus ends first, a sub-sandbox outlives the portal, and where it acts it kills only this shell: spawn's parent-death
  # signal takes the HAL along then.
  [ -n "$sd" ] && ln -sfn $sd /dev/socket   # its sockets (above)
  mkdir -p /dev/socket && ln -sfn /proc/self/fd/5 /dev/socket/rpc_servicemanager
  ln -sfn /dev/null /dev/hwbinder; [ -S $DW/logdw/logdw ] && ln -sfn $DW/logdw/logdw /dev/socket/logdw   # as above (no HIDL services); logd
  [ -e /proc/self/fd/7 ] && ln -sfn /proc/self/fd/7 /dev/udmabuf   # its descriptor (above)
  [ -n "$AHL_VENUS_SOCK" ] && ln -sfn $AHL_VENUS_SOCK /dev/socket/venus   # its render server (above)
  [ -n "$AHL_HAL_DISPLAY" ] && ln -sfn $DW/socket/desktop /dev/socket/desktop   # the composer's (above)
  # Every process of the sub-sandbox ends with this shell (kill -1 in its own pid namespace), also when the portal's
  # --watch-bus signals the shell alone (FLAT2)
  trap 'kill -KILL -1 2> /dev/null' EXIT INT TERM HUP
  $B/spawn - - env -i PATH=/system/bin:/vendor/bin "${ie[@]}" "$@" 200>&- &
  read -r -u 200 &
  wait -n; exit
fi
# box.sh appzygote PACKAGE UID SOCK   (ahl.SystemZygote) the app's sandbox with AOSP's zygote in
# the device ART (app_process64 -Xzygote, AHL draft 7.2 §3, §4), unchanged; every process of the app is forked from it on
# ActivityManagerService's requests, which ahl.SystemZygote hands on to /dev/socket/zygote of this sandbox. The device's
# layout as for a native service (/system, /vendor, /apex, the linker configuration, the property area read only, logd),
# the app's broker socket SOCK as its service manager, its data at /data (code as the PackageManagerService installed it:
# AHL_APP_CODE), the world's app partition /product (the WebView provider, the starter app: device-world.sh) and /system_ext as the
# link into /system it is in the world (the class loader of an app of the system's partitions asks for it), its own render server at /dev/socket/venus
# (graphics: Venus, §11), only the app's uid mapped, no capabilities. The broker sockets of the app's isolated processes,
# one per isolated uid, at /dev/socket/isolated/UID (ahl.SystemZygote: SOCK without .sock, .iso). libahl_d_appzygote: what
# the sandbox refuses of the zygote's specialization, init's sockets, and an isolated process' confinement.
# /data/system holds the broker's socket unsolzygotesocket (ahl.SystemZygote reportExits: the zygote's reports of its
# children's ends), read only for the app natively.
# A privileged or platform-signed app (AHL_APP_STAGED=1 from ahl.SystemZygote) sees /data/app read only, the sessions' staging
# directories in it: on a device SELinux gives them to priv_app and platform_app (AOSP's PackageInstaller reads a session's APK
# by its path).
# The packages of the system's partitions share one sandbox and one zygote, as on a device (AHL_APP_SHARED from
# ahl.SystemZygote: the file with their names; PACKAGE is the sandbox' name, UID its number, SOCK the directory of the broker
# sockets of its uids, one per uid, at /dev/socket/uid): the zygote under the system's uid, every listed package's data of
# user 0, the network and /data/app as above. libahl_d_appzygote (AHL_UIDS) gives each process the uid it was forked for and
# its socket. The packages in it are not kept apart from each other (NAMED DEVIATION, ahl.SystemZygote).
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
  pkg=$1 uid=$2 sock=$3; d=$AHL_APPS/$pkg; base=${sock%.sock}; muid=$uid; SH=(); PK=()
  if [ -n "$AHL_APP_SHARED" ]; then base=${sock%.uid}; muid=1000; SH=(AHL_UIDS=1); [ -n "$IN" ] || mapfile -t PK < "$AHL_APP_SHARED"; fi   # the list: outside (the sub-sandbox does not show it)
  S=$base.dev
  ENV=(); while read -r k n v; do [ "$k" = export ] && ENV+=("$n=$v"); done < $DV/init.environ.rc
  while read -r k n v; do [ "$k" = export ] && ENV+=("$n=$v"); done < $DW/classpath.env
  SDKV=(); [ -n "$AHL_SDK" ] && SDKV=(AHL_SDK=$AHL_SDK AHL_RELEASE=$AHL_RELEASE)   # the Android version the app sees (ahl.SystemZygote)
  if [ -n "$IN" ]; then   # the portal sub-sandbox (below): its paths, then the zygote as natively
    echo >&200   # it began (spawn --retry)
    ulimit -Sn $(h=$(ulimit -Hn); [ "$h" = unlimited ] || [ $h -gt 32768 ] && echo 32768 || echo $h)   # init.rc's, as device-world.sh (the portal's limits, not the broker's)
    ln -sfn $DV/system /system; ln -sfn $DV/vendor /vendor; ln -sfn $DW/product /product; ln -sfn $DV/apex /apex; ln -sfn $DV/system/system_ext /system_ext
    ln -sfn $DW/linkerconfig /linkerconfig; ln -sfn $DW/props /dev/__properties__; ln -sfn /dev/null /dev/hwbinder; acl
    ln -sfn $S /dev/socket; ln -sfn $d/root /data; cd /
    for f in /proc/$$/fd/*; do n=${f##*/}; [ $n -gt 2 ] && [ $n != 200 ] && [ $n != 255 ] && [ -e $f ] && exec {n}>&-; done   # nothing inherited reaches the zygote
    $B/spawn - - env -i PATH=/system/bin:/vendor/bin "${ENV[@]}" "${SDKV[@]}" "${SH[@]}" LD_PRELOAD=/system/lib64/libahl_d_appzygote.so AHL_ZYGOTE_SOCKETS=1 \
      AHL_UID=$muid AHL_WORLD=$DV /system/bin/app_process64 -Xzygote /system/bin --zygote --socket-name=zygote < /dev/null > /dev/null 2>&1 200>&- &
    read -r -u 200 &   # it ends with the broker (box.sh hal)
    # then the app's processes as well: forked by the zygote, they would keep the sub-sandbox (its bwrap) alive; this
    # sandbox's pid namespace is the app's alone. Also when the portal's --watch-bus signals this shell alone (FLAT2)
    trap 'kill -KILL -1 2> /dev/null' EXIT INT TERM HUP
    wait -n; exit
  fi
  mkdir -p $d/root/app $d/root/user/0 $d/root/user_de/0 $d/root/dalvik-cache $d/root/misc $d/ce $d/de
  . $B/render-server.sh; render_server $DW/venus/app-$uid || exit 1
  if [ -n "$FP" ]; then
    [ ${#PK[@]} = 0 ] && for l in user/0 user_de/0; do t=$d/ce; [ $l = user_de/0 ] && t=$d/de; [ -d $d/root/$l/$pkg ] && [ ! -L $d/root/$l/$pkg ] && rmdir $d/root/$l/$pkg; ln -sfn $t $d/root/$l/$pkg; done
    fs=(--sandbox --watch-bus --expose-pids --forward-fd=200 --sandbox-expose-path=$S --sandbox-expose-path=$d
        --sandbox-expose-path-ro=$DW/props --sandbox-expose-path-ro=$DW/linkerconfig --sandbox-expose-path-ro=$DW/product --sandbox-expose-path-ro=$DW/classpath.env "${acf[@]}")
    rm -rf $S; mkdir -p $S; ln $DW/venus/app-$uid/vtest $S/venus
    if [ ${#PK[@]} = 0 ]; then ln $sock $S/rpc_servicemanager; else ln -s $sock $S/uid; mkdir $S/rpc_servicemanager; fs+=(--sandbox-expose-path=$sock)
      for p in "${PK[@]}"; do mkdir -p $AHL_APPS/$p/ce $AHL_APPS/$p/de; ln -sfn $AHL_APPS/$p/ce $d/root/user/0/$p; ln -sfn $AHL_APPS/$p/de $d/root/user_de/0/$p; fs+=(--sandbox-expose-path=$AHL_APPS/$p); done; fi
    [ -S $DW/socket/logdw ] && ln -L $DW/socket/logdw $S/logdw
    if [ "$AHL_APP_STAGED" = 1 ]; then rm -rf $d/root/app; ln -sfn $AHL_REG $d/root/app; fs+=(--sandbox-expose-path-ro=$AHL_REG)
    elif [ -n "$AHL_APP_CODE" ]; then mkdir -p $d/root/app/${AHL_APP_CODE%/*}; ln -sfn $AHL_REG/$AHL_APP_CODE $d/root/app/$AHL_APP_CODE; fs+=(--sandbox-expose-path-ro=$AHL_REG/$AHL_APP_CODE); fi
    if [ -d $base.iso ]; then ln -s $base.iso $S/isolated; fs+=(--sandbox-expose-path=$base.iso); fi
    if [ "$AHL_APP_NET" = 1 ]; then [ -S $DW/socket/dnsproxyd ] && ln -L $DW/socket/dnsproxyd $S/dnsproxyd; else fs+=(--no-network); fi
    for v in $(compgen -e | grep '^AHL_'); do fs+=("--env=$v=${!v}"); done
    exec $B/spawn - - --retry flatpak-spawn "${fs[@]}" /bin/bash $B/box.sh appzygote-in "${ARGS[@]}"
  fi
  data=(--bind $d/ce /data/user/0/$pkg --bind $d/de /data/user_de/0/$pkg) sm=(--bind $sock /dev/socket/rpc_servicemanager)
  if [ ${#PK[@]} = 0 ]; then mkdir -p $d/root/user/0/$pkg $d/root/user_de/0/$pkg
  else data=() sm=(--bind $sock /dev/socket/uid --dir /dev/socket/rpc_servicemanager)   # the name libbinder looks for (ProcessState::init: is there a service manager socket); each process connects to its uid's (libahl_d_appzygote)
    for p in "${PK[@]}"; do mkdir -p $AHL_APPS/$p/ce $AHL_APPS/$p/de $d/root/user/0/$p $d/root/user_de/0/$p; data+=(--bind $AHL_APPS/$p/ce /data/user/0/$p --bind $AHL_APPS/$p/de /data/user_de/0/$p); done; fi
  net=() dns=(); [ "$AHL_APP_NET" = 1 ] && net=(--share-net) dns=(--bind-try $DW/socket/dnsproxyd /dev/socket/dnsproxyd)
  code=(); [ -n "$AHL_APP_CODE" ] && { mkdir -p $d/root/app/$AHL_APP_CODE; code=(--ro-bind $AHL_REG/$AHL_APP_CODE /data/app/$AHL_APP_CODE); }
  [ "$AHL_APP_STAGED" = 1 ] && code=(--ro-bind $AHL_REG /data/app)
  iso=(); [ -d $base.iso ] && iso=(--bind $base.iso /dev/socket/isolated)
  NE=(); for v in "${ENV[@]}"; do NE+=(--setenv "${v%%=*}" "${v#*=}"); done
  exec bwrap --die-with-parent --new-session --unshare-all --cap-drop ALL --unshare-user --uid $muid --gid $muid "${net[@]}" \
    --ro-bind $DV/system /system --ro-bind $DV/vendor /vendor --ro-bind $DW/product /product --ro-bind $DV/apex /apex --symlink system/system_ext /system_ext --ro-bind $DW/linkerconfig /linkerconfig \
    --proc /proc --dev /dev --dev-bind /dev/null /dev/hwbinder --dev-bind-try /dev/udmabuf /dev/udmabuf --ro-bind $DW/props /dev/__properties__ "${acb[@]}" \
    --bind $d/root /data --ro-bind-try $d/root/system /data/system "${code[@]}" "${data[@]}" \
    "${sm[@]}" --bind-try $DW/socket/logdw /dev/socket/logdw --bind $DW/venus/app-$uid/vtest /dev/socket/venus "${dns[@]}" "${iso[@]}" \
    --chdir / --clearenv --setenv PATH /system/bin:/vendor/bin "${NE[@]}" --setenv LD_PRELOAD /system/lib64/libahl_d_appzygote.so \
    --setenv AHL_ZYGOTE_SOCKETS 1 ${AHL_APP_SHARED:+--setenv AHL_UIDS 1} ${AHL_SDK:+--setenv AHL_SDK $AHL_SDK --setenv AHL_RELEASE $AHL_RELEASE} /system/bin/app_process64 -Xzygote /system/bin --zygote --socket-name=zygote < /dev/null > /dev/null 2>&1
fi
# box.sh am [cmd] COMMAND...   the shell client (ahl.Shell, AHL draft 7.2 §4): app_process64 of the device world with
# broker.dex, in a sandbox of its own with the device's layout as a native service has it (/system, /vendor, /apex, the
# linker configuration, the property area read only, logd), uid 2000 (in a Flatpak as libahl_d_appzygote reports it:
# the portal maps no uid), no network, nothing of the user. Its /data is the directory R/shell, where the broker puts the
# shell's socket (ahl.Broker: /data/broker.sock), the client's service manager at /dev/socket/rpc_servicemanager as for
# every process of the world (libbinder without kernel binder). Standard input and output and the
# exit status are the command's; 69: there is no broker, or it ended meanwhile (ahl.D).
if [ "$role" = am ]; then
  [ "$1" = cmd ] && shift
  SH=$R/shell; mapfile -t ie < <(cat $DW/environ 2> /dev/null)
  cl=(/system/bin/app_process64 -Djava.class.path=$B/broker.dex /system/bin ahl.D shell "$@")
  se=(); for v in AHL_START_SDK AHL_START_SIZE AHL_START_DEBUG AHL_START_ACTIVATION; do [ -n "${!v}" ] && se+=("$v=${!v}"); done   # of this start (ahl.Shell.launch)
  if [ -z "$IN" ]; then
    exec 9> $R/cmd.lock; flock -s 9   # the broker does not end meanwhile (ahl.DeviceLife)
    mkdir -p $SH
    # the command that started the broker (apk-starter: AHL_WAIT): until that one serves, or failed
    if [ -n "$AHL_WAIT" ]; then for i in $(seq 600); do [ -S $SH/broker.sock ] || [ -e $SH/failed ] && break; sleep 0.05; done; fi
    [ -e $SH/failed ] && exit 1
    [ -S $SH/broker.sock ] || { echo "box.sh: no broker ($SH/broker.sock)" >&2; exit 69; }
    mapfile -t ie < $DW/environ
    if [ -n "$FP" ]; then
      fs=(--sandbox --watch-bus --no-network --forward-fd=200 --sandbox-expose-path=$SH --sandbox-expose-path-ro=$DW/props
          --sandbox-expose-path-ro=$DW/linkerconfig --sandbox-expose-path-ro=$DW/environ "${acf[@]}")
      [ -S $DW/logdw/logdw ] && fs+=(--sandbox-expose-path=$DW/logdw)   # logd's socket in a directory of its own (role hal)
      for v in $(compgen -e | grep '^AHL_'); do fs+=("--env=$v=${!v}"); done
      exec $B/spawn - - --retry flatpak-spawn "${fs[@]}" /bin/bash $B/box.sh am-in "${ARGS[@]}"
    fi
    ne=(); for v in "${ie[@]}" "${se[@]}"; do ne+=(--setenv "${v%%=*}" "${v#*=}"); done
    exec bwrap --die-with-parent --unshare-all --cap-drop ALL --unshare-user --uid 2000 --gid 2000 \
      --ro-bind $DV/system /system --ro-bind $DV/vendor /vendor --ro-bind $DV/apex /apex --ro-bind $DW/linkerconfig /linkerconfig \
      --proc /proc --dev /dev --dev-bind /dev/null /dev/hwbinder --ro-bind $DW/props /dev/__properties__ "${acb[@]}" \
      --bind-try $DW/socket/logdw /dev/socket/logdw --ro-bind $B $B --bind $SH /data --bind $SH/broker.sock /dev/socket/rpc_servicemanager \
      --chdir / --clearenv --setenv PATH /system/bin "${ne[@]}" "${cl[@]}"
  fi
  echo >&200; exec 200>&-   # it began (spawn --retry)
  ln -sfn $DV/system /system; ln -sfn $DV/vendor /vendor; ln -sfn $DV/apex /apex; ln -sfn $DW/linkerconfig /linkerconfig
  ln -sfn $DW/props /dev/__properties__; ln -sfn /dev/null /dev/hwbinder; ln -sfn $SH /data; acl
  mkdir -p /dev/socket; ln -sfn /data/broker.sock /dev/socket/rpc_servicemanager; [ -S $DW/logdw/logdw ] && ln -sfn $DW/logdw/logdw /dev/socket/logdw
  cd /; exec env -i PATH=/system/bin "${ie[@]}" "${se[@]}" LD_PRELOAD=/system/lib64/libahl_d_appzygote.so AHL_UID=2000 "${cl[@]}"
fi
echo "box.sh: role?" >&2; exit 2
