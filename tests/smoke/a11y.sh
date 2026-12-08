#!/bin/bash
# Smoke test "a11y": an app's accessibility service (io.github.jimbambuli.ahl.a11y, tests/apps/a11ytest) through AOSP's
# AccessibilityManagerService (unchanged, step accessibility of data/system-services.txt), in the device world started as
# sysserv.sh starts it (broker/device-world.sh, no desktop session). The shell installs and starts the app through the
# unchanged PackageManagerService and ActivityManagerService. The app lists its services (only the one protected by
# BIND_ACCESSIBILITY_SERVICE); the test enables it as a user does (Settings.Secure enabled_accessibility_services through
# the shell's `settings`); AccessibilityManagerService binds it, accessibility goes on, and the service reads Main's window
# (text, button), clicks the button (ACTION_CLICK), taps it with a gesture (dispatchGesture: MotionEventInjector), lists
# the windows and system actions, sets the soft keyboard's show mode, goes back (GLOBAL_ACTION_BACK: SystemActionPerformer)
# and disables itself (out of the setting, unbound). The app's text is marked as sensitive content: its window reaches
# SensitiveContentProtectionManagerService (step sensitivecontent).
# usage: a11y.sh TREE OUTDIR    exit 0 if every check passed (OUTDIR/summary.txt)
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); B=$T/broker; PKG=io.github.jimbambuli.ahl.a11y
: > $O/summary.txt; rm -f $O/done
H=$(mktemp -d /tmp/ahl-a11y.XXXXXX)   # short: its sockets' paths have at most 108 bytes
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
L="$H/log/$PKG.log $O/logcat.txt"   # the app's System.err: its log file (box.sh appzygote) and logd
waitfor() { for i in $(seq $(( $2 * 10 ))); do grep -qE "$1" $L && return 0; sleep 0.1; done; return 1; }
sh package install -S $(stat -c %s $B/a11y.apk) < $B/a11y.apk > $O/install.txt 2>&1
sh activity start-activity -W -n $PKG/.Main > $O/start.txt 2>&1
waitfor 'A11Y enabled ' 60
# the user's step: enable the service; then until it has disabled itself
sh settings put secure enabled_accessibility_services $PKG/.Svc > $O/settings.txt 2>&1
waitfor 'A11Y unbound' 30
sh settings get secure enabled_accessibility_services > $O/enabled.txt 2>&1
timeout 60 bash $B/box.sh am cmd dumpsys accessibility > $O/accessibility.txt 2>&1
sh settings get secure accessibility_enabled > $O/on.txt 2>&1
timeout 60 bash $B/box.sh am cmd dumpsys sensitive_content_protection_service > $O/sensitive.txt 2>&1
touch $O/done; for i in $(seq 100); do kill -0 $BW 2>/dev/null || break; sleep 0.1; done
kill -KILL -- -$BW 2>/dev/null; for i in $(seq 100); do pgrep -s $BW > /dev/null || break; sleep 0.1; done
mkdir -p $O/log; cp -r $H/log/. $O/log/ 2>/dev/null; L="$O/log/$PKG.log $O/logcat.txt"
chk() { if grep -qE -- "$2" $3 2>/dev/null; then echo "ok   $1"; else echo "FAIL $1   ($2)"; fi >> $O/summary.txt; }
no() { if grep -qE -- "$2" $3 2>/dev/null; then echo "FAIL $1   ($(grep -E -- "$2" $3 | head -1 | cut -c1-200))"; else echo "ok   $1"; fi >> $O/summary.txt; }
chk "the shell installs the app through PackageManagerService" '^Success' $O/install.txt
chk "installed services: the protected one with its capabilities (window content 1, gestures 32)" "A11Y installed $PKG/.Svc capabilities 33" $L
no "... not the one without BIND_ACCESSIBILITY_SERVICE" "A11Y installed $PKG/.Unprotected" $L
chk "accessibility off before" 'A11Y enabled false services 0' $L
chk "enabled in the setting: bound and initialised" 'A11Y connected Svc capabilities 33' $L
chk "accessibility on, the service listed as enabled" 'A11Y state true services 1' $L
chk "its events: the app's window" 'A11Y event TYPE_' $L
chk "window content: the button and the text by their text" 'A11Y found (Press me|PRESS ME) clickable true text 1' $L
chk "ACTION_CLICK on the button" 'A11Y action click true' $L; chk "... the app's click" 'A11Y clicked 1' $L
chk "windows: the app's, active" 'A11Y windows [1-9][0-9]* active true' $L
chk "system actions, back among them" 'A11Y system actions [1-9][0-9]* back true' $L
chk "a gesture: dispatched, completed" 'A11Y gesture completed' $L; chk "... a tap on the button" 'A11Y clicked 2' $L
chk "soft keyboard show mode: hidden, told to the listener" 'A11Y show mode hidden true now 1' $L; chk "... changed" 'A11Y show mode changed 1' $L
chk "... auto again" 'A11Y show mode auto true now 0' $L
chk "GLOBAL_ACTION_BACK: the app's back" 'A11Y global back true' $L; chk "... the activity's back" 'A11Y back' $L
chk "disableSelf: unbound" 'A11Y unbound' $L
no "... out of the setting" 'a11y' $O/enabled.txt
chk "... ACCESSIBILITY_ENABLED 0" '^0$' $O/on.txt
no "sensitive content: the service is there (SensitiveContentProtectionManagerService)" "SensitiveContentProtectionService shouldn't be null|Can't find service" "$L $O/sensitive.txt"
no "no step of the list failed" 'system services: step [a-z_]* FAILED' $O/broker.log
no "no linker refusal" 'not accessible for the namespace' $O/broker.log
if pgrep -s $BW > /dev/null; then echo "FAIL every process ended with the broker" >> $O/summary.txt; else echo "ok   every process ended with the broker" >> $O/summary.txt; fi
findmnt -rn -o TARGET | grep -q "^$H" || rm -rf $H
cat $O/summary.txt; ! grep -q '^FAIL' $O/summary.txt
