#!/bin/bash
# Camera smoke test on an assembled tree: a private PipeWire (pipewire + wireplumber WITHOUT device monitors: no
# /dev/video*, no libcamera) with a GStreamer test camera (videotestsrc SMPTE bars 640x480 YUY2 30 fps ->
# pipewiresink as media.class Video/Source, media.role Camera), a private headless KWin, the broker with that PipeWire
# (AHL_PIPEWIRE) and io.github.jimbambuli.ahl.camtest (Camera2 preview, JPEG still, MediaRecorder clip with sound from a test microphone). Run three times:
# CAMERA granted (all checks), a camera that gives MJPEG as USB webcams do, and denied (openCamera must throw SecurityException as with CameraService's ERROR_PERMISSION_DENIED).
# The webcam is camera 0 (back) and 1 (front); list/list2: one and two cameras, two: both of one webcam, fg: "while in use".
# More runs (camtest's Modes): sizes/mic/rec/cam1 (YUV_420_888, Exif, AudioRecord, recorder limits and pause, HEVC, camera1), clip (sound and
# picture in step: flash and beep once a second), gone (the camera goes and comes back), idle (the activity finishes), evict
# (another process opens it), stay (closed while the app runs), die (the app is killed), noaudio (RECORD_AUDIO denied).
# usage: cam.sh TREE OUTDIR    exit 0 if the checks pass; OUTDIR/{granted,denied}/{broker.log,app.log,...}, summary.txt
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2)
export AHL_SYSTEM_BUS=${AHL_SYSTEM_BUS:-unix:path=/nonexistent/system_bus}   # never the machine's own
export AHL_A=$(readlink -f $T/art) AHL_S=$(readlink -f $T/system) AHL_B=$(readlink -f $T/broker)
export AHL_BIO=$(readlink -f $T/bionic) AHL_DGT=$(readlink -f $T/digitalis) AHL_J=$(readlink -f $T/java) AHL_N=$(readlink -f $T/own)
export AHL_HWUI_RENDERER=${AHL_HWUI_RENDERER:-skiagl} LANG=C.UTF-8
PKG=io.github.jimbambuli.ahl.camtest
ONLY=${CAM_ONLY-}   # tests of the test: only these runs
SRC="videotestsrc is-live=true pattern=smpte"
run() {   # run NAME PERMISSION CAPS [MODE] [RECORD_AUDIO]: one broker + app run with CAMERA=PERMISSION in $O/NAME, the test camera with these caps
  [ -n "$ONLY" ] && [[ " $ONLY " != *" $1 "* ]] && return
  local D=$O/$1 RUN=$O/$1/run
  [ -d $D ] && weg $D > /dev/null
  mkdir -p $D $RUN/xdg $RUN/home/.config/wireplumber/wireplumber.conf.d $RUN/b $RUN/reg/$PKG $D/hooks; chmod 700 $RUN/xdg
  cp $AHL_B/camtest.apk $RUN/reg/$PKG/base.apk
  echo "$PKG 10140 android.permission.CAMERA=$2 android.permission.RECORD_AUDIO=${5:-granted}" > $RUN/reg/packages.conf
  # the camera extensions' proxy of the system image, as apk-starter seeds it
  mkdir -p $RUN/reg/com.android.cameraextensions; cp $AHL_S/app/CameraExtensionsProxy.apk $RUN/reg/com.android.cameraextensions/base.apk
  echo "com.android.cameraextensions 10074 priv" >> $RUN/reg/packages.conf
  [ -n "$4" ] && mkdir -p $RUN/storage/Android/data/$PKG/files && echo "$4" > $RUN/storage/Android/data/$PKG/files/mode
  # the idle time of background uids (ActivityManagerConstants) short
  mkdir -p $RUN/broker/system/users/0; echo '<?xml version="1.0" encoding="UTF-8"?><!DOCTYPE properties SYSTEM "http://java.sun.com/dtd/properties.dtd"><properties><entry key="activity_manager_constants">background_settle_time='${SETTLE:-2000}'</entry></properties>' > $RUN/broker/system/users/0/settings_global.xml
  echo 'wireplumber.profiles = { main = { monitor.alsa = disabled, monitor.alsa-midi = disabled, monitor.bluez = disabled,
  monitor.bluez-midi = disabled, monitor.v4l2 = disabled, monitor.libcamera = disabled } }' > $RUN/home/.config/wireplumber/wireplumber.conf.d/90-ahl.conf
  cat > $RUN/inner.sh <<IN
