#!/bin/bash
# Smoke test "e2e": one run from the world's start to its end as a user meets an app (AHL draft 7.2 §8, §9, Audio, C1), in a
# test session of its own: kwin_wayland --virtual and the test bus (data/bus.conf) with a private runtime directory, a private
# PipeWire whose default sink is a null sink "out" (named to the broker as AHL_PIPEWIRE), a fake NetworkManager on a private
# system bus (nmfake.py: the machine's resolver as DNS, never the machine's NetworkManager). Never the desktop's own session.
#  - the app io.github.jimbambuli.ahl.systest, installed through PackageManagerService and started through
#    ActivityManagerService, is a window of the desktop (an xdg_toplevel of the Wayland bridge, named as the app);
#  - a click and a key of the desktop's seat arrive in the app's activity;
#  - the app fetches https://example.org/ with 200 (ConnectivityService, NetworkManager's network as its agent, DnsResolver);
#  - the app plays 440 Hz through AudioTrack: its own PipeWire node android.app.UID (named after the package) linked to the
#    sink, the recording of the sink's monitor has the tone;
#  - closed on the desktop: the task goes; then the world ends and every process of the run with it (world, KWin, PipeWire,
#    fake NetworkManager), nothing of it is left (its temporary directory, mounts).
# env AHL_TEST_COMPOSITOR=kwin (default) | mutter: the test session's compositor; Mutter's seat gets its keyboard from a
#   remote desktop session (mutterseat.py); the click and closing the window are KWin's part (its scripting).
# usage: e2e.sh TREE OUTDIR    exit 0 if all checks hold (OUTDIR/summary.txt)
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); B=$T/broker; P=io.github.jimbambuli.ahl.systest
C=${AHL_TEST_COMPOSITOR:-kwin}; case $C in kwin|mutter) ;; *) echo "e2e.sh: AHL_TEST_COMPOSITOR kwin or mutter" >&2; exit 2;; esac
if [ -z "$AHL_E2E_SESSION" ]; then   # the test session's bus (no service activation: nothing outlives it)
  rm -rf $O/xdg $O/home $O/cfg; mkdir -p $O/xdg $O/home $O/cfg/wireplumber/wireplumber.conf.d; chmod 700 $O/xdg
  export HOME=$O/home XDG_RUNTIME_DIR=$O/xdg XDG_CONFIG_HOME=$O/cfg XDG_DATA_HOME=$O/home/.local/share XDG_CACHE_HOME=$O/home/.cache
  export PIPEWIRE_RUNTIME_DIR=$O/xdg PULSE_RUNTIME_PATH=$O/xdg/pulse LANG=C.UTF-8 QT_QPA_PLATFORM=wayland AHL_E2E_SESSION=1
  export DBUS_SYSTEM_BUS_ADDRESS=unix:path=/nonexistent/system_bus
  unset PULSE_SERVER WAYLAND_DISPLAY DISPLAY AHL_RUN PIPEWIRE_REMOTE
  exec dbus-run-session --config-file=$T/data/bus.conf -- bash $0 "$@"
fi
[ "$XDG_RUNTIME_DIR" = $O/xdg ] || exit 2   # never the desktop's own session
ok=0; : > $O/summary.txt; rm -f $O/done $O/shot-*.png
H=$(mktemp -d /tmp/ahl-e2e.XXXXXX)   # short: its sockets' paths have at most 108 bytes
if [ $C = kwin ]; then
  QT_LOGGING_RULES="kwin_core.debug=true" KWIN_SCREENSHOT_NO_PERMISSION_CHECKS=1 kwin_wayland --virtual --no-lockscreen --socket ahle2e --width 1600 --height 1400 > $O/kwin.log 2>&1 & KP=$!
else
  MUTTER_DEBUG=focus,startup mutter --headless --wayland --no-x11 --wayland-display ahle2e --virtual-monitor 1600x1400 > $O/kwin.log 2>&1 & KP=$!
