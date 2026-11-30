#!/bin/bash
# Camera smoke test on an assembled tree: a private PipeWire (pipewire + wireplumber WITHOUT device monitors: no
# /dev/video*, no libcamera) with a GStreamer test camera (videotestsrc SMPTE bars 640x480 YUY2 30 fps ->
# pipewiresink as media.class Video/Source, media.role Camera), a private headless KWin, the broker with that PipeWire
# (WEGC_PIPEWIRE) and org.wegc.camtest (Camera2 preview, JPEG still, MediaRecorder clip with sound from a test microphone). Run three times:
# CAMERA granted (all checks), a camera that gives MJPEG as USB webcams do, and denied (openCamera must throw SecurityException as with CameraService's ERROR_PERMISSION_DENIED).
# usage: cam.sh TREE OUTDIR    exit 0 if the checks pass; OUTDIR/{granted,denied}/{broker.log,app.log,...}, summary.txt
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2)
export WEGC_A=$(readlink -f $T/art) WEGC_S=$(readlink -f $T/system) WEGC_B=$(readlink -f $T/broker)
export WEGC_BIO=$(readlink -f $T/bionic) WEGC_DGT=$(readlink -f $T/digitalis) WEGC_J=$(readlink -f $T/java) WEGC_N=$(readlink -f $T/own)
export WEGC_HWUI_RENDERER=${WEGC_HWUI_RENDERER:-skiagl} LANG=C.UTF-8
PKG=org.wegc.camtest
run() {   # run NAME PERMISSION CAPS: one broker + app run with CAMERA=PERMISSION in $O/NAME, the test camera with these caps
  local D=$O/$1 RUN=$O/$1/run
  [ -d $D ] && weg $D > /dev/null
  mkdir -p $D $RUN/xdg $RUN/home/.config/wireplumber/wireplumber.conf.d $RUN/b $RUN/reg/$PKG $D/hooks; chmod 700 $RUN/xdg
  cp $WEGC_B/camtest.apk $RUN/reg/$PKG/base.apk
  echo "$PKG 10140 android.permission.CAMERA=$2 android.permission.RECORD_AUDIO=granted" > $RUN/reg/packages.conf
  echo 'wireplumber.profiles = { main = { monitor.alsa = disabled, monitor.alsa-midi = disabled, monitor.bluez = disabled,
  monitor.bluez-midi = disabled, monitor.v4l2 = disabled, monitor.libcamera = disabled } }' > $RUN/home/.config/wireplumber/wireplumber.conf.d/90-wegc.conf
  cat > $RUN/inner.sh <<IN
export HOME=$RUN/home XDG_RUNTIME_DIR=$RUN/xdg XDG_CONFIG_HOME=$RUN/home/.config XDG_DATA_HOME=$RUN/home/.local/share XDG_CACHE_HOME=$RUN/home/.cache
export PIPEWIRE_RUNTIME_DIR=$RUN/xdg WEGC_RUN=$RUN/b WEGC_REG=$RUN/reg WEGC_OUT=$D/hooks QT_QPA_PLATFORM=wayland
unset PIPEWIRE_REMOTE PULSE_SERVER WAYLAND_DISPLAY DISPLAY
pipewire > $D/pipewire.log 2>&1 & PW1=\$!; wireplumber > $D/wireplumber.log 2>&1 & PW2=\$!; pipewire-pulse > $D/pipewire-pulse.log 2>&1 & PW3=\$!
for i in \$(seq 100); do [ -S $RUN/xdg/pipewire-0 ] && break; sleep 0.1; done
gst-launch-1.0 -q videotestsrc is-live=true pattern=smpte ! $3 ! \
  pipewiresink mode=provide client-name=wegc-testcam \
  stream-properties="props,media.class=Video/Source,media.role=Camera,node.name=wegc-testcam,node.description=Weg-C-Testkamera" > $D/gst.log 2>&1 & GP=\$!
