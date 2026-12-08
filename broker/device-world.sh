#!/bin/bash
# device-world.sh: the broker in the device ART (AHL draft 7.1 §4, §18 variant A), as apk-starter starts it, in a sandbox
# whose root and /dev are a writable tmpfs (the Flatpak's; natively the test sandbox of tests/smoke/device.sh); AHL has init's
# role there. The device world (components/device.sh) is read only at $AHL_TREE/device
# (/app/ahl/device); its fixed paths become symlinks in this sandbox's root and /dev: /system, /vendor, /apex, /product,
# /system_ext, /linkerconfig, /data, /dev/__properties__, /dev/socket. Then init's steps: the property service, the log daemon
# (AOSP's logd), derive_classpath, working directory /, and the broker in the device build's ART (app_process64). The sandbox
# ends with the broker: a Flatpak sandbox lives while any of its processes does (FW1).
set -e
T=${AHL_TREE:?}; DV=$(readlink -f $T/device); B=$(readlink -f $T/broker)
. $B/layout.sh; ahl_layout ${AHL_HOME:?}
V=$AHL_RUN/device; rm -rf $V; mkdir -p $V/props $V/socket $V/home $V/dexopt $V/linkerconfig $V/product; chmod 700 $V
log() { echo "device-world: $*" >&2; }
for l in "$DV/system /system" "$DV/vendor /vendor" "$DV/apex /apex" "$V/product /product" "$DV/system/system_ext /system_ext" \
         "$V/linkerconfig /linkerconfig" "$V/props /dev/__properties__" "$V/socket /dev/socket"; do
  ln -s $l || { log "cannot make ${l#* } (the root or /dev of this sandbox is not writable)"; exit 2; }; done
# /product as the device build's, plus the starter app as a privileged app of it (a device's own installer and launcher):
# the PackageManager scans it with the system's apps, its privileged permissions from its privapp-permissions file
cp -rs $DV/system/product/. $V/product/; S=${AHL_STARTER_APK:-$T/starter/apk-starter.apk}
if [ -f $S ]; then mkdir -p $V/product/priv-app/ApkStarter $V/product/etc/permissions; cp $S $V/product/priv-app/ApkStarter/ApkStarter.apk
  cp $B/etc/permissions/privapp-permissions-apkstarter.xml $V/product/etc/permissions/; fi
