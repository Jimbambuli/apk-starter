#!/bin/bash
# device-world.sh: the Android world and its broker (AHL draft 7.2 §4, §18 variant A), as apk-starter starts it, in a sandbox
# whose root and /dev are a writable tmpfs (the Flatpak's; natively the test sandbox of tests/smoke/device.sh); AHL has init's
# role there. The device world (components/device.sh) is read only at $AHL_TREE/device
# (/app/ahl/device); its fixed paths become symlinks in this sandbox's root and /dev: /system, /vendor, /apex, /product,
# /system_ext, /linkerconfig, /data, /dev/__properties__, /dev/socket. Then init's steps: the property service, the log daemon
# (AOSP's logd), derive_classpath, working directory /, and the broker in the device build's ART (app_process64). The sandbox
# ends with the broker: a Flatpak sandbox lives while any of its processes does (FW1).
set -e
T=${AHL_TREE:?}; DV=$(readlink -f $T/device); B=$(readlink -f $T/broker)
# init.rc's "setrlimit nofile 32768 32768" (within the hard limit), which every process of the world inherits: a desktop
# session's soft limit is 1024, which system_server passes at boot (~800 descriptors in the Flatpak); at the limit the
# bionic linker answers EMFILE with "library ... not found" (hwui's RenderThread: "couldn't load system EGL wrapper
# libraries", the broker aborts; FLAT2 f3); the broker also has the sessions of all of them (RPC binder:
# 2 x RpcSession::kConnections descriptors per process)
ulimit -Sn $(h=$(ulimit -Hn); [ "$h" = unlimited ] || [ $h -gt 32768 ] && echo 32768 || echo $h)
. $B/layout.sh; ahl_layout ${AHL_HOME:?}
V=$AHL_RUN/device; rm -rf $V; mkdir -p $V/props $V/socket/desktop $V/home $V/linkerconfig $V/product; chmod 700 $V
log() { echo "device-world: $*" >&2; }
# Each of them is a directory (a mount point) on a device: the broker's AHL_PATHS (below, jni/ahlpath.c) names them all
PATHS=
world_link() { ln -s $1 $2 || { log "cannot make $2 (the root or /dev of this sandbox is not writable)"; exit 2; }; PATHS=$PATHS${PATHS:+:}$2=$(readlink -f $1); }
for l in "$DV/system /system" "$DV/vendor /vendor" "$DV/apex /apex" "$V/product /product" "$DV/system/system_ext /system_ext" \
         "$V/linkerconfig /linkerconfig" "$V/props /dev/__properties__" "$V/socket /dev/socket"; do world_link $l; done
PATHS=$PATHS:/product=$(readlink -f $DV/system/product)   # /product's files are links into the system's (cp -rs below)
# /product as the device build's, plus the starter app as a privileged app of it (a device's own installer and launcher):
# the PackageManager scans it with the system's apps, its privileged permissions from its privapp-permissions file. The
# links name the files by their device path (/system/product), so an app's sandbox (box.sh appzygote) shows this /product too
cp -rs /system/product/. $V/product/; S=${AHL_STARTER_APK:-$T/starter/apk-starter.apk}
if [ -f $S ]; then mkdir -p $V/product/priv-app/ApkStarter $V/product/etc/permissions; cp -p $S $V/product/priv-app/ApkStarter/ApkStarter.apk   # -p: its time stays (PackageManager takes another time for a changed package and collects its certificates again)
  cp $B/etc/permissions/privapp-permissions-apkstarter.xml $V/product/etc/permissions/; fi
