#!/bin/bash
# Probe "apk": an app of the user's (not in the repository) on the device world in a desktop session of the probe's own
# (tests/smoke/world.sh): installed and started through its launcher activity, then left alone; a screenshot of the session
# after SECONDS, its fatal exceptions, the services it did not find and the activity starts that found no activity.
# Not a smoke part: it proves nothing about the product by itself; it shows what an app meets.
# usage: apk.sh TREE OUTDIR PACKAGE SECONDS APK...    OUTDIR/summary.txt, OUTDIR/shot.png, OUTDIR/log
. $(dirname $(readlink -f $0))/../../smoke/world.sh
world_init "$1" "$2" desktop -- "$@"
P=$3; S=$4; shift 4
world_start
install_apks "$@"
A=$(sh package resolve-activity --brief -c android.intent.category.LAUNCHER $P | tail -1)
echo "launcher activity: $A" >> $O/summary.txt
start app "$A"; echo "start: $(grep -m1 '^Status' $O/start-app.txt)" >> $O/summary.txt
sleep $S
spectacle -b -n -f -o $O/shot.png > /dev/null 2>&1
dumpsys activity activities > $O/activities.txt 2>&1
world_stop
applog $P > $O/app.log
chk "no fatal exception of $P" "! grep -q 'FATAL EXCEPTION' $O/app.log"
{ echo "--- fatal exceptions"; grep -A3 'FATAL EXCEPTION' $O/app.log | grep -E 'Exception|Error' | sort | uniq -c
  echo "--- services not found (app)"; grep -oE 'No service published for: \S+' $O/app.log | sort | uniq -c
  echo "--- activity starts without an activity (world)"; grep -oE 'No Activity found to handle Intent \{[^}]*\}' $O/app.log $L | sort | uniq -c
} >> $O/summary.txt
world_end
