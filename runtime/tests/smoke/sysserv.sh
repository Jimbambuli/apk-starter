#!/bin/bash
# Smoke test "sysserv": the device-ART broker's system services (AHL draft 7.1 §4, model L), started as apk-starter starts the
# broker (broker/device-world.sh, in a sandbox like the one of part device):
#  - AOSP's services unchanged, one by one in SystemServer's order (data/system-services.txt, ahl.SystemServices.boot): every
#    step of the list logged in its order with its duration, none failed; the stand-ins named there and no others;
#  - the shell (uid 2000) installs the app hello through the unchanged PackageManagerService (cmd package install, a
#    PackageInstaller session) and starts it through the unchanged ActivityManagerService (cmd activity start-activity):
#    AMS asks AHL's zygote socket for the process (ahl.SystemZygote), AOSP's zygote in the app's sandbox forks it (device
#    ART, box.sh appzygote), its ActivityThread attaches to AMS and the activity reaches onResume; its window's frames go to
#    the unchanged SurfaceFlinger (the app's layer there has a buffer: dumpsys SurfaceFlinger);
#  - fonts: the app mod (tests/apps/modtest), started the same way, gets the system font map of the unchanged
#    FontManagerService with bindApplication: it opens the few fonts it draws with (CJK, emoji, Arabic, Thai through the
#    fallback of fonts.xml/font_fallback.xml, serif and monospace families) and cannot write the map;
#  - the starter app (its stand-in) is a privileged app of /product the PackageManager scanned (broker/device-world.sh);
#  - the shell's config sets and reads an app's settings through the provider of the system package AhlAppConfig, which
#    the unchanged ActivityManager installed in the broker (installSystemProviders) and which hands the call to ahl.app_config;
#  - the stand-ins (data/system-services.txt): installd makes an app's data in the one place its sandbox sees, links it at
#    the services' path, empties it at pm clear (clearAppData) and removes it at uninstall; a method no stand-in implements
#    fails (pm trim-caches: installd's freeCache); apexservice names the partition of a vendor APEX as apex-info-list.xml does (com.android.hardware.audio);
#  - every process ends with the broker.
# usage: sysserv.sh TREE OUTDIR    exit 0 if all checks hold (OUTDIR/summary.txt)
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); ok=0; : > $O/summary.txt; B=$T/broker
rm -f $O/done   # of an earlier run in this OUTDIR (bau keeps its log directory): the sandbox would end at once
H=$(mktemp -d /tmp/ahl-sysserv.XXXXXX)   # short: its sockets' paths have at most 108 bytes
mkdir -p $O/xdg $O/home; chmod 700 $O/xdg
export HOME=$O/home XDG_RUNTIME_DIR=$O/xdg
export DBUS_SYSTEM_BUS_ADDRESS=unix:path=/nonexistent/system_bus DBUS_SESSION_BUS_ADDRESS=unix:path=/nonexistent/session_bus
unset PULSE_SERVER WAYLAND_DISPLAY DISPLAY AHL_RUN
SB=(bwrap --unshare-pid --unshare-ipc --die-with-parent --cap-drop ALL --tmpfs / --dev /dev --tmpfs /dev/shm --proc /proc --ro-bind /usr /usr
  --symlink usr/lib /lib --symlink usr/lib64 /lib64 --symlink usr/bin /bin --symlink usr/sbin /sbin --ro-bind /etc /etc --tmpfs /tmp
  --dev-bind-try /dev/udmabuf /dev/udmabuf --dev-bind-try /dev/dri /dev/dri --ro-bind /sys /sys --bind $O $O --bind $H $H --setenv AHL_TREE /app/ahl --setenv AHL_HOME $H
  --setenv AHL_STARTER_APK /app/ahl/broker/ststarter.apk)   # udmabuf, /dev/dri (the render servers), /sys: as apk-starter (world_sandbox); the starter app: its stand-in
for e in $T/*; do SB+=(--ro-bind $(readlink -f $e) /app/ahl/${e##*/}); [ -L $e ] && SB+=(--ro-bind $(readlink -f $e) $(readlink -f $e)); done
# the world's log (logd), read in the sandbox while it runs (OUTDIR/logcat.txt)
setsid nice -n 19 "${SB[@]}" bash -c 'bash /app/ahl/broker/device-world.sh & w=$!
  for i in $(seq 300); do [ -S /dev/socket/logdr ] && break; sleep 0.1; done
  env -i /system/bin/logcat -b all > '$O'/logcat.txt 2>&1 &
  for i in $(seq 1800); do [ -e '$O'/done ] && break; kill -0 $w || break; sleep 0.1; done
  kill $w; wait $w' > $O/broker.log 2>&1 & BW=$!
