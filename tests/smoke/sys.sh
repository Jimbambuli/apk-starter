#!/bin/bash
# System smoke test on an assembled tree (headless): io.github.jimbambuli.ahl.systest checks network (ConnectivityManager from the host
# network, DNS, HTTPS with the AOSP CA store, NsdManager discovery and registration), audio (AudioTrack tone 440 Hz, MediaPlayer ogg 660 Hz / mp3 880 Hz, SoundPool 1320 Hz (the ogg at rate 2), ToneGenerator 425 Hz, audio effects (an Equalizer measured by a Visualizer, an echo canceller on 330 Hz),
# AudioRecord from a 330 Hz test source, its recording configuration, the microphone muted, volume, focus, the communication
# device, Bluetooth SCO without a headset, vibrate settings) and background work (JobScheduler job, AlarmManager alarm).
# Audio runs against a private PipeWire (pipewire + wireplumber without device monitors + pipewire-pulse) with a null
# sink as default output (recorded and analysed: dominant frequencies) and a pipe source as default input.
# Network changes: a fake NetworkManager on a private bus (nmfake.py) switches ethernet -> wifi (metered) -> off -> on.
# usage: sys.sh TREE OUTDIR    exit 0 if the checks pass; OUTDIR/{broker.log,app.log,summary.txt,out.raw}
#   AHL_BOX: command for box.sh (default bash TREE/broker/box.sh; flatpak/fprun.sh: inside the Flatpak)
#   SYS_NM=host: the host's real NetworkManager (read only) instead of the fake, no change checks
#   SYS_SOUND=pulseaudio: a private PulseAudio instead of PipeWire (machines without PipeWire)
#   SYS_RECORD=denied: RECORD_AUDIO denied (AudioRecord must stay uninitialized)
T=$1; O=$2
export AHL_SYSTEM_BUS=${AHL_SYSTEM_BUS:-unix:path=/nonexistent/system_bus}   # never the machine's own
[ -d $O ] && weg $O > /dev/null
mkdir -p $O; O=$(readlink -f $O)
export AHL_A=$(readlink -f $T/art) AHL_S=$(readlink -f $T/system) AHL_B=$(readlink -f $T/broker)
export AHL_RUN=$O/run AHL_REG=$O/reg LANG=C.UTF-8
B=$AHL_B P=io.github.jimbambuli.ahl.systest
mkdir -p $AHL_RUN $AHL_REG/$P $AHL_REG/io.github.jimbambuli.ahl.work $O/xdg $O/cfg/wireplumber/wireplumber.conf.d $O/home; chmod 700 $O/xdg
cp $B/systest.apk $AHL_REG/$P/base.apk; cp $B/work.apk $AHL_REG/io.github.jimbambuli.ahl.work/base.apk
# the system's ringtone player of the system image, as apk-starter seeds it
mkdir -p $AHL_REG/io.github.jimbambuli.ahl.ringtoneplayer; cp $AHL_S/priv-app/AhlRingtonePlayer.apk $AHL_REG/io.github.jimbambuli.ahl.ringtoneplayer/base.apk
printf '%s\n' "$P 10130 android.permission.RECORD_AUDIO=${SYS_RECORD:-granted}" "io.github.jimbambuli.ahl.work 10131 android.permission.POST_NOTIFICATIONS=granted" \
  "io.github.jimbambuli.ahl.ringtoneplayer 10075 priv" > $AHL_REG/packages.conf
