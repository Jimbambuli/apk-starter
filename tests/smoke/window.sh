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
#    does not take the focus: hello keeps the keyboard (Wayland's and Android's focus) and a key goes there; the user's key L
#    in hello starts another app (the start test app): its window takes the focus (a token for that key); hello, behind it,
#    starts a task of its own without the user's input (a broadcast): its window comes without the focus;
#  - the time from the world's start (its first log line) to the first window shown.
# The default policies of both compositors give every new window the focus (KWin: Workspace::mayActivateOnMap at level Low;
# Mutter: window_state_on_map for a window without a user time); the test sets the protecting ones, which decide by the token.
#  - the desktop's wheel over hello's window scrolls there (ACTION_SCROLL, AXIS_VSCROLL at the pointer: the pointer is a mouse
#    tool on the touch screen, frameworks-native-0029); a drag of the window's size (a burst of the desktop's sizes) ends
#    with the task at the last size soon after the last step (ahl.DesktopTasks applies the latest size, not every step);
#  - the desktop's scale (AHL_TEST_SCALE, KWin): the display has the output's pixels, the density is 160 dpi times the scale.
# env AHL_TEST_SCALE=S (KWin only, default 1): the scale of KWin's virtual output (kscreen-doctor).
# env AHL_TEST_REFRESH=HZ (Mutter only, default 60): the rate of Mutter's virtual monitor; KWin's virtual output has its own.
# env AHL_TEST_COMPOSITOR=kwin (default) | mutter: the test session's compositor. Mutter's seat gets its keyboard from a
#   remote desktop session with a screen cast of its monitor (mutterseat.py, over a PipeWire of the session): keys, clicks
#   at points of the monitor, screenshots; Mutter has no scripting: the user's key bindings activate (Alt+Tab), resize
#   (Alt+F8, arrows) and close (Alt+F4) windows, and Mutter places the windows itself (KWin's test moves them side by side).
# usage: window.sh TREE OUTDIR    exit 0 if all checks hold (OUTDIR/summary.txt)
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); B=$T/broker; P=io.github.jimbambuli.ahl.hello; E=io.github.jimbambuli.ahl.gamepad
C=${AHL_TEST_COMPOSITOR:-kwin}; SC=${AHL_TEST_SCALE:-1}; case $C in kwin|mutter) ;; *) echo "window.sh: AHL_TEST_COMPOSITOR kwin or mutter" >&2; exit 2;; esac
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
  MUTTER_DEBUG=focus,startup,prefs GSETTINGS_BACKEND=keyfile mutter --headless --wayland --no-x11 --wayland-display ahlwin --virtual-monitor 1600x1400@${AHL_TEST_REFRESH:-60} > $O/kwin.log 2>&1 & KP=$!
fi
for i in $(seq 50); do [ -S $XDG_RUNTIME_DIR/ahlwin ] && break; sleep 0.2; done
export WAYLAND_DISPLAY=ahlwin
# the output's scale (KWin: its output management, as the display settings set it), before the world starts
[ $C = kwin ] && [ "$SC" != 1 ] && kscreen-doctor output.1.scale.$SC > $O/scale.txt 2>&1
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
wide() { awk -v w=$1 '$1 == "area" && $4 > w - 16 && $4 <= w + 8 {f = 1} END {exit !f}' $2; }   # an area about W wide (8x8 cells, a cell counts when most of it has the colour)
if [ $C = mutter ]; then   # the seat: a remote desktop session of Mutter with a screen cast of its monitor (as KWin's fake input
  # and screenshot), over a PipeWire of the session; WirePlumber links the cast's stream and leaves the computer's devices alone
  mkdir -p $XDG_CONFIG_HOME/wireplumber/wireplumber.conf.d
  printf 'wireplumber.profiles = {\n  main = {\n%s  }\n}\n' "$(for m in alsa alsa-midi bluez bluez-midi v4l2 libcamera; do echo "    monitor.$m = disabled"; done)" \
    > $XDG_CONFIG_HOME/wireplumber/wireplumber.conf.d/no-devices.conf
  pipewire > $O/pipewire.log 2>&1 & PWP=$!
  for i in $(seq 50); do [ -S $XDG_RUNTIME_DIR/pipewire-0 ] && break; sleep 0.1; done
  wireplumber > $O/wireplumber.log 2>&1 & WPP=$!
  mkfifo $O/seat.in; AHL_SEAT_SCREEN=1 python3 -I $B/mutterseat.py < $O/seat.in > $O/seat.txt 2>&1 & MS=$!; exec 7> $O/seat.in
  for i in $(seq 100); do grep -q '^ready' $O/seat.txt && break; sleep 0.1; done