fi
echo 'wireplumber.profiles = { main = { monitor.alsa = disabled, monitor.alsa-midi = disabled, monitor.bluez = disabled,
  monitor.bluez-midi = disabled, monitor.v4l2 = disabled, monitor.libcamera = disabled } }' > $O/cfg/wireplumber/wireplumber.conf.d/90-ahl.conf
pipewire > $O/pipewire.log 2>&1 & PW1=$!
for i in $(seq 100); do [ -S $O/xdg/pipewire-0 ] && break; sleep 0.1; done
wireplumber > $O/wireplumber.log 2>&1 & PW2=$!; pipewire-pulse > $O/pipewire-pulse.log 2>&1 & PW3=$!
for i in $(seq 100); do [ -S $O/xdg/pulse/native ] && pactl info > /dev/null 2>&1 && break; sleep 0.1; done
pactl load-module module-null-sink sink_name=out rate=48000 channels=2 > /dev/null; pactl set-default-sink out
python3 -I $B/nmfake.py $H/nm.ctl host > $O/nmfake.log 2>&1 & NM=$!
for i in $(seq 50); do grep -q '^bus ' $O/nmfake.log && break; sleep 0.1; done
export DBUS_SYSTEM_BUS_ADDRESS=$(sed -n 's/^bus //p' $O/nmfake.log)
for i in $(seq 50); do [ -S $XDG_RUNTIME_DIR/ahle2e ] && break; sleep 0.2; done
export WAYLAND_DISPLAY=ahle2e
SB=(bwrap --unshare-pid --unshare-ipc --die-with-parent --cap-drop ALL --tmpfs / --dev /dev --tmpfs /dev/shm --proc /proc --ro-bind /usr /usr
  --symlink usr/lib /lib --symlink usr/lib64 /lib64 --symlink usr/bin /bin --symlink usr/sbin /sbin --ro-bind /etc /etc --tmpfs /tmp
  --dev-bind-try /dev/udmabuf /dev/udmabuf --dev-bind-try /dev/dri /dev/dri --ro-bind /sys /sys --bind $O $O --bind $H $H --setenv AHL_TREE /app/ahl --setenv AHL_HOME $H
  --setenv AHL_PIPEWIRE $O/xdg/pipewire-0 --setenv AHL_STARTER_APK /app/ahl/broker/ststarter.apk)   # as parts window, devaudio, sysnet
rc=$(readlink -f /etc/resolv.conf) || rc=; [ "${rc#/run/}" != "$rc" ] && SB+=(--ro-bind $(dirname $rc) $(dirname $rc))   # as sysnet
for e in $T/*; do SB+=(--ro-bind $(readlink -f $e) /app/ahl/${e##*/}); [ -L $e ] && SB+=(--ro-bind $(readlink -f $e) $(readlink -f $e)); done
setsid nice -n 19 "${SB[@]}" bash -c 'bash /app/ahl/broker/device-world.sh & w=$!
  for i in $(seq 300); do [ -S /dev/socket/logdr ] && break; sleep 0.1; done
  env -i /system/bin/logcat -b all > '$O'/logcat.txt 2>&1 &
  for i in $(seq 1800); do [ -e '$O'/done ] && break; kill -0 $w || break; sleep 0.1; done
  kill $w; wait $w' > $O/broker.log 2>&1 & BW=$!
for i in $(seq 1200); do grep -q 'broker: serving /' $O/broker.log && break; kill -0 $BW 2>/dev/null || break; sleep 0.1; done
export AHL_B=$B; . $B/layout.sh; ahl_layout $H
sh() { timeout 120 bash $B/box.sh am cmd cmd "$@"; }   # the shell's cmd SERVICE ARGS
L=$O/logcat.txt
waitfor() { for i in $(seq $(( $2 * 10 ))); do [ $(grep -cE "$1" $L) -ge ${3:-1} ] && return 0; sleep 0.1; done; return 1; }
drive() { python3 -I $B/appdrive.py $O $L $O $T/own/bin/fakein $P "$@"; }   # KWin script steps on the app's window
if [ $C = mutter ]; then   # the seat's keyboard: a remote desktop session of Mutter (as KWin's fake input)
  mkfifo $O/seat.in; python3 -I $B/mutterseat.py < $O/seat.in > $O/seat.txt 2>&1 & MS=$!; exec 7> $O/seat.in
  for i in $(seq 50); do grep -q '^ready' $O/seat.txt && break; sleep 0.1; done
