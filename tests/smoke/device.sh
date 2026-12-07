#!/bin/bash
# Smoke test "device": the device-ART path as apk-starter starts it (broker/device-world.sh), natively in a sandbox like the
# Flatpak's main sandbox (root and /dev a writable tmpfs, the host's /usr read only, no capabilities, the tree at /app/ahl): the symlink world of the
# device world (AHL draft 7.1 §18), property service, logd, derive_classpath, the broker in the device ART up to
# "broker: serving"; no linker refusal; every process ends with the broker.
# usage: device.sh TREE OUTDIR    exit 0 if all checks hold (OUTDIR/summary.txt)
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); ok=0; : > $O/summary.txt; H=$O/home; mkdir -p $H
SB=(bwrap --unshare-pid --unshare-ipc --die-with-parent --cap-drop ALL --tmpfs / --dev /dev --tmpfs /dev/shm --proc /proc --ro-bind /usr /usr
  --symlink usr/lib /lib --symlink usr/lib64 /lib64 --symlink usr/bin /bin --symlink usr/sbin /sbin --ro-bind /etc /etc --tmpfs /tmp
  --bind $O $O --setenv AHL_TREE /app/ahl --setenv AHL_HOME $H)
# the tree at /app/ahl with real directories as in the Flatpak: the linker checks a library's namespace at its realpath and the
# world's ld.config.txt permits /app/ahl/device (components/device.sh); the store paths too, for links between the parts
for e in $T/*; do SB+=(--ro-bind $(readlink -f $e) /app/ahl/${e##*/}); [ -L $e ] && SB+=(--ro-bind $(readlink -f $e) $(readlink -f $e)); done
setsid "${SB[@]}" bash /app/ahl/broker/device-world.sh > $O/broker.log 2>&1 & BW=$!
for i in $(seq 600); do grep -q 'broker: serving /' $O/broker.log && break; kill -0 $BW 2>/dev/null || break; sleep 0.1; done
chk() { if eval "$2"; then echo "ok   $1" >> $O/summary.txt; else echo "FAIL $1" >> $O/summary.txt; ok=1; fi; }
chk "the broker serves in the device ART" "grep -q 'broker: serving /' $O/broker.log"
chk "property service, logd and derive_classpath ran" "[ -s $H/run/device/classpath.env ] && grep -q 'serving /dev/socket/property_service' $H/log/device.log"
chk "no linker refusal" "! grep -q 'not accessible for the namespace' $O/broker.log $H/log/device.log"
kill -KILL -- -$BW 2>/dev/null; sleep 1
chk "every process ended with the broker" "! pgrep -f 'ahl.D broker /data/app $H' > /dev/null && ! pgrep -f 'ahl_property_area serve' -s $BW > /dev/null"
cat $O/summary.txt; exit $ok