for i in \$(seq 100); do [ -S $RUN/xdg/pulse/native ] && pactl info > /dev/null 2>&1 && break; sleep 0.1; done
pactl load-module module-null-sink sink_name=wegc-testmic > /dev/null; pactl set-default-sink wegc-testmic; pactl set-default-source wegc-testmic.monitor
gst-launch-1.0 -q audiotestsrc is-live=true wave=sine freq=660 volume=0.5 ! audio/x-raw,format=S16LE,rate=48000,channels=1 ! pulsesink device=wegc-testmic > $D/gst-mic.log 2>&1 & GM=\$!
for i in \$(seq 50); do pw-cli ls Node 2>/dev/null | grep -q wegc-testmic && pw-cli ls Node 2>/dev/null | grep -q wegc-testcam && break; sleep 0.1; done
KWIN_SCREENSHOT_NO_PERMISSION_CHECKS=1 kwin_wayland --virtual --no-lockscreen --socket wegc --width 1280 --height 800 > $D/kwin.log 2>&1 & KP=\$!
for i in \$(seq 50); do [ -S $RUN/xdg/wegc ] && break; sleep 0.2; done
export WAYLAND_DISPLAY=wegc WEGC_PIPEWIRE=$RUN/xdg/pipewire-0 WEGC_PULSE=$RUN/xdg/pulse/native
bash $WEGC_B/box.sh broker 2> $D/broker.log & BP=\$!
for i in \$(seq 300); do [ -S $RUN/b/sock/shell.sock ] && grep -q 'broker: serving' $D/broker.log && break; kill -0 \$BP 2>/dev/null || break; sleep 0.1; done
bash $WEGC_B/box.sh am $PKG 1 2> $D/am.log
for i in \$(seq 600); do grep -q 'CAM preview\|CAM done' $RUN/b/apps/$PKG.log 2>/dev/null && break; kill -0 \$BP 2>/dev/null || break; sleep 0.1; done
spectacle -b -n -f -o $D/shot-preview.png > /dev/null 2>&1   # the compositor's picture: the SurfaceView's subsurface
for i in \$(seq 600); do grep -q 'CAM done' $RUN/b/apps/$PKG.log 2>/dev/null && break; kill -0 \$BP 2>/dev/null || break; sleep 0.1; done
pw-cli ls Node > $D/nodes.txt 2>&1
touch $D/hooks/quit; sleep 1
kill \$BP 2>/dev/null; wait \$BP 2>/dev/null
kill \$KP \$GP \$GM \$PW3 \$PW2 \$PW1 2>/dev/null; wait 2>/dev/null
IN
  nice -n 19 ionice -c3 dbus-run-session --config-file=$T/data/bus.conf -- bash $RUN/inner.sh
  cp $RUN/b/apps/$PKG.log $D/app.log 2>/dev/null
  cp $RUN/b/storage/Android/data/$PKG/files/* $D/ 2>/dev/null
}
Y=video/x-raw,format=YUY2,width=640,height=480,framerate=30/1
run granted granted $Y; run denied denied $Y; run mjpg granted "video/x-raw,width=640,height=480,framerate=30/1 ! jpegenc ! image/jpeg"
G=$O/granted; S=$O/summary.txt; : > $S
ok=1
chk() { if grep -qE "$2" $3; then echo "CAM ok   $1: $(grep -oE "$2" $3 | head -1 | cut -c1-200)" >> $S; else echo "CAM FAIL $1" >> $S; ok=0; fi; }
chk ids 'CAM feature camera.any true ids \[100\]' $G/app.log
chk characteristics 'CAM characteristics level 4 facing 2 jpeg \[640x480.*' $G/app.log
chk restricted 'camera remote: [1-9] objects visible, 1 camera' $G/app.log
chk opened 'CAM opened 100' $G/app.log
chk preview 'CAM preview results [0-9]+ .* pattern ok' $G/app.log
chk jpeg 'CAM jpeg [0-9]+ bytes image 640x480 .* decoded 640x480 bars 111 110 011 010 101 100 001 pattern ok' $G/app.log
chk recorded 'CAM recorded [0-9]+ ms frames [0-9]+ .* bytes [1-9][0-9]*' $G/app.log
chk denied 'CAM open denied SecurityException: Caller "org.wegc.camtest" .* cannot open camera "100" without camera permission' $O/denied/app.log
chk mjpg 'CAM preview results [0-9]+ .* pattern ok' $O/mjpg/app.log
chk mjpg-jpeg 'CAM jpeg [0-9]+ bytes image 640x480 .* pattern ok' $O/mjpg/app.log
# the clip's sound: an AAC track with the test microphone's 660 Hz (zero crossings of its second second)
ffprobe -v error -select_streams a:0 -show_entries stream=codec_name,sample_rate,channels,start_time,duration -of default=nw=1 $G/clip.mp4 | tr '\n' ' ' > $G/clip-audio.probe; echo >> $G/clip-audio.probe
chk sound 'codec_name=aac sample_rate=44100 channels=1 .*duration=(2\.[5-9]|3\.[0-4])' $G/clip-audio.probe
ffmpeg -v error -ss 1 -t 1 -i $G/clip.mp4 -vn -f s16le -ac 1 -ar 44100 $G/clip.raw
python3 -I -c "
import array, sys
a = array.array('h', open(sys.argv[1], 'rb').read()); n = sum(1 for i in range(1, len(a)) if (a[i - 1] < 0) != (a[i] < 0))
print('sound %d Hz peak %d' % (round(n / 2 * 44100 / len(a)), max(a)))" $G/clip.raw > $G/sound.txt 2>&1
chk sound-660 'sound 6(5[5-9]|6[0-5]) Hz' $G/sound.txt
# the files: JPEG and the H.264 track (ffprobe), and the SMPTE bars in a decoded frame of the clip
ffprobe -v error -show_entries stream=codec_name,width,height -of csv=p=0 $G/still.jpg > $G/still.probe 2>&1
chk jpeg-file 'mjpeg,640,480' $G/still.probe
ffprobe -v error -count_frames -select_streams v:0 -show_entries stream=codec_name,profile,width,height,nb_read_frames:format=duration,format_name -of default=nw=1 $G/clip.mp4 > $G/clip.probe 2>&1
tr '\n' ' ' < $G/clip.probe > $G/clip.probe1; echo >> $G/clip.probe1
chk mp4 'codec_name=h264 .*width=640 height=480 nb_read_frames=[0-9]+ format_name=mov,mp4.* duration=(2\.[5-9]|3\.[0-4])' $G/clip.probe1
ffmpeg -v error -ss 1.5 -i $G/clip.mp4 -frames:v 1 -f rawvideo -pix_fmt rgb24 $G/frame.rgb 2>> $G/clip.probe
python3 -I -c "
import sys
d = open(sys.argv[1], 'rb').read(); w, h = 640, 480
c = []
for i in range(7):
    x, y = w * (2 * i + 1) // 14, h // 4; o = (y * w + x) * 3
    c.append(''.join('1' if v > 128 else '0' for v in d[o:o + 3]))
print('mp4 frame bars ' + ' '.join(c))" $G/frame.rgb > $G/frame.txt 2>&1
chk mp4-frame 'mp4 frame bars 111 110 011 010 101 100 001' $G/frame.txt
# preview on the screen: the SMPTE bars white..red (in order, each at least 20 px wide; the window may crop blue) on a row of the compositor screenshot
ffmpeg -v error -i $G/shot-preview.png -f rawvideo -pix_fmt rgb24 $G/shot.rgb 2> /dev/null
python3 -I -c "
import sys
d = open(sys.argv[1], 'rb').read(); w = int(sys.argv[2]); h = len(d) // (3 * w); want = '111 110 011 010 101 100'.split()
for y in range(0, h, 4):
    runs = []
    for x in range(w):
        o = (y * w + x) * 3; c = ''.join('1' if v > 128 else '0' for v in d[o:o + 3])
        if runs and runs[-1][0] == c: runs[-1][1] += 1
        else: runs.append([c, 1])
    seq = [c for c, n in runs if n >= 20]
    for i in range(len(seq) - 5):
        if seq[i:i + 6] == want: print('screen bars at row %d of %dx%d' % (y, w, h)); sys.exit(0)
print('screen bars not found')" $G/shot.rgb $(ffprobe -v error -show_entries stream=width -of csv=p=0 $G/shot-preview.png 2>/dev/null) > $G/shot.txt 2>&1
chk surfaceview 'CAM surfaceview ready' $G/app.log
chk screen 'screen bars at row [0-9]+' $G/shot.txt
cat $S
[ $ok = 1 ]
