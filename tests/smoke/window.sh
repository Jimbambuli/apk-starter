#!/bin/bash
# Smoke test "window": the apps' windows on the desktop through the Wayland bridge (AHL draft 7.2 §8, §9), in a test session of
# its own: kwin_wayland --virtual with a private runtime directory on the test bus (data/bus.conf); KWin, the world and every
# process of the session end with the test.
#  - composer3 (ranchu) with its Wayland frame composer is the world's display (no other): hello, installed and started through
#    the unchanged PackageManagerService and ActivityManagerService, is an xdg_toplevel of the desktop named as the app (app id
#    = the package, ahl.DesktopTasks), and the screenshot shows hello's pixels (its background #2a7f62) there;
#  - no dialog of an inconsistent build at boot: the world's VINTF metadata are compatible (VintfObject.verifyBuildAtBoot);
#  - the home task (the starter app's home screen) is no window of the desktop (draft 7.2 §8: every task of an app is one);
#  - the task of a window comes from SurfaceFlinger's layers (the task id WMS sets, frameworks-native-0022). The device is a
#    desktop (the product's PC form factor and freeform window management): tasks are freeform with bounds of their own on a
#    display as large as the desktop's output (ahl.DesktopTasks places a new one at a free place), so a second app (gamepad)
#    is a second toplevel beside hello's;
#  - a click and a key of the desktop's seat arrive in hello (libahl_eventhub -> InputReader -> InputDispatcher -> the activity);
#    after a click on the other app's window (the desktop activates it) a key goes there, not to hello;
#  - the desktop resizes hello's window: the task gets that size (ahl.DesktopTasks -> resizeTask), hello's window too;
#  - closing a window on the desktop removes its task (ActivityTaskManagerService.removeTask): the activity ends, the other
#    app's window stays;
#  - the activation of windows (xdg-activation-v1, §9): the compositor protects the active window (KWin: focus stealing
#    prevention Medium; Mutter: focus-new-windows strict, in the session's own configuration). hello, started from a
#    launcher (testlaunch, with its activation token: what apk-starter gets as XDG_ACTIVATION_TOKEN), takes the focus from
#    the launcher; gamepad, started by the shell (no token) while the user clicks into hello, appears after that click and
#    does not take the focus: hello keeps the keyboard (Wayland's and Android's focus) and a key goes there;
#  - the time from the world's start (its first log line) to the first window shown.
# The default policies of both compositors give every new window the focus (KWin: Workspace::mayActivateOnMap at level Low;
# Mutter: window_state_on_map for a window without a user time); the test sets the protecting ones, which decide by the token.
# env AHL_TEST_COMPOSITOR=kwin (default) | mutter: the test session's compositor. Mutter's seat gets its keyboard from a
#   remote desktop session (mutterseat.py); it has no scripting and no screenshot here: there the checks of windows, names,
#   the home task, the focus and the key hold; pixels, clicks, moving, resizing and closing are KWin's part.
# usage: window.sh TREE OUTDIR    exit 0 if all checks hold (OUTDIR/summary.txt)
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); B=$T/broker; P=io.github.jimbambuli.ahl.hello; E=io.github.jimbambuli.ahl.gamepad
C=${AHL_TEST_COMPOSITOR:-kwin}; case $C in kwin|mutter) ;; *) echo "window.sh: AHL_TEST_COMPOSITOR kwin or mutter" >&2; exit 2;; esac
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
# the compositor's policy that protects the active window (in this session's own configuration); its log tells its focus decisions
mkdir -p $XDG_CONFIG_HOME/glib-2.0/settings
printf '[Windows]\nFocusStealingPreventionLevel=2\n' > $XDG_CONFIG_HOME/kwinrc
# Mutter: strict gives no new window the focus, not even the first: the launcher's window comes up with smart (strict once it
# has its token)
policy() { printf "[org/gnome/desktop/wm/preferences]\nfocus-new-windows='%s'\n" $1 > $XDG_CONFIG_HOME/glib-2.0/settings/keyfile; }
policy smart
if [ $C = kwin ]; then
  QT_LOGGING_RULES="kwin_core.debug=true" KWIN_SCREENSHOT_NO_PERMISSION_CHECKS=1 kwin_wayland --virtual --no-lockscreen --socket ahlwin --width 1600 --height 1400 > $O/kwin.log 2>&1 & KP=$!
