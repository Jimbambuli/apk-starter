#!/bin/bash
# Smoke test "media2": media on the device-ART path (AHL draft 7.2 §7 Codecs), AOSP's media stack unchanged: started as
# apk-starter starts the broker (broker/device-world.sh, as part devaudio), with a private PipeWire whose default sink is a
# null sink "out" (its own runtime directory, no session or system bus; never the user's):
#  - mediaextractor (media.extractor), mediaserver (media.player: the codec list) and media.swcodec (AOSP's software codecs
#    of the APEX com.android.media.swcodec as the Codec2 store IComponentStore/software, declared by mediaserver's framework
#    manifest fragment) start unchanged as native services of the list (data/system-services.txt);
#  - a process of the app hello (uid and broker socket of its sandbox, as in devaudio) plays a small file (H.264 with
#    B-frames, 320x240, 3 s; AAC 440 Hz) with the NDK's media API (device/test/bin/ahl_mediaplay): AMediaExtractor reads it
#    in mediaextractor, AMediaCodec decodes in the app's process through CCodec against media.swcodec (c2.android.avc.decoder,
#    c2.android.aac.decoder), AAudio plays the sound through audioserver;
#  - all 90 video frames decoded, bit-exact against the host's ffmpeg (SHA-256 of the I420 frames), the frames' count and
#    decoding time in the summary; MediaCodec chooses by type AHL's hardware decoder c2.ahl.avc.decoder (aosp/vendor/ahl/hal/
#    codec2: AOSP's AIDL ComponentStore in a vendor process, VA-API in its glibc helper) where the machine's VA-API driver
#    decodes H.264, else AOSP's c2.android.avc.decoder; for each of H.264, HEVC, VP9 and AV1 the driver decodes a 1080p
#    stream by c2.ahl.TYPE.decoder (by type) and by AOSP's software decoder (by name), both bit-exact, the time per frame
#    of each in the summary;
#  - the sound: AOSP's AAC decoder (in media.swcodec, its output blocks from the bufferpool media.swcodec makes for the app)
#    decodes the whole track; its PCM is the same as ffmpeg's with the same decoder library (libfdk_aac) up to the last
#    AAC frame; the app's AAudio stream reaches the private PipeWire on the app's own node
#    (android.app.UID, as part devaudio) and the recording of the sink has 440 Hz at a level above silence;
#  - every process ends with the broker; the same file plays a second time in the world, and again after a restart of the
#    world on its data (as the next start of apk-starter), each time by the same decoder, bit-exact.
# usage: media2.sh TREE OUTDIR    exit 0 if all checks hold (OUTDIR/summary.txt)
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); ok=0; : > $O/summary.txt; B=$T/broker; DV=$(readlink -f $T/device)
PKG=io.github.jimbambuli.ahl.hello
rm -f $O/done
H=$(mktemp -d /tmp/ahl-media2.XXXXXX)   # short: its sockets' paths have at most 108 bytes
mkdir -p $O/xdg $O/home $O/cfg/wireplumber/wireplumber.conf.d; chmod 700 $O/xdg
export HOME=$O/home XDG_RUNTIME_DIR=$O/xdg XDG_CONFIG_HOME=$O/cfg PIPEWIRE_RUNTIME_DIR=$O/xdg PULSE_RUNTIME_PATH=$O/xdg/pulse
export DBUS_SYSTEM_BUS_ADDRESS=unix:path=/nonexistent/system_bus DBUS_SESSION_BUS_ADDRESS=unix:path=/nonexistent/session_bus
unset PULSE_SERVER WAYLAND_DISPLAY DISPLAY AHL_RUN PIPEWIRE_REMOTE
echo 'wireplumber.profiles = { main = { monitor.alsa = disabled, monitor.alsa-midi = disabled, monitor.bluez = disabled,
  monitor.bluez-midi = disabled, monitor.v4l2 = disabled, monitor.libcamera = disabled } }' > $O/cfg/wireplumber/wireplumber.conf.d/90-ahl.conf
