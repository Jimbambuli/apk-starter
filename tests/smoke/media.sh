#!/bin/bash
# Smoke test "media": what a video app does with AOSP's media stack on the device world (AHL draft 7.3 §7, §11), driven
# through world.sh in a test session of its own (kwin_wayland --virtual) with a private PipeWire (world_pipewire):
# io.github.jimbambuli.ahl.mediatest, installed and started through PackageManager and ActivityManager, works on test
# media of the host's ffmpeg in its own storage (getFilesDir; shared storage is not in the device world yet): four
# quadrants red/green/blue/white around a moving testsrc box, sine tones.
#  - MediaCodecList, MediaExtractor (tracks, samples, seek), damaged files (no crash of the app or of a media service);
#  - decoders by type (AHL's c2.ahl.TYPE.decoder on VA-API where the machine decodes the type) and AOSP's software ones by
#    name, into ByteBuffers (sync and callback mode): every frame bit-exact against ffmpeg (SHA-256 of the I420 frames),
#    AAC by AOSP's software decoder;
#  - MediaMuxer (remux with the rotation, the encoders' output), encoders: AOSP's software encoders (c2.android.avc and
#    .hevc.encoder) and, where the machine encodes on the GPU, AHL's (c2.ahl.avc and .hevc.encoder on VA-API, by type before
#    AOSP's) from YUV buffers and from an input surface, the pictures checked by ffmpeg; no end-of-stream flag;
#  - output on a SurfaceView: the decoder by type and the software decoders (YV12: SurfaceFlinger's RenderEngine imports it
#    through ANGLE and Venus into the machine's GPU driver, external-minigbm-0001) render into the view's Surface; the HAL's output
#    pool is then the Surface's (BUFFERQUEUE or IGBA: the helper writes the frame on the GPU into the buffer the consumer
#    gets, no copy by the CPU); the screenshot of the test session shows the quadrants' colours in their places; the time per
#    frame at 1080p on the Surface (c2.ahl against c2.android);
#  - MediaPlayer on the SurfaceView (520 Hz) and a MediaCodec + AudioTrack player (780 Hz): both heard in the null sink;
#    MediaPlayer from an http source (an http server of the machine), MediaRecorder from a Surface the app draws: the proxies
#    of mediaserver's calls into the app over the RPC binder (Parcels for the session in libbinder, frameworks-native-0027).
# usage: media.sh TREE OUTDIR    exit 0 if all checks hold (OUTDIR/summary.txt)
. $(dirname $0)/world.sh; world_init "$1" "$2" desktop -- "$@"
P=io.github.jimbambuli.ahl.mediatest
world_pipewire
world_start --setenv AHL_PIPEWIRE $XDG_RUNTIME_DIR/pipewire-0
install_apks $B/mediatest.apk
M=$H/apps/$P/ce/files; mkdir -p $M   # the app's getFilesDir
F="ffmpeg -hide_banner -loglevel error -y"
Q="color=black:s=640x480:r=30:d=3,drawbox=x=0:y=0:w=320:h=240:color=red:t=fill,drawbox=x=320:y=0:w=320:h=240:color=lime:t=fill"
Q="$Q,drawbox=x=0:y=240:w=320:h=240:color=blue:t=fill,drawbox=x=320:y=240:w=320:h=240:color=white:t=fill[bg];testsrc=s=160x120:r=30:d=3[t];[bg][t]overlay=240:180"
$F -f lavfi -i "$Q" -f lavfi -i "sine=f=520:r=48000:d=3" -c:v libx264 -profile:v high -bf 2 -pix_fmt yuv420p -c:a aac -ac 1 -shortest $M/quad.mp4
$F -f lavfi -i "$Q" -c:v libvpx-vp9 -deadline realtime -cpu-used 8 -b:v 1M -pix_fmt yuv420p $M/quad.webm
$F -f lavfi -i "$Q" -f lavfi -i "sine=f=780:r=48000:d=3" -c:v libx264 -bf 0 -pix_fmt yuv420p -c:a aac -ac 2 -shortest $M/tone2.mp4
$F -f lavfi -i "testsrc2=s=1920x1080:r=60:d=5" -c:v libx264 -preset veryfast -profile:v high -pix_fmt yuv420p $M/perf-avc.mp4
$F -f lavfi -i "testsrc2=s=1920x1080:r=60:d=5" -c:v libvpx-vp9 -deadline realtime -cpu-used 8 -row-mt 1 -b:v 6M -pix_fmt yuv420p $M/perf-vp9.webm
# damaged ones: bytes changed, cut off, sizes that are too large (the same every time)
$F -f lavfi -i "sine=f=440:r=44100:d=2" -c:a libvorbis $O/a.ogg; $F -f lavfi -i "sine=f=440:r=44100:d=2" -c:a aac $O/a.aac
for x in mp3 flac wav; do $F -f lavfi -i "sine=f=440:r=44100:d=2" $O/a.$x; done
$F -i $M/quad.mp4 -c:v copy -c:a copy -f mpegts $O/a.ts
mkdir -p $M/broken; python3 -I $B/mediabroken.py $M/broken $M/quad.mp4 $M/quad.webm $O/a.ogg $O/a.mp3 $O/a.flac $O/a.wav $O/a.aac $O/a.ts
ref() { ffmpeg -hide_banner -loglevel error -noautorotate -i $1 -map 0:v:0 -fps_mode passthrough -f rawvideo -pix_fmt yuv420p - | sha256sum | cut -c1-64; }
REF_AVC=$(ref $M/quad.mp4) REF_VP9=$(ref $M/quad.webm)
# an http server of the machine for MediaPlayer's http source (the app has INTERNET: the machine's network)
HP=$(python3 -I -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])'); echo $HP > $M/http-port
python3 -I -m http.server --bind 127.0.0.1 --directory $M $HP > $O/http.log 2>&1 & HS=$!
parec -d out.monitor --format=s16le --rate=48000 --channels=1 --raw > $O/out.raw & REC=$!
start main $P/.Main
AL=$WL/$P.log
# the first decoder by type holds its last frame on the SurfaceView: the screenshot, then the app goes on
waitfor 'MEDIA surface c2[^ ]* holding the last frame' 240 && sleep 0.5
spectacle -b -n -f -o $O/shot.png > /dev/null 2>&1; touch $M/shot-done
# the clocks of the machine, and every process whose time namespace is not the machine's (none: the world's clocks are the
# machine's; the app writes its own at the MediaCodec + AudioTrack player)
{ echo "host $(python3 -I -c 'import time; print("wall", time.time_ns() // 1000000, "ms monotonic", time.monotonic_ns(), "ns boottime", time.clock_gettime_ns(time.CLOCK_BOOTTIME), "ns")') zone $(readlink /etc/localtime | sed "s,.*zoneinfo/,,") TZ=${TZ:-}"
  for p in /proc/[0-9]*; do [ "$(readlink $p/ns/time 2>/dev/null)" = "$(readlink /proc/self/ns/time)" ] || [ ! -r $p/ns/time ] || echo "$(cat $p/comm) $(tr '\n' ' ' < $p/timens_offsets)"; done; } > $O/clocks.txt 2>&1