# init.rc's directories of /data the services expect (post-fs-data: FontManagerService's updatable fonts)
mkdir -p $AHL_REG $AHL_APPS $AHL_SYS/system $AHL_SYS/tombstones $AHL_SYS/dalvik-cache $AHL_SYS/fonts/files $AHL_SYS/fonts/config $AHL_STORE $AHL_LOG $AHL_RUN/sock $AHL_RUN/shell
[ -e $AHL_SYS/app ] || ln -s $AHL_REG $AHL_SYS/app; [ -f $AHL_REG/packages.conf ] || : > $AHL_REG/packages.conf
ln -s $AHL_SYS /data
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
# init's property loading (build.prop files in init's order, later values win) and what AHL sets as init: no kernel binder,
# no HIDL, ashmem over memfd, logd without kernel log and audit readers (no CAP_SYSLOG/AUDIT_CONTROL, logd main.cpp:91-106);
# graphics (AHL draft 7.2 §11): buffers from minigbm (memfd + udmabuf; Mesa finds them through its gralloc0 module), GLES
# over ANGLE, Vulkan from Mesa's Venus over vtest to the process's own render server at /dev/socket/venus (Mesa reads
# VN_DEBUG and VTEST_SOCKET_NAME from vendor.mesa.*, os_misc.c; broker/box.sh hal), composer3 (ranchu) with its no-op
# display (720x1280; the Wayland bridge is ro.vendor.hwcomposer.mode=wayland, F1); Codec2's linear blocks from gralloc as BLOB
# buffers (debug.stagefright.c2-poolmask: ION, BUFFERQUEUE and BLOB, C2PlatformSupport.h), not from a DMA-BUF heap, which
# the sandboxes do not have; the apps' zygotes (AOSP's, one in each app's sandbox, box.sh appzygote): no GL preload (each app
# process has a render server of its own), no app data isolation by mounts (the sandbox shows the app only its own data), the
# device's heap sizes; PinnerService keeps the WebView provider out of locked memory (the sandbox's RLIMIT_MEMLOCK
# is the desktop's: mlock of its 20 MB fails, SystemImpl.pinWebviewIfRequired then ends the provider's preparation)
{ cat $DV/system/build.prop $DV/vendor/build.prop $DV/system/product/etc/build.prop $DV/system/system_ext/etc/build.prop 2>/dev/null || true
  printf '%s\n' ro.property_service.version=2 servicemanager.ready=true sys.use_memfd=true ro.ahl.memfd_without_ashmem=true \
    hwservicemanager.disabled=true ro.logd.kernel=false ro.logd.auditd=false \
    media.c2.hal.selection=aidl debug.stagefright.c2-poolmask=851968 ro.audio.ihaladaptervendorextension_enabled=true pinner.pin_webview_size=0 ro.input.event_hub_library=libahl_eventhub.so \
    ro.hardware.gralloc=minigbm ro.hardware.egl=angle ro.hardware.vulkan=virtio debug.renderengine.backend=skiaglthreaded \
    vendor.mesa.vn.debug=vtest vendor.mesa.vtest.socket.name=/dev/socket/venus \
    ro.vendor.hwcomposer.mode=noop ro.vendor.hwcomposer.display_finder_mode=noop \
    ro.zygote=zygote64 ro.zygote.disable_gl_preload=true persist.zygote.app_data_isolation=false persist.sys.vold_app_data_isolation_enabled=false \
    dalvik.vm.heapstartsize=8m dalvik.vm.heapgrowthlimit=192m dalvik.vm.heapsize=512m dalvik.vm.heaptargetutilization=0.75 dalvik.vm.heapminfree=512k dalvik.vm.heapmaxfree=8m \
    ro.product.cpu.abilist=x86_64 ro.product.cpu.abilist32= ro.system.product.cpu.abilist=x86_64 ro.system.product.cpu.abilist32= \
    ro.vendor.product.cpu.abilist=x86_64 ro.vendor.product.cpu.abilist32=; } > $V/props0.txt
{ cat $V/props0.txt; for k in cpu.abilist cpu.abilist32 cpu.abilist64 brand device manufacturer model name; do
  for part in product odm vendor system_ext system; do v=$(sed -n "s/^ro.$part.product.$k=//p" $V/props0.txt | tail -1); [ -n "$v" ] && { echo "ro.product.$k=$v"; break; }; done; done; } > $V/props1.txt
# init's fingerprints (property_service.cpp: ro.build.fingerprint and ro.<partition>.build.fingerprint, where the build.prop
# has none, from brand/name/device:release/id/incremental:type/tags of that partition)
g() { sed -n "s/^$1=//p" $V/props1.txt | tail -1; }
for part in "" system vendor product system_ext odm; do p=${part:+$part.}
  [ -n "$(g ro.${p}build.fingerprint)" ] || [ -z "$(g ro.${p}build.id)" ] && continue
  echo "ro.${p}build.fingerprint=$(g ro.product.${p}brand)/$(g ro.product.${p}name)/$(g ro.product.${p}device):$(g ro.${p}build.version.release_or_codename)/$(g ro.${p}build.id)/$(g ro.${p}build.version.incremental):$(g ro.${p}build.type)/$(g ro.${p}build.tags)"
done >> $V/props1.txt
# the patch levels the KeyMint HAL reports (on a device: the vendor build.prop and the bootloader's bootconfig): the system's
{ v=$(g ro.build.version.security_patch); [ -n "$(g ro.vendor.build.security_patch)" ] || echo "ro.vendor.build.security_patch=$v"
  [ -n "$(g ro.vendor.boot_security_patch)" ] || echo "ro.vendor.boot_security_patch=$v"; } >> $V/props1.txt
