#!/bin/bash
# Smoke part modules on the device world: the broker's life (ahl.DeviceLife, ahl.Autostart, apk-starter) and what
# io.github.jimbambuli.ahl.mod asks of the unchanged services. A test session of its own (world.sh: kwin --virtual, private
# runtime directory and bus); life and ready drive apk-starter itself, each with a data directory of its own.
#   life   an app's persisted job: the autostart entry; `stop` is AOSP's shutdown (ShutdownThread, sys.powerctl: init's role);
#          the next start (the session's autostart) is a boot: BOOT_COMPLETED for a package started before, not for one never
#          started; the persisted job comes back from JobStore and runs; an alarm fires on the kernel's timers without the
#          wake-up (jni/alarm_device.c); alarm and job keep the broker without an app process; then it ends and the entry goes
#   ready  "background" (the starter's switch): only 1, only of the starter; the entry at once, the broker stays; a new
#          version replaces it at once when no app has work, else after the last one ends (broker-next); off: entry and broker go
#   api    the app's calls: media libraries and SharedMemory, the shell's rights are not an app's, LauncherApps, accounts,
#          usage observers, a binder handed between apps (its death reaches the receiver)
# usage: modules.sh TREE OUTDIR [PART...]   exit 0 if all pass; OUTDIR/summary.txt
. $(dirname $0)/world.sh; world_init $1 $2 desktop -- "$@"; shift 2
PARTS=${*:-life ready api}
P=io.github.jimbambuli.ahl.mod S=io.github.jimbambuli.apkstarter
ENTRY=autostart/io.github.Jimbambuli.ApkStarter.desktop
KWIN_SCREENSHOT_NO_PERMISSION_CHECKS=1 kwin_wayland --virtual --no-lockscreen --socket ahlmod --width 1600 --height 1200 > $O/kwin.log 2>&1 & KP=$!
for i in $(seq 50); do [ -S $XDG_RUNTIME_DIR/ahlmod ] && break; sleep 0.2; done
export WAYLAND_DISPLAY=ahlmod

# has REGEX S FILE: a line within S seconds. Waiting is progress for bau's guard (alive: touched each second)
TOP=$O; alive() { touch $TOP/alive; }
has() { for i in $(seq $(( $2 * 10 ))); do [ $(( i % 10 )) = 0 ] && alive; grep -qaE "$1" $3 2>/dev/null && return 0; sleep 0.1; done; echo "timeout: $1" >> $O/out.txt; return 1; }

# apk-starter with a data directory of its own (in /tmp: its sockets' paths), as a desktop session runs it
cli_init() {   # NAME
  O=$O/$1; mkdir -p $O; : > $O/summary.txt
  W=$(mktemp -d /tmp/ahl-mod.XXXXXX)
  export AHL_HOME=$W AHL_TREE=$T XDG_CONFIG_HOME=$O/config AHL_STARTER_APK=/app/ahl/broker/ststarter.apk
  ahl_layout $W; A=$AHL_LOG/$P.log A2=$AHL_LOG/${P}2.log E=$XDG_CONFIG_HOME/$ENTRY
}
. $B/layout.sh
cli() { timeout 120 bash $B/apk-starter "$@"; }
runs() { ! flock -n $W/broker.lock true; }
gen() { stat -c %.9Y $W/run/device/props.txt 2>/dev/null; }   # which broker: its world's properties are made anew at each start
ended() { local t=$(date +%s); while runs && [ $(( $(date +%s) - t )) -lt $1 ]; do alive; sleep 0.5; done; echo $(( $(date +%s) - t )); }
cli_end() {
  runs && cli stop > /dev/null 2>&1
  cp -r $W/log $O/log 2>/dev/null; findmnt -rn -o TARGET | grep -q "^$W" || rm -rf $W
  A=$O/log/$P.log A2=$O/log/${P}2.log   # the apps' logs kept
}