for i in $(seq 1200); do grep -q 'broker: serving /' $O/broker.log && break; kill -0 $BW 2>/dev/null || break; sleep 0.1; done
export AHL_B=$B; . $B/layout.sh; ahl_layout $H
sh() { timeout 120 bash $B/box.sh am cmd cmd "$@"; }   # the shell's cmd SERVICE ARGS (Shell: cmd)
sh package install -S $(stat -c %s $B/hello.apk) < $B/hello.apk > $O/install.txt 2>&1
sh package install -S $(stat -c %s $B/mod.apk) < $B/mod.apk >> $O/install.txt 2>&1
sh package list packages > $O/packages.txt 2>&1
sh package list packages -f io.github.jimbambuli.apkstarter > $O/starter.txt 2>&1; sh package dump io.github.jimbambuli.apkstarter | grep -a -m1 'privateFlags=' >> $O/starter.txt 2>&1
sh activity start-activity -W -n io.github.jimbambuli.ahl.hello/.Main > $O/start.txt 2>&1
for i in $(seq 300); do grep -rqs 'HELLO onResume' $H/log $O/logcat.txt && break; sleep 0.1; done
sleep 2; timeout 60 bash $B/box.sh am cmd dumpsys SurfaceFlinger > $O/sf.txt 2>&1   # its frames meanwhile
grep -rhs 'HELLO on' $H/log $O/logcat.txt > $O/hello.txt
sh activity start-activity -W -n io.github.jimbambuli.ahl.mod/.Main > $O/start-mod.txt 2>&1   # its checks 1.5 s after onCreate
for i in $(seq 300); do grep -rqs 'MOD font map' $H/log $O/logcat.txt && break; sleep 0.1; done
grep -rhs 'MOD font' $H/log $O/logcat.txt > $O/fonts.txt
# the starter's settings of an app (the shell's config: AMS -> AhlAppConfig's provider -> ahl.app_config)
timeout 120 bash $B/box.sh am cmd config put io.github.jimbambuli.ahl.hello sdk 34 > $O/config.txt 2>&1
timeout 120 bash $B/box.sh am cmd config get io.github.jimbambuli.ahl.hello >> $O/config.txt 2>&1
# the stand-ins: installd's app data, a method not implemented, apexservice's partitions
{ readlink $H/broker/user/0/io.github.jimbambuli.ahl.mod; readlink $H/broker/user_de/0/io.github.jimbambuli.ahl.mod; } > $O/data.txt
sh package clear io.github.jimbambuli.ahl.mod > $O/clear.txt 2>&1
sh package trim-caches 9999G > $O/trim.txt 2>&1   # more than is free: PackageManager asks installd (FreeStorageHelper)
sh package uninstall io.github.jimbambuli.ahl.mod > $O/uninstall.txt 2>&1
ls -d $H/broker/user/0/io.github.jimbambuli.ahl.mod $H/broker/user_de/0/io.github.jimbambuli.ahl.mod $H/apps/io.github.jimbambuli.ahl.mod/ce $H/apps/io.github.jimbambuli.ahl.mod/de >> $O/uninstall.txt 2>/dev/null
sed -n 's/.*system services: step \([a-z_]*\) \(ok\|FAILED\) \([0-9]*\) ms.*/\1 \2 \3/p' $O/broker.log > $O/steps.txt
grep -v '^#' $B/system-services.txt | awk '$1 == "step" {print $2}' > $O/list.txt
# a failed step or install: the broker's threads (ART's dump on SIGQUIT goes to the log), for the cause
{ grep -q ' FAILED ' $O/steps.txt || [ "$(grep -c '^Success' $O/install.txt)" != 2 ]; } && pkill -QUIT -s $BW -f 'ahl.D broker' && sleep 3
chk() { if eval "$2"; then echo "ok   $1" >> $O/summary.txt; else echo "FAIL $1" >> $O/summary.txt; ok=1; fi; }
chk "the broker serves in the device ART after the list's steps" "grep -q 'broker: serving /' $O/broker.log && grep -q 'system services: [0-9]* steps after' $O/broker.log"
chk "every step of the list ran, in its order" "[ \"\$(cut -d' ' -f1 $O/steps.txt)\" = \"\$(cat $O/list.txt)\" ]"
chk "no step failed" "! grep -q ' FAILED ' $O/steps.txt"
chk "the shell installs the apps through PackageManagerService" "[ \$(grep -c '^Success' $O/install.txt) = 2 ] && grep -qx 'package:io.github.jimbambuli.ahl.hello' $O/packages.txt && grep -qx 'package:io.github.jimbambuli.ahl.mod' $O/packages.txt"
chk "the starter app is a privileged app of /product" "grep -qx 'package:/product/priv-app/ApkStarter/ApkStarter.apk=io.github.jimbambuli.apkstarter' $O/starter.txt && grep -q 'PRIVILEGED' $O/starter.txt"
chk "ActivityManagerService starts its process through AHL's zygote socket, AOSP's zygote forks it" "grep -q 'system zygote: io.github.jimbambuli.ahl.hello uid [0-9]* seq [0-9]* forked by AOSP.s zygote' $O/broker.log"
chk "the activity reaches onResume" "grep -q 'HELLO onResume' $O/hello.txt"
chk "fonts: the app opens few fonts, all there through the fallback (FontManagerService's map)" "grep -q 'MOD fonts few glyphs true true true true true serif true mono true cjk true' $O/fonts.txt"
chk "... the system font map is nobody's to write" "grep -q 'MOD font map refused' $O/fonts.txt"
chk "the app's window has a buffer in SurfaceFlinger" "grep -A1 -E 'Layer \\[[0-9]+\\] .*io.github.jimbambuli.ahl.hello/io.github.jimbambuli.ahl.hello.Main#' $O/sf.txt | grep -qE '^ *visible reason=.*buffer=[0-9]+ frame=[1-9]'"
chk "an app's settings through the system process' provider (AhlAppConfig, ahl.app_config)" "grep -qx 'sdk=34' $O/config.txt && grep -qx 'label=.*' $O/config.txt"
chk "installd: an app's data where its sandbox sees it, linked at the services' path" "[ \"\$(cat $O/data.txt)\" = \"$H/apps/io.github.jimbambuli.ahl.mod/ce
$H/apps/io.github.jimbambuli.ahl.mod/de\" ]"
chk "... and gone with the app" "grep -q '^Success' $O/uninstall.txt && ! grep -q '^/' $O/uninstall.txt"
chk "installd: pm clear empties it" "grep -qx Success $O/clear.txt && grep -q 'stand-in: installd clearAppData io.github.jimbambuli.ahl.mod user 0 flags' $O/broker.log"
chk "a stand-in's method not implemented fails (installd freeCache)" "grep -q 'stand-in: installd freeCache from uid [0-9]*: unsupported' $O/broker.log"
chk "apexservice: a vendor APEX in the vendor partition" "grep -q 'apexservice with [0-9]* active packages.*, com.android.hardware.audio VENDOR' $O/broker.log"
chk "DeviceLockService runs (FEATURE_DEVICE_LOCK of its APEX): its controller app does not crash" "grep -q 'system services: step devicelock ok' $O/broker.log && ! grep -qs 'FATAL EXCEPTION' $H/log/com.android.devicelockcontroller.log"
chk "no linker refusal" "! grep -q 'not accessible for the namespace' $O/broker.log $H/log/*.log"
touch $O/done; for i in $(seq 100); do kill -0 $BW 2>/dev/null || break; sleep 0.1; done
grep -o 'stand-in: [^ ]* [^ ]*' $O/broker.log | sort -u > $O/standins.txt
kill -KILL -- -$BW 2>/dev/null; for i in $(seq 100); do pgrep -s $BW > /dev/null || break; sleep 0.1; done   # up to 10 s: under load a killed process takes a while to end (A1-1)
chk "every process ended with the broker" "! pgrep -s $BW > /dev/null"
mkdir -p $O/log; cp -r $H/log/. $O/log/ 2>/dev/null; findmnt -rn -o TARGET | grep -q "^$H" || rm -rf $H
cat $O/summary.txt; exit $ok
