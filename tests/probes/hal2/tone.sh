#!/bin/bash
# tone.sh TREE OUTDIR TONE: (probe HAL2, not part of the product) the device world as in smoke part devhal, with a private
# PipeWire (pipewire, wireplumber without device monitors, pipewire-pulse; its own runtime directory, no session or system
# bus) whose default sink is a null sink "out"; TONE (build.sh) plays 440 Hz through the audio HAL as the shell (uid 2000),
# out.monitor is recorded. OUTDIR: tone.txt, nodes.txt (PipeWire's nodes and links while it plays), out.wav, freq.txt.
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); TONE=$(readlink -f $3)
H=$(mktemp -d /tmp/ahl-tone.XXXXXX)
mkdir -p $O/xdg $O/home $O/cfg/wireplumber/wireplumber.conf.d; chmod 700 $O/xdg
export HOME=$O/home XDG_RUNTIME_DIR=$O/xdg XDG_CONFIG_HOME=$O/cfg PIPEWIRE_RUNTIME_DIR=$O/xdg PULSE_RUNTIME_PATH=$O/xdg/pulse
export DBUS_SYSTEM_BUS_ADDRESS=unix:path=/nonexistent/system_bus DBUS_SESSION_BUS_ADDRESS=unix:path=/nonexistent/session_bus
unset PULSE_SERVER WAYLAND_DISPLAY DISPLAY AHL_RUN
echo 'wireplumber.profiles = { main = { monitor.alsa = disabled, monitor.alsa-midi = disabled, monitor.bluez = disabled,
  monitor.bluez-midi = disabled, monitor.v4l2 = disabled, monitor.libcamera = disabled } }' > $O/cfg/wireplumber/wireplumber.conf.d/90-ahl.conf
pipewire > $O/pipewire.log 2>&1 & PW1=$!
for i in $(seq 100); do [ -S $O/xdg/pipewire-0 ] && break; sleep 0.1; done
wireplumber > $O/wireplumber.log 2>&1 & PW2=$!; pipewire-pulse > $O/pipewire-pulse.log 2>&1 & PW3=$!
for i in $(seq 100); do [ -S $O/xdg/pulse/native ] && pactl info > /dev/null 2>&1 && break; sleep 0.1; done
pactl load-module module-null-sink sink_name=out rate=48000 channels=2 > /dev/null; pactl set-default-sink out
parecord -d out.monitor --file-format=wav $O/out.wav & REC=$!
SB=(bwrap --unshare-pid --unshare-ipc --die-with-parent --cap-drop ALL --tmpfs / --dev /dev --tmpfs /dev/shm --proc /proc --ro-bind /usr /usr
  --symlink usr/lib /lib --symlink usr/lib64 /lib64 --symlink usr/bin /bin --symlink usr/sbin /sbin --ro-bind /etc /etc --tmpfs /tmp
  --bind $O $O --bind $H $H --setenv AHL_TREE /app/ahl --setenv AHL_HOME $H --setenv AHL_PIPEWIRE $O/xdg/pipewire-0)
for e in $T/*; do SB+=(--ro-bind $(readlink -f $e) /app/ahl/${e##*/}); [ -L $e ] && SB+=(--ro-bind $(readlink -f $e) $(readlink -f $e)); done
setsid nice -n 19 "${SB[@]}" bash /app/ahl/broker/device-world.sh > $O/broker.log 2>&1 & BW=$!
for i in $(seq 600); do grep -q 'broker: serving /' $O/broker.log && break; kill -0 $BW 2>/dev/null || break; sleep 0.1; done
exec 9> $H/run/cmd.lock; flock -s 9   # the broker stays (ahl.DeviceLife)
( sleep 4; pw-cli ls Node > $O/nodes.txt 2>&1; pw-link -l >> $O/nodes.txt 2>&1 ) & DUMP=$!
LD_LIBRARY_PATH=$(readlink -f $T/device)/host/lib64 timeout 60 $TONE $H/run/sock/shell.sock 8 > $O/tone.txt 2>&1; echo "tone rc $?" >> $O/tone.txt
wait $DUMP; sleep 1; kill $REC; wait $REC 2>/dev/null
exec 9>&-; kill -KILL -- -$BW 2>/dev/null; kill $PW3 $PW2 $PW1 2>/dev/null; wait $PW3 $PW2 $PW1 2>/dev/null
cp -r $H/log $O/log 2>/dev/null; findmnt -rn -o TARGET | grep -q "^$H" || rm -rf $H
python3 -I - $O/out.wav > $O/freq.txt <<'PY'
import sys, wave, struct, math, cmath
w = wave.open(sys.argv[1]); r = w.getframerate(); ch = w.getnchannels(); d = w.readframes(w.getnframes())
s = struct.unpack('<%dh' % (len(d) // 2), d)[0::ch]
sec = [s[i:i + r] for i in range(0, len(s) - r + 1, r)]
print('wav', r, 'Hz', ch, 'ch', len(s), 'frames')
for k, c in enumerate(sec):   # RMS and the strongest of 200..2000 Hz (DFT in 20 Hz steps over the second)
    rms = math.sqrt(sum(x * x for x in c) / len(c))
    best = max(range(200, 2001, 20), key=lambda f: abs(sum(c[j] * cmath.exp(-2j * math.pi * f * j / r) for j in range(0, r, 8))))
    print('second', k, 'rms', int(rms), 'peak frequency', best if rms > 100 else '-')
PY
cat $O/tone.txt $O/freq.txt
