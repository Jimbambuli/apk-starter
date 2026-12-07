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
V=$AHL_RUN/device; rm -rf $V; mkdir -p $V/props $V/socket $V/home $V/dexopt $V/linkerconfig; chmod 700 $V
log() { echo "device-world: $*" >&2; }
for l in "$DV/system /system" "$DV/vendor /vendor" "$DV/apex /apex" "$DV/system/product /product" "$DV/system/system_ext /system_ext" \
         "$V/linkerconfig /linkerconfig" "$V/props /dev/__properties__" "$V/socket /dev/socket"; do
  ln -s $l || { log "cannot make ${l#* } (the root or /dev of this sandbox is not writable)"; exit 2; }; done
mkdir -p $AHL_REG $AHL_APPS $AHL_SYS/system $AHL_SYS/dalvik-cache $AHL_STORE $AHL_LOG $AHL_RUN/sock $AHL_RUN/shell
[ -e $AHL_SYS/app ] || ln -s $AHL_REG $AHL_SYS/app; [ -f $AHL_REG/packages.conf ] || : > $AHL_REG/packages.conf
ln -s $AHL_SYS /data
# the linker configuration of the world, plus the real path of /data (the world's own real paths are in it already)
cp -r $DV/linkerconfig/. $V/linkerconfig/; chmod -R u+w $V/linkerconfig
for f in $V/linkerconfig/ld.config.txt $V/linkerconfig/*/ld.config.txt; do [ -f "$f" ] || continue
  sed -E -i 's#^(namespace\.[^ ]+\.permitted\.paths) *\+?= */data(/.*)?$#&\n\1 += '$(readlink -f /data)'\2#' $f; done
# init's property loading (build.prop files in init's order, later values win) and what AHL sets as init: no kernel binder,
# no HIDL, ashmem over memfd, logd without kernel log and audit readers (no CAP_SYSLOG/AUDIT_CONTROL, logd main.cpp:91-106)
{ cat $DV/system/build.prop $DV/vendor/build.prop $DV/system/product/etc/build.prop $DV/system/system_ext/etc/build.prop 2>/dev/null || true
  printf '%s\n' ro.property_service.version=2 servicemanager.ready=true sys.use_memfd=true ro.ahl.memfd_without_ashmem=true \
    hwservicemanager.disabled=true ro.logd.kernel=false ro.logd.auditd=false; } > $V/props0.txt
{ cat $V/props0.txt; for k in cpu.abilist cpu.abilist32 cpu.abilist64 brand device manufacturer model name; do
  for part in product odm vendor system_ext system; do v=$(sed -n "s/^ro.$part.product.$k=//p" $V/props0.txt | tail -1); [ -n "$v" ] && { echo "ro.product.$k=$v"; break; }; done; done; } > $V/props1.txt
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
CP=(); while read -r k n v; do [ "$k" = export ] && CP+=("$n=$v"); done < $V/classpath.env
SSCP=$(sed -n 's/^ *export SYSTEMSERVERCLASSPATH //p' $V/classpath.env)
# every process finds its own service manager socket at the same path: fd 5 (AHL draft 7.1 §5, §18); libbinder 0007 goes on
# without kernel binder where it exists. The broker is the service manager itself: its fd 5 only marks the path.
: > $V/marker; ln -s /proc/self/fd/5 /dev/socket/rpc_servicemanager
# the broker keeps the environment it was started with, as today's broker does (box.sh broker): the desktop session
# (WAYLAND_DISPLAY, XDG_RUNTIME_DIR, the session bus, the language) and AHL_*; on top the device's init environment; no glibc
# loader variables (the bionic linker reads LD_PRELOAD and LD_LIBRARY_PATH too). Preloaded: thread priorities without rights
# (libahl_d_prio, AHL draft 7.1 §5; it takes LD_PRELOAD out of the broker's environment again). PATH: the broker starts glibc
# helpers (box.sh roles: app sandboxes, HALs, dexopt), which use the host's or runtime's /usr/bin
env -u LD_LIBRARY_PATH LD_PRELOAD=/system/lib64/libahl_d_prio.so HOME=$V/home "${ENV[@]}" "${CP[@]}" PATH=/usr/bin:/system/bin AHL_A=$(readlink -f $T/art) AHL_S=$(readlink -f $T/system) AHL_B=$B AHL_J=$(readlink -f $T/java) AHL_N=$(readlink -f $T/own) \
  AHL_DEVICE_ART=1 AHL_DEXOPT=$V/dexopt AHL_DEXKEY=device AHL_ISA=x86_64 \
  /system/bin/app_process64 -Djava.class.path=$SSCP:$B/broker.dex /system/bin ahl.D broker /data/app $AHL_RUN/sock 5< $V/marker &
bp=$!; wait $bp || true
log "the broker ended, ending the sandbox"
kill -KILL -1 2> /dev/null || true   # every process of this sandbox's pid namespace, not this shell