# while the MediaCodec + AudioTrack player plays: the sound server's quantum per node (QUANT), AudioFlinger's threads
# after it (HAL frame count, timestamp stats)
waitfor 'MEDIA avplayer c2' 300 && timeout 10 pw-top -b -n 3 > $O/pw-top.txt 2>&1
waitfor 'MEDIA avplayer shown' 60 && dumpsys media.audio_flinger > $O/audioflinger.txt 2>&1
waitfor 'MEDIA done' 300
kill $REC $HS; wait $REC $HS 2>/dev/null
cp $AL $O/app.log; mkdir -p $O/files; cp $M/*.mp4 $M/*.bin $O/files/ 2>/dev/null; rm -f $O/files/perf-*
world_stop
M=$O/files; AL=$O/app.log
# remuxed and encoded files
probe() { ffprobe -v error -count_frames -show_entries stream=codec_name,nb_read_frames -of csv=p=0 $1 2>&1 | tr '\n' ' '; }
{ echo "REF avc $REF_AVC vp9 $REF_VP9"
  echo "REMUX $(probe $M/remux.mp4) sha $(ref $M/remux.mp4)"
  echo "ROT $(ffprobe -v error -show_entries stream_side_data=rotation -of csv=p=0 $M/remux.mp4 2>&1)"
  echo "ENC $(probe $M/enc.mp4)"
  # picture 20 of the moving gradient (luma (x + 4 * 20) & 255 as written): its row 120, at most 10 off
  [ -f $M/enc-hw.mp4 ] && echo "ENCHW $(probe $M/enc-hw.mp4) luma $(ffmpeg -v error -i $M/enc-hw.mp4 -vf "select=eq(n\,20)" -frames:v 1 -f rawvideo -pix_fmt yuv420p - | python3 -I -c "
import sys; d = sys.stdin.buffer.read(); print('as written' if all(abs(d[120 * 320 + x] - ((x + 80) & 255)) <= 10 for x in (0, 50, 100, 150, 200, 250, 300)) else 'off')")"
  echo "REC $(probe $M/rec.mp4)"
  for k in sw hevc-sw hw hevc-hw; do [ -f $M/in-$k.mp4 ] && echo "IN $k $(probe $M/in-$k.mp4) colors $(for t in 4 14 24; do ffmpeg -v error -i $M/in-$k.mp4 -vf "select=eq(n\,$t)" -frames:v 1 -f rawvideo -pix_fmt rgb24 - | python3 -I -c "
import sys; d = sys.stdin.buffer.read(); o = (120 * 320 + 160) * 3; print(''.join('1' if v > 128 else '0' for v in d[o:o + 3]), end=' ')"; done)"; done
  # luma against the pictures that went in, of every one of the first five
  for k in $M/noeos-*.bin; do [ -f $k ] && echo "NOEOS $(basename $k .bin) $(ffmpeg -v error -f $([[ $k = *hevc* ]] && echo hevc || echo h264) -i $k -f rawvideo -pix_fmt gray - 2>&1 | python3 -I -c "
import sys, numpy as np; d = np.frombuffer(sys.stdin.buffer.read(), np.uint8); n = len(d) // 76800
print(n, max([int(abs(d[i * 76800:(i + 1) * 76800].astype(int) - np.tile(16 + (np.arange(320) + i * 8) % 220, 240)).mean()) for i in range(n)] or [255]))")"; done; true; } > $O/files.txt
python3 -I - $O > $O/check.txt 2>&1 <<'PY'
import sys, numpy as np
from PIL import Image
O = sys.argv[1]
a = np.fromfile(O + '/out.raw', dtype='<i2').astype(float)
r = 48000; seg = []
for i in range(0, len(a) - r // 10, r // 10):        # 100 ms blocks: dominant frequency of those above silence
    b = a[i:i + r // 10]                              # (ffmpeg's sine is 1/8 of full scale, an RMS near 2900; AOSP's default
    if np.sqrt((b * b).mean()) < 20: continue         # media index 5 of 15 is about -32 dB: an RMS near 70, as in part devaudio)
    f = int(round(np.argmax(np.abs(np.fft.rfft(b))) * 10))
    if not seg or seg[-1][0] != f: seg.append([f, 1])
    else: seg[-1][1] += 1
print('OUT ' + ' '.join('%dHz*%d' % (f, n) for f, n in seg if n >= 3))
# the screenshot: where the pattern's colours are (within 40 per channel), each as pixel count and middle
try:
    px = np.asarray(Image.open(O + '/shot.png').convert('RGB')).astype(int); m = {}
    for n, c in (('red', (255, 0, 0)), ('green', (0, 255, 0)), ('blue', (0, 0, 255))):
        y, x = np.nonzero(np.abs(px - c).max(axis=2) < 40); m[n] = (len(x), x.mean() if len(x) else 0, y.mean() if len(y) else 0)
    places = m['red'][1] < m['green'][1] and abs(m['red'][2] - m['green'][2]) < 20 and m['red'][2] < m['blue'][2] and abs(m['red'][1] - m['blue'][1]) < 20
    print('SHOT ' + ' '.join('%s=%d@%d,%d' % (k, v[0], v[1], v[2]) for k, v in m.items()) + ' places ' + ('ok' if places else 'wrong'))
except Exception as e:
    print('SHOT failed %s' % e)
PY
grep -E 'MEDIA (bytes|async|audio|surface|perf|player|avplayer|avsync|encode|broken|list|createDecoder)' $AL | cut -c1-240 > $O/media.txt
grep -E 'ahl-c2-decoder.*output pool' $L | cut -c1-200 >> $O/media.txt
AVC=$(sed -n 's/.*MEDIA createDecoderByType video\/avc -> \([^ ]*\) .*/\1/p' $AL)
VP9=$(grep -oE 'MEDIA bytes c2[^ ]*vp9.decoder' $AL | head -1 | cut -d' ' -f3)
chk "mediatest is installed and started through PMS and AMS" "grep -q '^Success' $O/install.txt && grep -q '^Status: ok' $O/start-main.txt"
chk "the app's steps end (MEDIA done), no step failed" "grep -q 'MEDIA done' $AL && ! grep -q 'MEDIA [a-z]* FAILED' $AL"
chk "MediaCodec chooses ${AVC:-?} for H.264 by type; it and c2.android.avc.decoder decode 90 frames bit-exact into ByteBuffers" "[ -n '$AVC' ] && grep -q 'MEDIA bytes $AVC frames 90 ordered true sha256 $REF_AVC' $AL && grep -q 'MEDIA bytes c2.android.avc.decoder frames 90 ordered true sha256 $REF_AVC' $AL"
chk "VP9 by type (${VP9:-?}) and c2.android.vp9.decoder: 90 frames bit-exact" "[ -n '$VP9' ] && grep -q 'MEDIA bytes $VP9 frames 90 ordered true sha256 $REF_VP9' $AL && grep -q 'MEDIA bytes c2.android.vp9.decoder frames 90 ordered true sha256 $REF_VP9' $AL"
chk "callback mode: $AVC decodes 90 frames bit-exact" "grep -q 'MEDIA async $AVC frames 90 eos true sha256 $REF_AVC' $AL"
chk "AOSP's AAC decoder decodes the 520 Hz track" "grep -q 'MEDIA audio c2.android.aac.decoder rate 48000 channels 1 samples 1[45][0-9][0-9][0-9][0-9] zero-crossings/s 10[0-9][0-9]' $AL"
chk "MediaMuxer remuxes the file (frames bit-exact, AAC, rotation -90)" "grep -q 'REMUX h264,90,* aac,[0-9]*,* *sha $REF_AVC' $O/files.txt && grep -q '^ROT -90' $O/files.txt"
chk "AOSP's software encoders and MediaMuxer: H.264 (30 frames) and AAC from buffers" "grep -q 'MEDIA encode with c2.android.avc.encoder and c2.android.aac.encoder' $AL && grep -q 'ENC .*h264,30' $O/files.txt && grep -q 'ENC .*aac,[0-9]' $O/files.txt"
chk "... H.264 and HEVC from an input surface, the colours of the pictures" "grep -q 'IN sw h264,\(29\|30\),* *colors 100 010 001' $O/files.txt && grep -q 'IN hevc-sw hevc,\(29\|30\),* *colors 100 010 001' $O/files.txt"
ENCHW=$(sed -n 's/.*MEDIA encode with \(c2\.ahl\.[^ ]*\) and .*/\1/p' $AL)
if [ -n "$ENCHW" ]; then   # the machine encodes H.264 on the GPU (VA-API): AHL's encoders, by type before AOSP's
  chk "$ENCHW (by type) and MediaMuxer: H.264 (30 frames) from buffers, the moving gradient's luma" "grep -qE 'ENCHW .*h264,30,* .*luma as written' $O/files.txt"
  chk "... c2.ahl.avc.encoder and c2.ahl.hevc.encoder from an input surface, the colours of the pictures" "grep -q 'IN hw h264,\(29\|30\),* *colors 100 010 001' $O/files.txt && grep -q 'IN hevc-hw hevc,\(29\|30\),* *colors 100 010 001' $O/files.txt"
