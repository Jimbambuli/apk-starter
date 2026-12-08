#!/bin/bash
# Smoke test "screen": Android's display follows the desktop session (AHL draft 7.3 §4 Energie, ahl.DesktopIdle), on the
# device world without a desktop of its own (world.sh; the display works without windows) with the session's state from
# deskfake.py on buses of the test's own, never the machine's. Two desktops as they tell it over freedesktop interfaces:
#   gnome  systemd-logind's display session (IdleHint, LockedHint), no org.freedesktop.ScreenSaver
#   kde    org.freedesktop.ScreenSaver (ActiveChanged) beside logind's LockedHint
# io.github.jimbambuli.ahl.screentest (installed and started through PackageManager and ActivityManager) plays a video on a
# SurfaceView without FLAG_KEEP_SCREEN_ON. Checked: while the session is active the display stays on beyond AOSP's default
# timeout of 60 s without input and the video plays on (gnome only: the timeout is the same in both); idle, screen saver
# and lock each put the display to sleep (PowerManagerService's wakefulness in dumpsys power, ACTION_SCREEN_OFF to the
# app), active again wakes it (ACTION_SCREEN_ON, the video's first frame again).
# usage: screen.sh TREE OUTDIR    exit 0 if all checks hold (OUTDIR/summary.txt: both desktops')
if [ "$1" != --desktop ]; then
  T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); r=0; : > $O/summary.txt
  for d in gnome kde; do bash $0 --desktop $d $T $O/$d > $O/$d.txt 2>&1 || r=1; sed "s/^\(ok  \|FAIL\) /\1 $d: /" $O/$d/summary.txt >> $O/summary.txt; done
  cat $O/summary.txt; exit $r
fi
DESK=$2; shift 2
. $(dirname $0)/world.sh; world_init "$1" "$2"
P=io.github.jimbambuli.ahl.screentest
mkfifo $O/desk.ctl
python3 -I $B/deskfake.py $DESK $O/bus < $O/desk.ctl > $O/deskfake.log 2>&1 & DF=$!
exec 7> $O/desk.ctl
for i in $(seq 50); do grep -q '^session ' $O/deskfake.log && break; sleep 0.1; done
export DBUS_SYSTEM_BUS_ADDRESS=$(sed -n 's/^system //p' $O/deskfake.log) DBUS_SESSION_BUS_ADDRESS=$(sed -n 's/^session //p' $O/deskfake.log)
world_start
install_apks $B/screentest.apk
M=$H/apps/$P/ce/files; mkdir -p $M   # the app's getFilesDir
ffmpeg -hide_banner -loglevel error -y -f lavfi -i "testsrc=s=640x480:r=30:d=10" -c:v libx264 -pix_fmt yuv420p -an $M/loop.mp4
desk() { echo "$*" >&7; }
cnt() { applog $P | grep -cE "$1"; }
# untilc REGEX N S: N lines of the app's log match, within S seconds
untilc() { for i in $(seq $(( $3 * 10 ))); do [ $(cnt "$1") -ge $2 ] && return 0; sleep 0.1; done; return 1; }
wake() { dumpsys power | sed -n 's/^ *mWakefulness=//p' | head -1; }
OFF='SCREEN broadcast android.intent.action.SCREEN_OFF interactive false' ON='SCREEN broadcast android.intent.action.SCREEN_ON interactive true'
start main $P/.Main
untilc 'SCREEN first frame' 1 60
chk "the app plays the video on its SurfaceView" "untilc 'SCREEN playing [0-9]+ s' 1 15"
if [ $DESK = gnome ]; then
  untilc 'SCREEN playing ([7-9][0-9]|[1-9][0-9]{2,}) s' 1 100
  chk "active session: the video plays over 70 s without input, the display on (no SCREEN_OFF, wakefulness Awake)" \
    "untilc 'SCREEN playing ([7-9][0-9]|[1-9][0-9]{2,}) s' 1 1 && [ \$(cnt 'SCREEN (surface destroyed|pause|broadcast)') = 0 ] && [ \"\$(wake)\" = Awake ]"
  away=(idle lock)
else away=(saver lock); fi
n=0
for a in "${away[@]}"; do
  n=$((n + 1)); desk $a true
  chk "$a: the display goes to sleep (SCREEN_OFF to the app, wakefulness Asleep)" "untilc '$OFF' $n 20 && [ \"\$(wake)\" = Asleep ]"
  desk $a false
  chk "$a over: the display wakes up (SCREEN_ON, wakefulness Awake), the video plays again" "untilc '$ON' $n 20 && [ \"\$(wake)\" = Awake ] && untilc 'SCREEN first frame' $((n + 1)) 30"
done
src=logind; [ $DESK = kde ] && src='screen saver'
chk "the state came from the desktop's $src (ahl.DesktopIdle)" "grep -q 'desktop idle: $src.*: display to sleep' $O/broker.log && grep -q 'system services: step desktopidle ok' $O/broker.log"
dumpsys power > $O/power.txt 2>&1
world_stop
exec 7>&-; kill $DF 2>/dev/null; wait $DF 2>/dev/null
applog $P > $O/app.log
world_end