else
  MUTTER_DEBUG=focus,startup,prefs GSETTINGS_BACKEND=keyfile mutter --headless --wayland --no-x11 --wayland-display ahlwin --virtual-monitor 1600x1400 > $O/kwin.log 2>&1 & KP=$!
fi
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
export AHL_B=$B; . $B/layout.sh; ahl_layout $H
sh() { timeout 120 bash $B/box.sh am cmd cmd "$@"; }   # the shell's cmd SERVICE ARGS
L=$O/logcat.txt
waitfor() { for i in $(seq $(( $2 * 10 ))); do [ $(grep -cE "$1" $L) -ge ${3:-1} ] && return 0; sleep 0.1; done; return 1; }
task() { grep -oE "hwc3-wayland: task [0-9]+: app $1 " $L | head -1 | awk '{print $3}' | tr -d :; }   # the task of PACKAGE's window
drive() { local p=$1; shift; python3 -I $B/appdrive.py $O $L $O $T/own/bin/fakein $p "$@"; }   # KWin script steps on PACKAGE's windows
F=$T/own/bin/fakein   # the desktop's seat: KWin's fake input
wide() { awk -v w=$1 '$1 == "area" && $4 > w - 16 && $4 <= w {f = 1} END {exit !f}' $2; }   # an area about W wide (whole 8x8 cells)
shot() { spectacle -b -n -f -o $O/shot-$1.png > /dev/null 2>&1; python3 -I $B/windowshot.py $O/shot-$1.png 2a7f62 > $O/areas-$1.txt 2>&1; }
if [ $C = mutter ]; then   # the seat's keyboard: a remote desktop session of Mutter (as KWin's fake input)
  mkfifo $O/seat.in; python3 -I $B/mutterseat.py < $O/seat.in > $O/seat.txt 2>&1 & MS=$!; exec 7> $O/seat.in
  for i in $(seq 50); do grep -q '^ready' $O/seat.txt && break; sleep 0.1; done
