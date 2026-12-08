#!/bin/bash
# Smoke test "shortcut": an app's pinned shortcut through AOSP's ShortcutService and LauncherAppsService (unchanged, step
# shortcut of data/system-services.txt), in the device world started as sysserv.sh starts it (broker/device-world.sh, no
# desktop session). The app io.github.jimbambuli.ahl.st (tests/apps/starttest) asks ShortcutManager.requestPinShortcut;
# ShortcutService hands the request to the default launcher (the starter app's stand-in, role HOME: its activity for
# ACTION_CONFIRM_PIN_SHORTCUT), which accepts it through LauncherApps.PinItemRequest as a user would; ShortcutService sends
# the app's result intent and lists the shortcut as pinned.
# Open (tests/smoke/new-path-open.txt, starterplus): the pinned shortcut's desktop entry, which starts it.
# usage: shortcut.sh TREE OUTDIR    exit 0 if every check passed (OUTDIR/summary.txt)
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); B=$T/broker; P=io.github.jimbambuli.ahl.st
: > $O/summary.txt; rm -f $O/done
H=$(mktemp -d /tmp/ahl-shortcut.XXXXXX)   # short: its sockets' paths have at most 108 bytes
mkdir -p $O/xdg $O/home; chmod 700 $O/xdg
export HOME=$O/home XDG_RUNTIME_DIR=$O/xdg
export DBUS_SYSTEM_BUS_ADDRESS=unix:path=/nonexistent/system_bus DBUS_SESSION_BUS_ADDRESS=unix:path=/nonexistent/session_bus
unset PULSE_SERVER WAYLAND_DISPLAY DISPLAY AHL_RUN
SB=(bwrap --unshare-pid --unshare-ipc --die-with-parent --cap-drop ALL --tmpfs / --dev /dev --tmpfs /dev/shm --proc /proc --ro-bind /usr /usr
  --symlink usr/lib /lib --symlink usr/lib64 /lib64 --symlink usr/bin /bin --symlink usr/sbin /sbin --ro-bind /etc /etc --tmpfs /tmp
  --dev-bind-try /dev/udmabuf /dev/udmabuf --dev-bind-try /dev/dri /dev/dri --ro-bind /sys /sys --bind $O $O --bind $H $H --setenv AHL_TREE /app/ahl --setenv AHL_HOME $H
  --setenv AHL_STARTER_APK /app/ahl/broker/ststarter.apk)   # as sysserv.sh (apk-starter's world_sandbox)
for e in $T/*; do SB+=(--ro-bind $(readlink -f $e) /app/ahl/${e##*/}); [ -L $e ] && SB+=(--ro-bind $(readlink -f $e) $(readlink -f $e)); done
setsid nice -n 19 "${SB[@]}" bash -c 'bash /app/ahl/broker/device-world.sh & w=$!
  for i in $(seq 300); do [ -S /dev/socket/logdr ] && break; sleep 0.1; done
  env -i /system/bin/logcat -b all > '$O'/logcat.txt 2>&1 &
  for i in $(seq 1800); do [ -e '$O'/done ] && break; kill -0 $w || break; sleep 0.1; done
  kill $w; wait $w' > $O/broker.log 2>&1 & BW=$!
for i in $(seq 1200); do grep -q 'broker: serving /' $O/broker.log && break; kill -0 $BW 2>/dev/null || break; sleep 0.1; done
export AHL_B=$B; . $B/layout.sh; ahl_layout $H
sh() { timeout 120 bash $B/box.sh am cmd cmd "$@"; }   # the shell's cmd SERVICE ARGS
L="$H/log/$P.log $O/logcat.txt"   # the app's System.err: its log file (box.sh appzygote) and logd
waitfor() { for i in $(seq $(( $2 * 10 ))); do grep -qE "$1" $L && return 0; sleep 0.1; done; return 1; }
sh package install -S $(stat -c %s $B/st.apk) < $B/st.apk > $O/install.txt 2>&1
timeout 60 bash $B/box.sh am cmd dumpsys launcherapps > $O/launcherapps.txt 2>&1
sh activity start-activity -W -n $P/.Main --es cmd pin > $O/start.txt 2>&1
waitfor 'ST pin result' 30
sh shortcut get-shortcuts --flags 4 $P > $O/pinned.txt 2>&1   # ShortcutManager.FLAG_MATCH_PINNED
touch $O/done; for i in $(seq 100); do kill -0 $BW 2>/dev/null || break; sleep 0.1; done
kill -KILL -- -$BW 2>/dev/null; for i in $(seq 100); do pgrep -s $BW > /dev/null || break; sleep 0.1; done
mkdir -p $O/log; cp -r $H/log/. $O/log/ 2>/dev/null; L="$O/log/$P.log $O/logcat.txt"
chk() { if grep -qE -- "$2" $3 2>/dev/null; then echo "ok   $1"; else echo "FAIL $1   ($2)"; fi >> $O/summary.txt; }
no() { if grep -qE -- "$2" $3 2>/dev/null; then echo "FAIL $1   ($(grep -E -- "$2" $3 | head -1 | cut -c1-200))"; else echo "ok   $1"; fi >> $O/summary.txt; }
chk "the shell installs the app through PackageManagerService" '^Success' $O/install.txt
no "LauncherAppsService is there" "Can't find service" $O/launcherapps.txt
chk "requestPinShortcut: supported, requested" 'ST pin supported true requested true' $L
chk "... the default launcher (the starter) gets the request and accepts it" 'ST pin shortcut pinned Pinned one valid true accepted true' "$O/log/io.github.jimbambuli.apkstarter.log $O/logcat.txt"
chk "... the app gets its result intent, one pinned shortcut" 'ST pin result 1' $L
chk "ShortcutService lists it as pinned" 'id=pinned' $O/pinned.txt
no "no step of the list failed" 'system services: step [a-z_]* FAILED' $O/broker.log
no "no linker refusal" 'not accessible for the namespace' $O/broker.log
if pgrep -s $BW > /dev/null; then echo "FAIL every process ended with the broker" >> $O/summary.txt; else echo "ok   every process ended with the broker" >> $O/summary.txt; fi
findmnt -rn -o TARGET | grep -q "^$H" || rm -rf $H
cat $O/summary.txt; ! grep -q '^FAIL' $O/summary.txt