# the app records without an activity: as "cmd appops set --uid ... RECORD_AUDIO allow" (its default is only while in use)
mkdir -p ${AHL_RUN%/*}/broker/system; echo "uid 10130 android:record_audio 0" > ${AHL_RUN%/*}/broker/system/appops-modes.txt
# before the test bus: the services it activates (xdg-desktop-portal, the document portal) get its environment, not
# inner.sh's; with the caller's XDG_RUNTIME_DIR the document portal would unmount the session's and mount its own there
export HOME=$O/home XDG_RUNTIME_DIR=$O/xdg XDG_CONFIG_HOME=$O/cfg PIPEWIRE_RUNTIME_DIR=$O/xdg PULSE_RUNTIME_PATH=$O/xdg/pulse
export DBUS_SYSTEM_BUS_ADDRESS=unix:path=/nonexistent/system_bus   # never the machine's system bus (PipeWire's Avahi modules)
. $B/docguard.sh; doc_guard || exit 2
# The test bus starts only the portals the broker uses (xdg-desktop-portal, the document portal, the permission store, the
# Flatpak portal), none of the desktop's other services: a watch on org.freedesktop.Notifications would start the desktop's
# notification service there, which outlives the test. Notifications go to the test's own service (notifyd.py).
mkdir -p $O/services
for n in org.freedesktop.portal.Desktop org.freedesktop.portal.Documents org.freedesktop.impl.portal.PermissionStore org.freedesktop.portal.Flatpak; do
  for d in /usr/local/share/dbus-1/services /usr/share/dbus-1/services; do
    [ -f $d/$n.service ] && { grep -v '^SystemdService=' $d/$n.service > $O/services/$n.service; break; }; done
done
sed "s#</busconfig>#  <servicedir>$O/services</servicedir>\n</busconfig>#" $T/data/bus.conf > $O/bus.conf
cat > $O/inner.sh <<IN
unset PULSE_SERVER WAYLAND_DISPLAY DISPLAY
echo 'wireplumber.profiles = { main = { monitor.alsa = disabled, monitor.alsa-midi = disabled, monitor.bluez = disabled,
  monitor.bluez-midi = disabled, monitor.v4l2 = disabled, monitor.libcamera = disabled } }' > $O/cfg/wireplumber/wireplumber.conf.d/90-ahl.conf
if [ "$SYS_SOUND" = pulseaudio ]; then   # machines without PipeWire: a private PulseAudio with the same modules
  pulseaudio -n --daemonize=no --exit-idle-time=-1 --use-pid-file=no --disable-shm=yes --enable-memfd=no -L "module-native-protocol-unix auth-anonymous=1" > $O/pulseaudio.log 2>&1 & PW1=\$!
else pipewire > $O/pipewire.log 2>&1 & PW1=\$!; for i in \$(seq 100); do [ -S \$XDG_RUNTIME_DIR/pipewire-0 ] && break; sleep 0.1; done; wireplumber > $O/wireplumber.log 2>&1 & PW2=\$!; pipewire-pulse > $O/pipewire-pulse.log 2>&1 & PW3=\$!; fi
for i in \$(seq 100); do [ -S $O/xdg/pulse/native ] && pactl info > /dev/null 2>&1 && break; sleep 0.1; done
pactl load-module module-null-sink sink_name=out rate=48000 channels=1 > /dev/null
[ "$SYS_SOUND" = pulseaudio ] || mkfifo $O/mic.fifo   # PulseAudio's module-pipe-source makes it itself
pactl load-module module-pipe-source source_name=mic file=$O/mic.fifo format=s16le rate=48000 channels=1 > /dev/null
pactl set-default-sink out; pactl set-default-source mic
python3 -I -c "
import math, struct, sys, time
f = open('$O/mic.fifo', 'wb'); n = 0
block = b''.join(struct.pack('<h', int(8000 * math.sin(2 * math.pi * 330 * i / 48000))) for i in range(4800))
while True: f.write(block); f.flush(); time.sleep(0.1)
" & MIC=\$!
parec -d out.monitor --format=s16le --rate=48000 --channels=1 --raw > $O/out.raw & REC=\$!
export AHL_PULSE=$O/xdg/pulse/native
python3 -I $B/notifyd.py $O/notify.log > $O/notifyd.log 2>&1 &   # test notification service (desktop stand-in)
for i in \$(seq 300); do gdbus call --session --dest org.freedesktop.DBus --object-path /org/freedesktop/DBus --method org.freedesktop.DBus.NameHasOwner org.freedesktop.Notifications 2>/dev/null | grep -q true && break; sleep 0.1; done
if [ "$SYS_NM" != host ]; then
  python3 -I $B/nmfake.py $O/nm.ctl host > $O/nmfake.log 2>&1 & NM=\$!
  for i in \$(seq 50); do grep -q '^bus ' $O/nmfake.log && break; sleep 0.1; done
  export AHL_SYSTEM_BUS=\$(sed -n 's/^bus //p' $O/nmfake.log)
fi
${AHL_BOX:-bash $B/box.sh} broker 2> $O/broker.log & BP=\$!
for i in \$(seq 300); do [ -S $AHL_RUN/sock/shell.sock ] && grep -q 'broker: serving /' $O/broker.log && break; kill -0 \$BP 2>/dev/null || break; sleep 0.1; done
AL=${AHL_RUN%/*}/log/$P.log
seen() { for i in \$(seq 300); do grep -q "\$1" \$AL 2>/dev/null && return 0; sleep 0.1; done; echo "not seen in 30 s: \$1" >> $O/seen.txt; return 1; }
# a device plugged in and out while the app has an AudioDeviceCallback: a USB headset (as the server describes one)
( for i in \$(seq 600); do grep -q 'SYS audio devcb registered' \$AL 2>/dev/null && break; sleep 0.1; done
  m=\$(pactl load-module module-null-sink sink_name=plug rate=44100 channels=2 sink_properties="device.bus=usb device.form_factor=headset alsa.card=3 alsa.device=0 device.description=Plug")
  for i in \$(seq 100); do grep -q 'SYS audio devcb added' \$AL 2>/dev/null && [ \$(grep -c 'SYS audio devcb added' \$AL) -ge 2 ] && break; sleep 0.1; done
  pactl unload-module \$m ) > $O/plug.log 2>&1 &
${AHL_BOX:-bash $B/box.sh} am $P 1 headless 2> $O/am.log
for i in \$(seq 300); do grep -q 'SYS done' \$AL 2>/dev/null && grep -q 'SYS jobs job 7 finished' \$AL && break; sleep 0.1; done
# AAudio (libaaudio of the broker component, as native code of an app would dlopen it): 550 Hz callback, 770 Hz write
PULSE_SERVER=unix:$O/xdg/pulse/native $B/aaudio_test $B/libaaudio.so > $O/aaudio.txt 2>&1
# OpenSL ES (libOpenSLES of the broker component): 990 Hz through a buffer queue player
PULSE_SERVER=unix:$O/xdg/pulse/native SDL_AUDIODRIVER=pulseaudio $B/sles_test > $O/sles.txt 2>&1
# WorkManager: a OneTimeWorkRequest (network, 2 s delay) runs through JobScheduler (SystemJobService)
${AHL_BOX:-bash $B/box.sh} am io.github.jimbambuli.ahl.work 1 headless 2> $O/am-work.log
for i in \$(seq 300); do grep -q 'WORK doWork' ${AHL_RUN%/*}/log/io.github.jimbambuli.ahl.work.log 2>/dev/null && grep -qE 'WORK foreground|FATAL' ${AHL_RUN%/*}/log/io.github.jimbambuli.ahl.work.log && break; sleep 0.1; done
# network changes through the fake NetworkManager: ethernet -> ethernet and wifi (metered) beside it -> wifi -> no network -> ethernet;
# each change once the app saw the one before (the app's process has work until the network is back: step hold)
if [ "$SYS_NM" != host ]; then
  echo both > $O/nm.ctl; seen 'SYS net listen onAvailable .* wifi=true .* all=2'
  echo wifi-metered > $O/nm.ctl; seen 'SYS net listen onLost .* all=1'
  echo none > $O/nm.ctl; seen 'SYS net callback onLost'
  echo ethernet > $O/nm.ctl; seen 'SYS hold released network back'
fi
kill \$BP 2>/dev/null; wait \$BP 2>/dev/null ; sleep 1   # in a Flatpak the portal of this test bus ends the sub-sandboxes of the gone broker
kill \$REC \$MIC \${NM:-} \$PW3 \$PW2 \$PW1 2>/dev/null; wait 2>/dev/null
IN
AHL_TEST_SESSION=$O nice -n 19 ionice -c3 timeout 120 dbus-run-session --config-file=$O/bus.conf -- bash $O/inner.sh
# every process of the test session ends with the part (a service the bus started, a daemon of a step): marked by AHL_TEST_SESSION
left=$(grep -lsaxzF "AHL_TEST_SESSION=$O" /proc/[0-9]*/environ | cut -d/ -f3)
[ -n "$left" ] && { ps -o pid,etime,args -p "$(echo $left | tr ' ' ,)" > $O/leftover.txt; kill -TERM $left 2>/dev/null; sleep 2; kill -KILL $left 2>/dev/null; }
cp ${AHL_RUN%/*}/log/$P.log $O/app.log 2>/dev/null; cp ${AHL_RUN%/*}/log/io.github.jimbambuli.ahl.work.log $O/work.log 2>/dev/null
python3 -I -c "
import numpy as np, sys
a = np.fromfile('$O/out.raw', dtype='<i2').astype(float)
r = 48000; seg = []
for i in range(0, len(a) - r // 10, r // 10):        # 100 ms blocks: dominant frequency of the loud ones
    b = a[i:i + r // 10]
    if np.sqrt((b * b).mean()) < 500: continue
    f = int(round(np.argmax(np.abs(np.fft.rfft(b))) * 10))
    if not seg or seg[-1][0] != f: seg.append([f, 1])
    else: seg[-1][1] += 1
print('OUT ' + ' '.join('%dHz*%d' % (f, n) for f, n in seg if n >= 3))
" > $O/out.txt 2>&1
{ grep -E '^D broker: (net|audio|job|alarm|keystore)|UNIMPLEMENTED|Exception' $O/broker.log | grep -v Aconfig | head -40; grep -E 'SYS |FATAL|Exception|UnsatisfiedLink|Caused by' $O/app.log | grep -v Aconfig | head -80
  grep -E 'WORK |FATAL' $O/work.log | head -10; grep -h 'not seen\|SYS hold' $O/seen.txt $O/app.log 2>/dev/null; cat $O/notify.log $O/leftover.txt 2>/dev/null; cat $O/aaudio.txt; grep SLES $O/sles.txt; cat $O/out.txt; } | cut -c1-300 > $O/summary.txt
[ "$SYS_NM" = host ] || [ "$SYS_RECORD" = denied ] && exit 0   # variants: looked at by hand
grep -q 'SYS net active .* internet=true validated=true' $O/app.log \
  && grep -q 'SYS net https https://[^ ]* -> 200 ' $O/app.log \
  && grep -q 'SYS net callback onAvailable' $O/app.log \
  && grep -q 'SYS net callback onCapabilitiesChanged wifi=true ethernet=false internet=true validated=true notMetered=false' $O/app.log \
  && grep -q 'SYS net callback onLost' $O/app.log && [ "$SYS_NM" = host -o "$(grep -c 'SYS net callback onLost' $O/app.log)" = 1 ] \
  && { [ "$SYS_NM" = host ] || grep -q 'SYS net listen onAvailable .* wifi=true .* all=2' $O/app.log && grep -q 'SYS net listen onLost .* all=1' $O/app.log; } \
  && grep -q 'SYS net dnsresolver raw rcode 0 answer true [1-9]' $O/app.log \
  && grep -q 'SYS net dnsresolver query rcode 0 [1-9][0-9]* addresses' $O/app.log \
  && grep -q 'SYS nsd manager true' $O/app.log && grep -q 'SYS nsd discovery started _ahltest._tcp' $O/app.log \
  && grep -q 'SYS nsd discovery stopped _ahltest._tcp' $O/app.log && grep -q 'SYS nsd unregistered ahl-systest' $O/app.log \
  && grep -q "SYS audio devices out \\[2 sink '[^']*' addr '' ch \\[1\\] rates \\[48000\\] enc [^]]*\\]\\] in \\[15 source '[^']*' addr '' ch \\[1\\] rates \\[48000\\] enc [^]]*\\]\\]$" $O/app.log \
  && grep -q "SYS audio devices for media \\[2 sink '[^']*' addr '' ch \\[1\\]" $O/app.log \
  && grep -q "SYS audio devcb added \\[22 sink 'Plug' addr 'card=3;device=0' ch \\[2\\] rates \\[44100\\]" $O/app.log \
  && grep -q "SYS audio devcb removed \\[22 sink 'Plug'" $O/app.log && grep -q 'SYS audio devcb plug true unplug true' $O/app.log \
  && grep -q 'SYS audio track wrote 72000' $O/app.log \
  && grep -q 'SYS audio player tone660.ogg completed true' $O/app.log \
  && grep -q 'SYS audio player tone880.mp3 completed true' $O/app.log \
  && grep -q 'SYS audio record got 48000 rms [1-9][0-9]* zero-crossings 6[4-9][0-9]' $O/app.log \
  && grep -q 'SYS audio comm types \[2\] current 2 set true now 2 speaker true cleared false' $O/app.log \
  && grep -q 'SYS audio sco states \[2, 0\] done true on false' $O/app.log \
  && grep -q 'SYS audio vibrate ringer 0 should false surround ac3 false' $O/app.log \
  && grep -q 'SYS audio recording configs 1 mine 1 48000 session true' $O/app.log \
  && grep -q 'SYS audio recording configs after stop 0 callbacks \[1, 0\]' $O/app.log \
  && grep -q 'SYS audio mic muted true then false rms 0' $O/app.log \
  && grep -q 'SYS ringtone player remote true title tone660.ogg playing false async allowed' $O/app.log \
  && grep -q 'SecurityException: Async playback only available from system UID' $O/log/io.github.jimbambuli.ahl.ringtoneplayer.log \
  && grep -q 'SYS audio soundpool sample 1 loaded true status 0 stream [1-9][0-9]* unloaded-play 0' $O/app.log \
  && grep -q 'SYS audio tone started true session true' $O/app.log \
  && grep -q 'SYS audio effects 15 ns true aec true agc true visualizer created' $O/app.log \
  && grep 'SYS audio effects equalizer bands 5 level -1500 rms' $O/app.log | awk '{ exit !($12 < $10 - 600) }' \
  && grep 'SYS audio effects echo canceller rms' $O/app.log | awk '{ exit !($9 * 2 < $7) }' \
  && grep -q 'OUT .*440Hz.*660Hz.*880Hz.*1320Hz.*4[23]0Hz.*550Hz.*770Hz.*990Hz' $O/out.txt \
  && grep -q 'AAUDIO write frames 48000' $O/aaudio.txt \
  && grep -q 'SLES played buffers 10' $O/sles.txt \
  && grep -q "SYS keystore aes-gcm iv 12 ct 28 decrypted 'ahl keystore' tamper-detected true provider AndroidKeyStoreBCWorkaround" $O/app.log \
  && grep -q 'SYS keystore hmac 32' $O/app.log && grep -q 'SYS keystore ec sign [0-9]* verify true' $O/app.log \
  && grep -q "SYS keystore rsa decrypted 'z'" $O/app.log && grep -q 'SYS keystore keyinfo size 256 securityLevel 0 ' $O/app.log \
  && grep -q 'SYS keystore attestation refused true done' $O/app.log \
  && grep -q "SYS localsocket got 'ahl local' fds 1 uid ok true eof -1" $O/app.log \
  && grep -q 'SYS idle ignoring false mode false list 0 SecurityException SecurityException SecurityException SecurityException' $O/app.log \
  && grep -q 'SYS links allowed true {systest.example.org=0} io.github.jimbambuli.ahl.systest other not found' $O/app.log \
  && grep -q 'SYS jobs job 7 started' $O/app.log \
  && grep -q 'SYS jobs alarm fired count 1' $O/app.log \
  && grep -q 'SYS hold released network back' $O/app.log && grep -q '^NOTIFY [0-9]* Work|Download|' $O/notify.log \
  && grep -q 'WORK doWork run 0 network [0-9]' $O/work.log && grep -q 'WORK notify ok' $O/work.log && grep -q 'WORK foreground ok' $O/work.log
