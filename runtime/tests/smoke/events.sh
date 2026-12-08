#!/bin/bash
# Smoke test "events": the system's broadcasts from the desktop's state, with fake system services (evfake.py: UPower,
# systemd-timedated, systemd-logind) on a private bus and a fake Settings portal (portalfake.py) on the session bus;
# io.github.jimbambuli.ahl.evtest (headless) logs what its receivers get:
#   battery    sticky BATTERY_CHANGED from UPower, POWER_DISCONNECTED/CONNECTED, BATTERY_LOW/OKAY at 20/25 %; POWER_CONNECTED
#              not to a manifest receiver of an app targeting O or later
#   time zone  TIMEZONE_CHANGED with the new zone, which the app's default time zone is already; also to its manifest receiver
#   screen     SCREEN_OFF/ON and USER_PRESENT from the session's lock and the machine's sleep; PowerManager.isInteractive follows
#   storage    DEVICE_STORAGE_LOW (sticky) and DEVICE_STORAGE_OK through `cmd devicestoragemonitor force-low|force-not-low -f`
#   config     CONFIGURATION_CHANGED when the desktop turns dark (Settings portal)
#   tick       TIME_TICK within a minute
#   package    MY_PACKAGE_REPLACED to the updated package's manifest receiver (the update ends its process)
#   locale     the desktop's language changed since the last run: LOCALE_CHANGED at the broker's start, to the manifest receiver
# Not here: TIME_SET (setting the clock needs CAP_SYS_TIME of the machine) and DATE_CHANGED (local midnight).
# usage: events.sh TREE OUTDIR    exit 0 if all pass; OUTDIR/summary.txt
T=$(readlink -f $1); O=$2
[ -d $O ] && weg $O > /dev/null
mkdir -p $O; O=$(readlink -f $O); B=$(readlink -f $T/broker)
export AHL_A=$(readlink -f $T/art) AHL_S=$(readlink -f $T/system) AHL_B=$B AHL_RUN=$O/run AHL_REG=$O/reg
P=io.github.jimbambuli.ahl.evtest L=$O/log/$P.log
mkdir -p $AHL_RUN $AHL_REG/$P $O/xdg $O/home; chmod 700 $O/xdg
cp $B/evtest.apk $AHL_REG/$P/base.apk
echo "$P 10160 started android.permission.POST_NOTIFICATIONS=granted" > $AHL_REG/packages.conf
printf '%s\n' "org.freedesktop.appearance color-scheme u 2" > $O/look.ctl
export HOME=$O/home XDG_RUNTIME_DIR=$O/xdg DBUS_SYSTEM_BUS_ADDRESS=unix:path=/nonexistent/system_bus
. $B/docguard.sh; doc_guard || exit 2
mkfifo $O/ctl
cat > $O/inner.sh <<IN
unset PULSE_SERVER WAYLAND_DISPLAY DISPLAY AHL_PULSE AHL_INPUT AHL_PIPEWIRE
python3 -I $B/evfake.py $O/sysbus < $O/ctl > $O/fake.log 2>&1 & FP=\$!
exec 7> $O/ctl
for i in \$(seq 100); do grep -q '^bus ' $O/fake.log && break; sleep 0.05; done
export AHL_SYSTEM_BUS=\$(sed -n 's/^bus //p' $O/fake.log)
AHL_FAKE_LOOK=$O/look.ctl python3 -I $B/portalfake.py $O/none > $O/portal.log 2>&1 & PP=\$!
c() { echo "\$*" >&7; }
w() { for i in \$(seq \${2:-100}); do grep -qE "\$1" $L 2>/dev/null && return; sleep 0.1; done; echo "timeout: \$1"; }
broker() { LANG=\$1 bash $B/box.sh broker 2> $O/broker-\$1.log & BP=\$!
  for i in \$(seq 300); do [ -S $AHL_RUN/sock/shell.sock ] && grep -q 'broker: serving' $O/broker-\$1.log && break; sleep 0.1; done; }