export HOME=$RUN/home XDG_RUNTIME_DIR=$RUN/xdg XDG_CONFIG_HOME=$RUN/home/.config XDG_DATA_HOME=$RUN/home/.local/share XDG_CACHE_HOME=$RUN/home/.cache
export PIPEWIRE_RUNTIME_DIR=$RUN/xdg AHL_RUN=$RUN/b AHL_REG=$RUN/reg AHL_OUT=$D/hooks QT_QPA_PLATFORM=wayland
unset PIPEWIRE_REMOTE PULSE_SERVER WAYLAND_DISPLAY DISPLAY
export DBUS_SYSTEM_BUS_ADDRESS=unix:path=/nonexistent/system_bus   # never the machine's system bus (PipeWire's Avahi modules)
pipewire > $D/pipewire.log 2>&1 & PW1=\$!; for i in \$(seq 100); do [ -S \$XDG_RUNTIME_DIR/pipewire-0 ] && break; sleep 0.1; done; wireplumber > $D/wireplumber.log 2>&1 & PW2=\$!; pipewire-pulse > $D/pipewire-pulse.log 2>&1 & PW3=\$!
# the test camera drops frames it could not send in time, as a camera does (max-lateness 100 ms): without, a sink that was
# held up (no consumer between two sessions, or starved under load) sends its whole backlog at once, its pool runs empty, its
# next buffer is the one the app still reads (EBUSY), and pipewiresink, the graph's driver, then waits for a cycle that only it
# could start: the camera stops for good (a V4L2 or libcamera node drops frames instead)
CAMSINK='pipewiresink mode=provide max-lateness=100000000 client-name=ahl-testcam stream-properties=props,media.class=Video/Source,media.role=Camera,node.name=ahl-testcam,node.description=AHL-Testkamera'
cam() { gst-launch-1.0 -q $SRC ! $3 ! \$CAMSINK >> $D/gst.log 2>&1 & GP=\$!; }
[ "$4" = clip ] || cam
[ -n "$CAM2" ] && { gst-launch-1.0 -q videotestsrc is-live=true pattern=ball ! video/x-raw,format=YUY2,width=320,height=240,framerate=30/1 ! \${CAMSINK//ahl-testcam/ahl-testcam2} >> $D/gst.log 2>&1 & GP2=\$!; }
for i in \$(seq 100); do [ -S $RUN/xdg/pulse/native ] && pactl info > /dev/null 2>&1 && break; sleep 0.1; done
pactl load-module module-null-sink sink_name=ahl-testmic > /dev/null; pactl set-default-sink ahl-testmic; pactl set-default-source ahl-testmic.monitor
if [ "$4" = clip ]; then   # flash and beep once a second, from one clock: the system's (provide-clock=false). With the audio
  # sink's clock the picture followed the private PipeWire's sound graph, which falls behind real time when starved; the HAL
  # stamps frames of a source without driver times with their arrival (as AOSP's external camera HAL), the recorder the
  # sound by its samples: the picture drifted behind the sound (to -201 ms in 6 s under load)
  gst-launch-1.0 -q filesrc location=$O/av.avi ! avidemux name=d d.video_0 ! queue ! jpegdec ! videoconvert ! $3 ! \$CAMSINK \
    d.audio_0 ! queue ! audioconvert ! audioresample ! pulsesink device=ahl-testmic buffer-time=40000 latency-time=10000 provide-clock=false > $D/gst.log 2>&1 & GP=\$!
else
gst-launch-1.0 -q audiotestsrc is-live=true wave=sine freq=660 volume=0.5 ! audio/x-raw,format=S16LE,rate=48000,channels=1 ! pulsesink device=ahl-testmic > $D/gst-mic.log 2>&1 & GM=\$!
fi
for i in \$(seq 50); do pw-cli ls Node 2>/dev/null | grep -q ahl-testmic && pw-cli ls Node 2>/dev/null | grep -q ahl-testcam && break; sleep 0.1; done
KWIN_SCREENSHOT_NO_PERMISSION_CHECKS=1 kwin_wayland --virtual --no-lockscreen --socket ahl --width 1280 --height 800 > $D/kwin.log 2>&1 & KP=\$!
for i in \$(seq 50); do [ -S $RUN/xdg/ahl ] && break; sleep 0.2; done
export WAYLAND_DISPLAY=ahl AHL_PIPEWIRE=$RUN/xdg/pipewire-0 AHL_PULSE=$RUN/xdg/pulse/native
bash $AHL_B/box.sh broker 2> $D/broker.log & BP=\$!
for i in \$(seq 300); do [ -S $RUN/b/sock/shell.sock ] && grep -q 'broker: serving /' $D/broker.log && break; kill -0 \$BP 2>/dev/null || break; sleep 0.1; done
bash $AHL_B/box.sh am $PKG 1 2> $D/am.log
A=$RUN/log/$PKG.log
until_log() { for i in \$(seq \$2); do grep -qE "\$1" \$A 2>/dev/null && return 0; kill -0 \$BP 2>/dev/null || return 1; sleep 0.1; done; return 1; }
until_log_b() { for i in \$(seq 50); do grep -qE "\$1" $D/broker.log && return 0; sleep 0.1; done; return 1; }
# a process of this run (other runs of the test may be on the machine at the same time): a descendant of this shell
ours() { local p=\$1; while [ "\$p" -gt 1 ]; do p=\$(awk '/^PPid:/ {print \$2}' /proc/\$p/status 2>/dev/null); [ -n "\$p" ] || return 1; [ "\$p" = \$\$ ] && return 0; done; return 1; }
streams() { echo "STREAMS \$1 \$(pw-cli ls Node 2>/dev/null | grep -c 'Stream/Input/Video')" >> $D/streams.txt; }
# the app's sound socket with a client of its own: recording, another source, modules, playback (bytes or the error)
guard() { (
  export PULSE_SERVER=unix:$RUN/b/pulse/10140/native
  echo "GUARD record \$(timeout 2 parec --raw --latency-msec=50 --format=s16le --rate=48000 --channels=1 2> $D/g1 | head -c 48000 | wc -c) \$(head -1 $D/g1)"
  echo "GUARD monitor \$(timeout 2 parec --raw -d ahl-testmic.monitor 2> $D/g2 | head -c 48000 | wc -c) \$(head -1 $D/g2)"
  echo "GUARD module \$(pactl load-module module-null-sink sink_name=evil 2>&1 | head -1)"
  echo "GUARD clients \$(pactl list clients 2>&1 | head -1)"
  echo "GUARD default \$(pactl set-default-source ahl-testmic.monitor 2>&1 | head -1)"
  head -c 96000 /dev/zero | timeout 3 pacat --raw --format=s16le --rate=48000 --channels=1 2> $D/g3; echo "GUARD play \$? \$(head -1 $D/g3)"
  ) > $D/guard.txt 2>&1; }
case "$4" in
  gone) until_log 'CAM holding' 600; streams holding; kill \$GP; until_log 'CAM held' 300; sleep 1; cam;;
  idle|evict) until_log 'CAM holding' 600; streams holding; until_log 'CAM held' 300; sleep 1; streams after;;
  fg) until_log 'CAM fg silent' 300; until_log 'CAM state error' 50; bash $AHL_B/box.sh am $PKG 2 2>> $D/am.log; until_log 'CAM fg camera' 300;;
  stay) until_log 'CAM holding' 600; streams holding; guard; until_log 'CAM closed, still' 300; streams after;;
  die) until_log 'CAM holding' 600; streams holding
    for z in \$(pgrep -f "[a]hl.D zygote $PKG"); do ours \$z || continue; for p in \$(pgrep -P \$z); do [[ \$(cat /proc/\$p/comm) = *ahl.camte* ]] && kill -9 \$p; done; done   # (it shows its name, not the command line)
    until_log_b 'process $PKG pid .* ended .exit 137' ; sleep 1; streams after; echo 'CAM done (killed)' >> \$A;;
