#!/bin/bash
# build host: wegc-probe-cli.sh with a test game pad (the runtime's uinput.py, at most 60 s, private /dev/input dir).
# usage: wegc-probe-cli-run.sh TREE OUTDIR   (env WEGC_STARTER_APK)
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); D=$O-pad
[ -d $D ] && weg $D > /dev/null; mkdir -p $D/dev/input; mkfifo $D/ctl
python3 -I $T/broker/uinput.py $D/nodes "wegc test gamepad:045e:028e" < $D/ctl > $D/uinput.log 2>&1 &
UP=$!; exec 7> $D/ctl
for i in $(seq 100); do [ -s $D/nodes ] && break; sleep 0.05; done
read -r _ N0 < $D/nodes
ln -s /run/wegc/evdev/${N0##*/} $D/dev/input/event-wegc0
WEGC_INPUT=$D/dev/input WEGC_INPUT_NODES=$N0 PAD_CTL=$D/ctl bash $T/broker/pkg.sh $T $O $(dirname $0)/wegc-probe-cli.sh; rc=$?
echo quit >&7; exec 7>&-; wait $UP; cat $D/uinput.log; exit $rc
