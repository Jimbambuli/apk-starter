#!/bin/bash
# Smoke test "window": the apps' windows on the desktop through the Wayland bridge (AHL draft 7.2 §8, §9), in a test session of
# its own: kwin_wayland --virtual with a private runtime directory on the test bus (data/bus.conf); KWin, the world and every
# process of the session end with the test.
#  - composer3 (ranchu) with its Wayland frame composer is the world's display (no other): hello, installed and started through
#    the unchanged PackageManagerService and ActivityManagerService, is an xdg_toplevel of the desktop named as the app (app id
#    = the package, ahl.DesktopTasks), and the screenshot shows hello's pixels (its background #2a7f62) there;
#  - the task of a window comes from SurfaceFlinger's layers (the task id WMS sets, frameworks-native-0022): a second task of
#    hello is a second toplevel; tasks are fullscreen (as on a phone), so the covered first task has no layers and its window
#    goes, and comes back when the second is closed (tasks side by side as freeform: not yet, see the round's report);
#  - a click and a key of the desktop's seat arrive in hello (libahl_eventhub -> InputReader -> InputDispatcher -> the activity);
#  - closing a window on the desktop removes its task (ActivityTaskManagerService.removeTask): the activity ends;
#  - the time from the world's start (its first log line) to the first window shown.
# usage: window.sh TREE OUTDIR    exit 0 if all checks hold (OUTDIR/summary.txt); env AHL_DEXOPT: the host ART's image (bau)
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); B=$T/broker; P=io.github.jimbambuli.ahl.hello
if [ -z "$AHL_WINDOW_SESSION" ]; then   # the test session's bus (no service activation: nothing outlives it)
  rm -rf $O/xdg; mkdir -p $O/xdg $O/home; chmod 700 $O/xdg
  export HOME=$O/home XDG_RUNTIME_DIR=$O/xdg XDG_CONFIG_HOME=$O/home/.config XDG_DATA_HOME=$O/home/.local/share XDG_CACHE_HOME=$O/home/.cache
  export LANG=C.UTF-8 QT_QPA_PLATFORM=wayland DBUS_SYSTEM_BUS_ADDRESS=unix:path=/nonexistent/system_bus AHL_WINDOW_SESSION=1
  unset PULSE_SERVER WAYLAND_DISPLAY DISPLAY AHL_RUN
  exec dbus-run-session --config-file=$T/data/bus.conf -- bash $0 "$@"
fi
[ "$XDG_RUNTIME_DIR" = $O/xdg ] || exit 2   # never the desktop's own session
ok=0; : > $O/summary.txt; rm -f $O/done $O/shot-*.png
H=$(mktemp -d /tmp/ahl-window.XXXXXX)   # short: its sockets' paths have at most 108 bytes
KWIN_SCREENSHOT_NO_PERMISSION_CHECKS=1 kwin_wayland --virtual --no-lockscreen --socket ahlwin --width 1600 --height 1400 > $O/kwin.log 2>&1 & KP=$!
for i in $(seq 50); do [ -S $XDG_RUNTIME_DIR/ahlwin ] && break; sleep 0.2; done
export WAYLAND_DISPLAY=ahlwin
SB=(bwrap --unshare-pid --unshare-ipc --die-with-parent --cap-drop ALL --tmpfs / --dev /dev --tmpfs /dev/shm --proc /proc --ro-bind /usr /usr
  --symlink usr/lib /lib --symlink usr/lib64 /lib64 --symlink usr/bin /bin --symlink usr/sbin /sbin --ro-bind /etc /etc --tmpfs /tmp
  --dev-bind-try /dev/udmabuf /dev/udmabuf --dev-bind-try /dev/dri /dev/dri --ro-bind /sys /sys --bind $O $O --bind $H $H --setenv AHL_TREE /app/ahl --setenv AHL_HOME $H
  --setenv AHL_STARTER_APK /app/ahl/broker/ststarter.apk)   # as sysserv.sh (apk-starter's world_sandbox); the session's runtime directory is in OUTDIR