esac
for i in \$(seq 600); do grep -q 'CAM preview\|CAM done' $RUN/log/$PKG.log 2>/dev/null && break; kill -0 \$BP 2>/dev/null || break; sleep 0.1; done
[ "$4" ] || spectacle -b -n -f -o $D/shot-preview.png > /dev/null 2>&1   # the compositor's picture: the SurfaceView's subsurface
for i in \$(seq 900); do grep -q 'CAM done' $RUN/log/$PKG.log 2>/dev/null && break; grep -q 'process $PKG pid .* ended' $D/broker.log && break; kill -0 \$BP 2>/dev/null || break; sleep 0.1; done
pw-cli ls Node > $D/nodes.txt 2>&1
touch $D/hooks/quit; sleep 1
kill \$BP 2>/dev/null; wait \$BP 2>/dev/null
kill \$KP \$GP \$GP2 \$GM \$PW3 \$PW2 \$PW1 2>/dev/null; wait 2>/dev/null
IN
  nice -n 19 ionice -c3 dbus-run-session --config-file=$T/data/bus.conf -- bash $RUN/inner.sh
  cp $RUN/log/$PKG.log $D/app.log 2>/dev/null
  cp $RUN/storage/Android/data/$PKG/files/* $D/ 2>/dev/null
}
Y=video/x-raw,format=YUY2,width=640,height=480,framerate=30/1
ffmpeg -v error -y -f lavfi -i "color=black:s=640x480:r=30,drawbox=c=white:t=fill:enable='lt(mod(t,1),0.1)'" -f lavfi -i "aevalsrc='if(lt(mod(t,1),0.1),0.5*sin(2*PI*1000*t),0)':s=48000" -t 40 -c:v mjpeg -q:v 3 -pix_fmt yuvj420p -c:a pcm_s16le $O/av.avi
run granted granted $Y; run denied denied $Y; run mjpg granted "video/x-raw,width=640,height=480,framerate=30/1 ! jpegenc ! image/jpeg"
run modes granted $Y "sizes mic rec cam1"; AHL_MEDIA_NO_VAAPI=1 run nova granted $Y hevc; run noaudio granted $Y "mic clip" denied; run cam1denied denied $Y cam1
run clip granted $Y clip
for m in gone idle evict two stay die; do run $m granted $Y $m; done
SETTLE=60000 run fg granted $Y fg
run list granted $Y list; CAM2=1 run list2 granted $Y list
run nomic granted $Y stay denied
G=$O/granted; S=$O/summary.txt; : > $S
ok=1
chk() { if grep -qE "$2" $3; then echo "CAM ok   $1: $(grep -oE "$2" $3 | head -1 | cut -c1-200)" >> $S; else echo "CAM FAIL $1" >> $S; ok=0; fi; }
chk ids 'CAM feature camera.any true ids \[0, 1\]' $G/app.log
chk characteristics 'CAM characteristics level 4 facing 1 jpeg \[640x480.*' $G/app.log
chk extensions 'CAM extensions \[\] proxy true' $G/app.log
chk restricted 'camera remote: [1-9] objects visible, 1 camera' $G/app.log
chk opened 'CAM opened 0' $G/app.log
chk preview 'CAM preview results [0-9]+ .* pattern ok' $G/app.log
chk jpeg 'CAM jpeg [0-9]+ bytes image 640x480 .* decoded 640x480 bars 111 110 011 010 101 100 001 pattern ok' $G/app.log
chk recorded 'CAM recorded [0-9]+ ms frames [0-9]+ .* bytes [1-9][0-9]*' $G/app.log
chk denied 'CAM open denied SecurityException: Caller "io.github.jimbambuli.ahl.camtest" .* cannot open camera "0" without camera permission' $O/denied/app.log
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
# YUV_420_888, Exif, limits, HEVC, camera1
M=$O/modes
chk yuv 'CAM yuv 640x480 frames [0-9]+ fps (2[0-9]|3[01])\.[0-9] age ms [0-9]+ planes 3 strides 640/1 640/2 .* pattern ok' $M/app.log
chk jpeg-exif 'CAM jpeg 640x480 bytes [0-9]+ decoded 640x480 .* exif orientation 6 size 640x480 date true pattern ok' $M/app.log
chk mic 'CAM mic source 1 got 96000 in [0-9]+ ms .* rms [0-9]+ .* timestamp 0 ' $M/app.log
for c in hevc pause maxd maxs cam1; do ffprobe -v error -show_entries stream=codec_name,codec_tag_string,start_time,duration -of compact $M/clip-$c.mp4 2>&1 | tr '\n' ' '; echo " $c"; done > $M/clips.txt
ffprobe -v error -show_entries stream=codec_name,duration -of compact $M/audio.m4a >> $M/clips.txt 2>&1
for d in $M $O/nova; do ffmpeg -v error -ss 1.5 -i $d/clip-hevc.mp4 -frames:v 1 -f rawvideo -pix_fmt rgb24 - 2>> $M/clips.txt | python3 -I -c "
import sys
d = sys.stdin.buffer.read(); w, h = 640, 480
print('hevc frame bars ' + ' '.join(''.join('1' if v > 128 else '0' for v in d[(h // 4 * w + w * (2 * i + 1) // 14) * 3:][:3]) for i in range(7)))" > $d/hevc.txt 2>&1; done
chk hevc-encoder 'encoder (hevc_vaapi|libx265) open' $M/app.log
if grep -qE 'encoder (hevc_vaapi|libx265) open' $M/app.log; then
  chk hevc 'CAM recorded clip-hevc.mp4 .* bytes [1-9][0-9]+' $M/app.log
  chk hevc-frame 'hevc frame bars 111 110 011 010 101 100 001' $M/hevc.txt
  chk hevc-file 'codec_name=hevc.codec_tag_string=hvc1.* hevc$' $M/clips.txt
fi
grep -q 'encoder libx265 open' $O/nova/app.log && chk hevc-software-frame 'hevc frame bars 111 110 011 010 101 100 001' $O/nova/hevc.txt
chk pause 'codec_name=h264.*duration=(2\.[6-9]|3\.[01])[0-9]* .*codec_name=aac.*duration=(2\.[6-9]|3\.[01])[0-9]* +pause$' $M/clips.txt
chk maxduration-told 'CAM recorder info 800' $M/app.log
chk maxduration 'codec_name=h264.*duration=1\.[3-6][0-9]* .* maxd$' $M/clips.txt
chk maxsize-told 'CAM recorder info 801' $M/app.log
chk maxsize 'CAM recorded clip-maxs.mp4 .* bytes 3[0-9]{5} ' $M/app.log
chk audio-only 'CAM recorded audio.m4a bytes [1-9][0-9]{4}' $M/app.log
chk cam1-preview 'CAM cam1 preview frames [3-9][0-9] pattern ok autofocus true' $M/app.log
chk cam1-picture 'CAM cam1 picture shutter 1 bytes [0-9]+ decoded 640x480 .* exif orientation 6 .* pattern ok' $M/app.log
chk cam1-stopped 'CAM cam1 preview stopped after the picture true' $M/app.log
chk cam1-recorded 'CAM cam1 recorded bytes [1-9][0-9]{4}' $M/app.log
chk cam1-bad 'CAM cam1 bad parameters: setParameters failed' $M/app.log
chk cam1-denied 'CAM cam1 open java.lang.RuntimeException: Fail to connect to camera service' $O/cam1denied/app.log
chk noaudio-record 'CAM mic source 1 not initialized' $O/noaudio/app.log
chk noaudio-recorder 'CAM FAIL java.lang.RuntimeException: setAudioSource failed' $O/noaudio/app.log
# sound and picture in step: when the flashes and the beeps start in the recorded clip
ffmpeg -v error -i $O/clip/clip-av.mp4 -vf scale=16:12,format=gray -fps_mode passthrough -f rawvideo $O/clip/v.gray
ffprobe -v error -select_streams v:0 -show_entries frame=pts_time -of csv=p=0 $O/clip/clip-av.mp4 | tr -d , > $O/clip/v.pts
ffmpeg -v error -i $O/clip/clip-av.mp4 -vn -f s16le -ac 1 -ar 48000 -af aresample=async=1:first_pts=0 $O/clip/a.raw
python3 -I -c "
import array, sys
d = sys.argv[1]; g = open(d + '/v.gray', 'rb').read(); pts = [float(x) for x in open(d + '/v.pts') if x.strip()]
on = [sum(g[i * 192:i * 192 + 192]) / 192 > 128 for i in range(len(pts))]
fl = [pts[i] for i in range(1, len(pts)) if on[i] and not on[i - 1]]
a = array.array('h', open(d + '/a.raw', 'rb').read()); be = []; last = -48000
for i, v in enumerate(a):
    if abs(v) > 3000:
        if i - last > 24000: be.append(i / 48000)
        last = i
o = sorted(min(((b - f) for b in be), key=abs) * 1000 for f in fl)
print('av %d flashes %d beeps, sound after picture ms median %.0f min %.0f max %.0f' % (len(fl), len(be), o[len(o) // 2], o[0], o[-1]))" $O/clip > $O/clip/av.txt 2>&1
chk av-sync 'av [4-7] flashes [4-7] beeps, sound after picture ms median -?[0-9]{1,2} min -?[0-9]{1,2} max -?[0-9]{1,2}$' $O/clip/av.txt
chk guard-record 'GUARD record 48000' $O/stay/guard.txt
chk guard-record-denied 'GUARD record 0 .*([Aa]ccess denied|Zugriff)' $O/nomic/guard.txt
chk guard-monitor 'GUARD monitor 0 .*[Aa]ccess denied' $O/stay/guard.txt
chk guard-module 'GUARD module .*[Aa]ccess denied' $O/stay/guard.txt
chk guard-clients 'GUARD clients .*[Aa]ccess denied' $O/stay/guard.txt
chk guard-default 'GUARD default .*[Aa]ccess denied' $O/stay/guard.txt
chk guard-play 'GUARD play 0' $O/nomic/guard.txt
# the camera goes, is taken, is given back
chk gone 'CAM held (disconnected|error 4) frames after 0 ids \[\]' $O/gone/app.log
chk gone-device 'CAM device CameraAccessException|CAM device IllegalStateException' $O/gone/app.log
chk gone-back 'CAM ids later \[0, 1\]' $O/gone/app.log
chk idle 'CAM held error 3 frames after 0 ids' $O/idle/app.log
chk evict 'CAM held disconnected frames after 0 ids' $O/evict/app.log
chk evict-other 'CAM other opened 0' $O/evict/app.log
chk unavailable 'CAM unavailable 0' $O/stay/app.log
chk two-refused 'CAM other id .*CameraAccessException.*\(5\).*Too many cameras|CAM other id .*MAX_CAMERAS|CAM other id error 2' $O/two/app.log
chk two-evicted 'CAM held disconnected frames after 0 ids' $O/two/app.log
chk two-other 'CAM other opened 1' $O/two/app.log
chk fg-before 'CAM fg before peak true frames 24000' $O/fg/app.log
chk fg-silent 'CAM fg silent after [5-7] s, running on' $O/fg/app.log
chk fg-back 'CAM fg back' $O/fg/app.log
chk fg-camera 'CAM fg camera error 3' $O/fg/app.log
chk fg-reason 'camera 0 taken from io.github.jimbambuli.ahl.camtest .* not in the foreground' $O/fg/broker.log
chk list-back 'CAM id 0 facing 1 sizes \[640x480\]' $O/list/app.log
chk list-front 'CAM id 1 facing 0 sizes \[640x480\]' $O/list/app.log
chk list-cam1 'CAM index 0 facing 0 orientation 0 profile 480p true' $O/list/app.log
chk list-cam1-front 'CAM index 1 facing 1 orientation 0 profile 480p true' $O/list/app.log
chk list-profile 'CAM default profile 480p true concurrent (\[\]|\{\})' $O/list/app.log
for f in camera camera.front camera.any; do chk feature-$f "CAM feature $f true" $O/list/app.log; done
chk list2-back 'CAM id 0 facing 1 sizes \[(640x480|320x240)\]' $O/list2/app.log
chk list2-front 'CAM id 1 facing 0 sizes \[(640x480|320x240)\]' $O/list2/app.log
[ "$(grep -oE 'CAM id [01] .*' $O/list2/app.log | grep -oE 'sizes.*' | sort -u | wc -l)" = 2 ] && echo "CAM ok   list2-nodes" >> $S || { echo "CAM FAIL list2-nodes" >> $S; ok=0; }
chk died 'process io.github.jimbambuli.ahl.camtest pid .* ended .exit 137' $O/die/broker.log
for m in idle evict stay die; do chk $m-streaming 'STREAMS holding 1' $O/$m/streams.txt; chk $m-released 'STREAMS after 0' $O/$m/streams.txt; done
chk surfaceview 'CAM surfaceview ready' $G/app.log
chk screen 'screen bars at row [0-9]+' $G/shot.txt
cat $S
[ $ok = 1 ]