fi
sh package install -S $(stat -c %s $B/systest.apk) < $B/systest.apk > $O/install.txt 2>&1
parecord -d out.monitor --file-format=wav $O/out.wav & REC=$!
( while [ ! -e $O/done ] && [ ! -e $O/sound-done ]; do pw-cli ls Node >> $O/nodes.txt 2>&1; pw-link -l >> $O/links.txt 2>&1; sleep 0.3; done ) & DUMP=$!
# the app: its window, then its steps net (https) and audio (AudioTrack 440 Hz, players) in its own thread
sh activity start-activity -W -n $P/.Main --es io.github.jimbambuli.ahl.steps net,audio > $O/start.txt 2>&1
waitfor "hwc3-wayland: task [0-9]+: app $P " 30
TK=$(grep -oE "hwc3-wayland: task [0-9]+: app $P " $L | head -1 | awk '{print $3}' | tr -d :)   # the app's (not the home task's)
waitfor "hwc3-wayland: -> broker: shown $TK( |\$)" 30
if [ $C = kwin ]; then
  sleep 1; spectacle -b -n -f -o $O/shot.png > /dev/null 2>&1
  drive "tapxy:80,80=>SYS touch ACTION_UP task $TK" > $O/drive.txt 2>&1
  $T/own/bin/fakein key 30 1 sleep 40 key 30 0 sleep 300 > $O/input.txt 2>&1
else
  waitfor "hwc3-wayland: keyboard focus on task $TK\$" 30; printf 'key 30 1\nsleep 40\nkey 30 0\nsleep 300\n' >&7
