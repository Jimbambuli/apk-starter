#!/bin/bash
# Smoke test "surf": Surfaces and SurfaceControls between processes (io.github.jimbambuli.ahl.surf: its Main says what): a second process of the
# app draws with Canvas and GL on a SurfaceView's Surface, sets a buffer on a layer and shows views in the window; another app
# (io.github.jimbambuli.ahl.surf2) draws on the layer and the Surface it is given, and gets nothing else of it.
# usage: surf.sh TREE OUTDIR    exit 0 if the checks pass (OUTDIR/summary.txt)
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); ok=0; : > $O/summary.txt
AHL_HWUI_RENDERER=skiagl AHL_EXTRA="$T/broker/surf2.apk io.github.jimbambuli.ahl.surf2 10181" bash $T/broker/gui.sh $T $O/gui $T/broker/surf.apk io.github.jimbambuli.ahl.surf 10180 "" \
  "waitlog:SURF shown" color:cc5500=0.2 color:00bbaa=0.2 color:7733ee=0.3 color:3344cc=0.3 color:ddcc11=0.3 shot:shown \
  "waitlog:SURF embed at" "tap:SURF embed at (\\d+) (\\d+)=>SURF embedded tap" "waitlog:SURF type now" "type:ab" "waitlog:SURF done" > $O/gui.txt 2>&1
L=$O/gui/app.log
chk() { if eval "$2"; then echo "ok   $1" >> $O/summary.txt; else echo "FAIL $1   $(grep -a "^SURF ${3:-none}" $L | head -1)" >> $O/summary.txt; ok=1; fi; }
has() { grep -aqE "^SURF $1" $L; }
chk "new buffers are zero" "has 'new buffers not zero: 0 of 100'" 'new buffers'
chk "Canvas of another process on a SurfaceView" "has 'canvas pid [0-9]+ uid 10180 pixel ff11aa33'" canvas
chk "GL of another process on a SurfaceView" "has 'gl frames 60 of 60 120x80 pixel ff3344cc'" gl
chk "a buffer of another process on a layer" "has 'layer uid 10180' && grep -q 'PASS color:cc5500' $O/gui.txt" layer
chk "views of another process in the window" "has 'embed ok package true' && grep -q 'PASS color:7733ee' $O/gui.txt" embed
chk "... in a SurfaceSyncGroup of this process (the window manager's group across processes): complete, its new frame shown" "has 'sync group added true complete true' && ! grep -aq 'Failed to receive transaction ready' $L && ! grep -aq 'UNIMPLEMENTED window' $L" sync
chk "... a press on them goes to them" "has 'embedded tap: .*ACTION_DOWN.*ACTION_UP'" 'embedded tap'
chk "... and gives them the window focus, which the host loses" "has 'embedded tap: .*focus true.* host false'" 'embedded tap'
chk "... the SurfaceView not focusable: the focus is the host's again (grantEmbeddedWindowFocus false)" "has 'focus back: focus false host true'" 'focus back'
chk "... focused again: theirs (grantEmbeddedWindowFocus true)" "has 'focus granted: focus true host false'" 'focus granted'
chk "... and the keys go to them" "has 'keys: key 29 down key 29 up key 30 down key 30 up'" keys
chk "another app draws on the layer it is given" "has 'other uid 10181' && grep -q 'PASS color:00bbaa' $O/gui.txt" other
chk "... and on the Surface" "has 'other canvas pid [0-9]+ uid 10181 pixel ffddcc11'" 'other canvas'
chk "... and sees nothing, takes nothing, reaches no compositor" "has 'attack uid 10181 handle=true capture=SecurityException adopt=SecurityException garbage=[A-Za-z]* many=[A-Za-z]* service=false'" attack
chk "... when it goes, the app goes on" "has 'died io.github.jimbambuli.ahl.surf2' && has 'after uid 10180 pixel ff11aa33'" after
chk "no crash" "has done && ! grep -aqE 'FATAL EXCEPTION|Fatal signal' $L"
cat $O/summary.txt; exit $ok
