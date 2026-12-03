#!/bin/bash
# TextureView/SurfaceTexture smoke test on an assembled tree: org.wegc.textest (its Main lists the checks) in a private
# headless KWin with a private PipeWire without device monitors and a GStreamer test camera (as cam.sh: SMPTE bars) and
# test media of the host's ffmpeg (as media.sh: four quadrants red/green/blue/white). Also checked here: the pattern in a
# compositor screenshot, and the clip that GL drew into an encoder's input surface (ffprobe, colours).
# usage: texture.sh TREE OUTDIR    exit 0 if the checks pass; OUTDIR/{app.log,summary.txt,shot.png,gl.mp4}
#   TEX_PERF=1: instead 1080p60 H.264 on a SurfaceView and on a TextureView (lines "TEX perf" in app.log)
T=$(readlink -f $1); O=$2
export WEGC_SYSTEM_BUS=${WEGC_SYSTEM_BUS:-unix:path=/nonexistent/system_bus}   # never the machine's own
[ -d $O ] && weg $O > /dev/null
mkdir -p $O; O=$(readlink -f $O)
export WEGC_A=$(readlink -f $T/art) WEGC_S=$(readlink -f $T/system) WEGC_B=$(readlink -f $T/broker)
export WEGC_BIO=$(readlink -f $T/bionic) WEGC_DGT=$(readlink -f $T/digitalis) WEGC_J=$(readlink -f $T/java) WEGC_N=$(readlink -f $T/own)
export WEGC_HWUI_RENDERER=${WEGC_HWUI_RENDERER-skiagl} LANG=C.UTF-8
SH=$O/run/b/storage; [ -n "$WEGC_BOX" ] && SH=$O/run/b/media/0   # shared storage (in the Flatpak: media/0)
P=org.wegc.textest RUN=$O/run M=$SH/Android/media/org.wegc.textest FILES=$SH/Android/data/org.wegc.textest/files
mkdir -p $RUN/xdg $RUN/home/.config/wireplumber/wireplumber.conf.d $RUN/reg/$P $M $FILES $O/hooks; chmod 700 $RUN/xdg
cp $WEGC_B/textest.apk $RUN/reg/$P/base.apk
echo "$P 10140 android.permission.CAMERA=granted" > $RUN/reg/packages.conf
F="ffmpeg -hide_banner -loglevel error -y"
Q="color=black:s=640x480:r=30:d=3,drawbox=x=0:y=0:w=320:h=240:color=red:t=fill,drawbox=x=320:y=0:w=320:h=240:color=lime:t=fill"
Q="$Q,drawbox=x=0:y=240:w=320:h=240:color=blue:t=fill,drawbox=x=320:y=240:w=320:h=240:color=white:t=fill"
$F -f lavfi -i "$Q" -f lavfi -i "sine=f=520:r=48000:d=3" -c:v libx264 -bf 0 -pix_fmt yuv420p -c:a aac -ac 1 -shortest $M/quad.mp4
if [ -n "$TEX_PERF" ]; then
  echo perf > $FILES/mode
  $F -f lavfi -i "testsrc2=s=1920x1080:r=60:d=10" -c:v libx264 -preset veryfast -profile:v high -pix_fmt yuv420p $M/perf-avc.mp4
fi
echo 'wireplumber.profiles = { main = { monitor.alsa = disabled, monitor.alsa-midi = disabled, monitor.bluez = disabled,
  monitor.bluez-midi = disabled, monitor.v4l2 = disabled, monitor.libcamera = disabled } }' > $RUN/home/.config/wireplumber/wireplumber.conf.d/90-wegc.conf
cat > $RUN/inner.sh <<IN
export HOME=$RUN/home XDG_RUNTIME_DIR=$RUN/xdg XDG_CONFIG_HOME=$RUN/home/.config XDG_DATA_HOME=$RUN/home/.local/share XDG_CACHE_HOME=$RUN/home/.cache
export PIPEWIRE_RUNTIME_DIR=$RUN/xdg WEGC_RUN=$RUN/b WEGC_REG=$RUN/reg WEGC_OUT=$O/hooks QT_QPA_PLATFORM=wayland
unset PIPEWIRE_REMOTE PULSE_SERVER WAYLAND_DISPLAY DISPLAY
export DBUS_SYSTEM_BUS_ADDRESS=unix:path=/nonexistent/system_bus   # never the machine's system bus (PipeWire's Avahi modules)
pipewire > $O/pipewire.log 2>&1 & PW1=\$!; for i in \$(seq 100); do [ -S \$XDG_RUNTIME_DIR/pipewire-0 ] && break; sleep 0.1; done; wireplumber > $O/wireplumber.log 2>&1 & PW2=\$!; pipewire-pulse > $O/pipewire-pulse.log 2>&1 & PW3=\$!
for i in \$(seq 100); do [ -S $RUN/xdg/pulse/native ] && pactl info > /dev/null 2>&1 && break; sleep 0.1; done
pactl load-module module-null-sink sink_name=wegc-null > /dev/null; pactl set-default-sink wegc-null
gst-launch-1.0 -q videotestsrc is-live=true pattern=smpte ! video/x-raw,format=YUY2,width=640,height=480,framerate=30/1 ! pipewiresink mode=provide client-name=wegc-testcam \
  stream-properties=props,media.class=Video/Source,media.role=Camera,node.name=wegc-testcam,node.description=Weg-C-Testkamera > $O/gst.log 2>&1 & GP=\$!