fi
chk "... without an end-of-stream flag every picture comes out" "grep -q '^NOEOS' $O/files.txt && ! grep '^NOEOS' $O/files.txt | grep -qvE ' 5 [0-9]$' && ! grep -E 'MEDIA noeos' $AL | grep -qvE 'packets 5'"
chk "48 damaged files: opened or refused, no crash" "grep -q 'MEDIA broken files 48 opened' $AL"
chk "on the SurfaceView: $AVC, c2.android.avc.decoder and the VP9 decoders render all 90 frames into its Surface" "grep -q 'MEDIA surface created' $AL && grep -q 'MEDIA surface $AVC frames 90 rendered [6-9][0-9]' $AL && grep -q 'MEDIA surface c2.android.avc.decoder frames 90 rendered [6-9][0-9]' $AL && grep -q 'MEDIA surface c2.android.vp9.decoder frames 90 rendered [6-9][0-9]' $AL && grep -q 'MEDIA surface $VP9 frames 90 rendered [6-9][0-9]' $AL"
[[ $AVC = c2.ahl.* ]] && chk "... the hardware decoder's output pool is the Surface's (no CPU copy: the helper writes into the consumer's buffer)" "grep -qE 'ahl-c2-decoder.*output pool [0-9]+: allocator [0-9]+ \((bufferqueue|igba)\)' $L"
chk "the screenshot shows the quadrants red, green, blue in their places" "grep -qE 'SHOT red=[0-9]{4,}@.* green=[0-9]{4,}@.* blue=[0-9]{4,}@.* places ok' $O/check.txt"
chk "MediaPlayer plays the file on the SurfaceView to its end" "grep -q 'MEDIA player completed true' $AL"
chk "MediaPlayer plays an http source to its end: mediaserver reads through the app's IMediaHTTPService and IMediaHTTPConnection over the RPC binder (frameworks-native-0027)" "grep -q 'MEDIA http prepared duration 3[0-9][0-9][0-9] video 640x480' $AL && grep -q 'MEDIA http completed true' $AL && grep -q 'GET /quad.mp4' $O/http.log"
chk "MediaRecorder records the app's Surface (H.264 in MP4); its maximal duration comes back to the app (IMediaRecorderClient over the RPC binder, frameworks-native-0027)" "grep -q 'MEDIA recorder max duration reached true' $AL && grep -qE 'REC h264,[1-9][0-9]' $O/files.txt"
chk "the MediaCodec + AudioTrack player shows the video by the audio clock" "grep -q 'MEDIA avplayer shown [5-9][0-9] ' $AL"
Z=$(sed -n 's/.* zone \([^ ]*\) TZ=.*/\1/p' $O/clocks.txt)
chk "the system's time zone is the desktop's (${Z:-?}), the world's clocks are the machine's (no time namespace)" "[ -n '$Z' ] && grep -q 'MEDIA avsync clocks .* zone $Z ' $AL && [ \$(wc -l < $O/clocks.txt) = 1 ]"
chk "both are heard in the private PipeWire's sink: 520 Hz, then 780 Hz" "grep -q 'OUT .*520Hz.*780Hz' $O/check.txt"
grep -oE 'MEDIA perf c2.*' $AL | awk '{ for (i = 1; i <= NF; i++) if ($i == "frames") f = $(i + 1); else if ($i == "wall") w = $(i + 1)
  printf "time   1080p60 %s on the Surface at full speed: %.2f ms per frame (%s)\n", $3, w / (f ? f : 1), $0 }' >> $O/times.txt
cat $O/media.txt $O/files.txt $O/check.txt >> $O/summary.txt
world_end
