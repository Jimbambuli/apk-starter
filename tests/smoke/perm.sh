#!/bin/bash
# Smoke test "perm": runtime permissions as on a device, on the device world in a desktop session of the test's own (world.sh):
#  - the app permtest asks for CAMERA, RECORD_AUDIO and POST_NOTIFICATIONS; AOSP's PermissionController shows its dialog in
#    the app's task, the user answers each (taps on its buttons by their resource ids: while using the app, don't allow, allow)
#    and the app gets the result 7 with exactly these decisions;
#  - the permission APIs an app reaches (permtest's Api: its own failures 0);
#  - a resize of the app's task (cmd activity task resize) relaunches its activity (configuration change);
#  - the decisions are kept over a restart of the world.
# usage: perm.sh TREE OUTDIR    exit 0 if all checks hold (OUTDIR/summary.txt)
. $(dirname $(readlink -f $0))/world.sh; world_init "$1" "$2" desktop -- "$@"
P=io.github.jimbambuli.ahl.permtest; PC=com.android.permissioncontroller
DECIDED='CAMERA=GRANTED RECORD_AUDIO=DENIED POST_NOTIFICATIONS=GRANTED'
world_start
install_apks $B/permtest.apk
start main $P/.Main
waitfor 'PT check' 30; sleep 1
tap Button#1 "$P/"; waitfor 'PT request' 10   # Ask permissions
for b in allow_foreground_only deny allow; do tap id/permission_${b}_button $PC; sleep 2; done
waitfor "PT result 7 $DECIDED" 10
waitfor 'PT api done failures' 60
TK=$(dumpsys activity activities | grep -oE "#[0-9]+ type=standard A=[0-9]+:$P" | head -1 | cut -d' ' -f1 | tr -d '#')
[ -n "$TK" ] && sh activity task resize $TK 100 100 800 600 > $O/resize.txt 2>&1; waitfor 'PT Main destroy \(changing configurations\)' 10
dumpsys package $P > $O/package.txt 2>&1
cp $L $O/logcat-1.txt; WKEEP=1 world_stop; N1=$(applog $P | wc -l)
# a restart: the same data
WH=$H world_start
start again $P/.Main; for i in $(seq 300); do applog $P | tail -n +$((N1 + 1)) | grep -q 'PT check' && break; sleep 0.1; done
applog $P | tail -n +$((N1 + 1)) > $O/app-again.log
world_stop
{ applog $P; grep -a 'PT ' $O/logcat-1.txt $L; } > $O/app.log
chk "the app is installed through PackageManagerService, started through ActivityManagerService (am start -W)" "grep -q '^Success' $O/install.txt && grep -q '^Status: ok' $O/start-main.txt"
chk "PermissionController's dialog in the app's task: each decision by a tap on its button" "[ \$(grep -c '^tap id/permission_.* at ' $O/drive.txt) = 3 ]"
chk "the app gets the result with these decisions ($DECIDED)" "grep -q 'PT result 7 $DECIDED' $O/app.log"
chk "... PackageManager has them" "grep -q 'android.permission.CAMERA: granted=true' $O/package.txt && grep -q 'android.permission.RECORD_AUDIO: granted=false' $O/package.txt"
chk "the permission APIs an app reaches: no failure" "grep -q 'PT api done failures 0' $O/app.log"
chk "a resize of its task relaunches its activity (configuration change)" "[ -n '$TK' ] && grep -q 'PT Main destroy (changing configurations)' $O/app.log"
chk "the decisions are kept over a restart of the world" "grep -q '^Status: ok' $O/start-again.txt && grep -q 'PT check $DECIDED' $O/app-again.log"
world_end