pipewire > $O/pipewire.log 2>&1 & PW1=$!
for i in $(seq 100); do [ -S $O/xdg/pipewire-0 ] && break; sleep 0.1; done
wireplumber > $O/wireplumber.log 2>&1 & PW2=$!; pipewire-pulse > $O/pipewire-pulse.log 2>&1 & PW3=$!
for i in $(seq 100); do [ -S $O/xdg/pulse/native ] && pactl info > /dev/null 2>&1 && break; sleep 0.1; done
pactl load-module module-null-sink sink_name=out rate=48000 channels=2 > /dev/null; pactl set-default-sink out
# the test file: H.264 (high profile, B-frames) and AAC (stereo, 44.1 kHz, 440 Hz), 3 s; the reference frames from ffmpeg
F="ffmpeg -hide_banner -loglevel error -y"
$F -f lavfi -i "testsrc=s=320x240:r=30:d=3" -f lavfi -i "sine=f=440:r=44100:d=3" -c:v libx264 -profile:v high -bf 2 -pix_fmt yuv420p \
  -c:a aac -ac 2 -b:a 128k -shortest $O/a.mp4
REF=$(ffmpeg -hide_banner -loglevel error -i $O/a.mp4 -map 0:v:0 -fps_mode passthrough -f rawvideo -pix_fmt yuv420p - | sha256sum | cut -c1-64)
SB=(bwrap --unshare-pid --unshare-ipc --die-with-parent --cap-drop ALL --tmpfs / --dev /dev --tmpfs /dev/shm --proc /proc --ro-bind /usr /usr
  --symlink usr/lib /lib --symlink usr/lib64 /lib64 --symlink usr/bin /bin --symlink usr/sbin /sbin --ro-bind /etc /etc --tmpfs /tmp
  --dev-bind-try /dev/udmabuf /dev/udmabuf --dev-bind-try /dev/dri /dev/dri --ro-bind /sys /sys --bind $O $O --bind $H $H --setenv AHL_TREE /app/ahl --setenv AHL_HOME $H
  --setenv AHL_PIPEWIRE $O/xdg/pipewire-0 --setenv AHL_STARTER_APK /app/ahl/broker/ststarter.apk)   # as part sysserv, with the PipeWire
