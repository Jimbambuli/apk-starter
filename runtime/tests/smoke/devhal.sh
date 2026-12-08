#!/bin/bash
# Smoke test "devhal": the HALs of the device world on the device-ART path (AHL draft 7.1 §3, §7, §18), started as
# apk-starter starts the broker there (broker/device-world.sh, in a sandbox like the one of part device):
#  - the device build's HALs (allocator, health, lights, power: bionic, the world's vendor/etc/init and vintf) start on the
#    first lookup of a declared instance (ahl.Hals, box.sh hal), each in a sandbox of its own as its init user, and add
#    their instances over the broker's service manager; the first lookup is one of the system services of the list
#    (data/system-services.txt: PowerManagerService, LightsService, BatteryService, SurfaceFlinger), before the shell's;
#  - the list's native services (surfaceflinger, keystore2) start before its steps, as init starts them;
#  - AHL's audio HAL (ahl_audio_hal, data/ahl_audio_hal.rc and .xml) starts with them as a glibc program of the world's
#    host/ part: the runtime's libc, libahlprio.so for thread priorities, the PipeWire socket the launcher names
#    (AHL_PIPEWIRE: a private PipeWire here, never the user's), no bionic preload and none of the device world's environment;
#    it adds IModule/default, IModule/r_submix, IConfig/default and IHalAdapterVendorExtension/default as uid audioserver;
#  - the shell (uid 2000) finds every instance; every HAL ends with the broker;
#  - the HALs' transport, RPC binder in the place of the kernel's (device/test/bin/ahl_rpcbinder, a program of its own with the
#    world's host libbinder and its sessions' connections, patch frameworks/native 0023): a call with a reply is answered while
#    the far side handles a oneway call (the audio HAL's calls come through the broker's connections, which carry audioserver's
#    oneway callbacks to AudioService too), and a process takes further calls while a thread of it is in a callback that calls back;
#    a Parcel that a proxy written by hand filled without naming its target arrives as written (patches frameworks/native 0007, 0027),
#    also from a process with many sessions and no default one, whose Parcels belong to no session (the broker; patch 0028).
# The sound itself through the audio HAL into PipeWire needs a client of IModule (audioserver: AHL draft 7.1 §4, Einschaltliste).
# usage: devhal.sh TREE OUTDIR    exit 0 if all checks hold (OUTDIR/summary.txt)
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); ok=0; : > $O/summary.txt; B=$T/broker
# the data directory: short, its sockets' paths (run/sock/UID.sock) have at most 108 bytes
H=$(mktemp -d /tmp/ahl-devhal.XXXXXX)
# a private PipeWire (its own runtime directory, no session bus, no system bus)
mkdir -p $O/xdg $O/home; chmod 700 $O/xdg
export HOME=$O/home XDG_RUNTIME_DIR=$O/xdg PIPEWIRE_RUNTIME_DIR=$O/xdg
export DBUS_SYSTEM_BUS_ADDRESS=unix:path=/nonexistent/system_bus DBUS_SESSION_BUS_ADDRESS=unix:path=/nonexistent/session_bus
unset PULSE_SERVER WAYLAND_DISPLAY DISPLAY AHL_RUN
pipewire > $O/pipewire.log 2>&1 & PW=$!
for i in $(seq 100); do [ -S $O/xdg/pipewire-0 ] && break; sleep 0.1; done
SB=(bwrap --unshare-pid --unshare-ipc --die-with-parent --cap-drop ALL --tmpfs / --dev /dev --tmpfs /dev/shm --proc /proc --ro-bind /usr /usr
  --symlink usr/lib /lib --symlink usr/lib64 /lib64 --symlink usr/bin /bin --symlink usr/sbin /sbin --ro-bind /etc /etc --tmpfs /tmp
  --dev-bind-try /dev/udmabuf /dev/udmabuf --dev-bind-try /dev/dri /dev/dri --ro-bind /sys /sys --bind $O $O --bind $H $H --setenv AHL_TREE /app/ahl --setenv AHL_HOME $H --setenv AHL_PIPEWIRE $O/xdg/pipewire-0)   # udmabuf, /dev/dri (the render servers), /sys: as apk-starter (world_sandbox)
