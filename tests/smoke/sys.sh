#!/bin/bash
# Smoke test "sys": what an app does beside its window while the device world runs (AHL draft 7.3 §7, §13), on the driver
# world.sh without a desktop session, with a private PipeWire (pipewire, wireplumber without device monitors, pipewire-pulse;
# its own runtime directory, never the user's) named to the world as AHL_PIPEWIRE: a null sink "out" as default output
# (recorded, its dominant frequencies) and a pipe source "mic" with 330 Hz as default input; a fake NetworkManager on a
# private bus (nmfake.py host) gives the world a network for the jobs that need one.
# The app io.github.jimbambuli.ahl.systest (steps nsd, audio, jobs, keystore), installed through PackageManagerService and
# started through ActivityManagerService, checks with public SDK calls only:
#  - NsdManager: discovery of a service type started and stopped, a service registered and unregistered (NsdService of
#    service-connectivity, started with ConnectivityService);
#  - sound of every player through AudioService, audioserver and AHL's audio HAL: AudioTrack 440 Hz, MediaPlayer ogg 660 Hz and
#    mp3 880 Hz, SoundPool 1320 Hz (the ogg at rate 2), ToneGenerator 425 Hz; the devices (an AudioDeviceCallback), the
#    communication device, Bluetooth SCO without a headset, the vibrate settings, the volume and the audio focus;
#  - effects (AOSP's software effects of the effect HAL): an Equalizer measured by a Visualizer, an echo canceller;
#  - recording: AudioRecord from the pipe source, its recording configuration, the microphone muted;
#  - JobScheduler (a job with a network), AlarmManager (an alarm in 1.5 s), the AndroidKeyStore, local sockets, Doze;
#  - WorkManager (the app io.github.jimbambuli.ahl.work): its requests reach JobScheduler (SystemJobService starts one), a
#    OneTimeWorkRequest with a network and a delay runs (in the app's foreground WorkManager's GreedyScheduler may run it
#    first, then without a network of JobParameters), a foreground worker posts its notification to NotificationManagerService.
# Open: an echo canceller (AOSP's pre-processing of the effect HAL) leaves the far end in the recording as it is: the audio
# HAL gives no echo reference. The alarm's EXTRA_ALARM_COUNT, which AlarmManagerService fills into the alarm's mutable
# PendingIntent, is not in the intent the receiver gets (count -1); not explained yet.
# Open: a device plugged in at PipeWire (a sink with the properties of a USB headset) does not reach AudioService's
# AudioDeviceCallback: AHL's audio HAL has fixed ports, and no desktop side tells AudioService of a device's connection as
# WiredAccessoryManager or UsbAlsaManager do on a device (AudioService.setWiredDeviceConnectionState).
# Not here: network changes (part sysnet), an app's AudioTrack on its own PipeWire node and audioserver's restart (devaudio),
# a played file through the codecs (media2), AAudio of the NDK (devaudio's ahl_apptone).
# usage: sys.sh TREE OUTDIR    exit 0 if all checks hold (OUTDIR/summary.txt)
. $(dirname $(readlink -f $0))/world.sh; world_init "$1" "$2"
P=io.github.jimbambuli.ahl.systest W=io.github.jimbambuli.ahl.work
export XDG_CONFIG_HOME=$O/cfg PIPEWIRE_RUNTIME_DIR=$O/xdg PULSE_RUNTIME_PATH=$O/xdg/pulse; unset PIPEWIRE_REMOTE
mkdir -p $O/cfg/wireplumber/wireplumber.conf.d
echo 'wireplumber.profiles = { main = { monitor.alsa = disabled, monitor.alsa-midi = disabled, monitor.bluez = disabled,
  monitor.bluez-midi = disabled, monitor.v4l2 = disabled, monitor.libcamera = disabled } }' > $O/cfg/wireplumber/wireplumber.conf.d/90-ahl.conf