for e in $T/*; do SB+=(--ro-bind $(readlink -f $e) /app/ahl/${e##*/}); [ -L $e ] && SB+=(--ro-bind $(readlink -f $e) $(readlink -f $e)); done
setsid nice -n 19 "${SB[@]}" bash -c 'bash /app/ahl/broker/device-world.sh & w=$!
  for i in $(seq 300); do [ -S /dev/socket/logdr ] && break; sleep 0.1; done
  env -i /system/bin/logcat -b all > '$O'/logcat.txt 2>&1 &
  for i in $(seq 1800); do [ -e '$O'/done ] && break; kill -0 $w || break; sleep 0.1; done
  kill $w; wait $w' > $O/broker.log 2>&1 & BW=$!
for i in $(seq 1200); do grep -q 'broker: serving /' $O/broker.log && break; kill -0 $BW 2>/dev/null || break; sleep 0.1; done
export AHL_A=$T/art AHL_S=$T/system AHL_B=$B; . $B/layout.sh; ahl_layout $H
sh() { timeout 120 bash $B/box.sh am cmd cmd "$@"; }   # the shell's cmd SERVICE ARGS
L=$O/logcat.txt
waitfor() { for i in $(seq $(( $2 * 10 ))); do [ $(grep -cE "$1" $L) -ge ${3:-1} ] && return 0; sleep 0.1; done; return 1; }
task() { grep -oE 'hwc3-wayland: task [0-9]+ at' $L | awk '{print $3}' | awk '!s[$0]++' | sed -n ${1}p; }   # the Nth task shown
drive() { python3 -I $B/appdrive.py $O $L $O $T/own/bin/fakein $P "$@"; }   # its KWin script steps (close)
F=$T/own/bin/fakein   # the desktop's seat: KWin's fake input
shot() { spectacle -b -n -f -o $O/shot-$1.png > /dev/null 2>&1; python3 -I $B/windowshot.py $O/shot-$1.png 2a7f62 > $O/areas-$1.txt 2>&1; }
sh package install -S $(stat -c %s $B/hello.apk) < $B/hello.apk > $O/install.txt 2>&1
# one task: a toplevel, hello's pixels, input
sh activity start-activity -W -n $P/.Main > $O/start-1.txt 2>&1
waitfor 'HELLO onResume' 60 && waitfor 'hwc3-wayland: -> broker: shown' 20
# AOSP's dialog of an inconsistent build at boot (ActivityTaskManagerService: here VINTF's check fails) is a system window: it
# lies over the app's task (no window of its own yet) and takes its input; closed as the shell can close system dialogs
grep -q 'Build fingerprint is not consistent' $L && sh activity broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS > $O/dialog.txt 2>&1
T1=$(task 1)
sleep 2; shot one
read -r _ x y w h < <(grep -m1 '^area' $O/areas-one.txt)   # a click in the middle of hello's pixels, then the key A
[ -n "$h" ] && $F abs $((x + w / 2)) $((y + h / 2)) sleep 80 btn 272 1 sleep 50 btn 272 0 sleep 300 key 30 1 sleep 40 key 30 0 sleep 80 > $O/input-1.txt 2>&1
waitfor 'HELLO key up KEYCODE_A' 5
# a second task of the same app: a second toplevel
sh activity start-activity -W -f 0x18000000 -n $P/.Main > $O/start-2.txt 2>&1   # NEW_TASK | MULTIPLE_TASK
waitfor 'HELLO onResume' 60 2 && waitfor 'hwc3-wayland: -> broker: shown' 20 2 && waitfor 'hwc3-wayland: -> broker: gone' 5
T2=$(task 2)
sleep 1; shot two
timeout 60 bash $B/box.sh am cmd dumpsys SurfaceFlinger > $O/sf.txt 2>&1
# closed on the desktop: the task goes, its activity ends, the first task's window is back; then that one closed too
drive "close:=>HELLO onDestroy task $T2" > $O/drive-close.txt 2>&1
waitfor "hwc3-wayland: task $T1: xdg_toplevel" 10 2 && waitfor "hwc3-wayland: task $T1: toplevel configured" 10 2; sleep 1
drive "close:=>HELLO onDestroy task $T1" >> $O/drive-close.txt 2>&1
waitfor "hwc3-wayland: -> broker: gone $T1" 10 2; sleep 1
touch $O/done; for i in $(seq 100); do kill -0 $BW 2>/dev/null || break; sleep 0.1; done
kill -KILL -- -$BW 2>/dev/null; for i in $(seq 100); do pgrep -s $BW > /dev/null || break; sleep 0.1; done
kill $KP 2>/dev/null; wait $KP 2>/dev/null
grep -E 'hwc3-wayland|HELLO (touch|key|onResume|onDestroy)|desktop tasks' $L $O/broker.log | cut -c1-240 > $O/window.txt
chk() { if eval "$2"; then echo "ok   $1" >> $O/summary.txt; else echo "FAIL $1" >> $O/summary.txt; ok=1; fi; }
chk "composer3 with the Wayland bridge is the display: connected to the test session's KWin" "grep -q 'hwc3-wayland: connected; decoration yes' $L"
chk "hello's task is an xdg_toplevel of the desktop, configured, decorated by KWin" "grep -qE 'hwc3-wayland: task $T1: xdg_toplevel' $L && grep -qE 'hwc3-wayland: task $T1: toplevel configured' $L && grep -q 'decoration $T1 server' $L"
chk "... named as the app (ahl.DesktopTasks: app id = the package, the label)" "grep -q 'hwc3-wayland: task $T1: app $P \"Hello\"' $L"
chk "the screenshot shows hello's pixels (#2a7f62) across the window's width (720)" "grep -qE '^area [0-9]+ [0-9]+ 720 [0-9]+$' $O/areas-one.txt"
chk "a click of the desktop's pointer arrives in hello's activity" "grep -q 'HELLO touch ACTION_DOWN at [0-9]*,[0-9]* task $T1' $L && grep -q 'HELLO touch ACTION_UP at [0-9]*,[0-9]* task $T1' $L"
chk "a key of the desktop's keyboard arrives in hello's activity" "grep -q 'HELLO key down KEYCODE_A task $T1' $L && grep -q 'HELLO key up KEYCODE_A task $T1' $L"
chk "a second task of hello: its own toplevel, named as the app; the covered first task's window goes" "[ -n '$T2' ] && [ '$T1' != '$T2' ] && grep -qE 'hwc3-wayland: task $T2: xdg_toplevel' $L && grep -q 'hwc3-wayland: task $T2: app $P \"Hello\"' $L && grep -q 'hwc3-wayland: -> broker: gone $T1' $L"
chk "... the screenshot shows the second task's window with hello's pixels" "grep -qE '^area [0-9]+ [0-9]+ 720 [0-9]+$' $O/areas-two.txt"
chk "closing its window removes the second task: its activity ends, the first task's window comes back" "grep -q 'desktop tasks: task $T2 removed: true' $O/broker.log && grep -q 'HELLO onDestroy task $T2' $L && [ \$(grep -c 'hwc3-wayland: task $T1: xdg_toplevel \"' $L) -ge 2 ]"
chk "closing that one too removes the first task: its activity ends, its window goes" "grep -q 'desktop tasks: task $T1 removed: true' $O/broker.log && grep -q 'HELLO onDestroy task $T1' $L && grep -q 'hwc3-wayland: -> broker: gone $T1' <(grep -A1000 'HELLO onDestroy task $T2' $L)"
chk "every process ended with the test: the world's and KWin" "! pgrep -s $BW > /dev/null && ! kill -0 $KP 2>/dev/null"
# the time from the world's first log line to the first window shown (orientation, no bound)
python3 -I - $L >> $O/summary.txt 2>/dev/null <<'PY'
import re, sys
t = lambda l: (lambda h, m, s: h * 3600 + m * 60 + s)(*[float(x) for x in re.match(r"\S+ (\d+):(\d+):([\d.]+)", l).groups()])
ls = [l for l in open(sys.argv[1], errors="replace") if re.match(r"\d\d-\d\d \d", l)]
shown = [l for l in ls if "hwc3-wayland: -> broker: shown" in l]
if ls and shown: print("time   world start to the first window shown: %.2f s" % (t(shown[0]) - t(ls[0])))
PY
mkdir -p $O/log; cp -r $H/log/. $O/log/ 2>/dev/null; findmnt -rn -o TARGET | grep -q "^$H" || rm -rf $H
cat $O/summary.txt
exit $ok
