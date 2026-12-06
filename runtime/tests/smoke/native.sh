#!/bin/bash
# Smoke test "native": a native app (io.github.jimbambuli.ahl.nattest, NativeActivity with the NDK's android_native_app_glue) on an assembled tree:
#   x86_64, arm64   life cycle, window (EGL on the window's own surface), input queue (pointer, keyboard), choreographer, resize, end
#   idle            no vsync and no CPU time while nobody waits; hidden (minimised): nearly the same, frames again afterwards; a hidden window can be closed
# usage: native.sh TREE OUTDIR [PART...]   exit 0 if all pass; OUTDIR/summary.txt
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); shift 2; PARTS=${*:-x86_64 arm64 idle}
B=$(readlink -f $T/broker); X=$(dirname $(readlink -f $0)); P=io.github.jimbambuli.ahl.nattest
export AHL_HWUI_RENDERER=skiagl; : > $O/summary.txt
chk() { if grep -aqE "NAT $2" $O/$N/app.log; then echo "ok   $N: $1"; else echo "FAIL $N: $1   ($2)"; fi >> $O/summary.txt; }
ok() { if [ "$1" = 1 ]; then echo "ok   $N: $2"; else echo "FAIL $N: $2"; fi >> $O/summary.txt; }
run() { local p=$1; shift; timeout 150 bash $X/gui.sh $T $O/$N $B/nattest.apk $P 10151 "$p" "$@" > $O/$N.txt 2>&1; }
life() {
  run "$1" "waitlog:NAT frames 120" "tapxy:100,120=>NAT motion action 1 .*" "type:a=>NAT key up code 29" "scroll:2=>NAT motion action 8" \
    "type:f=>NAT flags set" "resize:640,500=>NAT surface 640x" "type:r=>NAT key up code 46" wait:3 "color:ff8040=25" shot:native "type:q=>NAT destroyed"
  grep -a '^FAIL' $O/$N.txt | sed "s/^FAIL/FAIL $N:/" >> $O/summary.txt
  chk "android_main, data directory, asset, ANativeActivity" "start $2 sdk [0-9]+ data writable asset asset of the native app vm ok"
  for c in START RESUME "INPUT_CHANGED queue" INIT_WINDOW GAINED_FOCUS WINDOW_RESIZED PAUSE TERM_WINDOW STOP DESTROY; do chk "command $c" "cmd $c"; done
  chk "window and EGL" "window [0-9]+x[0-9]+ egl ok"
  chk "choreographer: own thread, frame timelines" "vsync thread own timelines ok id ok deadline ok shown ok"
  chk "refresh rate callback" "refresh period 1666666[67]"
  chk "key with scan code" "key down code 29 scan 30 meta 0 repeat 0 dev [0-9]+ source 101"
  chk "pointer down with position" "motion action 0 source [0-9a-f]+ pointers 1 x 100 y 120 "
  chk "wheel" "motion action 8 source 2002 .* scroll -[12] "
  chk "the window got its size" "surface 640x[0-9]+ window 640x"
  # as on Android (emulator, freeform window): AConfiguration from the activity's AssetManager keeps the start's values
  chk "configuration change: AConfiguration as at the start" "config 480x640 dp density 160"
  ok $(sed -n '/^NAT cmd CONFIG_CHANGED/,$p' $O/$N/app.log | grep -ac '^NAT cmd WINDOW_REDRAW_NEEDED' | awk '{print ($1 > 0) ? 1 : 0}') "resize: the window is to be drawn again (WINDOW_REDRAW_NEEDED)"
  ok $(grep -a 'NAT frames 120 in' $O/$N/app.log | sed -n 's/.* in \([0-9.]*\) periods, left out \([0-9]*\),.*/\1 \2/p' | head -1 | awk '{print ($1 >= 118 && $1 <= 135) ? 1 : 0}') "120 frames, one per period"
}
for N in $PARTS; do case $N in
  x86_64) life "" x86_64;;
  arm64) life "abi=arm64-v8a" arm64;;
  idle) run "" "waitlog:NAT frames 120" "type:p=>NAT still" wait:1 "quiet:5,30,1" "type:r=>NAT frames 120" \
      "minimize:1" wait:3 "quiet:5,100,20" "minimize:0" wait:1 "type:r=>NAT frames 120" \
      "minimize:1" wait:1 "close:=>NAT destroyed"
    grep -aE '^(FAIL|PASS) *(quiet|type|minimize|close|waitlog)' $O/$N.txt | sed "s/^PASS/ok   $N:/; s/^FAIL/FAIL $N:/" >> $O/summary.txt
    # a window hwui draws in: the compositor's frame callback of the hidden one stays out, a vsync a second
    AHL_AM_URL=draw timeout 100 bash $X/gui.sh $T $O/draw $B/ndktest.apk io.github.jimbambuli.ahl.ndktest 10150 "" "waitlog:NDKT drawn 120" \
      "minimize:1" wait:2 "quiet:5,150,20" "minimize:0" "tapxy:50,50=>NDKT drawn" > $O/draw.txt 2>&1
    grep -aE '^(FAIL|PASS)' $O/draw.txt | sed "s/^PASS/ok   $N: drawing view:/; s/^FAIL/FAIL $N: drawing view:/" >> $O/summary.txt;;
  *) echo "part? $N"; exit 2;;
esac; done
! grep -q '^FAIL' $O/summary.txt && grep -q '^ok' $O/summary.txt