pipewire > $O/pipewire.log 2>&1 & PW1=$!
for i in $(seq 100); do [ -S $O/xdg/pipewire-0 ] && break; sleep 0.1; done
wireplumber > $O/wireplumber.log 2>&1 & PW2=$!; pipewire-pulse > $O/pipewire-pulse.log 2>&1 & PW3=$!
for i in $(seq 100); do [ -S $O/xdg/pulse/native ] && pactl info > /dev/null 2>&1 && break; sleep 0.1; done
pactl load-module module-null-sink sink_name=out rate=48000 channels=1 > /dev/null
rm -f $O/mic.fifo; mkfifo $O/mic.fifo
pactl load-module module-pipe-source source_name=mic file=$O/mic.fifo format=s16le rate=48000 channels=1 > /dev/null
pactl set-default-sink out; pactl set-default-source mic
python3 -I -c "
import math, struct, time
f = open('$O/mic.fifo', 'wb')
block = b''.join(struct.pack('<h', int(8000 * math.sin(2 * math.pi * 330 * i / 48000))) for i in range(4800))
while True: f.write(block); f.flush(); time.sleep(0.1)
" & MIC=$!
parec -d out.monitor --format=s16le --rate=48000 --channels=1 --raw > $O/out.raw & REC=$!
python3 -I $B/nmfake.py $O/nm.ctl host > $O/nmfake.log 2>&1 & NM=$!
for i in $(seq 50); do grep -q '^bus ' $O/nmfake.log && break; sleep 0.1; done
export DBUS_SYSTEM_BUS_ADDRESS=$(sed -n 's/^bus //p' $O/nmfake.log)
# name resolution as apk-starter's sandbox has it (/run of the host): /etc/resolv.conf often links into /run (systemd-resolved)
RB=(); rc=$(readlink -f /etc/resolv.conf) || rc=; [ "${rc#/run/}" != "$rc" ] && RB=(--ro-bind $(dirname $rc) $(dirname $rc))
world_start --setenv AHL_PIPEWIRE $O/xdg/pipewire-0 "${RB[@]}"
install_apks $B/systest.apk $B/work.apk
for p in "$P android.permission.RECORD_AUDIO" "$W android.permission.POST_NOTIFICATIONS"; do sh package grant $p; done > $O/grant.txt 2>&1   # the user's decisions
AL=$WL/$P.log
# a device plugged in and out while the app has an AudioDeviceCallback: a USB headset (as the server describes one)
( for i in $(seq 600); do grep -q 'SYS audio devcb registered' $AL 2>/dev/null && break; sleep 0.1; done
  m=$(pactl load-module module-null-sink sink_name=plug rate=44100 channels=2 sink_properties="device.bus=usb device.form_factor=headset alsa.card=3 alsa.device=0 device.description=Plug")
  sleep 3; pactl unload-module $m ) > $O/plug.log 2>&1 & PL=$!
