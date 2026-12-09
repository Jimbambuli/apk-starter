#!/bin/bash
# Smoke test "sessionend": the world ends with the desktop session (AHL draft 7.3 §4, ahl.SessionEnd), on the device world
# without a desktop of its own (world.sh) with systemd-logind from deskfake.py on buses of the test's own, never the machine's.
# Checked: the broker holds a delay inhibitor of logind for the machine's shutdown; logind's PrepareForShutdown(true) shuts
# Android down as a device (AOSP's ShutdownThread, sys.powerctl) while an app runs; the world has ended within logind's default
# InhibitDelayMaxSec (5 s) plus the world's own end (device-world.sh: 5 s), its delay inhibitor is released with it, and no
# sandbox started after the session's end. (The end of the session's Flatpak portal: Flatpak case life, part session.)
# usage: sessionend.sh TREE OUTDIR    exit 0 if all checks hold (OUTDIR/summary.txt)
. $(dirname $0)/world.sh; world_init "$1" "$2"
P=io.github.jimbambuli.ahl.screentest
mkfifo $O/desk.ctl
python3 -I $B/deskfake.py gnome $O/bus < $O/desk.ctl > $O/deskfake.log 2>&1 & DF=$!
exec 7> $O/desk.ctl
for i in $(seq 50); do grep -q '^session ' $O/deskfake.log && break; sleep 0.1; done
export DBUS_SYSTEM_BUS_ADDRESS=$(sed -n 's/^system //p' $O/deskfake.log) DBUS_SESSION_BUS_ADDRESS=$(sed -n 's/^session //p' $O/deskfake.log)
world_start
install_apks $B/screentest.apk
chk "an app runs (am start -W: Status ok)" "start main $P/.Main"
chk "the broker holds logind's delay inhibitor of the machine's shutdown" "grep -q '^call Inhibit shutdown APK Starter .* delay' $O/deskfake.log && ! grep -q '^released shutdown delay' $O/deskfake.log"
echo "shutdown true" >&7; T0=$(date +%s%N)
ended() { for i in $(seq 100); do ! kill -0 $BW 2>/dev/null && return 0; sleep 0.1; done; return 1; }
chk "PrepareForShutdown: the world has ended within 10 s" "ended"
echo "time   the world's end after PrepareForShutdown: $(( ($(date +%s%N) - T0) / 1000000 )) ms" >> $O/times.txt
chk "... as a device shuts down: AOSP's ShutdownThread to its low-level shutdown, then sys.powerctl" \
  "grep -q 'session end: the machine shuts down' $O/broker.log && grep -q 'ShutdownThread: Performing low-level shutdown' $L && grep -q 'sys.powerctl: the broker ends\|the broker ended' $O/broker.log"
chk "... logind's delay inhibitor released with it" "for i in \$(seq 50); do grep -q '^released shutdown delay' $O/deskfake.log && break; sleep 0.1; done; grep -q '^released shutdown delay' $O/deskfake.log"
chk "... no sandbox started after the session's end" "! sed -n '/session end: /,\$p' $O/broker.log | grep -q 'hals: started\|forked by AOSP.s zygote\|system zygote: .*: its socket'"
world_stop
exec 7>&-; wait $DF
world_end