for i in \$(seq 50); do pw-cli ls Node 2>/dev/null | grep -q wegc-testcam && break; sleep 0.1; done
KWIN_SCREENSHOT_NO_PERMISSION_CHECKS=1 kwin_wayland --virtual --no-lockscreen --socket wegc --width 1280 --height 800 > $O/kwin.log 2>&1 & KP=\$!
for i in \$(seq 50); do [ -S $RUN/xdg/wegc ] && break; sleep 0.2; done
export WAYLAND_DISPLAY=wegc WEGC_PIPEWIRE=$RUN/xdg/pipewire-0 WEGC_PULSE=$RUN/xdg/pulse/native
${WEGC_BOX:-bash $WEGC_B/box.sh} broker 2> $O/broker.log & BP=\$!
for i in \$(seq 300); do [ -S $RUN/b/sock/shell.sock ] && grep -q 'broker: serving' $O/broker.log && break; kill -0 \$BP 2>/dev/null || break; sleep 0.1; done
${WEGC_BOX:-bash $WEGC_B/box.sh} am $P 1 2> $O/am.log
for i in \$(seq 900); do grep -q 'TEX shot\|TEX FAIL canvas\|TEX done' $RUN/b/apps/$P.log 2>/dev/null && break; kill -0 \$BP 2>/dev/null || break; sleep 0.1; done
spectacle -b -n -f -o $O/shot.png > /dev/null 2>&1
for i in \$(seq 1800); do grep -q 'TEX done' $RUN/b/apps/$P.log 2>/dev/null && break; grep -q 'process $P pid .* ended' $O/broker.log && break; kill -0 \$BP 2>/dev/null || break; sleep 0.1; done
touch $O/hooks/quit; sleep 1
kill \$BP 2>/dev/null; wait \$BP 2>/dev/null
kill \$KP \$GP \$PW3 \$PW2 \$PW1 2>/dev/null; wait 2>/dev/null
IN
nice -n 19 ionice -c3 dbus-run-session --config-file=$T/data/bus.conf -- bash $RUN/inner.sh
A=$O/app.log S=$O/summary.txt ok=1; : > $S
cp $RUN/b/apps/$P.log $A 2>/dev/null; cp $FILES/gl.mp4 $O/ 2>/dev/null
grep -a '^TEX ' $A >> $S
# PipeWire lets a Flatpak's own connection only look; with the camera portal: flatpak/camera.sh
CAM="camera2 camera1"; [ -n "$WEGC_BOX" ] && CAM= && sed -i 's/^TEX FAIL camera/TEX not checked: camera/' $S
grep -q '^TEX done' $A || { echo "TEX FAIL the app did not finish" >> $S; }
if [ -z "$TEX_PERF" ]; then
  for c in canvas hwcanvas gl msaa resize player codec oes drop single reader encoder $CAM leak viewleak; do grep -q "^TEX ok $c " $A || echo "TEX FAIL missing $c" >> $S; done
  ffmpeg -v error -i $O/shot.png -f rawvideo -pix_fmt rgb24 $O/shot.rgb 2> /dev/null
  python3 -I -c "
import sys
d = open(sys.argv[1], 'rb').read(); n = {}
for i in range(0, len(d), 3): k = d[i:i + 3]; n[k] = n.get(k, 0) + 1
w = [n.get(bytes.fromhex(c), 0) for c in ('ff0000', '00ff00', '0000ff')]
m = n.get(bytes.fromhex('ff00ff'), 0)
print('TEX', 'ok' if min(w) > 20000 and max(w) < 40000 and 35000 < m < 45000 else 'FAIL', 'screen', w, 'window', m)" $O/shot.rgb >> $S
  ffprobe -v error -count_frames -select_streams v:0 -show_entries stream=codec_name,width,height,nb_read_frames:format=duration -of csv=p=0 $O/gl.mp4 2>&1 | tr '\n' ' ' > $O/gl.probe
  ffmpeg -v error -ss 1 -i $O/gl.mp4 -frames:v 1 -f rawvideo -pix_fmt rgb24 $O/gl.rgb 2>> $O/gl.probe
  python3 -I -c "
import sys
d = open(sys.argv[1], 'rb').read(); s = ''
for i in range(4):
    o = (480 * (1 if i < 2 else 3) // 4 * 640 + 640 * (1 + i % 2 * 2) // 4) * 3
    s += ''.join('1' if v > 127 else '0' for v in d[o:o + 3]) + ' '
print(s)" $O/gl.rgb >> $O/gl.probe 2>&1
  if grep -qE '^h264,640,480,60 (1\.9|2\.0)[0-9]* 100 010 001 111' $O/gl.probe; then echo "TEX ok clip $(cat $O/gl.probe)" >> $S; else echo "TEX FAIL clip $(cat $O/gl.probe)" >> $S; fi
fi
grep -q FAIL $S && ok=0
cat $S
[ $ok = 1 ]
