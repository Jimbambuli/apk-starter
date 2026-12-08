#!/bin/bash
# Smoke test "toast": a text toast of an app (permtest's "Show toast", Toast.makeText) is shown: a toast window in
# WindowManager while it lasts, on the device world in a desktop session of the test's own (world.sh).
# usage: toast.sh TREE OUTDIR    exit 0 if all checks hold (OUTDIR/summary.txt)
. $(dirname $(readlink -f $0))/world.sh; world_init "$1" "$2" desktop -- "$@"
P=io.github.jimbambuli.ahl.permtest
world_start
install_apks $B/permtest.apk
start main $P/.Main; waitfor 'PT check' 30; sleep 1
tap Button#2 "$P/"; waitfor 'PT toast' 10; sleep 1
dumpsys window windows > $O/windows.txt 2>&1
world_stop
chk "the app's text toast is shown: a toast window" "grep -qE 'ty=TOAST|TYPE_TOAST|type=2005' $O/windows.txt"
world_end
