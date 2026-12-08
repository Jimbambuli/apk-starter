#!/bin/bash
# Smoke test "texture": TextureView and SurfaceTexture on the device world (AHL draft 7.3 §11), driven through world.sh in a
# test session of its own (kwin_wayland --virtual) with a private PipeWire (world_pipewire): io.github.jimbambuli.ahl.textest
# (its Main lists the checks, each "TEX ok NAME ..." or "TEX FAIL NAME ...") with every producer but the camera: Canvas,
# hardware Canvas, GL (also with MSAA), MediaPlayer and MediaCodec (the decoder by type: AHL's c2.ahl.avc.decoder where the
# machine decodes H.264), the app's own GL consumer, GL into an ImageReader and into an encoder's input surface (the
# encoder by type: AHL's c2.ahl.avc.encoder where the machine encodes H.264), size changes, release, leaks. Test media of the host's ffmpeg (as media.sh: four quadrants
# red/green/blue/white) are in the app's own storage (getFilesDir). Checked here as well: the pattern in the screenshot of
# the test session, and the clip that GL drew into the encoder (ffprobe, colours). The camera is a producer of its own and
# open with the part camera: on a world without a camera the app says "TEX not checked camera2 camera1: no camera".
# usage: texture.sh TREE OUTDIR    exit 0 if all checks hold (OUTDIR/summary.txt)
#   TEX_PERF=1: instead 1080p60 H.264 on a SurfaceView and on a TextureView (lines "TEX perf" in app.log)
. $(dirname $0)/world.sh; world_init "$1" "$2" desktop -- "$@"
P=io.github.jimbambuli.ahl.textest
world_pipewire
world_start --setenv AHL_PIPEWIRE $XDG_RUNTIME_DIR/pipewire-0
install_apks $B/textest.apk
M=$H/apps/$P/ce/files; mkdir -p $M   # the app's getFilesDir
F="ffmpeg -hide_banner -loglevel error -y"
Q="color=black:s=640x480:r=30:d=3,drawbox=x=0:y=0:w=320:h=240:color=red:t=fill,drawbox=x=320:y=0:w=320:h=240:color=lime:t=fill"
Q="$Q,drawbox=x=0:y=240:w=320:h=240:color=blue:t=fill,drawbox=x=320:y=240:w=320:h=240:color=white:t=fill"
$F -f lavfi -i "$Q" -f lavfi -i "sine=f=520:r=48000:d=3" -c:v libx264 -bf 0 -pix_fmt yuv420p -c:a aac -ac 1 -shortest $M/quad.mp4
if [ -n "$TEX_PERF" ]; then
  echo perf > $M/mode
  $F -f lavfi -i "testsrc2=s=1920x1080:r=60:d=10" -c:v libx264 -preset veryfast -profile:v high -pix_fmt yuv420p $M/perf-avc.mp4
fi
start main $P/.Main
waitfor 'TEX shot|TEX FAIL canvas|TEX done' 90
spectacle -b -n -f -o $O/shot.png > /dev/null 2>&1
waitfor 'TEX done' 240
A=$O/app.log; applog $P > $A; cp $M/gl.mp4 $O/ 2>/dev/null
world_stop
grep -a 'TEX ' $A >> $O/summary.txt
chk "the app's checks end (TEX done)" "grep -q 'TEX done' $A"
if [ -z "$TEX_PERF" ]; then
  CAM="camera2 camera1"; grep -q 'TEX not checked camera2 camera1: no camera' $A && CAM=
  for c in canvas hwcanvas gl msaa resize player codec oes drop single reader encoder $CAM leak viewleak; do chk "TEX $c" "grep -q 'TEX ok $c ' $A"; done
  ffmpeg -v error -i $O/shot.png -f rawvideo -pix_fmt rgb24 $O/shot.rgb 2> /dev/null
  python3 -I -c "
import sys
d = open(sys.argv[1], 'rb').read(); n = {}
for i in range(0, len(d), 3): k = d[i:i + 3]; n[k] = n.get(k, 0) + 1
w = [n.get(bytes.fromhex(c), 0) for c in ('ff0000', '00ff00', '0000ff')]
m = n.get(bytes.fromhex('ff00ff'), 0)
print('screen', w, 'window', m, 'ok' if min(w) > 20000 and max(w) < 40000 and 35000 < m < 45000 else 'wrong')" $O/shot.rgb > $O/shot.txt
  chk "the screenshot: the TextureView's quadrants and the SurfaceView's window ($(cat $O/shot.txt))" "grep -q ' ok$' $O/shot.txt"
  ffprobe -v error -count_frames -select_streams v:0 -show_entries stream=codec_name,width,height,nb_read_frames:format=duration -of csv=p=0 $O/gl.mp4 2>&1 | tr '\n' ' ' > $O/gl.probe
  ffmpeg -v error -ss 1 -i $O/gl.mp4 -frames:v 1 -f rawvideo -pix_fmt rgb24 $O/gl.rgb 2>> $O/gl.probe
  python3 -I -c "
import sys
d = open(sys.argv[1], 'rb').read(); s = ''
for i in range(4):
    o = (480 * (1 if i < 2 else 3) // 4 * 640 + 640 * (1 + i % 2 * 2) // 4) * 3
    s += ''.join('1' if v > 127 else '0' for v in d[o:o + 3]) + ' '
print(s)" $O/gl.rgb >> $O/gl.probe 2>&1
  chk "the clip GL drew into the encoder's input surface: H.264 640x480, 60 frames in 2 s, the four colours ($(cat $O/gl.probe))" "grep -qE '^h264,640,480,60 (1\.9|2\.0)[0-9]* 100 010 001 111' $O/gl.probe"
fi
world_end
