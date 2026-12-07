#!/bin/bash
# Smoke test "device": the device-ART path as apk-starter starts it (broker/device-world.sh), natively in a sandbox like the
# Flatpak's main sandbox (root and /dev a writable tmpfs, the host's /usr read only, no capabilities): the symlink world of the
# device world (AHL draft 7.1 §18), property service, logd, derive_classpath, the broker in the device ART up to
# "broker: serving"; no linker refusal; every process ends with the broker.
# usage: device.sh TREE OUTDIR    exit 0 if all checks hold (OUTDIR/summary.txt)
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); ok=0; : > $O/summary.txt; H=$O/home; mkdir -p $H
SB=(bwrap --unshare-pid --unshare-ipc --die-with-parent --cap-drop ALL --tmpfs / --dev /dev --tmpfs /dev/shm --proc /proc --ro-bind /usr /usr
  --symlink usr/lib /lib --symlink usr/lib64 /lib64 --symlink usr/bin /bin --symlink usr/sbin /sbin --ro-bind /etc /etc --tmpfs /tmp
  --ro-bind $T $T --bind $O $O --setenv AHL_TREE $T --setenv AHL_HOME $H)
for d in $(readlink -f $T/device $T/broker $T/art $T/system $T/java $T/own); do SB+=(--ro-bind $d $d); done
setsid "${SB[@]}" bash $T/broker/device-world.sh > $O/broker.log 2>&1 & BW=$!
for i in $(seq 600); do grep -q 'broker: serving /' $O/broker.log && break; kill -0 $BW 2>/dev/null || break; sleep 0.1; done
chk() { if eval "$2"; then echo "ok   $1" >> $O/summary.txt; else echo "FAIL $1" >> $O/summary.txt; ok=1; fi; }
chk "the broker serves in the device ART" "grep -q 'broker: serving /' $O/broker.log"
chk "property service, logd and derive_classpath ran" "[ -s $H/run/device/classpath.env ] && grep -q 'serving /dev/socket/property_service' $H/log/device.log"
chk "no linker refusal" "! grep -q 'not accessible for the namespace' $O/broker.log $H/log/device.log"
kill -KILL -- -$BW 2>/dev/null; sleep 1
chk "every process ended with the broker" "! pgrep -f 'ahl.D broker /data/app $H' > /dev/null && ! pgrep -f 'ahl_property_area serve' -s $BW > /dev/null"
cat $O/summary.txt; exit $ok