for e in $T/*; do SB+=(--ro-bind $(readlink -f $e) /app/ahl/${e##*/}); [ -L $e ] && SB+=(--ro-bind $(readlink -f $e) $(readlink -f $e)); done
world() {   # world N: the world on the data of $H (N: its logs' suffix, "" the first), returns when the broker serves
  setsid nice -n 19 "${SB[@]}" bash -c 'bash /app/ahl/broker/device-world.sh & w=$!
    for i in $(seq 300); do [ -S /dev/socket/logdr ] && break; sleep 0.1; done
    env -i /system/bin/logcat -b all > '$O'/logcat'$1'.txt 2>&1 &
    for i in $(seq 1800); do [ -e '$O'/done ] && break; kill -0 $w || break; sleep 0.1; done
    kill $w; wait $w' > $O/broker$1.log 2>&1 & BW=$!
  for i in $(seq 1200); do grep -q 'broker: serving /' $O/broker$1.log && break; kill -0 $BW 2>/dev/null || break; sleep 0.1; done
}
world_end() {   # the world ends (as apk-starter's): up to 10 s, under load a killed process takes a while to end (A1-1)
  touch $O/done; for i in $(seq 100); do kill -0 $BW 2>/dev/null || break; sleep 0.1; done
  kill -KILL -- -$BW 2>/dev/null; for i in $(seq 100); do pgrep -s $BW > /dev/null || break; sleep 0.1; done; rm -f $O/done
}
world
export AHL_B=$B; . $B/layout.sh; ahl_layout $H
sh() { timeout 120 bash $B/box.sh am cmd cmd "$@"; }   # the shell's cmd SERVICE ARGS (Shell: cmd)
sh package install -S $(stat -c %s $B/hello.apk) < $B/hello.apk > $O/install.txt 2>&1
sh activity start-activity -W -n $PKG/.Main > $O/start.txt 2>&1
U=$(sed -n "s/.*system zygote: $PKG uid \([0-9]*\) seq .*/\1/p" $O/broker.log | head -1)
for i in $(seq 300); do grep -q "app audio: uid $U on bus" $O/broker.log && break; sleep 0.1; done
# a process of the app: its uid, its sandbox's broker socket, the world's /system, /vendor, /apex, linker configuration,
# property area and log (as box.sh gives a native process of the world), the test program at /data/local/tmp
V=$H/run/device
parecord -d out.monitor --file-format=wav $O/out.wav & REC=$!
( sleep 3; pw-cli ls Node > $O/nodes.txt 2>&1; pw-link -l > $O/links.txt 2>&1 ) & DUMP=$!
play() {   # play FILE NAME [VIDEO_CODEC|- [p010]]: ahl_mediaplay in a process of the app, its files to $O/NAME, its output to $O/NAME.txt
  mkdir -p $O/$2; chmod 777 $O/$2
  [ -n "$U" ] && [ -S $H/run/sock/$U.sock ] && timeout 90 bwrap --die-with-parent --new-session --unshare-all --cap-drop ALL \
    --ro-bind $DV/system /system --ro-bind $DV/vendor /vendor --ro-bind $DV/apex /apex --ro-bind $V/linkerconfig /linkerconfig \
    --proc /proc --dev /dev --ro-bind $V/props /dev/__properties__ --bind $H/run/sock/$U.sock /dev/socket/rpc_servicemanager \
    --bind-try $V/socket/logdw /dev/socket/logdw --dev-bind /dev/null /dev/hwbinder --dev-bind-try /dev/udmabuf /dev/udmabuf --tmpfs /data \
    --ro-bind $DV/test/bin/ahl_mediaplay /data/local/tmp/ahl_mediaplay --ro-bind $1 /data/local/tmp/in.mp4 --bind $O/$2 /data/local/tmp/out \
    --unshare-user --uid $U --gid $U --clearenv --setenv PATH /system/bin /data/local/tmp/ahl_mediaplay /data/local/tmp/in.mp4 /data/local/tmp/out $3 $4 > $O/$2.txt 2>&1
  echo "rc $?" >> $O/$2.txt
}
play $O/a.mp4 play; cp $O/play.txt $O/mediaplay.txt
play $O/a.mp4 again   # a second time in the same world
wait $DUMP; sleep 1; kill $REC; wait $REC 2>/dev/null
# the hardware decoders (AHL's Codec2 HAL on VA-API, AHL draft 7.3 §7): the HAL logs what its helper decodes; where the
# machine's VA-API driver decodes H.264, MediaCodec chooses c2.ahl.avc.decoder by type for the file above. For each type the
# driver decodes (H.264, HEVC, VP9, AV1) a 1080p stream (2 s) by c2.ahl.TYPE.decoder (chosen by type) and by AOSP's
# software decoder (by name), both bit-exact against ffmpeg, with the time per frame of each
VA=$(sed -n 's/.*VA-API helper: mask 0x\([0-9a-f]*\).*/\1/p' $O/logcat.txt | tail -1)
HW=0; [ -n "$VA" ] && [ $(( 0x$VA & 1 )) = 1 ] && HW=1
chk() { if eval "$2"; then echo "ok   $1" >> $O/summary.txt; else echo "FAIL $1" >> $O/summary.txt; ok=1; fi; }
hwtype() {   # hwtype BIT TYPE MIME FILE SOFTWARE_DECODER FFMPEG_ENCODER_ARGS...
  local bit=$1 t=$2 mime=$3 f=$O/$4 sw=$5; shift 5
  if [ -z "$VA" ] || [ $(( 0x$VA >> bit & 1 )) = 0 ]; then echo "1080p $t: not decoded by the machine's VA-API driver" >> $O/hwtypes.txt; return; fi
  $F -f lavfi -i "testsrc2=s=1920x1080:r=30:d=2" "$@" -pix_fmt yuv420p $f
  local ref=$(ffmpeg -hide_banner -loglevel error -i $f -map 0:v:0 -fps_mode passthrough -f rawvideo -pix_fmt yuv420p - | sha256sum | cut -c1-64)
  play $f hw-$t; play $f sw-$t $sw
  local ghw=$(sha256sum < $O/hw-$t/video.i420 2>/dev/null | cut -c1-64) gsw=$(sha256sum < $O/sw-$t/video.i420 2>/dev/null | cut -c1-64)
  rm -f $O/hw-$t/video.i420 $O/sw-$t/video.i420   # 187 MB each
  chk "1080p $t: MediaCodec chooses c2.ahl.$t.decoder (VA-API) by type, all 60 frames bit-exact against ffmpeg" "grep -q 'mediaplay: c2.ahl.$t.decoder $mime: 60 frames in' $O/hw-$t.txt && [ -n '$ref' ] && [ '$ghw' = '$ref' ]"
  chk "1080p $t: $sw (software) decodes all 60 frames, bit-exact against ffmpeg" "grep -q 'mediaplay: $sw $mime: 60 frames in' $O/sw-$t.txt && [ '$gsw' = '$ref' ]"
  for c in hw-$t sw-$t; do sed -n 's/.*mediaplay: \(c2[^ ]*\) video\/[^:]*: \([0-9]*\) frames in \([0-9]*\) ms.*/1080p \1: \2 frames in \3 ms/p' $O/$c.txt \
    | awk '{ printf "%s, %.2f ms per frame\n", $0, $6 / ($3 ? $3 : 1) }' >> $O/hwtypes.txt; done
}
hwtype 0 avc video/avc b-avc.mp4 c2.android.avc.decoder -c:v libx264 -profile:v high -bf 3
hwtype 1 hevc video/hevc b-hevc.mp4 c2.android.hevc.decoder -c:v libx265 -preset ultrafast -x265-params bframes=3:log-level=error -tag:v hvc1
hwtype 2 vp9 video/x-vnd.on2.vp9 b-vp9.webm c2.android.vp9.decoder -c:v libvpx-vp9 -deadline realtime -cpu-used 8 -b:v 4M
hwtype 3 av1 video/av01 b-av1.mp4 c2.android.av1.decoder -c:v libsvtav1 -preset 10
# 10 bit (HEVC Main10, VP9 profile 2, AV1 profile 0 with 10 bit) where the driver decodes it: asked for P010
# (COLOR_FormatYUVP010) the hardware decoder gives the 10-bit samples bit-exact against ffmpeg (yuv420p10le), as AOSP's
# software decoder by name does (it has no HEVC Main10); asked for nothing (YUV420Flexible) it gives 8 bit, by the
# video processor rounded (at most 1 off the 10-bit sample / 4, probe MED4 p2): all 60 frames
hwtype10() {   # hwtype10 BIT TYPE MIME FILE SOFTWARE_DECODER|- FFMPEG_ENCODER_ARGS...
  local bit=$(( $1 + 4 )) t=$2 mime=$3 f=$O/$4 sw=$5; shift 5
  if [ -z "$VA" ] || [ $(( 0x$VA >> bit & 1 )) = 0 ]; then echo "1080p $t: not decoded by the machine's VA-API driver" >> $O/hwtypes.txt; return; fi
  $F -f lavfi -i "testsrc2=s=1920x1080:r=30:d=2" "$@" -pix_fmt yuv420p10le $f
  local ref=$(ffmpeg -hide_banner -loglevel error -i $f -map 0:v:0 -fps_mode passthrough -f rawvideo -pix_fmt yuv420p10le - | sha256sum | cut -c1-64)
  play $f hw-$t - p010; play $f hw8-$t
  local ghw=$(sha256sum < $O/hw-$t/video.i420 2>/dev/null | cut -c1-64) gsw=
  if [ $sw != - ]; then play $f sw-$t $sw p010; gsw=$(sha256sum < $O/sw-$t/video.i420 2>/dev/null | cut -c1-64); fi
  rm -f $O/hw-$t/video.i420 $O/hw8-$t/video.i420 $O/sw-$t/video.i420
  chk "1080p $t: c2.ahl.${t%10}.decoder (VA-API) by type gives all 60 frames as P010, bit-exact against ffmpeg" "grep -q 'mediaplay: c2.ahl.${t%10}.decoder $mime: 60 frames in' $O/hw-$t.txt && grep -q 'color-format: int32(54)' $O/hw-$t.txt && [ -n '$ref' ] && [ '$ghw' = '$ref' ]"
  chk "1080p $t: c2.ahl.${t%10}.decoder without a color format gives all 60 frames with 8 bit" "grep -q 'mediaplay: c2.ahl.${t%10}.decoder $mime: 60 frames in' $O/hw8-$t.txt"
  [ $sw != - ] && chk "1080p $t: $sw (software) gives all 60 frames as P010, bit-exact against ffmpeg" "grep -q 'mediaplay: $sw $mime: 60 frames in' $O/sw-$t.txt && [ '$gsw' = '$ref' ]"
  for c in hw-$t sw-$t; do [ -f $O/$c.txt ] && sed -n 's/.*mediaplay: \(c2[^ ]*\) video\/[^:]*: \([0-9]*\) frames in \([0-9]*\) ms.*/1080p 10 bit \1: \2 frames in \3 ms/p' $O/$c.txt \
    | awk '{ printf "%s, %.2f ms per frame\n", $0, $8 / ($5 ? $5 : 1) }' >> $O/hwtypes.txt; done
}
hwtype10 1 hevc10 video/hevc b-hevc10.mp4 - -c:v libx265 -preset ultrafast -x265-params bframes=3:log-level=error -tag:v hvc1
hwtype10 2 vp910 video/x-vnd.on2.vp9 b-vp910.webm c2.android.vp9.decoder -c:v libvpx-vp9 -deadline realtime -cpu-used 8 -b:v 4M
hwtype10 3 av110 video/av01 b-av110.mp4 c2.android.av1.decoder -c:v libsvtav1 -preset 10
python3 -I - $O/out.wav > $O/freq.txt <<'PY'
import sys, wave, struct, math, cmath
w = wave.open(sys.argv[1]); r = w.getframerate(); ch = w.getnchannels(); d = w.readframes(w.getnframes())
s = struct.unpack('<%dh' % (len(d) // 2), d)[0::ch]
sec = [s[i:i + r] for i in range(0, len(s) - r + 1, r)]
print('wav', r, 'Hz', ch, 'ch', len(s), 'frames')
for k, c in enumerate(sec):   # RMS and the strongest of 200..2000 Hz (DFT in 20 Hz steps over the second)
    rms = math.sqrt(sum(x * x for x in c) / len(c))
    best = max(range(200, 2001, 20), key=lambda f: abs(sum(c[j] * cmath.exp(-2j * math.pi * f * j / r) for j in range(0, r, 8))))
    print('second', k, 'rms', int(rms), 'peak frequency', best if rms > 20 else '-')
PY
# the decoder's PCM against ffmpeg's with the same decoder library (libfdk_aac): both start after the encoder delay; they are
# compared up to the track's last AAC frame (1024 PCM frames), whose end each decoder makes in its own way
ffmpeg -hide_banner -loglevel error -c:a libfdk_aac -i $O/a.mp4 -map 0:a:0 -f s16le $O/ref.s16
python3 -I - $O/play/audio.s16 $O/ref.s16 > $O/pcm.txt <<'PY'
import sys, hashlib
try:
    got = open(sys.argv[1], 'rb').read()
except OSError:
    print('pcm none'); sys.exit()
ref = open(sys.argv[2], 'rb').read(); n = max(len(ref) - 1024 * 4, 0)   # 2 channels of 16 bit
same = next((i for i in range(0, n, 4) if got[i:i + 4] != ref[i:i + 4]), n) // 4
h = lambda b: hashlib.sha256(b).hexdigest()[:16]
print('pcm %s: the first %d of %d frames equal (SHA-256 %s / %s); decoder %d frames, ffmpeg %d'
      % ('same' if same == n // 4 and n > 0 else 'differs', same, n // 4, h(got[:n]), h(ref[:n]), len(got) // 4, len(ref) // 4))
PY
sed -n 's/.*system services: step \([a-z_]*\) \(ok\|FAILED\) \([0-9]*\) ms.*/\1 \2 \3/p' $O/broker.log > $O/steps.txt
GOT=$(sha256sum < $O/play/video.i420 2>/dev/null | cut -c1-64)
chk "mediaextractor, mediaserver and media.swcodec start as native services of the list" "grep -q 'hals: started mediaextractor (/system/bin/mediaextractor) as uid 1040' $O/broker.log && grep -q 'hals: started media (/system/bin/mediaserver) as uid 1013' $O/broker.log && grep -q 'hals: started media.swcodec (/apex/com.android.media.swcodec/bin/mediaswcodec) as uid 1046' $O/broker.log"
chk "media.swcodec registers AOSP's software codecs as the AIDL Codec2 store" "grep -q 'Software Codec2 service created and registered' $O/logcat.txt"
chk "no step failed" "[ -s $O/steps.txt ] && ! grep -q ' FAILED ' $O/steps.txt"
chk "the app is installed and started through PMS and AMS" "grep -q '^Success' $O/install.txt && grep -q 'system zygote: $PKG uid $U seq [0-9]* forked' $O/broker.log"
chk "the app's MediaExtractor finds both tracks (in mediaextractor)" "grep -q 'track 0 .*video/avc' $O/mediaplay.txt && grep -q 'track 1 .*audio/mp4a-latm' $O/mediaplay.txt"
chk "the Codec2 HAL of AHL is started through its VA-API helper and reports what it decodes" "[ -n '$VA' ] && grep -q 'hals: started vendor.media.c2-ahl (/vendor/bin/hw/ahl_codec2_hal)' $O/broker.log"
DEC=c2.android.avc.decoder; [ $HW = 1 ] && DEC=c2.ahl.avc.decoder
chk "MediaCodec chooses $DEC for H.264 by type and decodes all 90 frames in the app's process" "grep -q 'mediaplay: $DEC video/avc: 90 frames in' $O/mediaplay.txt"
chk "the frames are bit-exact (SHA-256 of the I420 frames as ffmpeg decodes them)" "[ -n '$REF' ] && [ '$GOT' = '$REF' ]"
cat $O/hwtypes.txt >> $O/summary.txt 2>/dev/null
chk "AOSP's software AAC decoder decodes the whole track in the app's process" "grep -q 'mediaplay: c2.android.aac.decoder audio/mp4a-latm: [0-9]* audio frames in [0-9]* ms (first after [0-9]* ms)$' $O/mediaplay.txt"
chk "the PCM is the same as ffmpeg's with libfdk_aac (up to the last AAC frame)" "grep -q '^pcm same' $O/pcm.txt"
chk "the app plays it through AAudio without underruns" "grep -q 'mediaplay: [0-9]* frames played, 0 underruns' $O/mediaplay.txt"
chk "the app's stream is on its own PipeWire node" "grep -q 'android.app.$U' $O/nodes.txt"
chk "the sink's recording has 440 Hz above silence in at least two seconds" "[ \$(grep -c 'peak frequency 440$' $O/freq.txt) -ge 2 ]"
cat $O/pcm.txt >> $O/summary.txt; grep -h 'frames played' $O/mediaplay.txt >> $O/summary.txt; grep '^second' $O/freq.txt >> $O/summary.txt
echo "reference $REF decoded ${GOT:-none}" >> $O/summary.txt
grep 'mediaplay: c2' $O/mediaplay.txt >> $O/summary.txt
world_end
chk "every process ended with the broker" "! pgrep -s $BW > /dev/null"
# the world again on the same data, as the next start of apk-starter: the app plays the file as before
world 2
sh activity start-activity -W -n $PKG/.Main > $O/start2.txt 2>&1
for i in $(seq 300); do [ -S $H/run/sock/$U.sock ] && grep -q "app audio: uid $U on bus" $O/broker2.log && break; sleep 0.1; done
play $O/a.mp4 restart
world_end
sha() { sha256sum < $O/$1/video.i420 2>/dev/null | cut -c1-64; }
chk "a second play in the same world: $DEC again, all 90 frames bit-exact" "grep -q 'mediaplay: $DEC video/avc: 90 frames in' $O/again.txt && [ \"\$(sha again)\" = '$REF' ]"
chk "after a restart of the world on its data: $DEC again, all 90 frames bit-exact, the Codec2 HAL up" \
  "grep -q 'mediaplay: $DEC video/avc: 90 frames in' $O/restart.txt && [ \"\$(sha restart)\" = '$REF' ] && ! grep -q 'hals: vendor.media.c2-ahl exited' $O/broker2.log"
grep -h 'mediaplay: c2' $O/again.txt $O/restart.txt | sed 's/^/again or after the restart: /' >> $O/summary.txt
kill $PW3 $PW2 $PW1 2>/dev/null; wait $PW3 $PW2 $PW1 2>/dev/null
mkdir -p $O/log; cp -r $H/log/. $O/log/ 2>/dev/null; findmnt -rn -o TARGET | grep -q "^$H" || rm -rf $H
cat $O/summary.txt $O/mediaplay.txt $O/freq.txt; exit $ok