sh() { bash $B/box.sh am cmd cmd "\$@" >> $O/cmd.txt 2>&1; }
broker de_CH.UTF-8
bash $B/box.sh am $P 1 headless 2> $O/am.log
w 'EV ready' 300
c set /org/freedesktop/UPower org.freedesktop.UPower OnBattery true
c set /org/freedesktop/UPower/devices/DisplayDevice org.freedesktop.UPower.Device State 'uint32 2'; w 'POWER_DISCONNECTED'
c set /org/freedesktop/UPower/devices/DisplayDevice org.freedesktop.UPower.Device Percentage 15.0; w 'BATTERY_LOW'
c set /org/freedesktop/UPower/devices/DisplayDevice org.freedesktop.UPower.Device Percentage 30.0; c set /org/freedesktop/UPower org.freedesktop.UPower OnBattery false; w 'BATTERY_OKAY'
c set /org/freedesktop/timedate1 org.freedesktop.timedate1 Timezone '"Asia/Tokyo"'; w 'manifest android.intent.action.TIMEZONE_CHANGED'
c set /org/freedesktop/login1/session/_31 org.freedesktop.login1.Session LockedHint true; w 'SCREEN_OFF'
c set /org/freedesktop/login1/session/_31 org.freedesktop.login1.Session LockedHint false; w 'USER_PRESENT'
c sleep true; sleep 1; c sleep false; sleep 1
sh devicestoragemonitor force-low -f; w 'registered android.intent.action.DEVICE_STORAGE_LOW'
sh devicestoragemonitor force-not-low -f; w 'DEVICE_STORAGE_OK'; sh devicestoragemonitor reset
sh notification allow_listener $P/$P.Listener; w 'EV tile request'
printf '%s\n' "org.freedesktop.appearance color-scheme u 1" > $O/look.ctl; w 'CONFIGURATION_CHANGED'
w 'TIME_TICK' 700
bash $B/box.sh am cmd install $(stat -c %s $B/evtest.apk) < $B/evtest.apk >> $O/cmd.txt 2>&1; w 'manifest android.intent.action.MY_PACKAGE_REPLACED'
kill \$BP; wait \$BP 2>/dev/null; sleep 1
broker fr_CH.UTF-8
w 'manifest android.intent.action.LOCALE_CHANGED' 300
kill \$BP; wait \$BP 2>/dev/null
kill \$PP \$FP 2>/dev/null; exec 7>&-; wait 2>/dev/null
IN
nice -n 19 ionice -c3 timeout 300 dbus-run-session --config-file=$T/data/bus.conf -- bash $O/inner.sh > $O/inner.txt 2>&1   # the test's own bus (data/bus.conf): it activates none of the desktop's services
cp $L $O/app.log 2>/dev/null
chk() { if grep -qE -- "$2" $O/app.log; then echo "ok   $1"; else echo "FAIL $1   ($2)"; fi; }
nchk() { if grep -qE -- "$2" $O/app.log; then echo "FAIL $1   ($2)"; else echo "ok   $1"; fi; }
{
chk "battery from UPower at registration (sticky)" 'registered android.intent.action.BATTERY_CHANGED level 80 status 2 plugged 1 present true low false sticky'
chk "charger unplugged" 'registered android.intent.action.ACTION_POWER_DISCONNECTED'
chk "battery level follows" 'registered android.intent.action.BATTERY_CHANGED level 15 status 3 plugged 0'
chk "battery low at 20 %" 'registered android.intent.action.BATTERY_LOW'
chk "charger plugged in" 'registered android.intent.action.ACTION_POWER_CONNECTED'
chk "battery okay again at 25 %" 'registered android.intent.action.BATTERY_OKAY'
nchk "POWER_CONNECTED not to a manifest receiver (targetSdk 36)" 'manifest android.intent.action.ACTION_POWER_CONNECTED'
chk "time zone of the desktop at the start" 'EV start zone Europe/Zurich interactive true'
chk "time zone changed, the default zone is the new one" 'registered android.intent.action.TIMEZONE_CHANGED extra Asia/Tokyo default Asia/Tokyo'
chk "... also to the manifest receiver" 'manifest android.intent.action.TIMEZONE_CHANGED zone Asia/Tokyo'
chk "session locked: screen off, not interactive" 'registered android.intent.action.SCREEN_OFF interactive false'
chk "unlocked: screen on" 'registered android.intent.action.SCREEN_ON interactive true'
chk "... and the user present" 'registered android.intent.action.USER_PRESENT'
chk "storage low (sticky to later receivers too)" 'registered android.intent.action.DEVICE_STORAGE_LOW'
chk "... and to the manifest receiver" 'manifest android.intent.action.DEVICE_STORAGE_LOW'
chk "storage ok" 'registered android.intent.action.DEVICE_STORAGE_OK'
chk "notification listener connected (cmd notification allow_listener)" 'EV listener connected'
chk "... hears a posted notification, with its ranking" 'EV listener posted 0\|io.github.jimbambuli.ahl.evtest\|7\|t\|10160 title Ev title ranked true channel ev importance 3'
chk "... lists the active ones" 'EV listener active 1 first 7'
chk "... hints it asked for" 'EV listener hints 1'
chk "... sets the interruption filter" 'EV listener filter 2'
chk "... call filter without DND: everyone" 'EV listener matchesCallFilter true'
chk "... no privileged calls without a companion device" 'EV listener privileged refused'
chk "... cancels it, hears it removed (REASON_LISTENER_CANCEL)" 'EV listener removed 7 reason 10 active 0'
chk "tile request without a status bar: TILE_ADD_REQUEST_ERROR_NO_STATUS_BAR_SERVICE" 'EV tile request [0-9]+ no status bar true'
chk "configuration changed (dark)" 'registered android.intent.action.CONFIGURATION_CHANGED night true'
chk "MY_PACKAGE_REPLACED after an update" 'manifest android.intent.action.MY_PACKAGE_REPLACED'
chk "TIME_TICK" 'registered android.intent.action.TIME_TICK'
chk "LOCALE_CHANGED when the desktop's language changed since the last run" 'manifest android.intent.action.LOCALE_CHANGED .* locale fr-CH'
} > $O/summary.txt
[ $(grep -c 'registered android.intent.action.SCREEN_OFF' $O/app.log) -ge 2 ] && echo "ok   asleep and awake: off and on again" >> $O/summary.txt || echo "FAIL asleep: a second SCREEN_OFF" >> $O/summary.txt
cat $O/summary.txt
! grep -q '^FAIL' $O/summary.txt