life() {
  cli_init life
  cli install $B/mod.apk > $O/install.txt 2>&1; cli install --allow-old-target $B/mod2.apk >> $O/install.txt 2>&1   # targetSdk 23
  cli $P -- --es url job,finish > $O/start1.txt 2>&1; has 'MOD job set 1' 20 $A
  for i in $(seq 150); do [ -f $E ] && break; sleep 0.1; done; cp $E $O/entry.txt 2>/dev/null; sleep 3
  cp $AHL_LOG/broker.log $O/broker1.log
  local t=$(date +%s); cli stop > $O/stop.txt 2>&1; echo "stop rc $? after $(( $(date +%s) - t )) s" >> $O/stop.txt
  cp $AHL_LOG/broker.log $O/broker1-end.log; cp $AHL_LOG/device.log $O/device1.log 2>/dev/null
  [ -f $E ] && echo "entry after stop" >> $O/out.txt
  cli boot > $O/boot.txt 2>&1   # as the session's autostart
  has "manifest $P android.intent.action.BOOT_COMPLETED" 30 $A
  cli $P -- --es url alarm,finish > $O/start2.txt 2>&1; has 'MOD alarm set' 20 $A; sleep 2
  cli shell cmd activity kill $P > $O/kill1.txt 2>&1   # its cached process: alarm and job alone keep the broker
  has 'MOD alarm fired rtc' 70 $A && echo "alarm fired, broker $(runs && echo runs)" >> $O/out.txt
  has 'MOD job ran 7' 120 $A && echo "job ran, broker $(runs && echo runs)" >> $O/out.txt
  cli shell dumpsys alarm > $O/alarm.txt 2>&1   # the text dump reads the kernel's timers (getNextAlarm)
  sleep 2; cli shell cmd activity kill $P > $O/kill2.txt 2>&1
  echo "ended after $(ended 70) s" >> $O/out.txt; [ -f $E ] || echo "entry gone" >> $O/out.txt
  cp $AHL_LOG/broker.log $O/broker2.log; cli_end
  chk "an app's persisted job: the autostart entry (apk-starter boot)" "grep -q '^Exec=.*apk-starter.* boot$' $O/entry.txt && grep -q 'autostart entry $E' $O/broker1.log"
  chk "stop: AOSP's shutdown (ShutdownThread, sys.powerctl as init's), nothing killed" "grep -q 'stop rc 0' $O/stop.txt && grep -q 'sys.powerctl=shutdown' $O/device1.log && ! grep -q 'killed' $O/stop.txt"
  chk "... the entry stays" "grep -q 'entry after stop' $O/out.txt"
  chk "the next start is a boot: BOOT_COMPLETED for the package started before" "[ \$(grep -c 'manifest $P android.intent.action.BOOT_COMPLETED' $A) = 1 ]"
  chk "... not for a package never started (stopped)" "[ \$(grep -c '^Success' $O/install.txt) = 2 ] && ! grep -q 'BOOT_COMPLETED' $A2"
  chk "... LOCKED_BOOT_COMPLETED only for direct boot aware receivers" "! grep -q 'LOCKED_BOOT_COMPLETED' $A"
  chk "the persisted job comes back (JobStore) and runs, the broker kept by it" "grep -q 'MOD job ran 7 ä' $A && grep -q 'job ran, broker runs' $O/out.txt"
  chk "alarms fire on the kernel's timers without the wake-up, the broker kept by them" "grep -q 'MOD alarm fired null' $A && grep -q 'alarm fired, broker runs' $O/out.txt && grep -q 'wake-up alarm clocks refused' $O/broker2.log"
  chk "... no fallback of AlarmManagerService" "! grep -q 'getAlarmOperationBundle\|Unable to set kernel alarm' $O/broker2.log"
  chk "nothing left: the broker ends, the entry goes" "grep -qE 'ended after ([3-5][0-9]) s' $O/out.txt && grep -q 'entry gone' $O/out.txt"
}

ready() {
  cli_init ready
  cli install $B/mod.apk > $O/install.txt 2>&1
  cli shell config put $S background 2 > /dev/null 2>&1; echo "wrong value rc $?" >> $O/out.txt
  cli shell config put $P background 1 > /dev/null 2>&1; echo "another package rc $?" >> $O/out.txt
  cli shell config put $S background 1 > /dev/null 2>&1; for i in $(seq 100); do [ -f $E ] && break; sleep 0.1; done
  echo "on: entry $(grep -c 'apk-starter.* boot' $E 2>/dev/null)" >> $O/out.txt; for i in $(seq 40); do alive; sleep 1; done; echo "on: runs $(runs && echo yes || echo no)" >> $O/out.txt
  local g=$(gen); echo another > $W/run/version; cli list > /dev/null 2> $O/list1.err
  [ "$g" != "$(gen)" ] && runs && echo "replaced idle: entry $(ls $E 2>/dev/null | wc -l)" >> $O/out.txt
  cli $P > $O/start.txt 2>&1; has "MOD $P pid" 20 $A
  g=$(gen); echo another > $W/run/version; cli list > /dev/null 2> $O/list2.err
  [ "$g" = "$(gen)" ] && grep -q 'was updated' $O/list2.err && echo "busy: the previous version goes on" >> $O/out.txt
  cli shell cmd activity force-stop $P > /dev/null 2>&1
  for i in $(seq 300); do [ "$g" != "$(gen)" ] && [ -S $W/run/sock/shell.sock ] && break; [ $(( i % 10 )) = 0 ] && alive; sleep 0.1; done
  [ "$g" != "$(gen)" ] && runs && echo "replaced after the last app" >> $O/out.txt
  cli shell config put $S background > /dev/null 2>&1; for i in $(seq 100); do [ -f $E ] || break; sleep 0.1; done
  echo "off: entry $(ls $E 2>/dev/null | wc -l)" >> $O/out.txt; echo "off: ended after $(ended 70) s" >> $O/out.txt
  cli_end
  chk "background: only 1, only of the starter" "grep -q 'wrong value rc [1-9]' $O/out.txt && grep -q 'another package rc [1-9]' $O/out.txt"
  chk "on: the entry at once, the broker stays" "grep -qx 'on: entry 1' $O/out.txt && grep -qx 'on: runs yes' $O/out.txt"
  chk "a new version replaces it at once when no app has work, the entry stays" "grep -qx 'replaced idle: entry 1' $O/out.txt"
  chk "... with an app at work the previous version goes on" "grep -qx 'busy: the previous version goes on' $O/out.txt"
  chk "... and the new one takes over after the last app" "grep -qx 'replaced after the last app' $O/out.txt"
  chk "off: the entry goes, the broker ends after 30 s" "grep -qx 'off: entry 0' $O/out.txt && grep -qE 'off: ended after [3-4][0-9] s' $O/out.txt"
}

