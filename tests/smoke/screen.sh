#!/bin/bash
# Smoke test "screen": Android's display follows the desktop session (AHL draft 7.3 §4 Energie, ahl.DesktopIdle), on the
# device world without a desktop of its own (world.sh; the display works without windows) with the session's state from
# deskfake.py on buses of the test's own, never the machine's. Two desktops as they tell it over freedesktop interfaces:
#   gnome  systemd-logind's display session (IdleHint, LockedHint), no org.freedesktop.ScreenSaver
#   kde    org.freedesktop.ScreenSaver (ActiveChanged) beside logind's LockedHint
# io.github.jimbambuli.ahl.screentest (installed and started through PackageManager and ActivityManager) plays a video on a
# SurfaceView without FLAG_KEEP_SCREEN_ON. Checked: while the session is active the display stays on beyond AOSP's default
# timeout of 60 s without input and the video plays on (gnome only: the timeout is the same in both); idle, screen saver,
# lock and the machine's sleep (logind's PrepareForSleep) each put the display to sleep (PowerManagerService's wakefulness
# in dumpsys power, ACTION_SCREEN_OFF to the app), active again wakes it (ACTION_SCREEN_ON, the video's first frame again);
# the machine's sleep under logind's delay inhibitor, and after it with the session locked the display stays asleep (gnome).
# The other direction: the app with FLAG_KEEP_SCREEN_ON inhibits the desktop's idle (gnome: xdg-desktop-portal's Inhibit,
# kde: org.freedesktop.ScreenSaver.Inhibit), ended while the session is locked and when the app is closed.
# The product's settings upgrade (kde): a world set up before with AOSP's 60 s stored gets the product's timeout once, a
# value chosen after it stays.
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
  away=(idle lock sleep)
else away=(saver lock sleep); fi
n=0
for a in "${away[@]}"; do
  n=$((n + 1)); desk $a true
  chk "$a: the display goes to sleep (SCREEN_OFF to the app, wakefulness Asleep)" "untilc '$OFF' $n 20 && [ \"\$(wake)\" = Asleep ]"
  desk $a false
  chk "$a over: the display wakes up (SCREEN_ON, wakefulness Awake), the video plays again" "untilc '$ON' $n 20 && [ \"\$(wake)\" = Awake ] && untilc 'SCREEN first frame' $((n + 1)) 30"
done
dcnt() { grep -cE "$1" $O/deskfake.log; }
untildc() { for i in $(seq $(( $3 * 10 ))); do [ $(dcnt "$1") -ge $2 ] && return 0; sleep 0.1; done; return 1; }   # REGEX N S, in deskfake's log
chk "the machine's sleep under logind's delay inhibitor: it ends once the display sleeps, a new one after" \
  "[ \$(dcnt '^released sleep delay') = 1 ] && [ \$(dcnt '^call Inhibit sleep APK Starter .* delay') = 2 ]"
if [ $DESK = gnome ]; then
  n=$((n + 1)); desk lock true; untilc "$OFF" $n 20; desk sleep true; desk sleep false; sleep 3
  chk "after the machine's sleep with the session locked: the display stays asleep" "[ \"\$(wake)\" = Asleep ] && [ \$(cnt '$ON') = $((n - 1)) ]"
  desk lock false
  chk "... until the unlock" "untilc '$ON' $n 20 && [ \"\$(wake)\" = Awake ]"
fi
src=logind; [ $DESK = kde ] && src='screen saver'
chk "the state came from the desktop's $src and logind's PrepareForSleep (ahl.DesktopIdle)" \
  "grep -q 'desktop idle: $src.*: display to sleep' $O/broker.log && grep -q 'desktop idle: machine sleep: .*sleep=true: display to sleep' $O/broker.log && grep -q 'system services: step desktopidle ok' $O/broker.log"

# the other direction: a video app keeps the display on (FLAG_KEEP_SCREEN_ON), the desktop does not go idle
if [ $DESK = gnome ]; then INH='^call Inhibit portal 8 ' END='^call Close /org/freedesktop/portal/desktop/request/' how="xdg-desktop-portal's Inhibit"
else INH='^call Inhibit /org/freedesktop/ScreenSaver APK Starter ' END='^call UnInhibit ' how='org.freedesktop.ScreenSaver.Inhibit'; fi
sh activity force-stop $P; start keep $P/.Main --ez keep true
chk "a video app with FLAG_KEEP_SCREEN_ON: the desktop's idle inhibited ($how), only by it" \
  "untilc 'SCREEN keep screen on' 1 30 && untildc '$INH' 1 20 && [ \$(dcnt '$END') = 0 ] && [ \$(dcnt '^call Inhibit (portal|/org/freedesktop/ScreenSaver)') = 1 ]"
n=$((n + 1)); desk lock true
chk "... locked: Android's display asleep, the inhibitor ends" "untilc '$OFF' $n 20 && [ \"\$(wake)\" = Asleep ] && untildc '$END' 1 20"
desk lock false
chk "... unlocked: the display on, the desktop's idle inhibited again" "untilc '$ON' $n 20 && untildc '$INH' 2 20"
sh activity force-stop $P
chk "the app closed: the inhibitor ends" "untildc '$END' 2 20 && [ \$(dcnt '$INH') = 2 ]"
dumpsys power > $O/power.txt 2>&1

if [ $DESK = kde ]; then   # the product's settings upgrade (ahl.SettingsUpgrade)
  SV=$H/broker/system/users/0/ahl_settings_version
  tmo() { sh settings get system screen_off_timeout | tr -d '\r '; }
  # put VALUE: written as the shell; returns once SettingsProvider has written its file (SettingsState writes it later)
  put() { touch $O/put.ref; sh settings put system screen_off_timeout $1
    for i in $(seq 100); do [ $H/broker/system/users/0/settings_system.xml -nt $O/put.ref ] && return 0; sleep 0.1; done; return 1; }
  chk "a new world: the product's screen-off timeout, its settings at the product's version 1" "[ \"\$(tmo)\" = 2147483647 ] && [ \"\$(cat $SV)\" = 1 ]"
  # as a world set up before: AOSP's default of 60 s stored, no version of the product's steps
  chk "60 s stored as the shell (SettingsProvider wrote its file)" "put 60000"; cp $O/broker.log $O/broker-1.log; cp $L $O/logcat-1.txt; WKEEP=1 world_stop; rm -f $SV
  WH=$H world_start
  chk "a world set up before (60 s stored): the product's timeout once" \
    "[ \"\$(tmo)\" = 2147483647 ] && [ \"\$(cat $SV)\" = 1 ] && grep -q 'settings of user 0: screen_off_timeout 60000 -> 2147483647' $O/broker.log"
  chk "60 s chosen as the shell (SettingsProvider wrote its file)" "put 60000"; cp $O/broker.log $O/broker-2.log; cp $L $O/logcat-2.txt; WKEEP=1 world_stop
  WH=$H world_start
  chk "a value chosen after it (60 s) stays" "[ \"\$(tmo)\" = 60000 ] && ! grep -q 'settings of user 0 upgraded' $O/broker.log"
fi
world_stop
exec 7>&-; kill $DF 2>/dev/null; wait $DF 2>/dev/null
applog $P > $O/app.log
world_end
