#!/bin/bash
# Smoke test "devaudio": sound on the device-ART path (AHL draft 7.2 §7 Audio, gate Audio), started as apk-starter starts the
# broker (broker/device-world.sh, in a sandbox like the one of part sysserv), with a private PipeWire (pipewire, wireplumber
# without device monitors, pipewire-pulse; its own runtime directory, no session or system bus; never the user's) whose
# default sink is a null sink "out", named to the broker as AHL_PIPEWIRE:
#  - audioserver starts unchanged as a native service of the list before its steps, AudioService unchanged as its step audio
#    (data/system-services.txt), no stand-in "audio";
#  - the shell installs and starts the app hello through PackageManagerService and ActivityManagerService; AHL gives its uid an
#    app bus of the audio HAL (ahl.AppAudio: AOSP's dynamic audio policy, RULE_MATCH_UID, the uid through the HAL's vendor
#    extension);
#  - a process of that app (uid and broker socket of hello's sandbox) plays 440 Hz through AAudio of the NDK, which is
#    AudioTrack in the process (device/test/bin/ahl_apptone): AudioTrack -> audioserver (AudioFlinger) -> AHL's audio HAL ->
#    PipeWire, all frames out without underrun;
#  - PipeWire has the app's own node android.app.UID (application.name: the app's package) linked to the sink while it plays;
#    the recording of the sink's monitor has the tone (440 Hz) in the seconds it plays, at the product's default media index
#    (ro.config.media_vol_default: 15 of 15, AOSP's volume curve 0 dB) unchanged: the 0.2 of full scale the program writes,
#    an RMS near 4630; at index 5 (cmd audio set-volume) AOSP's curve on the app's node: -32.5 dB, an RMS near 110;
#  - audioserver killed: init's role (ahl.Hals) starts it again with the audio HALs its rc file names (onrestart restart), AudioService
#    registers the policies again and AHL tells the new HAL the apps of the buses; a process of the app plays again on its node;
#  - every process ends with the broker.
# usage: devaudio.sh TREE OUTDIR    exit 0 if all checks hold (OUTDIR/summary.txt)
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); ok=0; : > $O/summary.txt; B=$T/broker; DV=$(readlink -f $T/device)
PKG=io.github.jimbambuli.ahl.hello
rm -f $O/done
H=$(mktemp -d /tmp/ahl-devaudio.XXXXXX)   # short: its sockets' paths have at most 108 bytes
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
SB=(bwrap --unshare-pid --unshare-ipc --die-with-parent --cap-drop ALL --tmpfs / --dev /dev --tmpfs /dev/shm --proc /proc --ro-bind /usr /usr
  --symlink usr/lib /lib --symlink usr/lib64 /lib64 --symlink usr/bin /bin --symlink usr/sbin /sbin --ro-bind /etc /etc --tmpfs /tmp
  --dev-bind-try /dev/udmabuf /dev/udmabuf --dev-bind-try /dev/dri /dev/dri --ro-bind /sys /sys --bind $O $O --bind $H $H --setenv AHL_TREE /app/ahl --setenv AHL_HOME $H
  --setenv AHL_PIPEWIRE $O/xdg/pipewire-0 --setenv AHL_STARTER_APK /app/ahl/broker/ststarter.apk)   # as part sysserv, with the PipeWire
for e in $T/*; do SB+=(--ro-bind $(readlink -f $e) /app/ahl/${e##*/}); [ -L $e ] && SB+=(--ro-bind $(readlink -f $e) $(readlink -f $e)); done
setsid nice -n 19 "${SB[@]}" bash -c 'bash /app/ahl/broker/device-world.sh & w=$!
  for i in $(seq 300); do [ -S /dev/socket/logdr ] && break; sleep 0.1; done
  env -i /system/bin/logcat -b all > '$O'/logcat.txt 2>&1 &
  for i in $(seq 1800); do [ -e '$O'/done ] && break; kill -0 $w || break; sleep 0.1; done
  kill $w; wait $w' > $O/broker.log 2>&1 & BW=$!