fi
key() { if [ $C = kwin ]; then $F key $1 1 sleep 40 key $1 0 sleep 300; else printf 'key %s 1\nsleep 40\nkey %s 0\nsleep 300\n' $1 $1 >&7; fi; }
for a in hello gamepad; do sh package install -S $(stat -c %s $B/$a.apk) < $B/$a.apk >> $O/install.txt 2>&1; done
# one task: a toplevel, hello's pixels; started from the launcher with its activation token (as apk-starter start with
# XDG_ACTIVATION_TOKEN: ahl.Shell.launch)
$T/own/bin/testlaunch $P > $O/launch.txt 2> $O/launch.log & LP=$!
for i in $(seq 100); do grep -q '^token ' $O/launch.txt && break; sleep 0.1; done
TOK=$(sed -n 's/^token //p' $O/launch.txt)
if [ $C = mutter ]; then policy strict; for i in $(seq 50); do grep -qi 'pref.*focus.new.windows' $O/kwin.log && break; sleep 0.1; done; fi
AHL_START_ACTIVATION=$TOK timeout 120 bash $B/box.sh am cmd start $P > $O/start-1.txt 2>&1
waitfor 'HELLO onResume' 60 && waitfor "hwc3-wayland: task [0-9]+: app $P " 20
T1=$(task $P); waitfor "hwc3-wayland: -> broker: shown $T1( |\$)" 20
waitfor "hwc3-wayland: keyboard focus on task $T1\$" 10
[ $C = kwin ] && { sleep 2; shot one; }
# a second app, started by the shell (no token) while the user clicks into hello: its own task and toplevel beside
# hello's, shown after the click, without the focus; a key goes to hello
sh activity start-activity -W -n $E/.Main > $O/start-2.txt 2>&1 & SP=$!
for i in $(seq 300); do grep -qE "desktop tasks: onTaskCreated [0-9]+ $E" $O/broker.log && break; sleep 0.1; done   # its start is under way
read -r _ x y w h < <(grep -m1 '^area' $O/areas-one.txt 2>/dev/null)
[ -n "$h" ] && $F abs $((x + w / 2)) $((y + h / 2)) sleep 40 btn 272 1 sleep 40 btn 272 0 > $O/input-0.txt 2>&1
waitfor "hwc3-wayland: task [0-9]+: app $E " 30
T2=$(task $E); waitfor "hwc3-wayland: -> broker: shown $T2( |\$)" 30; wait $SP
for i in $(seq 100); do grep -q "desktop tasks: task $T2 started without the user" $O/broker.log && break; sleep 0.1; done; sleep 0.5
key 46 > $O/input-0k.txt 2>&1
waitfor 'HELLO key up KEYCODE_C' 5
if [ $C = kwin ]; then
drive $P "move:20,20" > $O/drive.txt 2>&1; drive $E "move:800,20" >> $O/drive.txt 2>&1   # the user puts them side by side
sleep 2; shot two
fi
timeout 60 bash $B/box.sh am cmd dumpsys activity activities > $O/activities.txt 2>&1
timeout 60 bash $B/box.sh am cmd dumpsys activity containers > $O/containers.txt 2>&1
at() { grep -oE "hwc3-wayland: task $1 at [0-9]+,[0-9]+ [0-9]+x[0-9]+" $L | tail -1 | awk '{split($5, p, ","); split($6, s, "x"); print p[1], p[2], s[1], s[2]}'; }
TH=$(grep -oE '#[0-9]+ type=home A=[0-9]+:io.github.jimbambuli.apkstarter' $O/activities.txt | head -1 | cut -d' ' -f1 | tr -d '#')   # the starter app's
read -r X1 Y1 W1 H1 < <(at $T1); read -r X2 Y2 W2 H2 < <(at $T2)   # where the tasks are on the display (the bridge's view)
timeout 60 bash $B/box.sh am cmd dumpsys SurfaceFlinger > $O/sf.txt 2>&1
if [ $C = kwin ]; then
# input: a click in the middle of hello's pixels, then the key A; a click on gamepad's window (the desktop activates it), then B
read -r _ x y w h < <(grep -m1 '^area' $O/areas-two.txt)
[ -n "$h" ] && $F abs $((x + w / 2)) $((y + h / 2)) sleep 80 btn 272 1 sleep 50 btn 272 0 sleep 300 key 30 1 sleep 40 key 30 0 sleep 80 > $O/input-1.txt 2>&1
waitfor 'HELLO key up KEYCODE_A' 5
drive $E "tapxy:60,60" >> $O/drive.txt 2>&1
waitfor "hwc3-wayland: keyboard focus on task $T2" 5; sleep 0.5
$F key 48 1 sleep 40 key 48 0 sleep 300 >> $O/input-1.txt 2>&1
# the desktop resizes hello's window: hello's task and window get that size
drive $P "resize:600,700=>HELLO window .* task $T1" >> $O/drive.txt 2>&1
waitfor "hwc3-wayland: task $T1 at [0-9]+,[0-9]+ 600x700" 10; sleep 1; shot three
# closed on the desktop: gamepad's task goes, hello's window stays; then hello's closed too
drive $E "close:=>hwc3-wayland: -> broker: gone $T2" >> $O/drive.txt 2>&1
 sleep 2; shot four