awk -F= '/^[^#].*=/{k=$1; if(!(k in v)) o[++n]=k; v[k]=$0} END{for(i=1;i<=n;i++) print v[o[i]]}' $V/props1.txt > $V/props.txt
cd /
env -i PATH=/system/bin /system/bin/ahl_property_area serve < $V/props.txt 2>> $AHL_LOG/device.log &
for i in $(seq 50); do [ -S /dev/socket/property_service ] && break; sleep 0.1; done
[ -S /dev/socket/property_service ] || { log "no property service"; exit 1; }
ln -s property_service /dev/socket/property_service_for_system
ENV=(); while read -r k n v; do [ "$k" = export ] && ENV+=("$n=$v"); done < $DV/init.environ.rc
E0=(env -i PATH=/system/bin HOME=$V/home "${ENV[@]}")
env -i PATH=/system/bin /system/bin/logd 2>> $AHL_LOG/device.log &
"${E0[@]}" /apex/com.android.sdkext/bin/derive_classpath $V/classpath.env 2>> $AHL_LOG/device.log
# aconfigd.rc: the flag storage the services read (/metadata/aconfig; platform-init for the system's flags, init for the
# mainline modules')
mkdir -p $V/metadata/aconfig/flags $V/metadata/aconfig/maps $V/metadata/aconfig/boot; ln -s $V/metadata /metadata
"${E0[@]}" /system/bin/aconfigd-system platform-init 2>> $AHL_LOG/device.log || log "aconfigd-system platform-init: rc $?"
"${E0[@]}" /apex/com.android.configinfrastructure/bin/aconfigd-mainline init 2>> $AHL_LOG/device.log || log "aconfigd-mainline init: rc $?"
CP=(); while read -r k n v; do [ "$k" = export ] && CP+=("$n=$v"); done < $V/classpath.env
# init's environment, which its services inherit (box.sh hal)
printf '%s\n' "${ENV[@]}" "${CP[@]}" > $V/environ
# every process finds its own service manager socket at the same path: fd 5 (AHL draft 7.1 §5, §18); libbinder 0007 goes on
# without kernel binder where it exists. The broker is the service manager itself: its fd 5 only marks the path.
: > $V/marker; ln -s /proc/self/fd/5 /dev/socket/rpc_servicemanager
# the broker keeps the environment it was started with, as today's broker does (box.sh broker): the desktop session
# (WAYLAND_DISPLAY, XDG_RUNTIME_DIR, the session bus, the language) and AHL_*; on top the device's init environment; no glibc
# loader variables (the bionic linker reads LD_PRELOAD and LD_LIBRARY_PATH too). Preloaded: thread priorities without rights
# (libahl_d_prio, AHL draft 7.1 §5; it takes LD_PRELOAD out of the broker's environment again), and /data with /data/app (the
# registry), /product (the starter's partition above) and /apex as the mount points they are on a device (AHL_PATHS, jni/ahlpath.c: realpath of a path in them stays under them;
# StorageManager.getUuidForPath compares canonical paths with /data: PackageInstallerService's sessions; the PackageManager scans the
# APEXes' apps from canonical partition paths, and ConnectivityService takes its resources app only from /apex/com.android.tethering/). PATH: the broker starts glibc
# helpers (box.sh roles: app sandboxes, HALs, dexopt), which use the host's or runtime's /usr/bin. The apps' native code
# (bionic, x86_64 or arm64; the WebView provider's too) through the native bridge of today's app process, as apk-starter
# names it for the host-ART broker (AHL_BIO, AHL_DGT: box.sh NB)
NBE=(); for c in bionic:AHL_BIO digitalis:AHL_DGT; do if [ -d $T/${c%:*} ]; then NBE+=(${c#*:}=$(readlink -f $T/${c%:*})); fi; done
# the GPU of system_server's own windows (hwui's RenderThread, as in group graphics on a device): a render server of its own
# (render-server.sh), at /dev/socket/venus
. $B/render-server.sh; render_server $V/venus || exit 1; ln -s $V/venus/vtest /dev/socket/venus
env -u LD_LIBRARY_PATH LD_PRELOAD=/system/lib64/libahl_d_prio.so AHL_PATHS=/data=$(readlink -f /data):/data/app=$(readlink -f $AHL_REG):/product=$(readlink -f $V/product):/apex=$(readlink -f /apex) HOME=$V/home "${ENV[@]}" "${CP[@]}" PATH=/usr/bin:/system/bin AHL_A=$(readlink -f $T/art) AHL_S=$(readlink -f $T/system) AHL_B=$B AHL_J=$(readlink -f $T/java) AHL_N=$(readlink -f $T/own) "${NBE[@]}" \
  AHL_DEVICE_ART=1 AHL_DEXOPT=$V/dexopt AHL_DEXKEY=device AHL_ISA=x86_64 \
  /system/bin/app_process64 -Djava.class.path=$B/broker.dex /system/bin ahl.D broker /data/app $AHL_RUN/sock 5< $V/marker &
bp=$!; wait $bp || true
log "the broker ended, ending the sandbox"
kill -KILL -1 2> /dev/null || true   # every process of this sandbox's pid namespace, not this shell
