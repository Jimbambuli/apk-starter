#!/bin/bash
# camera.sh TREE OUTDIR : the camera in the Flatpak through the camera portal (a fake one, camportal.py, and a private PipeWire
#   with SPA's videotestsrc as the camera; no device monitors): asked once, only when an app that holds CAMERA opens it (or
#   asks what it can do), refused = no camera; the app streams from the portal's remote. Used by test.sh (AHL_BOX).
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); F=$(cd $(dirname $0) && pwd -P); G=$F/../tests/smoke; PKG=io.github.jimbambuli.ahl.camtest
run() {   # run NAME ANSWER "PERMS" MODE
  local D=$O/$1 X=$O/$1/pw; [ -d $D ] && weg $D > /dev/null
  mkdir -p $X/home/.config/wireplumber/wireplumber.conf.d $X/home/.config/pipewire/pipewire.conf.d $X/xdg $D/g/run/storage/Android/data/$PKG/files; chmod 700 $X/xdg
  echo "$4" > $D/g/run/storage/Android/data/$PKG/files/mode
  echo 'wireplumber.profiles = { main = { monitor.alsa = disabled, monitor.alsa-midi = disabled, monitor.bluez = disabled,
  monitor.bluez-midi = disabled, monitor.v4l2 = disabled, monitor.libcamera = disabled } }' > $X/home/.config/wireplumber/wireplumber.conf.d/90-ahl.conf
  echo 'context.spa-libs = { videotestsrc = videotestsrc/libspa-videotestsrc }
  context.objects = [ { factory = adapter args = { factory.name = videotestsrc node.name = ahl-testcam node.description = "Testkamera"
  media.class = "Video/Source" media.role = Camera } } ]' > $X/home/.config/pipewire/pipewire.conf.d/90-cam.conf
  cat > $X/inner.sh <<IN
( export HOME=$X/home XDG_RUNTIME_DIR=$X/xdg XDG_CONFIG_HOME=$X/home/.config XDG_STATE_HOME=$X/home/.local/state; unset PIPEWIRE_REMOTE WAYLAND_DISPLAY DISPLAY
  pipewire > $D/pipewire.log 2>&1 & echo \$! > $X/p1; wireplumber > $D/wireplumber.log 2>&1 & echo \$! > $X/p2 )
for i in \$(seq 100); do [ -S $X/xdg/pipewire-0 ] && break; sleep 0.1; done
unset AHL_PIPEWIRE PIPEWIRE_REMOTE
AHL_GUI_HELPER="python3 -I $F/camportal.py $X/xdg/pipewire-0 $2" AHL_KEEP=1 bash $G/gui.sh $T $D/g $T/broker/camtest.apk $PKG 10140 "$3" "waitlog:CAM done" > $D/gui.txt 2>&1
kill \$(cat $X/p1 $X/p2)
IN
  dbus-run-session --config-file=$T/data/bus.conf -- bash $X/inner.sh
}
P="android.permission.CAMERA=granted android.permission.RECORD_AUDIO=granted"
run allowed 0 "$P" "sizes stay"; run refused 1 "$P" sizes; run denied 0 "android.permission.CAMERA=denied" ask0
S=$O/summary.txt; : > $S; ok=1
chk() { if grep -qE "$2" $3; then echo "FPCAM ok   $1: $(grep -oE "$2" $3 | head -1 | cut -c1-160)" >> $S; else echo "FPCAM FAIL $1" >> $S; ok=0; fi; }
A=$O/allowed
chk frames 'CAM yuv [0-9]+x[0-9]+ frames [1-9][0-9] ' $A/g/app.log
chk jpeg 'CAM jpeg [0-9]+x[0-9]+ bytes [1-9][0-9]+ decoded ' $A/g/app.log
chk released 'broker: camera 0 closed by io.github.jimbambuli.ahl.camtest' $A/g/broker.log
chk closed 'CAM closed, still running' $A/g/app.log
[ $(grep -c AccessCamera $A/g/helper.log) = 1 ] && echo "FPCAM ok   asked once" >> $S || { echo "FPCAM FAIL asked once" >> $S; ok=0; }
chk refused 'broker: camera portal: refused' $O/refused/g/broker.log
chk refused-app 'CAM FAIL .*(CameraAccessException|IllegalArgumentException)' $O/refused/g/app.log
chk denied 'CAM open without permission: SecurityException' $O/denied/g/app.log
if grep -q AccessCamera $O/denied/g/helper.log; then echo "FPCAM FAIL portal asked for an app without CAMERA" >> $S; ok=0; else echo "FPCAM ok   portal not asked for an app without CAMERA" >> $S; fi
cat $S
[ $ok = 1 ]
