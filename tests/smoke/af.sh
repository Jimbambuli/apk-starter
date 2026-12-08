#!/bin/bash
# Smoke test "af": autofill and Credential Manager through AOSP's AutofillManagerService and CredentialManagerService
# (unchanged, steps autofill and credential of data/system-services.txt; the product declares FEATURE_AUTOFILL and
# FEATURE_CREDENTIALS) with the test app io.github.jimbambuli.ahl.af (tests/apps/aftest), in the device world started as
# sysserv.sh starts it (broker/device-world.sh, no desktop session):
#   fill  the app's own autofill service, chosen as the user's autofill service (Settings.Secure autofill_service through the
#         shell's `settings`, as the settings app writes it), is bound; its fill request carries the form's views and hints
#         (the activity's AssistStructure); the dropdown with its dataset (AutoFillUI's FillUi) is a window of the system
#         process in WindowManagerService
#   cred  Credential Manager: a component that is no enabled provider, a password request without any provider ends in
#         TYPE_NO_CREDENTIAL
# Not checked here (open): a tap on the dropdown and the save dialog, windows of the system process,
# which the Wayland bridge does not show on the desktop (it shows the apps' tasks).
# usage: af.sh TREE OUTDIR    exit 0 if every check passed (OUTDIR/summary.txt)
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); B=$T/broker; AF=io.github.jimbambuli.ahl.af
: > $O/summary.txt; rm -f $O/done
H=$(mktemp -d /tmp/ahl-af.XXXXXX)   # short: its sockets' paths have at most 108 bytes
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
L="$H/log/$AF.log $O/logcat.txt"   # the app's System.err: its log file (box.sh appzygote) and logd
waitfor() { for i in $(seq $(( $2 * 10 ))); do grep -qE "$1" $L && return 0; sleep 0.1; done; return 1; }
sh package install -S $(stat -c %s $B/af.apk) < $B/af.apk > $O/install.txt 2>&1
timeout 60 bash $B/box.sh am cmd dumpsys autofill > $O/autofill.txt 2>&1
timeout 60 bash $B/box.sh am cmd dumpsys credential > $O/credential.txt 2>&1
# fill: the user's choice, then the form
sh settings put secure autofill_service $AF/.Fill > $O/setting.txt 2>&1; sh settings get secure autofill_service >> $O/setting.txt 2>&1
sh activity start-activity -W -n $AF/.Login --es url enabled,fill > $O/start-fill.txt 2>&1
waitfor 'AF service fill request' 30 && waitfor 'AF done' 10; sleep 2
timeout 60 bash $B/box.sh am cmd dumpsys window windows > $O/windows.txt 2>&1
# cred: a second form, in a new process (-S: the same intent would only bring the task to the front)
n=$(cat $L 2>/dev/null | grep -c 'AF done')
sh activity start-activity -S -W -n $AF/.Login --es url cred > $O/start-cred.txt 2>&1
for i in $(seq 300); do [ $(cat $L 2>/dev/null | grep -c 'AF done') -gt $n ] && break; sleep 0.1; done
touch $O/done; for i in $(seq 100); do kill -0 $BW 2>/dev/null || break; sleep 0.1; done
kill -KILL -- -$BW 2>/dev/null; for i in $(seq 100); do pgrep -s $BW > /dev/null || break; sleep 0.1; done
mkdir -p $O/log; cp -r $H/log/. $O/log/ 2>/dev/null; L="$O/log/$AF.log $O/logcat.txt"
chk() { if grep -qE -- "$2" $3 2>/dev/null; then echo "ok   $1"; else echo "FAIL $1   ($2)"; fi >> $O/summary.txt; }
no() { if grep -qE -- "$2" $3 2>/dev/null; then echo "FAIL $1   ($(grep -E -- "$2" $3 | head -1 | cut -c1-200))"; else echo "ok   $1"; fi >> $O/summary.txt; }
chk "the shell installs the app through PackageManagerService" '^Success' $O/install.txt
no "the services are there (autofill, credential)" "Can't find service" "$O/autofill.txt $O/credential.txt"
chk "the shell sets the autofill service" "$AF/.Fill" $O/setting.txt
chk "AutofillManager: enabled, the app's chosen service" "AF enabled true supported true own true service ComponentInfo\{$AF/$AF.Fill\}" $L
chk "the service is bound" 'AF service connected' $L
chk "its fill request: the activity's views with their hints" "AF service fill request $AF/.Login views [0-9]+ hints username password" $L
chk "the dropdown: FillUi's window of the system process in WindowManagerService" 'Window\{[0-9a-f]+ u0 Autofill UI\}' $O/windows.txt
chk "CredentialManager: the service is there, the app's component is no enabled provider" 'AF cred manager true enabled false' $L
chk "a password request without providers: TYPE_NO_CREDENTIAL" 'AF cred error android.credentials.GetCredentialException.TYPE_NO_CREDENTIAL' $L
no "no failure" 'AF FAILED' $L
no "the services run without unimplemented calls" 'UNIMPLEMENTED' $O/broker.log
no "no step of the list failed" 'system services: step [a-z_]* FAILED' $O/broker.log
no "no linker refusal" 'not accessible for the namespace' $O/broker.log
if pgrep -s $BW > /dev/null; then echo "FAIL every process ended with the broker" >> $O/summary.txt; else echo "ok   every process ended with the broker" >> $O/summary.txt; fi
findmnt -rn -o TARGET | grep -q "^$H" || rm -rf $H
cat $O/summary.txt; ! grep -q '^FAIL' $O/summary.txt