api() {
  local X=$XDG_RUNTIME_DIR; O=$O/api; mkdir -p $O; : > $O/summary.txt; WMODE=plain   # the session's KWin above
  world_start --bind $X $X
  install_apks $B/mod.apk; sh package install --bypass-low-target-sdk-block -S $(stat -c %s $B/mod2.apk) < $B/mod2.apk >> $O/install.txt 2>&1   # targetSdk 23
  sh settings put global hidden_api_policy 1 >> $O/install.txt 2>&1   # as for AOSP's tests: the app reaches the hidden calls, the services check them
  start plain $P/.Main; waitfor 'MOD shared memory' 30
  start cmds $P/.Main -S --es url shell,launcher,account,usage,pass; waitfor 'MOD pass after (linked|linkToDeath)' 60; waitfor 'MOD usage limit' 20; sleep 2
  KP= world_stop; local A="applog $P" A2="applog ${P}2"   # the session's KWin stays
  chk "an app without sound or codecs has none of their libraries" "$A | grep -qF 'MOD media libraries []'"
  chk "SharedMemory" "$A | grep -q 'MOD shared memory 4096 7 read only true'"
  chk "an app asking for the shell's permissions: SecurityException" "$A | grep -q 'MOD shell startDelegateShellPermissionIdentity SecurityException'"
  chk "an app force-stopping another: SecurityException" "$A | grep -q 'MOD shell forceStopPackage SecurityException'"
  chk "an app injecting a key into its own window: SecurityException" "$A | grep -q 'MOD shell injectInputEvent SecurityException'"
  chk "an app asking how many users could be added: SecurityException" "$A | grep -q 'MOD shell users SecurityException'"
  chk "launcher apps: its own launcher activity, package enabled, no shortcut host" "$A | grep -q 'MOD launcher own 1 io.github.jimbambuli.ahl.mod.Main enabled true host false'"
  chk "... shortcuts without the host permission: SecurityException" "$A | grep -q 'MOD launcher shortcuts SecurityException'"
  chk "accounts: none of a type nobody authenticates, no authenticator of its own" "$A | grep -q 'MOD account types 0 accounts 0'"
  chk "... the password of another app's account type: SecurityException" "$A | grep -q 'MOD account password SecurityException'"
  chk "usage observers: an app registering one: SecurityException" "$A | grep -q 'MOD usage observer SecurityException'"
  chk "... and a usage limit: SecurityException" "$A | grep -q 'MOD usage limit SecurityException'"
  chk "a binder handed on, its process ends right after: the receiver hears binderDied" "$A2 | grep -q 'MOD pass during linked' && $A2 | grep -q 'MOD pass during binderDied'"
  chk "a binder dead before it is handed on: its obituary at once, linkToDeath says DEAD_OBJECT" "$A | grep -q 'MOD pass own binderDied true' && $A2 | grep -q 'MOD pass after alive false' && $A2 | grep -q 'MOD pass after linkToDeath DeadObjectException'"
}

W8=; for p in $PARTS; do ( $p ) & W8="$W8 $!"; done; wait $W8   # not the session's KWin
for p in $PARTS; do sed "s/^\(ok  \|FAIL\) /&$p: /" $O/$p/summary.txt; done > $O/summary.txt
kill $KP 2> /dev/null; wait $KP 2> /dev/null
cat $O/summary.txt
! grep -q '^FAIL' $O/summary.txt