drive $P "close:=>HELLO onDestroy task $T1" >> $O/drive.txt 2>&1
waitfor "hwc3-wayland: -> broker: gone $T1" 10; sleep 1
fi
touch $O/done; for i in $(seq 100); do kill -0 $BW 2>/dev/null || break; sleep 0.1; done
kill -KILL -- -$BW 2>/dev/null; for i in $(seq 100); do pgrep -s $BW > /dev/null || break; sleep 0.1; done
kill $LP 2>/dev/null; wait $LP 2>/dev/null
[ $C = mutter ] && { exec 7>&-; wait $MS 2>/dev/null; }
kill $KP 2>/dev/null; wait $KP 2>/dev/null
grep -E 'hwc3-wayland|HELLO (touch|key|onResume|onDestroy)|desktop tasks' $L $O/broker.log | cut -c1-240 > $O/window.txt
chk() { if eval "$2"; then echo "ok   $1" >> $O/summary.txt; else echo "FAIL $1" >> $O/summary.txt; ok=1; fi; }
kchk() { if [ $C = kwin ]; then chk "$@"; else echo "skip $1 (KWin's part: input, screenshot, scripting)" >> $O/summary.txt; fi; }   # needs KWin's tools
echo "compositor $C" >> $O/summary.txt
ln1() { grep -nE "$1" $L | head -1 | cut -d: -f1; }   # the first line in logcat with ERE
chk "no dialog of an inconsistent build: VINTF's check at boot holds (Build.isBuildConsistent)" "grep -q 'ActivityTaskManager' $L && ! grep -qE 'Vendor interface is incompatible|Build fingerprint is not consistent|verifyBuildAtBoot' $L"
DEC=yes; [ $C = mutter ] && DEC=no   # Mutter has no xdg-decoration (the client decorates)
chk "composer3 with the Wayland bridge is the display: connected to the test session's $C, as large as its output" "grep -q 'hwc3-wayland: connected; decoration $DEC, activation yes.*: display 1600x1400' $L && grep -q 'hwc3-wayland: display 1600x1400' $L"
chk "hello's task is an xdg_toplevel of the desktop, configured (decorated by KWin)" "grep -qE 'hwc3-wayland: task $T1: xdg_toplevel' $L && grep -qE 'hwc3-wayland: task $T1: toplevel configured' $L && { [ $C = mutter ] || grep -q 'decoration $T1 server' $L; }"
chk "hello, started from the launcher with its activation token (as apk-starter with XDG_ACTIVATION_TOKEN), takes the focus from the launcher" "[ -n '$TOK' ] && grep -q 'desktop tasks: task $T1 started from the launcher' $O/broker.log && grep -q 'hwc3-wayland: task $T1: activation with the launcher.s token $TOK' $L && grep -q 'hwc3-wayland: keyboard focus on task $T1\$' $L && grep -q 'keyboard focus lost' $O/launch.log"
F2=$(ln1 "keyboard focus on task $T2\$"); KC=$(ln1 'hwc3-wayland: key 46 up'); PD=$(ln1 "hwc3-wayland: pointer down on task $T1 "); TL2=$(ln1 "hwc3-wayland: task $T2: xdg_toplevel")
if [ $C = kwin ]; then KEPT="[ -n '$KC' ] && { [ -z '$F2' ] || [ '$F2' -gt '$KC' ]; }"; else KEPT="[ -z '$F2' ]"; fi   # KWin: until the click on it
chk "gamepad, started by the shell (no token) while hello is active, does not take the focus: hello keeps the desktop's and Android's (DesktopTasks at the start)" "[ -n '$TL2' ] && grep -q 'desktop tasks: task $T2 started without the user: the focus stays with task $T1' $O/broker.log && $KEPT"
kchk "... its window appears after the user's click into hello (the staggered start)" "[ -n '$PD' ] && [ -n '$TL2' ] && [ '$PD' -lt '$TL2' ]"
chk "... a key then goes to hello (C), not to gamepad" "grep -q 'HELLO key up KEYCODE_C task $T1' $L"
chk "... named as the app (ahl.DesktopTasks: app id = the package, the label) when it is made, after the broker's answer" "grep -q 'hwc3-wayland: task $T1: app $P \"Hello\"' $L && grep -q 'hwc3-wayland: task $T1: xdg_toplevel \"Hello\" app id $P ' $L && ! grep -q 'no answer from the broker' $L"
chk "the home task (the starter app's) is no window of the desktop: no toplevel, never shown, never focused (draft 7.2 §8)" "[ -n '$TH' ] && grep -q 'desktop tasks: task $TH is the home task' $O/broker.log && grep -qE 'hwc3-wayland: task $TH: home $TH(, no window| before its first layers)' $L && ! grep -q 'hwc3-wayland: task $TH: xdg_toplevel' $L && ! grep -qE 'broker: shown $TH( |\$)' $L && ! grep -qE 'desktop tasks: focus $TH\$' $O/broker.log"
kchk "the screenshot shows hello's pixels (#2a7f62) across its task's width ($W1)" "[ -n '$W1' ] && wide $W1 $O/areas-one.txt"
chk "the tasks are freeform, side by side on the display: $X1,$Y1 ${W1}x$H1 and $X2,$Y2 ${W2}x$H2 (PC form factor, freeform window management)" "grep -qE '#$T1 .*mode=freeform' $O/activities.txt && grep -qE '#$T2 .*mode=freeform' $O/activities.txt && [ -n '$W2' ] && [ \$(( $X1 + $W1 <= $X2 || $X2 + $W2 <= $X1 || $Y1 + $H1 <= $Y2 || $Y2 + $H2 <= $Y1 )) = 1 ]"
kchk "a click of the desktop's pointer arrives in hello's activity" "grep -q 'HELLO touch ACTION_DOWN at [0-9]*,[0-9]* task $T1' $L && grep -q 'HELLO touch ACTION_UP at [0-9]*,[0-9]* task $T1' $L"
kchk "a key of the desktop's keyboard arrives in hello's activity" "grep -q 'HELLO key down KEYCODE_A task $T1' $L && grep -q 'HELLO key up KEYCODE_A task $T1' $L"
chk "a second app (gamepad): its own task and toplevel, named as the app, while hello's window stays" "[ -n '$T2' ] && [ '$T1' != '$T2' ] && grep -q 'hwc3-wayland: task $T2: xdg_toplevel \"Gamepad\" app id $E ' $L && ! sed -n '/broker: shown $T2/,/broker: close $T2/p' $L | grep -q 'broker: gone $T1'"
kchk "... the screenshot shows hello's pixels beside it, as wide as hello's task" "wide '$W1' $O/areas-two.txt"
kchk "a click on gamepad's window gives it the keyboard: the key B does not reach hello" "grep -q 'hwc3-wayland: keyboard focus on task $T2' $L && grep -q 'desktop tasks: focus $T2' $O/broker.log && grep -q 'hwc3-wayland: key 48 up' $L && ! grep -q 'HELLO key .* KEYCODE_B' $L"
kchk "the desktop resizes hello's window to 600x700: its task (resizeTask) and its window in the app get that size" "grep -qE 'desktop tasks: task $T1 .* resized: ' $O/broker.log && grep -qE 'hwc3-wayland: task $T1 at [0-9]+,[0-9]+ 600x700' $L && grep -E 'HELLO window \\[[0-9]+,[0-9]+\\]\\[[0-9]+,[0-9]+\\] task $T1' $L | tail -1 | awk -F'[][,]' '{exit !(\$5-\$2==600 && \$6-\$3==700)}'"
kchk "closing gamepad's window removes its task; hello's window stays and shows hello" "grep -q 'desktop tasks: task $T2 removed: true' $O/broker.log && grep -q 'hwc3-wayland: -> broker: gone $T2' $L && ! sed -n '/broker: gone $T2/,/broker: close $T1/p' $L | grep -q 'broker: gone $T1' && wide 600 $O/areas-four.txt"
kchk "closing hello's window removes its task: its activity ends, its window goes" "grep -q 'desktop tasks: task $T1 removed: true' $O/broker.log && grep -q 'HELLO onDestroy task $T1' $L && grep -q 'hwc3-wayland: -> broker: gone $T1' $L"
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
