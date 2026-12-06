#!/bin/bash
# Media smoke test on an assembled tree: io.github.jimbambuli.ahl.mediatest in a private headless KWin (SurfaceView on the GPU path)
# with a private PipeWire (as sys.sh: null sink recorded with parec). Test media come from the host's ffmpeg (testsrc
# pattern: four colored quadrants red/green/blue/white around a moving testsrc box; sine tones) in the app's shared
# storage. Checks: decoded frames bit-exact against ffmpeg (SHA-256 of all I420 frames: H.264 with B-frames, VP9;
# software and VA-API decoders, sync and callback mode), the remuxed and the encoded mp4 (ffprobe, decode), the
# pattern's colors read back from MediaPlayer's Surface (renderer log) and in a compositor screenshot of MediaCodec's, and the sound of
# MediaPlayer (520 Hz) and of the MediaCodec + AudioTrack player (780 Hz).
# usage: media.sh TREE OUTDIR    exit 0 if the checks pass; OUTDIR/{app.log,summary.txt,shot.png,out.raw}
#   MEDIA_PERF=1: also 1080p60 files (10 s H.264 and VP9) for the VA-API vs software measurement (perf lines in app.log)
T=$(readlink -f $1); O=$2
export AHL_SYSTEM_BUS=${AHL_SYSTEM_BUS:-unix:path=/nonexistent/system_bus}   # never the machine's own
[ -d $O ] && weg $O > /dev/null
mkdir -p $O; O=$(readlink -f $O)
export AHL_A=$(readlink -f $T/art) AHL_S=$(readlink -f $T/system) AHL_B=$(readlink -f $T/broker)
export AHL_BIO=$(readlink -f $T/bionic) AHL_DGT=$(readlink -f $T/digitalis) AHL_J=$(readlink -f $T/java) AHL_N=$(readlink -f $T/own)
export AHL_RUN=$O/run AHL_REG=$O/reg AHL_OUT=$O/hooks AHL_HWUI_RENDERER=skiagl LANG=C.UTF-8
B=$AHL_B P=io.github.jimbambuli.ahl.mediatest M=${AHL_RUN%/*}/storage/Android/media/io.github.jimbambuli.ahl.mediatest   # its own media directory (scoped storage)
mkdir -p $AHL_REG/$P $AHL_OUT $M $O/xdg $O/home/.config $O/cfg/wireplumber/wireplumber.conf.d; chmod 700 $O/xdg
cp $B/mediatest.apk $AHL_REG/$P/base.apk
echo "$P 10140" > $AHL_REG/packages.conf
# test media
F="ffmpeg -hide_banner -loglevel error -y"
Q="color=black:s=640x480:r=30:d=3,drawbox=x=0:y=0:w=320:h=240:color=red:t=fill,drawbox=x=320:y=0:w=320:h=240:color=lime:t=fill"
Q="$Q,drawbox=x=0:y=240:w=320:h=240:color=blue:t=fill,drawbox=x=320:y=240:w=320:h=240:color=white:t=fill[bg];testsrc=s=160x120:r=30:d=3[t];[bg][t]overlay=240:180"
$F -f lavfi -i "$Q" -f lavfi -i "sine=f=520:r=48000:d=3" -c:v libx264 -profile:v high -bf 2 -pix_fmt yuv420p -c:a aac -ac 1 -shortest $M/quad.mp4
$F -f lavfi -i "$Q" -c:v libvpx-vp9 -deadline realtime -cpu-used 8 -b:v 1M -pix_fmt yuv420p $M/quad.webm
$F -f lavfi -i "$Q" -f lavfi -i "sine=f=780:r=48000:d=3" -c:v libx264 -bf 0 -pix_fmt yuv420p -c:a aac -ac 2 -shortest $M/tone2.mp4
# damaged ones: bytes changed, cut off, sizes that are too large (the same every time)
$F -f lavfi -i "sine=f=440:r=44100:d=2" -c:a libvorbis $O/a.ogg; $F -f lavfi -i "sine=f=440:r=44100:d=2" $O/a.mp3; $F -f lavfi -i "sine=f=440:r=44100:d=2" $O/a.flac
$F -f lavfi -i "sine=f=440:r=44100:d=2" $O/a.wav; $F -f lavfi -i "sine=f=440:r=44100:d=2" -c:a aac $O/a.aac; $F -i $M/quad.mp4 -c:v copy -c:a copy -f mpegts $O/a.ts
mkdir -p $M/broken; python3 -I $(dirname $0)/mediabroken.py $M/broken $M/quad.mp4 $M/quad.webm $O/a.ogg $O/a.mp3 $O/a.flac $O/a.wav $O/a.aac $O/a.ts
if [ -n "$MEDIA_PERF" ]; then
  $F -f lavfi -i "testsrc2=s=1920x1080:r=60:d=10" -c:v libx264 -preset veryfast -profile:v high -pix_fmt yuv420p $M/perf-avc.mp4
  $F -f lavfi -i "testsrc2=s=1920x1080:r=60:d=10" -c:v libvpx-vp9 -deadline realtime -cpu-used 8 -row-mt 1 -b:v 6M -pix_fmt yuv420p $M/perf-vp9.webm
fi
ref() { ffmpeg -hide_banner -loglevel error -noautorotate -i $1 -map 0:v:0 -fps_mode passthrough -f rawvideo -pix_fmt yuv420p - | sha256sum | cut -c1-64; }
REF_AVC=$(ref $M/quad.mp4) REF_VP9=$(ref $M/quad.webm)
cat > $O/inner.sh <<IN
export HOME=$O/home XDG_RUNTIME_DIR=$O/xdg XDG_CONFIG_HOME=$O/cfg XDG_DATA_HOME=$O/home/.local/share XDG_CACHE_HOME=$O/home/.cache
export PIPEWIRE_RUNTIME_DIR=$O/xdg PULSE_RUNTIME_PATH=$O/xdg/pulse QT_QPA_PLATFORM=wayland
unset PULSE_SERVER WAYLAND_DISPLAY DISPLAY
echo 'wireplumber.profiles = { main = { monitor.alsa = disabled, monitor.alsa-midi = disabled, monitor.bluez = disabled,
  monitor.bluez-midi = disabled, monitor.v4l2 = disabled, monitor.libcamera = disabled } }' > $O/cfg/wireplumber/wireplumber.conf.d/90-ahl.conf
export DBUS_SYSTEM_BUS_ADDRESS=unix:path=/nonexistent/system_bus   # never the machine's system bus (PipeWire's Avahi modules)
pipewire > $O/pipewire.log 2>&1 & PW1=\$!; for i in \$(seq 100); do [ -S \$XDG_RUNTIME_DIR/pipewire-0 ] && break; sleep 0.1; done; wireplumber > $O/wireplumber.log 2>&1 & PW2=\$!; pipewire-pulse > $O/pipewire-pulse.log 2>&1 & PW3=\$!
for i in \$(seq 100); do [ -S $O/xdg/pulse/native ] && pactl info > /dev/null 2>&1 && break; sleep 0.1; done
pactl load-module module-null-sink sink_name=out rate=48000 channels=1 > /dev/null; pactl set-default-sink out
parec -d out.monitor --format=s16le --rate=48000 --channels=1 --raw > $O/out.raw & REC=\$!
export AHL_PULSE=$O/xdg/pulse/native
KWIN_SCREENSHOT_NO_PERMISSION_CHECKS=1 kwin_wayland --virtual --no-lockscreen --socket ahl --width 1280 --height 800 > $O/kwin.log 2>&1 & KP=\$!
for i in \$(seq 50); do [ -S $O/xdg/ahl ] && break; sleep 0.2; done
export WAYLAND_DISPLAY=ahl
bash $B/box.sh broker 2> $O/broker.log & BP=\$!
for i in \$(seq 300); do [ -S $AHL_RUN/sock/shell.sock ] && grep -q 'broker: serving' $O/broker.log && break; kill -0 \$BP 2>/dev/null || break; sleep 0.1; done
bash $B/box.sh am $P 1 2> $O/am.log
AL=${AHL_RUN%/*}/log/$P.log
for i in \$(seq 1200); do grep -q 'MEDIA avplayer shown' \$AL 2>/dev/null && break; grep -q 'MEDIA done' \$AL 2>/dev/null && break; sleep 0.1; done
spectacle -b -n -f -o $O/shot.png > /dev/null 2>&1
for i in \$(seq 3000); do grep -q 'MEDIA done' \$AL 2>/dev/null && break; kill -0 \$BP 2>/dev/null || break; sleep 0.1; done
sleep 0.5
kill \$BP 2>/dev/null; wait \$BP 2>/dev/null
kill \$KP \$REC \$PW3 \$PW2 \$PW1 2>/dev/null; wait 2>/dev/null
IN
nice -n 19 ionice -c3 timeout ${MEDIA_TIMEOUT:-240} dbus-run-session --config-file=$T/data/bus.conf -- bash $O/inner.sh
cp ${AHL_RUN%/*}/log/$P.log $O/app.log 2>/dev/null
# remuxed / encoded files
probe() { ffprobe -v error -count_frames -show_entries stream=codec_name,nb_read_frames -of csv=p=0 $1 2>&1 | tr '\n' ' '; }
{ echo "REF avc $REF_AVC vp9 $REF_VP9"
  echo "REMUX $(probe $M/remux.mp4) sha $(ref $M/remux.mp4)"
  echo "ROT $(ffprobe -v error -show_entries stream_side_data=rotation -of csv=p=0 $M/remux.mp4 2>&1)"
  echo "ENC $(probe $M/enc.mp4)"
  for k in sw hw hevc-sw hevc-hw; do [ -f $M/in-$k.mp4 ] && echo "IN $k $(probe $M/in-$k.mp4) colors $(for t in 4 14 24; do ffmpeg -v error -i $M/in-$k.mp4 -vf "select=eq(n\\,$t)" -frames:v 1 -f rawvideo -pix_fmt rgb24 - | python3 -I -c "
import sys; d = sys.stdin.buffer.read(); o = (120 * 320 + 160) * 3; print(''.join('1' if v > 128 else '0' for v in d[o:o + 3]), end=' ')"; done)"; done
  # luma against the pictures that went in, of every one of the first five
  for k in $M/noeos-*.bin; do [ -f $k ] && echo "NOEOS $(basename $k .bin) $(ffmpeg -v error -f $([[ $k = *hevc* ]] && echo hevc || echo h264) -i $k -f rawvideo -pix_fmt gray - 2>&1 | python3 -I -c "
import sys, numpy as np; d = np.frombuffer(sys.stdin.buffer.read(), np.uint8); n = len(d) // 76800
print(n, max([int(abs(d[i * 76800:(i + 1) * 76800].astype(int) - np.tile(16 + (np.arange(320) + i * 8) % 220, 240)).mean()) for i in range(n)] or [255]))")"; done; true; } > $O/files.txt
python3 -I - $O > $O/check.txt 2>&1 <<'PY'
import sys, re, numpy as np
O = sys.argv[1]
a = np.fromfile(O + '/out.raw', dtype='<i2').astype(float)
r = 48000; seg = []
for i in range(0, len(a) - r // 10, r // 10):        # 100 ms blocks: dominant frequency of the loud ones
    b = a[i:i + r // 10]
    if np.sqrt((b * b).mean()) < 300: continue
    f = int(round(np.argmax(np.abs(np.fft.rfft(b))) * 10))
    if not seg or seg[-1][0] != f: seg.append([f, 1])
    else: seg[-1][1] += 1
print('OUT ' + ' '.join('%dHz*%d' % (f, n) for f, n in seg if n >= 3))
# screenshot: pixels close to the pattern's four colors (the SurfaceView's content on screen)
try:
    import gi; gi.require_version('GdkPixbuf', '2.0'); from gi.repository import GdkPixbuf
    p = GdkPixbuf.Pixbuf.new_from_file(O + '/shot.png')
    px = np.frombuffer(p.get_pixels(), dtype=np.uint8)[:p.get_rowstride() * p.get_height()].reshape(p.get_height(), p.get_rowstride())
    px = px[:, :p.get_width() * p.get_n_channels()].reshape(p.get_height(), p.get_width(), p.get_n_channels())[:, :, :3].astype(int)
    cnt = {n: int((np.abs(px - c).max(axis=2) < 40).sum()) for n, c in (('red', (255, 0, 0)), ('green', (0, 255, 0)), ('blue', (0, 0, 255)), ('white', (255, 255, 255)))}
    print('SHOT ' + ' '.join('%s=%d' % kv for kv in cnt.items()))
except Exception as e:
    print('SHOT failed %s' % e)
# renderer read-back: TL red, TR green, BL blue, BR white within 24
ok = bad = 0
want = {'TL': (255, 0, 0), 'TR': (0, 255, 0), 'BL': (0, 0, 255), 'BR': (255, 255, 255)}
for l in open(O + '/app.log', errors='replace'):
    if 'MEDIA perf start' in l: break   # the perf files have another pattern
    m = re.search(r'render frame \d+ \d+x\d+ (\S+) TL=(\S+) TR=(\S+) BL=(\S+) BR=(\S+)', l)
    if not m: continue
    good = all(max(abs(int(v) - w) for v, w in zip(m.group(i).split(','), want[k])) <= 24 for i, k in ((2, 'TL'), (3, 'TR'), (4, 'BL'), (5, 'BR')))
    ok += good; bad += not good
print('READBACK ok %d bad %d' % (ok, bad))
PY
{ grep -E 'MEDIA |ahl-media|FATAL|UnsatisfiedLink|Caused by|SIGSEGV' $O/app.log | grep -v 'MEDIA codec ' | head -80; cat $O/files.txt $O/check.txt; } | cut -c1-300 > $O/summary.txt
AL=$O/app.log
# without the SurfaceView path (the composer) the picture checks are skipped, the rest still runs
if grep -q 'MEDIA surface created' $AL; then SURF=1; else SURF=0; echo "SKIP picture checks: no SurfaceView Surface" >> $O/summary.txt; fi
pic() { [ $SURF = 0 ] || grep -q "$@"; }
grep -q "MEDIA bytes c2.ahl.avc.decoder frames 90 ordered true sha256 $REF_AVC" $AL \
  && grep -q "MEDIA bytes c2.ahl.vp9.decoder frames 90 ordered true sha256 $REF_VP9" $AL \
  && { ! grep -q 'codec c2.ahl.vaapi.avc.decoder' $AL || grep -q "MEDIA bytes c2.ahl.vaapi.avc.decoder frames 90 ordered true sha256 $REF_AVC" $AL; } \
  && { ! grep -q 'codec c2.ahl.vaapi.vp9.decoder' $AL || grep -q "MEDIA bytes c2.ahl.vaapi.vp9.decoder frames 90 ordered true sha256 $REF_VP9" $AL; } \
  && grep -q "MEDIA async c2.ahl.avc.decoder frames 90 eos true sha256 $REF_AVC" $AL \
  && grep -q 'MEDIA audio c2.ahl.aac.decoder rate 48000 channels 1 samples 1[45][0-9][0-9][0-9][0-9] zero-crossings/s 10[0-9][0-9]' $AL \
  && grep -q "REMUX h264,90,* aac,[0-9]*,* *sha $REF_AVC" $O/files.txt \
  && grep -q "ENC .*h264,30" $O/files.txt && grep -q "ENC .*aac,[0-9]" $O/files.txt \
  && grep -q 'IN sw h264,\(29\|30\),* *colors 100 010 001' $O/files.txt \
  && { ! grep -q 'codec c2.ahl.hevc.encoder' $AL || grep -q 'IN hevc-sw hevc,\(29\|30\),* *colors 100 010 001' $O/files.txt; } \
  && { ! grep -q 'codec c2.ahl.vaapi.hevc.encoder' $AL || grep -q 'IN hevc-hw hevc,\(29\|30\),* *colors 100 010 001' $O/files.txt; } \
  && { ! grep -q 'codec c2.ahl.vaapi.avc.encoder' $AL || grep -q 'IN hw h264,\(29\|30\),* *colors 100 010 001' $O/files.txt; } \
  && grep -q '^NOEOS' $O/files.txt && ! grep '^NOEOS' $O/files.txt | grep -qvE ' 5 [0-9]$' \
  && ! grep -E 'MEDIA noeos' $AL | grep -qvE 'packets 5' \
  && { ! grep -q 'codec c2.ahl.vaapi.avc.encoder' $AL || { grep -qE 'MEDIA died c2.ahl.vaapi.avc.encoder helpers 0 then 1 error (CodecException|IllegalStateException) left 0' $AL \
       && grep -q 'MEDIA died then helpers 0' $AL && grep -q '^NOEOS noeos-c2.ahl.vaapi.avc.encoder-died 5 ' $O/files.txt && [ $(grep -c '^NOEOS noeos-c2.ahl.vaapi.avc.encoder-t' $O/files.txt) = 20 ]; }; } \
  && grep -q '^ROT -90' $O/files.txt \
  && grep -q 'MEDIA broken files 48 opened' $AL \
  && pic 'MEDIA surface c2.ahl.[a-z.]*avc.decoder frames 90' $AL \
  && pic 'MEDIA surface c2.ahl.avc.decoder frames 90' $AL \
  && pic 'MEDIA surface c2.ahl.[a-z.]*vp9.decoder frames 90' $AL \
  && grep -q 'MEDIA player completed true' $AL \
  && grep -q 'MEDIA avplayer shown [5-9][0-9] ' $AL \
  && pic 'READBACK ok [1-9][0-9]* bad 0' $O/check.txt \
  && pic 'SHOT red=[1-9][0-9][0-9][0-9]* green=[1-9][0-9][0-9][0-9]* blue=[1-9][0-9][0-9][0-9]* white=[1-9][0-9][0-9][0-9]*' $O/check.txt \
  && grep -q 'OUT .*520Hz.*780Hz' $O/check.txt