for e in $T/*; do SB+=(--ro-bind $(readlink -f $e) /app/ahl/${e##*/}); [ -L $e ] && SB+=(--ro-bind $(readlink -f $e) $(readlink -f $e)); done
setsid nice -n 19 "${SB[@]}" bash /app/ahl/broker/device-world.sh > $O/broker.log 2>&1 & BW=$!
for i in $(seq 1200); do grep -q 'broker: serving /' $O/broker.log && break; kill -0 $BW 2>/dev/null || break; sleep 0.1; done
# a command's lock as box.sh am holds it: the broker without apps stays meanwhile (ahl.DeviceLife)
exec 9> $H/run/cmd.lock; flock -s 9
sleep 1; grep 'hals: started' $O/broker.log > $O/started-before.txt
# the shell's lookups (box.sh am cmd dumpsys NAME), each until the instance is there (servicemanager's waitForService)
export AHL_B=$B; . $B/layout.sh; ahl_layout $H
NAMES="android.hardware.light.ILights/default android.hardware.power.IPower/default android.hardware.health.IHealth/default
  android.hardware.graphics.allocator.IAllocator/default android.hardware.audio.core.IModule/default android.hardware.audio.core.IModule/r_submix
  android.hardware.audio.core.IConfig/default android.media.audio.IHalAdapterVendorExtension/default"
: > $O/lookup.txt
for n in $NAMES; do
  for i in $(seq 20); do
    timeout 30 bash $B/box.sh am cmd dumpsys $n > $O/dumpsys.out 2>&1 && { echo "found $n after $i" >> $O/lookup.txt; break; }
    sleep 0.5
  done
done
cat $O/dumpsys.out >> $O/lookup.txt
hp=$(pgrep -s $BW -x ahl_audio_hal | head -1)
if [ -n "$hp" ]; then tr '\0' '\n' < /proc/$hp/environ > $O/audio-hal.env; cp /proc/$hp/maps $O/audio-hal.maps; tr '\0' ' ' < /proc/$hp/cmdline > $O/audio-hal.cmdline; fi
chk() { if eval "$2"; then echo "ok   $1" >> $O/summary.txt; else echo "FAIL $1" >> $O/summary.txt; ok=1; fi; }
added() { grep -q "hals: $1 added by uid $2" $O/broker.log; }
chk "the broker serves in the device ART" "grep -q 'broker: serving /' $O/broker.log"
# the services of class early_hal and hal in the world's vendor/etc/init (ahl.Hals starts all of them on the first lookup)
awk '$1 == "service" {n = $2} $1 == "class" && n != "" && ($2 == "hal" || $2 == "early_hal") {print n; n = ""}' $(readlink -f $T/device)/vendor/etc/init/*.rc | sort > $O/hal-services.txt
grep -v '^#' $B/system-services.txt | awk '$1 == "native" {print $2}' | sort > $O/native-services.txt
# what started before the shell's lookups, by service name (a HAL's program may be in an APEX: the audio effects HAL)
sed 's/.*started \([^ ]*\) .*/\1/' $O/started-before.txt | sort > $O/started-names.txt
chk "the list's native services started before its steps" "[ -s $O/native-services.txt ] && [ \"\$(comm -23 $O/started-names.txt $O/hal-services.txt)\" = \"\$(cat $O/native-services.txt)\" ]"
chk "the HALs started when the list's services first looked up an instance, before the shell's lookups" "[ \"\$(comm -12 $O/started-names.txt $O/hal-services.txt)\" = \"\$(cat $O/hal-services.txt)\" ]"
chk "the world's HALs are declared (its VINTF fragments)" "grep 'hals: declared' $O/broker.log | grep -q 'android.hardware.light.ILights/default' && grep 'hals: declared' $O/broker.log | grep -q 'android.hardware.audio.core.IModule/default'"
chk "lights: started on the lookup, its instance added as nobody" "added android.hardware.light.ILights/default 9999"
chk "power: likewise" "added android.hardware.power.IPower/default 9999"
chk "health: likewise, as system" "added android.hardware.health.IHealth/default 1000"
chk "allocator (minigbm): likewise, as system" "added android.hardware.graphics.allocator.IAllocator/default 1000"
chk "audio HAL: IModule/default, IModule/r_submix, IConfig/default, IHalAdapterVendorExtension/default added as audioserver" \
  "added android.hardware.audio.core.IModule/default 1041 && added android.hardware.audio.core.IModule/r_submix 1041 && added android.hardware.audio.core.IConfig/default 1041 && added android.media.audio.IHalAdapterVendorExtension/default 1041"