for i in $(seq 1200); do grep -q 'broker: serving /' $O/broker.log && break; kill -0 $BW 2>/dev/null || break; sleep 0.1; done
# when audioserver's TimeCheck fires (a HAL call that does not return) or the app's tone fails: the threads of the audio HAL
# and of audioserver as they stand (OUTDIR/stacks-*.txt), before the processes end
ours() { local p=$1; while [ -n "$p" ] && [ "$p" -gt 1 ]; do [ $p = $BW ] && return 0; p=$(cut -d' ' -f4 /proc/$p/stat 2>/dev/null); done; return 1; }   # below the broker's bwrap (HALs: sessions of their own)
stacks() {
  [ -e $O/stacks-taken ] && return; echo "$1" > $O/stacks-taken
  # eu-stack (gdb cannot read the device build's libraries); its addresses resolved with the process' maps by eu-addr2line,
  # the files at their place in the tree (the sandbox's /app/ahl is TREE, /system, /apex, /vendor the device's)
  local p a f off
  for p in $(pgrep -x ahl_audio_hal) $(pgrep -x audioserver); do ours $p || continue
    cp /proc/$p/maps $O/maps-$p.txt
    { echo "== $(cat /proc/$p/comm) pid $p: $1"; for f in /proc/$p/task/*; do echo "${f##*/} $(cat $f/comm) $(cut -d' ' -f3 $f/stat) $(cat $f/wchan)"; done
      timeout 60 eu-stack -p $p 2>&1 | while read -r n a rest; do
        [[ $n == \#* ]] || { echo "$n $a $rest"; continue; }
        read -r f off < <(awk -v a=$a 'BEGIN {x = strtonum(a) - 1} {split($1, r, "-"); if (x >= strtonum("0x" r[1]) && x < strtonum("0x" r[2])) {printf "%s 0x%x\n", $6, x - strtonum("0x" r[1]) + strtonum("0x" $3); exit}}' $O/maps-$p.txt)
        local h=${f/#\/app\/ahl/$T}; h=${h/#\/system/$DV/system}; h=${h/#\/apex/$DV/apex}; h=${h/#\/vendor/$DV/vendor}; h=${h/#\/lib64//usr/lib64}
        echo "$n $a $rest  $( [ -f "$h" ] && eu-addr2line -f -C -i -e $h $off 2>/dev/null | paste -sd' ' | cut -c1-300) ($f)"
      done; } > $O/stacks-$p.txt
  done
  for p in $(pgrep -f 'ahl.D broker'); do ours $p && kill -QUIT $p; done   # the broker's service manager: ART writes its threads to the logcat
}
( for i in $(seq 1800); do [ -e $O/done ] && break; grep -aq 'TimeCheck timeout' $O/logcat.txt 2>/dev/null && { stacks "TimeCheck"; break; }; sleep 0.1; done ) & TC=$!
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
tone() { [ -n "$U" ] && [ -S $H/run/sock/$U.sock ] && timeout 60 bwrap --die-with-parent --new-session --unshare-all --cap-drop ALL \
  --ro-bind $DV/system /system --ro-bind $DV/vendor /vendor --ro-bind $DV/apex /apex --ro-bind $V/linkerconfig /linkerconfig \
  --proc /proc --dev /dev --ro-bind $V/props /dev/__properties__ --bind $H/run/sock/$U.sock /dev/socket/rpc_servicemanager \
  --bind-try $V/socket/logdw /dev/socket/logdw --dev-bind /dev/null /dev/hwbinder --tmpfs /data --ro-bind $DV/test/bin/ahl_apptone /data/local/tmp/ahl_apptone \
  --unshare-user --uid $U --gid $U --clearenv --setenv PATH /system/bin /data/local/tmp/ahl_apptone $1 440; echo "rc $?"; }   # tone SECONDS
tone 8 > $O/apptone.txt 2>&1
grep -qx 'rc 0' $O/apptone.txt || stacks "the app's tone failed"
wait $DUMP; sleep 1; kill $REC; wait $REC 2>/dev/null
# an Android volume step: index 5 of 15 for music, the app's node at AOSP's curve
sh audio set-volume 3 5 > $O/setvol.txt 2>&1
parecord -d out.monitor --file-format=wav $O/out5.wav & REC=$!
tone 4 > $O/apptone5.txt 2>&1; sleep 1; kill $REC; wait $REC 2>/dev/null
# audioserver's end and what init does then
for p in $(pgrep -x audioserver); do ours $p && kill -KILL $p; done
for i in $(seq 300); do grep -q "app audio: uid $U on bus[0-9]* again" $O/broker.log && break; sleep 0.1; done
( sleep 2; pw-cli ls Node > $O/nodes2.txt 2>&1 ) & DUMP=$!
tone 4 > $O/apptone2.txt 2>&1
wait $DUMP
for w in out out5; do python3 -I - $O/$w.wav > $O/freq${w#out}.txt <<'PY'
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
done
sed -n 's/.*system services: step \([a-z_]*\) \(ok\|FAILED\) \([0-9]*\) ms.*/\1 \2 \3/p' $O/broker.log > $O/steps.txt
chk() { if eval "$2"; then echo "ok   $1" >> $O/summary.txt; else echo "FAIL $1" >> $O/summary.txt; ok=1; fi; }
chk "audioserver starts as a native service of the list (uid audioserver)" "grep -q 'hals: started audioserver (/system/bin/audioserver) as uid 1041' $O/broker.log"
chk "AudioService runs as the list's step audio, no stand-in audio" "grep -qx 'audio ok [0-9]*' $O/steps.txt && ! grep -q 'stand-in: audio ' $O/broker.log"
chk "no step failed" "[ -s $O/steps.txt ] && ! grep -q ' FAILED ' $O/steps.txt"
chk "audioserver reaches the audio HAL (its modules)" "grep -q 'hals: started vendor.audio-hal-aidl' $O/broker.log && grep -q 'IModule/default added by uid 1041' $O/broker.log"
chk "the app is installed and started through PMS and AMS" "grep -q '^Success' $O/install.txt && grep -q 'system zygote: $PKG uid $U seq [0-9]* forked' $O/broker.log"
chk "the app's uid gets an app bus (dynamic audio policy)" "[ -n '$U' ] && grep -q 'app audio: uid $U on bus[0-9]*' $O/broker.log"
chk "a process of the app plays through AudioTrack and audioserver, no underrun" "grep -q 'apptone: open' $O/apptone.txt && grep -q 'frames written, 0 underruns' $O/apptone.txt && grep -qx 'rc 0' $O/apptone.txt"
chk "the app's own PipeWire node android.app.UID named after its package" "grep -q 'node.name = \"android.app.$U\"' $O/nodes.txt && grep -q 'application.name = \"$PKG\"' $O/nodes.txt"
chk "the app's node is linked to the sink while it plays" "grep -A1 '^android.app.$U:output_F[LR]' $O/links.txt | grep -q 'out:playback_F[LR]'"
chk "the recording has the tone: 440 Hz in at least 5 seconds" "[ \$(grep -c 'peak frequency 440$' $O/freq.txt) -ge 5 ]"
chk "at the default media volume (15 of 15) the level is unchanged, 0 dB (RMS 4200 to 5100)" "[ \$(awk '\$7 == 440 && \$4 >= 4200 && \$4 <= 5100' $O/freq.txt | wc -l) -ge 5 ]"
chk "at index 5 of 15 the app's node has AOSP's curve, -32.5 dB (RMS 80 to 150)" "[ \$(awk '\$7 == 440 && \$4 >= 80 && \$4 <= 150' $O/freq5.txt | wc -l) -ge 2 ]"
started() { [ "$(grep -c "hals: started $1 " $O/broker.log)" = 2 ]; }
chk "audioserver killed: started again, with the audio HALs its rc file names" "grep -q 'hals: audioserver exited, restarting' $O/broker.log && started audioserver && started vendor.audio-hal-aidl && started vendor.audio-effect-hal-aidl"
chk "... the new HAL learns the app of the bus" "grep -q 'app audio: uid $U on bus[0-9]* again' $O/broker.log"
chk "... a process of the app plays again, no underrun" "grep -q 'apptone: open' $O/apptone2.txt && grep -q 'frames written, 0 underruns' $O/apptone2.txt && grep -qx 'rc 0' $O/apptone2.txt"
chk "... on the app's own PipeWire node" "grep -q 'node.name = \"android.app.$U\"' $O/nodes2.txt"
touch $O/done; wait $TC; for i in $(seq 100); do kill -0 $BW 2>/dev/null || break; sleep 0.1; done
kill -KILL -- -$BW 2>/dev/null; for i in $(seq 100); do pgrep -s $BW > /dev/null || break; sleep 0.1; done   # up to 10 s: under load a killed process takes a while to end (A1-1)
chk "every process ended with the broker" "! pgrep -as $BW > $O/leftover.txt"
kill $PW3 $PW2 $PW1 2>/dev/null; wait $PW3 $PW2 $PW1 2>/dev/null
mkdir -p $O/log; cp -r $H/log/. $O/log/ 2>/dev/null; findmnt -rn -o TARGET | grep -q "^$H" || rm -rf $H
cat $O/summary.txt $O/apptone.txt $O/apptone2.txt $O/freq.txt; exit $ok