fi
waitfor 'SYS key up KEYCODE_A' 5
waitfor 'SYS done' 120
touch $O/sound-done; wait $DUMP; sleep 1; kill $REC; wait $REC 2>/dev/null
U=$(sed -n "s/.*system zygote: $P uid \([0-9]*\) seq .*/\1/p" $O/broker.log | head -1)
python3 -I - $O/out.wav > $O/freq.txt <<'PY'
import sys, wave, struct, math, cmath
w = wave.open(sys.argv[1]); r = w.getframerate(); ch = w.getnchannels(); d = w.readframes(w.getnframes())
s = struct.unpack('<%dh' % (len(d) // 2), d)[0::ch]
h = r // 2   # half seconds: the AudioTrack plays 1.5 s
print('wav', r, 'Hz', ch, 'ch', len(s), 'frames')
for k in range(0, len(s) - h + 1, h):   # RMS and the strongest of 200..2000 Hz (DFT in 20 Hz steps)
    c = s[k:k + h]; rms = math.sqrt(sum(x * x for x in c) / len(c))
    best = max(range(200, 2001, 20), key=lambda f: abs(sum(c[j] * cmath.exp(-2j * math.pi * f * j / r) for j in range(0, h, 8))))
    print('half', k // h, 'rms', int(rms), 'peak frequency', best if rms > 20 else '-')
PY
# closed on the desktop: the task goes; then the world ends
[ $C = kwin ] && drive "close:=>hwc3-wayland: -> broker: gone $TK" >> $O/drive.txt 2>&1
[ $C = mutter ] && { exec 7>&-; wait $MS 2>/dev/null; }
touch $O/done; for i in $(seq 100); do kill -0 $BW 2>/dev/null || break; sleep 0.1; done
kill -KILL -- -$BW 2>/dev/null; for i in $(seq 100); do pgrep -s $BW > /dev/null || break; sleep 0.1; done
kill $KP $PW3 $PW2 $PW1 $NM 2>/dev/null; wait $KP $PW3 $PW2 $PW1 $NM 2>/dev/null
mkdir -p $O/log; cp -r $H/log/. $O/log/ 2>/dev/null; findmnt -rn -o TARGET | grep -q "^$H" || rm -rf $H
{ sed -n 's/.* System\.\(out\|err\): \(SYS .*\)$/\2/p' $L; cat $O/log/$P.log 2>/dev/null; } > $O/app.log
chk() { if eval "$2"; then echo "ok   $1" >> $O/summary.txt; else echo "FAIL $1" >> $O/summary.txt; ok=1; fi; }
kchk() { if [ $C = kwin ]; then chk "$@"; else echo "skip $1 (KWin's part: its scripting)" >> $O/summary.txt; fi; }
echo "compositor $C" >> $O/summary.txt
chk "the app is installed through PackageManagerService and started through ActivityManagerService" "grep -q '^Success' $O/install.txt && [ -n '$U' ] && grep -q 'system zygote: $P uid $U seq [0-9]* forked' $O/broker.log"
chk "the app is a window of the desktop: an xdg_toplevel of the Wayland bridge, named as the app, shown" "[ -n '$TK' ] && grep -q 'hwc3-wayland: task $TK: xdg_toplevel \"Systest\" app id $P ' $L && grep -q 'hwc3-wayland: -> broker: shown $TK' $L"
kchk "a click of the desktop's pointer on the window arrives in the app's activity" "grep -q 'PASS tapxy' $O/drive.txt && grep -q 'SYS touch ACTION_DOWN task $TK' $O/app.log && grep -q 'SYS touch ACTION_UP task $TK' $O/app.log"
chk "a key of the desktop's keyboard arrives in the app's activity" "grep -q 'SYS key down KEYCODE_A task $TK' $O/app.log && grep -q 'SYS key up KEYCODE_A task $TK' $O/app.log"
chk "the app fetches https://example.org/ with 200 (NetworkManager's network, DnsResolver)" "grep -q 'SYS net https https://example.org/ -> 200 ' $O/app.log"
chk "the app's AudioTrack plays: its own PipeWire node android.app.$U, named after the package" "grep -q 'SYS audio track wrote 72000 ' $O/app.log && grep -q 'node.name = \"android.app.$U\"' $O/nodes.txt && grep -q 'application.name = \"$P\"' $O/nodes.txt"
chk "... linked to the private sink" "grep -A1 '^android.app.$U:output_F[LR]' $O/links.txt | grep -q 'out:playback_F[LR]'"
chk "the recording of the sink has the tone: 440 Hz in at least two half seconds" "[ \$(grep -c 'peak frequency 440$' $O/freq.txt) -ge 2 ]"
kchk "closing the window on the desktop removes the task" "grep -q 'desktop tasks: task $TK removed: true' $O/broker.log && grep -q 'hwc3-wayland: -> broker: gone $TK' $L"
chk "a clean end: every process of the run ended (world, KWin, PipeWire, fake NetworkManager), nothing of it left" "! pgrep -s $BW > /dev/null && ! kill -0 $KP $PW1 $PW2 $PW3 $NM 2>/dev/null && [ ! -e $H ]"
python3 -I - $L >> $O/summary.txt 2>/dev/null <<'PY'
import re, sys
t = lambda l: (lambda h, m, s: h * 3600 + m * 60 + s)(*[float(x) for x in re.match(r"\S+ (\d+):(\d+):([\d.]+)", l).groups()])
ls = [l for l in open(sys.argv[1], errors="replace") if re.match(r"\d\d-\d\d \d", l)]
shown = [l for l in ls if "hwc3-wayland: -> broker: shown" in l]
if ls and shown: print("time   world start to the app's window shown: %.2f s, to the world's end: %.2f s" % (t(shown[0]) - t(ls[0]), t(ls[-1]) - t(ls[0])))
PY
cat $O/summary.txt
exit $ok