# init.rc's directories of /data the services expect (post-fs-data: FontManagerService's updatable fonts)
mkdir -p $AHL_REG $AHL_APPS $AHL_SYS/system $AHL_SYS/tombstones $AHL_SYS/dalvik-cache $AHL_SYS/fonts/files $AHL_SYS/fonts/config $AHL_STORE $AHL_LOG $AHL_RUN/sock $AHL_RUN/shell
[ -e $AHL_SYS/app ] || ln -s $AHL_REG $AHL_SYS/app
world_link $AHL_SYS /data
# the linker configuration of the world, plus the real path of /data (the world's own real paths are in it already)
cp -r $DV/linkerconfig/. $V/linkerconfig/; chmod -R u+w $V/linkerconfig
for f in $V/linkerconfig/ld.config.txt $V/linkerconfig/*/ld.config.txt; do [ -f "$f" ] || continue
  sed -E -i 's#^(namespace\.[^ ]+\.permitted\.paths) *\+?= */data(/.*)?$#&\n\1 += '$(readlink -f /data)'\2#' $f; done
# An APEX's program finds its configuration (/linkerconfig/APEX/ld.config.txt) by its path under /apex, which the linker takes
# from /proc/self/exe: in a sandbox whose /apex is a symlink (a portal sub-sandbox, box.sh hal) that is the world's real path,
# and the linker reads the general file. So that file has every APEX's section too, chosen by its dir. line (realpath-resolved
# by the linker as the others): artd, the media and audio APEXes' services then link as natively (box.sh binds /apex there)
d=; c=; for f in $V/linkerconfig/*/ld.config.txt; do [ -f "$f" ] || continue
  d+=$(grep '^dir\.' $f)$'\n'; c+=$(grep -v '^dir\.' $f)$'\n'; done
[ -n "$d" ] && { printf '%s' "$d"; cat $V/linkerconfig/ld.config.txt; printf '%s' "$c"; } > $V/linkerconfig/ld.config.all && mv $V/linkerconfig/ld.config.all $V/linkerconfig/ld.config.txt
# init's property loading (build.prop files in init's order, later values win; AHL's own fixed values are the product's:
# aosp/vendor/ahl/product/ahl_x86_64.mk; what the tree is built from, ro.ahl.build.*: bau's data/build.prop) and what init
# and servicemanager set at run time
{ cat $DV/system/build.prop $DV/vendor/build.prop $DV/system/product/etc/build.prop $DV/system/system_ext/etc/build.prop $T/data/build.prop 2>/dev/null || true
  printf '%s\n' ro.property_service.version=2 servicemanager.ready=true; } > $V/props0.txt
{ cat $V/props0.txt; for k in cpu.abilist cpu.abilist32 cpu.abilist64 brand device manufacturer model name; do
  for part in product odm vendor system_ext system; do v=$(sed -n "s/^ro.$part.product.$k=//p" $V/props0.txt | tail -1); [ -n "$v" ] && { echo "ro.product.$k=$v"; break; }; done; done; } > $V/props1.txt
# init's fingerprints (property_service.cpp: ro.build.fingerprint and ro.<partition>.build.fingerprint, where the build.prop
# has none, from brand/name/device:release/id/incremental:type/tags of that partition)
g() { sed -n "s/^$1=//p" $V/props1.txt | tail -1; }
for part in "" system vendor product system_ext odm; do p=${part:+$part.}
  [ -n "$(g ro.${p}build.fingerprint)" ] || [ -z "$(g ro.${p}build.id)" ] && continue
  echo "ro.${p}build.fingerprint=$(g ro.product.${p}brand)/$(g ro.product.${p}name)/$(g ro.product.${p}device):$(g ro.${p}build.version.release_or_codename)/$(g ro.${p}build.id)/$(g ro.${p}build.version.incremental):$(g ro.${p}build.type)/$(g ro.${p}build.tags)"
done >> $V/props1.txt
# the system's language is the desktop's (AndroidRuntime's readLocale: persist.sys.locale, which init loads on a device from
# the persistent properties): LANGUAGE's first entry where LC_ALL, LC_MESSAGES or LANG name a locale, else that locale; none
# for C/POSIX (the device build's ro.product.locale then)
posix_tag() { local v=${1%%[.@]*}; [ -n "$v" ] && [ "$v" != C ] && [ "$v" != POSIX ] && echo ${v//_/-}; }
loc=$(posix_tag "${LC_ALL:-${LC_MESSAGES:-$LANG}}") || loc=
if [ -n "$loc" ]; then for l in ${LANGUAGE//:/ }; do t=$(posix_tag $l) && { loc=$t; break; }; done; echo persist.sys.locale=$loc >> $V/props1.txt; fi
# the system's time zone is the desktop's (bionic's tzset and AOSP's time zone detector read persist.sys.timezone, which init
# loads on a device from the persistent properties): an Olson name in TZ, else the zone /etc/localtime links to; none: GMT
tz=${TZ#:}; [[ $tz = */* && $tz != /* ]] || { tz=$(readlink -f /etc/localtime 2>/dev/null) && tz=${tz#*/zoneinfo/}; } || tz=
[[ $tz = */* && $tz != /* ]] && echo persist.sys.timezone=$tz >> $V/props1.txt
# the patch levels the KeyMint HAL reports (on a device: the vendor build.prop and the bootloader's bootconfig): the system's
{ v=$(g ro.build.version.security_patch); [ -n "$(g ro.vendor.build.security_patch)" ] || echo "ro.vendor.build.security_patch=$v"
  [ -n "$(g ro.vendor.boot_security_patch)" ] || echo "ro.vendor.boot_security_patch=$v"; } >> $V/props1.txt
# init's ro.vendor.api_level (property_initialize_ro_vendor_api_level), where the vendor build.prop has none: the lower of
# the board's (ro.board.api_level, if ro.board.first_api_level is set) and the product's first api level as a vendor api
# level (AVendorSupport_getVendorApiLevelOf: up to 34 the same, from 35 on 202404, 202504, ...); Codec2 reads it (P010)
[ -n "$(g ro.vendor.api_level)" ] || { f=$(g ro.product.first_api_level); f=${f:-$(g ro.build.version.sdk)}
  [ -n "$f" ] && [ "$f" -ge 35 ] && f=$(( 202404 + (f - 35) * 100 ))
  b=; [ -n "$(g ro.board.first_api_level)" ] && { b=$(g ro.board.api_level); b=${b:-$(g ro.board.first_api_level)}; }
  [ -n "$b" ] && { [ -z "$f" ] || [ "$b" -lt "$f" ]; } && f=$b
  [ -n "$f" ] && echo "ro.vendor.api_level=$f"; } >> $V/props1.txt
awk -F= '/^[^#].*=/{k=$1; if(!(k in v)) o[++n]=k; v[k]=$0} END{for(i=1;i<=n;i++) print v[o[i]]}' $V/props1.txt > $V/props.txt
cd /
env -i PATH=/system/bin /system/bin/ahl_property_area serve < $V/props.txt 2>> $AHL_LOG/device.log & PS=$!
for i in $(seq 50); do [ -S /dev/socket/property_service ] && break; sleep 0.1; done
[ -S /dev/socket/property_service ] || { log "no property service"; exit 1; }
ln -s property_service /dev/socket/property_service_for_system
ENV=(); while read -r k n v; do [ "$k" = export ] && ENV+=("$n=$v"); done < $DV/init.environ.rc
E0=(env -i PATH=/system/bin HOME=$V/home "${ENV[@]}")
env -i PATH=/system/bin /system/bin/logd 2>> $AHL_LOG/device.log &
"${E0[@]}" /apex/com.android.sdkext/bin/derive_classpath $V/classpath.env 2>> $AHL_LOG/device.log
# aconfigd.rc: the flag storage the services read (/metadata/aconfig; platform-init for the system's flags, init for the
# mainline modules')
mkdir -p $V/metadata/aconfig/flags $V/metadata/aconfig/maps $V/metadata/aconfig/boot; world_link $V/metadata /metadata
"${E0[@]}" /system/bin/aconfigd-system platform-init 2>> $AHL_LOG/device.log || log "aconfigd-system platform-init: rc $?"
"${E0[@]}" /apex/com.android.configinfrastructure/bin/aconfigd-mainline init 2>> $AHL_LOG/device.log || log "aconfigd-mainline init: rc $?"
CP=(); while read -r k n v; do [ "$k" = export ] && CP+=("$n=$v"); done < $V/classpath.env
# init's environment, which its services inherit (box.sh hal)
printf '%s\n' "${ENV[@]}" "${CP[@]}" > $V/environ
# every process finds its own service manager socket at the same path: fd 5 (AHL draft 7.1 §5, §18); libbinder 0007 goes on
# without kernel binder where it exists. The broker is the service manager itself: its fd 5 only marks the path.
: > $V/marker; ln -s /proc/self/fd/5 /dev/socket/rpc_servicemanager
# the broker keeps the environment it was started with: the desktop session (WAYLAND_DISPLAY, XDG_RUNTIME_DIR, the session
# bus, the language) and AHL_*; on top the device's init environment; no glibc loader variables (the bionic linker reads
# LD_PRELOAD and LD_LIBRARY_PATH too). Preloaded for the broker alone (AHL_PRELOAD_ONCE): thread priorities without rights
# (libahl_d_prio, AHL draft 7.2 §5), and the world's symlinks above with /data/app (the registry) as the mount points they
# are on a device (AHL_PATHS, jni/ahlpath.c: realpath of a path in them stays under them; StorageManager.getUuidForPath
# compares canonical paths with /data: PackageInstallerService's sessions; the PackageManager scans the APEXes' apps from
# canonical partition paths, and ConnectivityService takes its resources app only from /apex/com.android.tethering/).
# PATH: the broker starts glibc helpers (box.sh: app sandboxes, native services), which use the host's or runtime's /usr/bin.
# the GPU of system_server's own windows (hwui's RenderThread, as in group graphics on a device): a render server of its own
# (render-server.sh), at /dev/socket/venus
. $B/render-server.sh; render_server $V/venus || exit 1; ln -s $V/venus/vtest /dev/socket/venus
env -u LD_LIBRARY_PATH LD_PRELOAD=/system/lib64/libahl_d_prio.so AHL_PRELOAD_ONCE=1 AHL_PATHS=$PATHS:/data/app=$(readlink -f $AHL_REG) HOME=$V/home "${ENV[@]}" "${CP[@]}" \
  PATH=/usr/bin:/system/bin AHL_B=$B AHL_N=$(readlink -f $T/own) \
  /system/bin/app_process64 -Djava.class.path=$B/broker.dex /system/bin ahl.D broker $AHL_RUN/sock 5< $V/marker &
bp=$!; wait -n $bp $PS || true
# init's shutdown: the property service ends with sys.powerctl (ShutdownThread's last step, `apk-starter stop`); then the
# broker gets SIGTERM, as init sends its services, and 5 s
if kill -0 $bp 2> /dev/null; then log "sys.powerctl: the broker ends"; kill -TERM $bp; for i in $(seq 50); do kill -0 $bp 2> /dev/null || break; sleep 0.1; done; fi
log "the broker ended, ending the sandbox"
# A portal sub-sandbox with its pid namespace inside this one (flatpak-spawn --expose-pids: an app's, box.sh appzygote)
# ends by itself now (its spawn is gone: fd 200), and its bwrap reports that to the bwrap outside that waits for it. Killed
# from here, its bwrap cannot: the one outside waited for ever, an orphan of the user's session (FLAT2 f1, f2). At most 5 s
ns=$(readlink /proc/self/ns/pid)
for i in $(seq 50); do o=; for p in /proc/[0-9]*/ns/pid; do q=$(readlink $p 2> /dev/null) && [ "$q" != "$ns" ] && o=1 && break; done; [ -z "$o" ] && break; sleep 0.1; done
kill -KILL -1 2> /dev/null || true   # every process of this sandbox's pid namespace, not this shell