fi
seat() { local n=$(grep -c '^done' $O/seat.txt); printf '%s\n' "$@" >&7   # Mutter's seat: lines of mutterseat.py, back when done
  for i in $(seq 300); do [ $(grep -c '^done' $O/seat.txt) -ge $((n + $#)) ] && break; sleep 0.1; done; }
shot() {
  if [ $C = kwin ]; then spectacle -b -n -f -o $O/shot-$1.png > /dev/null 2>&1; else seat "shot $O/shot-$1.png"; fi
  python3 -I $B/windowshot.py $O/shot-$1.png 2a7f62 > $O/areas-$1.txt 2>&1
}
key() { if [ $C = kwin ]; then $F key $1 1 sleep 40 key $1 0 sleep 300; else seat "key $1 1" "sleep 40" "key $1 0" "sleep 300"; fi; }
lg() { awk -v p=$1 -v s=$SC 'BEGIN {printf "%d", p / s}'; }   # a screenshot's pixel -> the desktop's logical pixel
click() {   # X Y: a click of the desktop's pointer there (screenshot pixels)
  if [ $C = kwin ]; then $F abs $(lg $1) $(lg $2) sleep 80 btn 272 1 sleep 50 btn 272 0 sleep 300
  else seat "abs $1 $2" "sleep 80" "btn 272 1" "sleep 50" "btn 272 0" "sleep 300"; fi
}
combo() { seat "key $1 1" "key $2 1" "sleep 40" "key $2 0" "key $1 0" "sleep 300"; }   # Mutter: MODIFIER KEY, a key binding
S=io.github.jimbambuli.ahl.st   # the start test app: started by hello
for a in hello gamepad st; do sh package install -S $(stat -c %s $B/$a.apk) < $B/$a.apk >> $O/install.txt 2>&1; done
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
sleep 2; shot one
# a second app, started by the shell (no token) while the user clicks into hello: its own task and toplevel beside
# hello's, shown after the click, without the focus; a key goes to hello
sh activity start-activity -W -n $E/.Main > $O/start-2.txt 2>&1 & SP=$!
for i in $(seq 300); do grep -qE "desktop tasks: onTaskCreated [0-9]+ $E" $O/broker.log && break; sleep 0.1; done   # its start is under way
read -r _ x y w h < <(grep -m1 '^area' $O/areas-one.txt 2>/dev/null)
[ -n "$h" ] && click $((x + w / 2)) $((y + h / 2)) > $O/input-0.txt 2>&1
waitfor "hwc3-wayland: task [0-9]+: app $E " 30
T2=$(task $E); waitfor "hwc3-wayland: -> broker: shown $T2( |\$)" 30; wait $SP
for i in $(seq 100); do grep -q "desktop tasks: task $T2 started without the user" $O/broker.log && break; sleep 0.1; done; sleep 0.5
key 46 > $O/input-0k.txt 2>&1
waitfor 'HELLO key up KEYCODE_C' 5
# a start by the app of the active window from the user's input: the key L in hello starts the start test app; its window
# takes the focus with a token for that key (DesktopTasks "launched", the bridge's xdg_activation_token_v1 with its serial)
key 38 > $O/input-0l.txt 2>&1
waitfor "hwc3-wayland: task [0-9]+: app $S " 30
T3=$(task $S); waitfor "hwc3-wayland: -> broker: shown $T3( |\$)" 30
waitfor "hwc3-wayland: keyboard focus on task $T3\$" 10
for i in $(seq 100); do grep -q "desktop tasks: focus $T3\$" $O/broker.log && break; sleep 0.1; done
# a start without the user's input: hello, now behind the active window, starts a task of its own when the shell asks (a
# broadcast); its window comes without the focus, a key goes to the start test app's
sh activity broadcast -a io.github.jimbambuli.ahl.hello.START_HIDDEN -p $P > $O/start-3.txt 2>&1
waitfor 'HELLO Hidden onCreate' 30
for i in $(seq 300); do T4=$(grep -oE "hwc3-wayland: task [0-9]+: app $P " $L | awk '{print $3}' | tr -d : | grep -vx "$T1" | head -1); [ -n "$T4" ] && break; sleep 0.1; done
waitfor "hwc3-wayland: -> broker: shown $T4( |\$)" 30
for i in $(seq 100); do grep -q "desktop tasks: task $T4 started without the user" $O/broker.log && break; sleep 0.1; done
key 32 > $O/input-0d.txt 2>&1
waitfor 'hwc3-wayland: key 32 up' 5
sh activity stack remove $T4 > /dev/null 2>&1; sh activity stack remove $T3 > /dev/null 2>&1   # Android removes both tasks
waitfor "hwc3-wayland: -> broker: gone $T4( |\$)" 10; waitfor "hwc3-wayland: -> broker: gone $T3( |\$)" 10
# the user puts them side by side (KWin's scripting; Mutter places a window that does not get the focus beside the active one)
[ $C = kwin ] && { drive $P "move:20,20" > $O/drive.txt 2>&1; drive $E "move:800,20" >> $O/drive.txt 2>&1; }
sleep 2; shot two
timeout 60 bash $B/box.sh am cmd dumpsys activity activities > $O/activities.txt 2>&1
timeout 60 bash $B/box.sh am cmd dumpsys activity containers > $O/containers.txt 2>&1
at() { grep -oE -- "hwc3-wayland: task $1 at [0-9]+,[0-9]+ [0-9]+x[0-9]+" $L | tail -1 | awk '{split($5, p, ","); split($6, s, "x"); print p[1], p[2], s[1], s[2]}'; }
TH=$(grep -oE '#[0-9]+ type=home A=[0-9]+:io.github.jimbambuli.apkstarter' $O/activities.txt | head -1 | cut -d' ' -f1 | tr -d '#')   # the starter app's
read -r X1 Y1 W1 H1 < <(at $T1); read -r X2 Y2 W2 H2 < <(at $T2)   # where the tasks are on the display (the bridge's view)
timeout 60 bash $B/box.sh am cmd dumpsys SurfaceFlinger > $O/sf.txt 2>&1
# input: a click in the middle of hello's pixels, then the key A; the desktop activates gamepad's window (KWin: a click on it;
# Mutter: its key binding Alt+Tab, switch-applications), then B
read -r _ x y w h < <(grep -m1 '^area' $O/areas-two.txt)
[ -n "$h" ] && { click $((x + w / 2)) $((y + h / 2)); key 30; } > $O/input-1.txt 2>&1
waitfor 'HELLO key up KEYCODE_A' 5
if [ $C = kwin ]; then drive $E "tapxy:60,60" >> $O/drive.txt 2>&1; else combo 56 15 >> $O/input-1.txt 2>&1; fi
waitfor "hwc3-wayland: keyboard focus on task $T2" 5; sleep 0.5
key 48 >> $O/input-1.txt 2>&1
# the desktop resizes hello's window: hello's task and window get that size (KWin: scripting to 600x700; Mutter: hello
# activated again, its key binding Alt+F8 and the arrow keys: wider and higher, Return)
nf=$(grep -c "keyboard focus on task $T1\$" $L); nr=$(grep -c "hwc3-wayland: -> broker: resize $T1 " $L)
if [ $C = kwin ]; then
  drive $P "resize:600,700=>HELLO window .* task $T1" >> $O/drive.txt 2>&1
else
  combo 56 15; waitfor "keyboard focus on task $T1\$" 5 $((nf + 1))
  combo 56 66; for i in 1 2 3 4 5 6; do key 106; done; for i in 1 2 3 4 5 6; do key 108; done; key 28
fi > /dev/null 2>&1
waitfor "hwc3-wayland: -> broker: resize $T1 " 10 $((nr + 1))
read -r RW RH < <(grep -oE "hwc3-wayland: -> broker: resize $T1 [0-9]+ [0-9]+" $L | tail -1 | awk '{print $6, $7}')
waitfor "hwc3-wayland: task $T1 at [0-9]+,[0-9]+ ${RW}x$RH" 10
# hello's task, at its place on the display, now lies partly over gamepad's (the tasks' places on the display are Android's,
# the windows' places the desktop's): each window shows the layers of its task only. KWin keeps a window's centre when
# scripting resizes it (hello's left edge left the screen): the user moves it back
[ $C = kwin ] && drive $P "move:20,20" >> $O/drive.txt 2>&1
sleep 1; shot three
read -r X1R Y1R W1R H1R < <(at $T1); read -r X2R Y2R W2R H2R < <(at $T2)
# a dialog and a popup window of hello (its keys G and P), while the tasks overlap: windows of hello's task, in hello's window
read -r _ x y w h < <(grep -m1 '^area' $O/areas-three.txt 2>/dev/null); HX=$x; HW=$w
colour() { python3 -I $B/windowshot.py $O/shot-$1.png $2 > $O/areas-$1.txt 2>&1; }   # the areas of that colour in the screenshot
if [ -n "$h" ]; then
  click $((x + w / 2)) $((y + h / 2)) > $O/input-2.txt 2>&1; waitfor "hwc3-wayland: keyboard focus on task $T1\$" 5 $((nf + 1))
  key 34 >> $O/input-2.txt 2>&1; waitfor "HELLO dialog shown task $T1" 5; sleep 1; shot dialog; colour dialog c2185b
  key 34 >> $O/input-2.txt 2>&1; waitfor "HELLO dialog dismissed task $T1" 5
  key 25 >> $O/input-2.txt 2>&1; waitfor "HELLO popup shown task $T1" 5; sleep 1; shot popup; colour popup f9a825
  key 25 >> $O/input-2.txt 2>&1; waitfor "HELLO popup dismissed task $T1" 5
fi
# closed on the desktop (KWin: scripting; Mutter: gamepad activated, its key binding Alt+F4): gamepad's task goes, hello's
# window stays; then hello's closed too
nf=$(grep -c "keyboard focus on task $T2\$" $L)
if [ $C = kwin ]; then drive $E "close:=>hwc3-wayland: -> broker: gone $T2" >> $O/drive.txt 2>&1
else combo 56 15 > /dev/null 2>&1; waitfor "keyboard focus on task $T2\$" 5 $((nf + 1)) && combo 56 62 > /dev/null 2>&1; fi
waitfor "hwc3-wayland: -> broker: gone $T2" 10
sleep 2; shot four
NL=$(wc -l < $L)   # the log before the wheel and the drag (the check of the resize above reads only that)
# the desktop's wheel over hello's window: down one detent, then up one (KWin: fake input's axis 15, Mutter: a discrete step)
read -r _ x y w h < <(grep -m1 '^area' $O/areas-four.txt 2>/dev/null)
if [ -n "$h" ]; then
  if [ $C = kwin ]; then $F abs $(lg $((x + w / 2))) $(lg $((y + h / 2))) sleep 200 axis 15 sleep 300 axis -15 sleep 300
  else seat "abs $((x + w / 2)) $((y + h / 2))" "sleep 200" "axis 1" "sleep 300" "axis -1" "sleep 300"; fi
fi > $O/input-wheel.txt 2>&1
waitfor "HELLO scroll v [0-9.]+ h 0.0 at [0-9]+,[0-9]+ task $T1" 5
# a drag of hello's window's size: a burst of sizes from the desktop (KWin: fake input drags its right edge in 30 steps of
# 25 ms; Mutter: Alt+F8 and 30 presses of the arrow key right, 20 ms apart); the task follows to the last one
nr=$(grep -c "hwc3-wayland: -> broker: resize $T1 " $L)
if [ $C = kwin ]; then
  drive $P "edge:240" >> $O/drive.txt 2>&1
else
  combo 56 66; a=(); for i in $(seq 30); do a+=("key 106 1" "key 106 0" "sleep 20"); done; seat "${a[@]}"; key 28
fi > /dev/null 2>&1
sleep 3
python3 -I - $L $T1 $nr > $O/resize-drag.txt 2>&1 <<'PY'
import re, sys
t = lambda l: (lambda h, m, s: h * 3600 + m * 60 + s)(*[float(x) for x in re.match(r"\S+ (\d+):(\d+):([\d.]+)", l).groups()])
ls = [l for l in open(sys.argv[1], errors="replace") if re.match(r"\d\d-\d\d \d", l)]
asked = [(i, m.group(1)) for i, l in enumerate(ls) for m in [re.search(r"hwc3-wayland: -> broker: resize %s (\d+ \d+)" % sys.argv[2], l)] if m][int(sys.argv[3]):]
if not asked: print("sizes 0"); sys.exit(1)
last, size = asked[-1]; w, h = size.split()
at = next((l for l in ls[last:] if re.search(r"hwc3-wayland: task %s at \d+,\d+ %sx%s" % (sys.argv[2], w, h), l)), None)
print("sizes %d last %sx%s after %s s" % (len(asked), w, h, "%.2f" % (t(at) - t(ls[last])) if at else "never"))
PY
read -r _ RN _ RS _ RT _ < $O/resize-drag.txt
nf=$(grep -c "keyboard focus on task $T1\$" $L)
if [ $C = kwin ]; then drive $P "close:=>HELLO onDestroy task $T1" >> $O/drive.txt 2>&1
else waitfor "keyboard focus on task $T1\$" 5 $((nf + 1)) || waitfor "keyboard focus on task $T1\$" 1; combo 56 62 > /dev/null 2>&1; fi
waitfor "hwc3-wayland: -> broker: gone $T1" 10; sleep 1
# a dialog of the system (no task), over the app the user works in: hello, started again and clicked into (active), crashes
# with its window shown (a broadcast asks it); the system's crash dialog (AppErrorDialog; AOSP's global setting
# show_first_crash_dialog shows it at the first crash, as at a repeated one) is a window of the desktop of its own, activated
# with a token for the click; the user clicks its button "Close app" (its place from WindowManager's view dump; KWin: on the
# window by scripting; Mutter: the window centred, its setting center-new-windows)
sh settings put global show_first_crash_dialog 1 > /dev/null 2>&1
[ $C = mutter ] && { printf "[org/gnome/mutter]\ncenter-new-windows=true\n" >> $XDG_CONFIG_HOME/glib-2.0/settings/keyfile; sleep 1; }
sh activity start-activity -n $P/.Main > $O/start-crash.txt 2>&1
for i in $(seq 300); do T5=$(grep -oE "hwc3-wayland: task [0-9]+: app $P " $L | awk '{print $3}' | tr -d : | grep -vxE "$T1|$T4" | head -1); [ -n "$T5" ] && break; sleep 0.1; done
waitfor "hwc3-wayland: -> broker: shown $T5( |\$)" 30; sleep 1; shot five
read -r _ x y w h < <(grep -m1 '^area' $O/areas-five.txt 2>/dev/null)
[ -n "$h" ] && click $((x + w / 2)) $((y + h / 2)) > $O/input-crash.txt 2>&1
waitfor "hwc3-wayland: keyboard focus on task $T5\$" 5
sh activity broadcast -a io.github.jimbambuli.ahl.hello.CRASH -p $P > $O/start-crash-2.txt 2>&1
waitfor "hwc3-wayland: task -[0-9]+: a system dialog of no task" 20
SW=$(grep -oE "hwc3-wayland: task -[0-9]+: a system dialog of no task" $L | tail -1 | awk '{print $3}' | tr -d :)
waitfor "hwc3-wayland: task $SW: first frame" 20; sleep 1; shot crash
read -r SX SY SWW SWH < <(at "$SW")
for i in $(seq 50); do sh window dump-visible-window-views > $O/views-crash.zip 2> /dev/null
  CB=$(python3 -I $B/viewdump.py $O/views-crash.zip 'Application Error' 2> /dev/null | tee $O/views-crash.txt | python3 -I $B/viewdump.py --pick id/aerr_close) && break; sleep 0.2; done
read -r BX BY <<< "$CB"
if [ -n "$BY" ] && [ -n "$SWH" ]; then
  if [ $C = kwin ]; then drive android "tapxy:$((BX - SX)),$((BY - SY))" >> $O/drive.txt 2>&1
  else click $(( (1600 - SWW) / 2 + BX - SX )) $(( (1400 - SWH) / 2 + BY - SY )) >> $O/input-crash.txt 2>&1; fi
fi
waitfor "hwc3-wayland: task $SW: xdg_toplevel destroyed" 10
# the display's rate is the test monitor's: an app's Choreographer on its window (ndktest's part vsync: a view that draws
# every frame, 300 frames each of Choreographer on the main thread, on a thread of its own and AChoreographer)
N=io.github.jimbambuli.ahl.ndktest
sh package install -S $(stat -c %s $B/ndktest.apk) < $B/ndktest.apk >> $O/install.txt 2>&1
sh activity start-activity -n $N/.Main --es url vsync > $O/start-vsync.txt 2>&1
waitfor 'NDKT (done|FAILED) vsync' 60
timeout 60 bash $B/box.sh am cmd dumpsys SurfaceFlinger > $O/sf-vsync.txt 2>&1
sh activity force-stop $N > /dev/null 2>&1
touch $O/done; for i in $(seq 100); do kill -0 $BW 2>/dev/null || break; sleep 0.1; done
kill -KILL -- -$BW 2>/dev/null; for i in $(seq 100); do pgrep -s $BW > /dev/null || break; sleep 0.1; done
kill $LP 2>/dev/null; wait $LP 2>/dev/null
[ $C = mutter ] && { exec 7>&-; wait $MS 2>/dev/null; kill $WPP $PWP 2>/dev/null; wait $WPP $PWP 2>/dev/null; }
kill $KP 2>/dev/null; wait $KP 2>/dev/null
grep -E 'hwc3-wayland|HELLO (touch|key|onResume|onDestroy)|desktop tasks' $L $O/broker.log | cut -c1-240 > $O/window.txt
chk() { if eval "$2"; then echo "ok   $1" >> $O/summary.txt; else echo "FAIL $1" >> $O/summary.txt; ok=1; fi; }
echo "compositor $C" >> $O/summary.txt
ln1() { grep -nE "$1" $L | head -1 | cut -d: -f1; }   # the first line in logcat with ERE
chk "no dialog of an inconsistent build: VINTF's check at boot holds (Build.isBuildConsistent)" "grep -q 'ActivityTaskManager' $L && ! grep -qE 'Vendor interface is incompatible|Build fingerprint is not consistent|verifyBuildAtBoot' $L"
DEC=yes; [ $C = mutter ] && DEC=no   # Mutter has no xdg-decoration (the client decorates)
chk "composer3 with the Wayland bridge is the display: connected to the test session's $C, as large as its output" "grep -q 'hwc3-wayland: connected; decoration $DEC, activation yes.*: display 1600x1400' $L && grep -q 'hwc3-wayland: display 1600x1400' $L"
chk "hello's task is an xdg_toplevel of the desktop, configured (KWin: decorated by it)" "grep -qE 'hwc3-wayland: task $T1: xdg_toplevel' $L && grep -qE 'hwc3-wayland: task $T1: toplevel configured' $L && { [ $C = mutter ] || grep -q 'decoration $T1 server' $L; }"
chk "hello, started from the launcher with its activation token (as apk-starter with XDG_ACTIVATION_TOKEN), takes the focus from the launcher" "[ -n '$TOK' ] && grep -q 'desktop tasks: task $T1 started from the launcher' $O/broker.log && grep -q 'hwc3-wayland: task $T1: activation with the launcher.s token $TOK' $L && grep -q 'hwc3-wayland: keyboard focus on task $T1\$' $L && grep -q 'keyboard focus lost' $O/launch.log"
F2=$(ln1 "keyboard focus on task $T2\$"); KC=$(ln1 'hwc3-wayland: key 46 up'); PD=$(ln1 "hwc3-wayland: pointer button 272 down on task $T1 "); TL2=$(ln1 "hwc3-wayland: task $T2: xdg_toplevel")
KEPT="[ -n '$KC' ] && { [ -z '$F2' ] || [ '$F2' -gt '$KC' ]; }"   # until the desktop activates it
chk "gamepad, started by the shell (no token) while hello is active, does not take the focus: hello keeps the desktop's and Android's (DesktopTasks at the start)" "[ -n '$TL2' ] && grep -q 'desktop tasks: task $T2 started without the user: the focus stays with task $T1' $O/broker.log && $KEPT"
F3=$(ln1 "keyboard focus on task $T3\$"); F4=$(ln1 "keyboard focus on task $T4\$"); KD=$(ln1 'hwc3-wayland: key 32 up')
chk "an app started by the app of the active window from the user's key (hello, key L): its window takes the focus with a token for that key" "[ -n '$T3' ] && grep -q 'desktop tasks: task $T3 ($S) started by uid' $O/broker.log && grep -q 'hwc3-wayland: task $T3: started by task $T1: a token for its input' $L && [ -n '$F3' ]"
if [ $C = kwin ]; then KEPT4="[ -n '$KD' ] && { [ -z '$F4' ] || [ '$F4' -gt '$KD' ]; }"; else KEPT4="[ -z '$F4' ]"; fi
chk "a start without the user's input (hello behind the active window, asked by a broadcast): its window comes without the focus, a key goes to the active window" "[ -n '$T4' ] && grep -q 'desktop tasks: task $T4 started without the user: the focus stays with task $T3' $O/broker.log && grep -q 'hwc3-wayland: -> broker: shown $T4' $L && ! grep -q 'hwc3-wayland: task $T4: started by task' $L && $KEPT4"
chk "... its window appears after the user's click into hello (the staggered start)" "[ -n '$PD' ] && [ -n '$TL2' ] && [ '$PD' -lt '$TL2' ]"
chk "... a key then goes to hello (C), not to gamepad" "grep -q 'HELLO key up KEYCODE_C task $T1' $L"
chk "... named as the app (ahl.DesktopTasks: app id = the package, the label) when it is made, after the broker's answer" "grep -q 'hwc3-wayland: task $T1: app $P \"Hello\"' $L && grep -q 'hwc3-wayland: task $T1: xdg_toplevel \"Hello\" app id $P ' $L && ! grep -q 'no answer from the broker' $L"
chk "the home task (the starter app's) is no window of the desktop: no toplevel, never shown, never focused (draft 7.2 §8)" "[ -n '$TH' ] && grep -q 'desktop tasks: task $TH is the home task' $O/broker.log && grep -qE 'hwc3-wayland: task $TH: home $TH(, no window| before its first layers)' $L && ! grep -q 'hwc3-wayland: task $TH: xdg_toplevel' $L && ! grep -qE 'broker: shown $TH( |\$)' $L && ! grep -qE 'desktop tasks: focus $TH\$' $O/broker.log"
chk "the screenshot shows hello's pixels (#2a7f62) across its task's width ($W1)" "[ -n '$W1' ] && wide $W1 $O/areas-one.txt"
chk "the tasks are freeform, side by side on the display: $X1,$Y1 ${W1}x$H1 and $X2,$Y2 ${W2}x$H2 (PC form factor, freeform window management)" "grep -qE '#$T1 .*mode=freeform' $O/activities.txt && grep -qE '#$T2 .*mode=freeform' $O/activities.txt && [ -n '$W2' ] && [ \$(( $X1 + $W1 <= $X2 || $X2 + $W2 <= $X1 || $Y1 + $H1 <= $Y2 || $Y2 + $H2 <= $Y1 )) = 1 ]"
chk "a click of the desktop's pointer arrives in hello's activity" "grep -q 'HELLO touch ACTION_DOWN at [0-9]*,[0-9]* task $T1' $L && grep -q 'HELLO touch ACTION_UP at [0-9]*,[0-9]* task $T1' $L"
chk "a key of the desktop's keyboard arrives in hello's activity" "grep -q 'HELLO key down KEYCODE_A task $T1' $L && grep -q 'HELLO key up KEYCODE_A task $T1' $L"
chk "a second app (gamepad): its own task and toplevel, named as the app, while hello's window stays" "[ -n '$T2' ] && [ '$T1' != '$T2' ] && grep -q 'hwc3-wayland: task $T2: xdg_toplevel \"Gamepad\" app id $E ' $L && ! sed -n '/broker: shown $T2/,/broker: close $T2/p' $L | grep -q 'broker: gone $T1'"
chk "... the screenshot shows hello's pixels beside it, as wide as hello's task" "wide '$W1' $O/areas-two.txt"
chk "the desktop activates gamepad's window (KWin: a click on it; Mutter: Alt+Tab): it has the keyboard: the key B does not reach hello" "grep -q 'hwc3-wayland: keyboard focus on task $T2' $L && grep -q 'desktop tasks: focus $T2' $O/broker.log && grep -q 'hwc3-wayland: key 48 up' $L && ! grep -q 'HELLO key .* KEYCODE_B' $L"
chk "the desktop resizes hello's window to ${RW}x$RH: its task (resizeTask) and its window in the app get that size" "[ -n '$RH' ] && { [ $C = mutter ] || [ ${RW}x$RH = $(awk -v s=$SC 'BEGIN {printf "%dx%d", 600 * s, 700 * s}') ]; } && grep -qE 'desktop tasks: task $T1 .* resized: ' $O/broker.log && grep -qE 'hwc3-wayland: task $T1 at [0-9]+,[0-9]+ ${RW}x$RH' $L && head -n $NL $L | grep -E 'HELLO window \\[[0-9]+,[0-9]+\\]\\[[0-9]+,[0-9]+\\] task $T1' | tail -1 | awk -F'[][,]' '{exit !(\$5-\$2==$RW && \$6-\$3==$RH)}'"
onewindow() { awk 'function near(a, b) {return a - b <= 16 && b - a <= 16} $1 == "area" {if (!n++) {x = $2; w = $4} else if (!near($2, x) || !near($4, w)) bad = 1} END {exit !(n && !bad)}' $1; }   # every area spans the same window
within() { awk -v x="$HX" -v w="$HW" '$1 == "area" {n++; if ($2 < x - 8 || $2 + $4 > x + w + 8) bad = 1} END {exit !(n == 1 && !bad)}' $1; }   # one area, within hello's window
chk "the tasks overlap on the display (hello $X1R,$Y1R ${W1R}x$H1R over gamepad $X2R,$Y2R ${W2R}x$H2R): hello's window shows hello's pixels across its whole width, no other window shows them" "[ -n '$W2R' ] && [ \$(( ${X1R:-0} + ${W1R:-0} )) -gt '${X2R:-99999}' ] && wide '$RW' $O/areas-three.txt && onewindow $O/areas-three.txt"
chk "... the desktop composes: hello's and gamepad's layers are subsurfaces of their windows" "grep -q 'hwc3-wayland: layer [0-9]* of task $T1: a subsurface of its window' $L && grep -q 'hwc3-wayland: layer [0-9]* of task $T2: a subsurface of its window' $L"
echo "info layers in the client target, by reason: $(grep -oE 'hwc3-wayland: layer [0-9]+ of task [0-9]+: in the client target: .*' $L | sed 's/.*client target: //' | sort | uniq -c | tr -s ' \n' ' '); $(grep -oE 'hwc3-wayland: frames [0-9]+ \([0-9]+ with layers of a task in the client target\)' $L | tail -1 | sed 's/hwc3-wayland: //')" >> $O/summary.txt
chk "a dialog of hello (its dim layer and its window) is in hello's window, in no other" "grep -q 'HELLO dialog shown task $T1' $L && within $O/areas-dialog.txt"
chk "a popup window of hello is in hello's window, in no other" "grep -q 'HELLO popup shown task $T1' $L && within $O/areas-popup.txt"
chk "the desktop's wheel scrolls in hello's window where the pointer is: down (AXIS_VSCROLL < 0), then up" "grep -qE 'HELLO scroll v -[0-9.]+ h 0.0 at [0-9]+,[0-9]+ task $T1' $L && grep -qE 'HELLO scroll v [1-9][0-9.]* h 0.0 at [0-9]+,[0-9]+ task $T1' $L"
chk "a drag of the window's size: $RN sizes from the desktop, the task at the last ($RS) $RT s after it (at most 1.5 s)" "[ '${RN:-0}' -ge 5 ] && awk -v t='$RT' 'BEGIN {exit !(t != \"never\" && t <= 1.5)}'"
DPI=$(awk -v s=$SC 'BEGIN {printf "%d", 160 * s + 0.5}'); SCF=$(awk -v s=$SC 'BEGIN {printf "%.3f", s}')
chk "the desktop's scale $SCF: the display has the output's pixels, the density is $DPI dpi (160 per logical pixel)" "grep -qE 'hwc3-wayland: connected; .*: display [0-9]+x[0-9]+, logical [0-9]+x[0-9]+, scale $SCF' $L && grep -qE 'desktop tasks: the desktop.s scale .*: density $DPI dpi' $O/broker.log && grep -q 'HELLO density $DPI task $T1' $L"
chk "closing gamepad's window removes its task; hello's window stays and shows hello" "grep -q 'desktop tasks: task $T2 removed: true' $O/broker.log && grep -q 'hwc3-wayland: -> broker: gone $T2' $L && ! sed -n '/broker: gone $T2/,/broker: close $T1/p' $L | grep -q 'broker: gone $T1' && wide '$RW' $O/areas-four.txt"
chk "closing hello's window removes its task: its activity ends, its window goes" "grep -q 'desktop tasks: task $T1 removed: true' $O/broker.log && grep -q 'HELLO onDestroy task $T1' $L && grep -q 'hwc3-wayland: -> broker: gone $T1' $L"
PC=$(ln1 "hwc3-wayland: pointer button 272 down on task $SW "); GONE=$(ln1 "hwc3-wayland: task $SW: xdg_toplevel destroyed")
KL=$(ln1 "ActivityManager: Killing [0-9]+:$P/[a-z0-9]+ \\(adj [0-9]+\\): crash")   # the dialog's answer: the crashed app ends
chk "a dialog of the system of no task (hello's crash dialog, AppErrorDialog) is a window of the desktop of its own: named as the system, with its pixels as a subsurface" "[ -n '$SW' ] && grep -q 'HELLO crash asked task $T5' $L && grep -qE 'hwc3-wayland: task $SW: xdg_toplevel \"[^\"]*\" app id android ' $L && grep -qE 'hwc3-wayland: layer [0-9]+ of task $SW: a subsurface of its window' $L && grep -q 'hwc3-wayland: task $SW: first frame' $L"
chk "... activated over hello, the active window, with a token for the user's click there; it has the keyboard" "grep -q 'hwc3-wayland: task $SW: started by task $T5: a token for its input' $L && grep -q 'hwc3-wayland: keyboard focus on task $SW\$' $L"
chk "... the user's click on its button Close app ($CB) closes it: hello's process ends, the dialog's window goes" "[ -n '$PC' ] && [ -n '$KL' ] && [ -n '$GONE' ] && [ '$PC' -lt '$KL' ] && [ '$KL' -lt '$GONE' ]"
chk "no window timed out waiting for input (no ANR: the system dialog did not hold the focus unseen)" "! grep -q 'Input dispatching timed out' $L"
:
MHZ=$(grep -oE 'hwc3-wayland: connected; .* [0-9]+ mHz: display' $L | head -1 | awk '{print $(NF-2)}')
HZ=$(awk -v m="$MHZ" 'BEGIN {printf "%.2f", m / 1000}')
grep -aoE 'NDKT vsync .*' $L | sed 's/^NDKT //' > $O/vsync.txt
near() { awk -v x="$1" -v y="$2" 'BEGIN {exit !(x != "" && y > 0 && x > y * 0.995 && x < y * 1.005)}'; }   # within 0.5 %
chk "the display's rate is the test monitor's: ${MHZ:-?} mHz (Mutter: ${AHL_TEST_REFRESH:-60} Hz asked), SurfaceFlinger's mode ${HZ} Hz" "[ -n '$MHZ' ] && { [ $C = kwin ] || near $MHZ $(( ${AHL_TEST_REFRESH:-60} * 1000 )); } && grep -q 'hwc3-wayland: display 1600x1400, vsync period [0-9]* ns (the output.s mode)' $L && grep -q 'activeMode=.*vsyncRate=$HZ Hz' $O/sf-vsync.txt && grep -q 'renderRate=$HZ Hz' $O/sf-vsync.txt"
chk "the display's vsyncs are the desktop's: on the grid of wp_presentation's times of the window's output, mapped to CLOCK_MONOTONIC" "grep -qE 'hwc3-wayland: vsync from the desktop: presentation clock [0-9]+, refresh [0-9]+ ns' $L && grep -qE 'hwc3-wayland: vsync: presented [0-9]+ .*anchored [1-9]' $L && ! grep -q 'the display.s vsyncs keep its mode' $L"
P1=$(awk '/^vsync main:/ {print $6}' $O/vsync.txt); P2=$(awk '/^vsync thread:/ {print $6}' $O/vsync.txt); P3=$(awk '/^vsync native:/ {print $6}' $O/vsync.txt)
PER=$(( 1000000000000 / ${MHZ:-1} ))   # the monitor's period (ns)
R=$(awk '/^vsync display/ {print $3}' $O/vsync.txt); FPS=$(awk '/^vsync drawing/ {print $3}' $O/vsync.txt)
echo "vsync  $(tr '\n' '|' < $O/vsync.txt)" >> $O/summary.txt
chk "an app sees it: Display.getRefreshRate $R Hz; Choreographer's frame period (median of 300) main $P1, thread $P2, AChoreographer $P3 ns; drawing $FPS frames/s" "grep -q '^done vsync' <(grep -aoE 'NDKT .*' $L | sed 's/^NDKT //') && near '$R' $HZ && near '$P1' $PER && near '$P2' $PER && near '$P3' $PER"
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