start systest $P/.Main --es io.github.jimbambuli.ahl.steps nsd,audio,jobs,keystore
waitfor 'SYS done' 120; waitfor 'SYS jobs job 7 finished' 20; waitfor 'SYS jobs alarm fired' 10
wait $PL
start work $W/.Main
waitfor 'WORK doWork' 60; waitfor 'WORK foreground (ok|android)' 20
dumpsys notification --noredact > $O/notification.txt 2>&1
dumpsys jobscheduler > $O/jobscheduler.txt 2>&1
dumpsys alarm > $O/alarm.txt 2>&1
dumpsys activity intents > $O/intents.txt 2>&1
world_stop
kill $REC $MIC $NM $PW3 $PW2 $PW1 2>/dev/null; wait $REC $MIC $NM $PW3 $PW2 $PW1 2>/dev/null
{ applog $P; cat $L; } | grep -a ' System.err: SYS ' | sed 's/.* System\.err: //' | sort -u > $O/app.log   # the app's lines (System.err)
{ applog $W; cat $L; } | grep -a ' System.err: WORK ' | sed 's/.* System\.err: //' | sort -u > $O/work.log
python3 -I -c "
import numpy as np
a = np.fromfile('$O/out.raw', dtype='<i2').astype(float)
r = 48000; seg = []
for i in range(0, len(a) - r // 10, r // 10):        # 100 ms blocks: dominant frequency of the loud ones
    b = a[i:i + r // 10]
    if np.sqrt((b * b).mean()) < 50: continue
    f = int(round(np.argmax(np.abs(np.fft.rfft(b))) * 10))
    if not seg or seg[-1][0] != f: seg.append([f, 1])
    else: seg[-1][1] += 1
print('OUT ' + ' '.join('%dHz*%d' % (f, n) for f, n in seg if n >= 3))
" > $O/out.txt 2>&1
A=$O/app.log
chk "systest is installed through PackageManagerService and started through ActivityManagerService" "grep -q '^Success' $O/install.txt && grep -q '^Status: ok' $O/start-systest.txt"
chk "NsdManager: discovery started and stopped, a service unregistered" "grep -q 'SYS nsd manager true' $A && grep -q 'SYS nsd discovery started _ahltest._tcp' $A && grep -q 'SYS nsd discovery stopped _ahltest._tcp' $A && grep -q 'SYS nsd unregistered ahl-systest' $A"
chk "audio devices: the output and the input of the audio HAL" "grep -q 'SYS audio devices out \[.*sink.*\] in \[.*source.*\]' $A"
chk "audio: an AudioDeviceCallback gets the devices there" "grep -q 'SYS audio devcb added \[2 sink' $A && grep -q 'SYS audio devcb registered' $A"
chk "AudioTrack writes its 1.5 s" "grep -q 'SYS audio track wrote 72000' $A"
chk "MediaPlayer plays the ogg and the mp3 to their end" "grep -q 'SYS audio player tone660.ogg completed true' $A && grep -q 'SYS audio player tone880.mp3 completed true' $A"
chk "SoundPool loads and plays a sample" "grep -q 'SYS audio soundpool sample 1 loaded true status 0 stream [1-9][0-9]* unloaded-play 0' $A"
chk "ToneGenerator starts its tone" "grep -q 'SYS audio tone started true session true' $A"
chk "the sink has every player's sound: 440, 660, 880, 1320, 425 Hz" "grep -q 'OUT .*440Hz.*660Hz.*880Hz.*1320Hz.*4[23]0Hz' $O/out.txt"
chk "audio effects: AOSP's effects of the effect HAL (noise suppressor, echo canceller), a Visualizer" "grep -q 'SYS audio effects [1-9][0-9]* ns true aec true agc [a-z]* visualizer created' $A"
chk "... an Equalizer at its minimum lowers the level the Visualizer sees (by 2 dB at least)" "grep 'SYS audio effects equalizer bands 5 level -1500 rms' $A | awk '{ exit !(\$12 < \$10 - 200) }'"
chk "AudioRecord records the source's 330 Hz" "grep -q 'SYS audio record got 48000 rms [1-9][0-9]* zero-crossings 6[4-9][0-9]' $A"
chk "... its recording configuration, gone after the stop" "grep -q 'SYS audio recording configs 1 mine 1 48000 session true' $A && grep -q 'SYS audio recording configs after stop 0 callbacks \[1, 0\]' $A"
chk "... the microphone muted records silence" "grep -q 'SYS audio mic muted true then false rms 0' $A"
chk "volume of the music stream set and read" "grep -qE 'SYS audio volume music [0-9]+/[0-9]+' $A"
chk "audio focus granted" "grep -q 'SYS audio focus request 1' $A"
chk "communication device (its clearing is asynchronous in AudioDeviceBroker: not read back), Bluetooth SCO without a headset, vibrate settings" "grep -q 'SYS audio comm types \[2[0-9,]*\] current 2 set true now 2 speaker true cleared ' $A && grep -q 'SYS audio sco states \[\(.*, \)\?0\] done true on false' $A && grep -q 'SYS audio vibrate ringer 0 should false surround ac3 false' $A"
chk "JobScheduler runs the job with a network" "grep -q 'SYS jobs job 7 started network [0-9]' $A && grep -q 'SYS jobs job 7 finished' $A"
chk "AlarmManager fires the alarm" "grep -q 'SYS jobs alarm fired count' $A"
chk "AndroidKeyStore: AES-GCM, HMAC, EC, RSA, key info (the world's KeyMint: TRUSTED_ENVIRONMENT), a key with attestation answered" "grep -q \"SYS keystore aes-gcm iv 12 ct 28 decrypted 'ahl keystore' tamper-detected true\" $A && grep -q 'SYS keystore hmac 32' $A && grep -q 'SYS keystore ec sign [0-9]* verify true' $A && grep -q \"SYS keystore rsa decrypted 'z'\" $A && grep -q 'SYS keystore keyinfo size 256 securityLevel 1 ' $A && grep -qE 'SYS keystore attestation refused (true|false) done' $A"
chk "local sockets: data, a descriptor, the peer's uid" "grep -q \"SYS localsocket got 'ahl local' fds 1 uid ok true eof -1\" $A"
chk "Doze: the app is not exempt and cannot make itself so" "grep -qE 'SYS idle ignoring false mode false list (0|hidden)( (SecurityException|hidden)){4}$' $A"
chk "WorkManager: its requests reach JobScheduler (SystemJobService), the one with a network runs" "grep -q 'WORK doWork run 0 network ' $O/work.log && grep -aq 'WM-SystemJobService: onStartJob' $L"
chk "... a foreground worker's notification reaches NotificationManagerService" "grep -q 'WORK notify ok' $O/work.log && grep -q 'WORK foreground ok' $O/work.log && grep -qE 'NotificationRecord.*pkg=$W' $O/notification.txt"
world_end