chk "the shell finds every instance" "[ \$(grep -c '^found ' $O/lookup.txt) = 8 ]"
chk "each HAL process started once" "[ \$(grep -c 'hals: started' $O/broker.log) = \$(cat $O/hal-services.txt $O/native-services.txt | wc -l) ]"
chk "audio HAL: a glibc process of the world's host/ part (the runtime's libc, no bionic)" \
  "grep -q '/host/bin/ahl_audio_hal' $O/audio-hal.cmdline && grep -q '/libc.so.6' $O/audio-hal.maps && ! grep -q '/bionic/libc.so' $O/audio-hal.maps"
chk "... thread priorities through libahlprio.so, the launcher's PipeWire, nothing of the device world's environment" \
  "grep -q '/libahlprio.so' $O/audio-hal.maps && grep -qx 'PIPEWIRE_REMOTE=$O/xdg/pipewire-0' $O/audio-hal.env && ! grep -qE '^(ANDROID_|BOOTCLASSPATH|AHL_)' $O/audio-hal.env"
# with a /dev of its own: without /dev/binder, as the world's processes, whatever this machine has
DV=$(readlink -f $T/device); LD_LIBRARY_PATH=$DV/host/lib64 timeout 60 bwrap --dev-bind / / --dev /dev $DV/test/bin/ahl_rpcbinder > $O/rpcbinder.txt 2>&1; echo "rc $?" >> $O/rpcbinder.txt
chk "RPC binder: calls with a reply are answered while a oneway call is handled, the oneway calls arrive in order" "grep -q '^rpcbinder oneway: .* (held throughout: yes); 64 of 64 notes, in order' $O/rpcbinder.txt"
chk "RPC binder: a process takes further calls while a thread of it is in a callback that calls back (one incoming thread would not)" \
  "grep -q '^rpcbinder nested: 20 incoming .*: further calls taken at once' $O/rpcbinder.txt && grep -q '^rpcbinder nested: 1 incoming .*waiting there.*: further calls not taken' $O/rpcbinder.txt && grep -qx 'rc 0' $O/rpcbinder.txt"
chk "RPC binder: a hand-written proxy's Parcel (no target named) arrives as written when it was made for the process's session or for another one (binders, file descriptor), or has the kernel's format without objects" \
  "grep -q '^rpcbinder hand-written: unmarked Parcels: made for the process.s session, with objects: arrived; made for another session, with objects: arrived; .*; the kernel.s format without objects: arrived; ' $O/rpcbinder.txt"
chk "... and does not carry a proxy of another session into the target's session; the kernel's format with objects is refused" \
  "grep -q '^rpcbinder hand-written: .*; a proxy of that session in it: refused; .*; with objects: refused\$' $O/rpcbinder.txt"
chk "RPC binder: a Parcel of no session (a process without the kernel's binder and with many sessions: binders, file descriptor, their length before them) is read back in the process and arrives as written at two sessions, more than once, and after it was appended to another" \
  "grep -q '^rpcbinder without session: .*: read back and appended in the process: as written; sent to two sessions and to the first again: arrived, arrived, arrived; appended to another Parcel and sent: arrived; the target.s own proxy in it: arrived; ' $O/rpcbinder.txt"
chk "... and carries a proxy of another session into the target's session only from a process that forwards: as its forwarder" \
  "grep -q '^rpcbinder without session: .*; a proxy of the other session in it: refused; from a process that forwards: the target reaches that session.s service\$' $O/rpcbinder.txt"
chk "no linker refusal" "! grep -q 'not accessible for the namespace' $O/broker.log $H/log/*.log"
# the HAL processes: their launchers (bwrap, spawn) name their socket (the world's /dev/socket/hal-NAME.sock), and what runs under those
tree() { local p; for p in "$@"; do echo $p; tree $(pgrep -P $p); done; }
HP=$(tree $(pgrep -s $BW -f "/dev/socket/hal-") | sort -u | xargs); echo "HAL processes: $HP" >> $O/lookup.txt
exec 9>&-
kill -KILL -- -$BW 2>/dev/null; sleep 1
alive() { local p; for p in "$@"; do kill -0 $p 2>/dev/null && return 0; done; return 1; }
chk "every HAL ended with the broker" "[ -n '$HP' ] && ! pgrep -s $BW > /dev/null && ! alive $HP"
kill $PW 2>/dev/null; wait $PW 2>/dev/null
cp -r $H/log $O/log 2>/dev/null; findmnt -rn -o TARGET | grep -q "^$H" || rm -rf $H
cat $O/summary.txt $O/rpcbinder.txt; exit $ok
