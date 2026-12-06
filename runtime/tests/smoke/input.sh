#!/bin/bash
# Smoke test "input": game controllers through the broker's EventHub/InputReader to the focused app (io.github.jimbambuli.ahl.gamepad).
# Two uinput pads (uinput.py, visible system-wide, so clearly named and destroyed at the end, at most 60 s):
#   0 "ahl test gamepad" 045e:028e (Xbox 360: Vendor_045e_Product_028e.kl), 1 "ahl test gamepad generic" 1209:7a77 (Generic.kl).
# The broker's /run/ahl/input is a private directory with symlinks to just these nodes (box.sh AHL_INPUT,
# AHL_INPUT_NODES): it never sees the desktop's input devices; it links them into the reader's /dev/input as game
# controllers (sysfs). Pad 0 is there at the start, pad 1 is plugged in and out while the app runs
# (EventHub's inotify on /dev/input). The app runs in gui.sh (private headless KWin, focused window).
# Then pad 0 to a native app (io.github.jimbambuli.ahl.nattest).
# usage: input.sh TREE OUTDIR    exit 0 if every expected line is in the app/broker logs (OUTDIR/summary.txt)
trap "" PIPE   # the uinput helper may have ended (its time limit) before "quit"
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); B=$(readlink -f $T/broker)
export AHL_SYSTEM_BUS=${AHL_SYSTEM_BUS:-unix:path=/nonexistent/system_bus}   # never the machine's own
for d in $O/dev $O/sys; do [ -d $d ] && weg $d > /dev/null; done
mkdir -p $O/dev/input; rm -f $O/ctl $O/nodes $O/summary.txt
mkfifo $O/ctl
python3 -I $B/uinput.py $O/nodes "ahl test gamepad:045e:028e" "ahl test gamepad generic:1209:7a77" "ahl test vibra:1209:7a78" "ahl test motion:1209:7a79" < $O/ctl > $O/uinput.log 2>&1 &
UP=$!
exec 7> $O/ctl
for i in $(seq 100); do [ -s $O/nodes ] && break; kill -0 $UP 2>/dev/null || break; sleep 0.05; done
read -r _ N0 < <(sed -n 1p $O/nodes); read -r _ N1 < <(sed -n 2p $O/nodes); read -r _ N2 < <(sed -n 3p $O/nodes); read -r _ N3 < <(sed -n 4p $O/nodes)
if [ -z "$N1" ]; then echo "input: no uinput devices"; cat $O/uinput.log; exit 1; fi
ln -s /run/ahl/evdev/${N2##*/} $O/dev/input/event-ahl2
ln -s /run/ahl/evdev/${N3##*/} $O/dev/input/event-ahl3   # the motion sensor
ln -s /run/ahl/evdev/${N0##*/} $O/dev/input/event-ahl0
# pad 0 in a fake /sys: the device's directory has a battery (power_supply) and two lights (leds: player id, RGB)
D=$O/sys/devices/pad0; mkdir -p $D/input/input0/event0 $D/power_supply/pad-battery $O/sys/dev/char
echo 57 > $D/power_supply/pad-battery/capacity; echo Discharging > $D/power_supply/pad-battery/status; echo Device > $D/power_supply/pad-battery/scope; echo Battery > $D/power_supply/pad-battery/type
for l in pad0:white:player{1,2,3,4} pad0:rgb:indicator; do mkdir -p $D/leds/$l; echo 0 > $D/leds/$l/brightness; echo 255 > $D/leds/$l/max_brightness; done
echo "red green blue" > $D/leds/pad0:rgb:indicator/multi_index; echo "0 0 0" > $D/leds/pad0:rgb:indicator/multi_intensity
ln -s ../../devices/pad0/input/input0/event0 $O/sys/dev/char/$(( 16#$(stat -c %t $N0) )):$(( 16#$(stat -c %T $N0) ))
# what the broker sorts the nodes by (ahl.Input: sysfs, the node not opened): pad 0 its name and capabilities as the
# kernel has them, pads 1 and 2 the kernel's own sysfs (the broker's /run/ahl/sys)
rd() { echo $(( 16#$(stat -c %t $1) )):$(( 16#$(stat -c %T $1) )); }
cp -r /sys/dev/char/$(rd $N0)/device/{name,capabilities} $D/input/input0/; ln -s .. $D/input/input0/event0/device
for n in $N1 $N2 $N3; do ln -s /run/ahl/sys/dev/char/$(rd $n) $O/sys/dev/char/$(rd $n); done
export AHL_INPUT=$O/dev/input AHL_INPUT_NODES="$N0 $N1 $N2 $N3" AHL_SYSFS=$O/sys
# while the app runs (gui.sh, after its first frame): hotplug and events
cat > $O/drive.sh <<EOF
L=\$2; c() { echo "\$*" > $O/ctl; sleep 0.15; }
w() { for i in \$(seq 50); do grep -q "\$1" \$L && return; sleep 0.1; done; echo "timeout: \$1"; }
w 'PAD list.*ahl test gamepad"'
ln -s /run/ahl/evdev/${N1##*/} $O/dev/input/event-ahl1; w 'PAD added'
c 0 key 304 1; c 0 key 304 0; c 0 abs 0 32767; c 0 abs 0 0; c 0 abs 2 255; c 0 abs 2 0; c 0 abs 3 -32768; c 0 abs 3 0
w 'PAD sensor listening'; c 3 abs 0 4096 1 0 2 -8192; c 3 abs 0 0 1 4096 2 0
c 0 abs 16 1; c 0 abs 16 0
c 1 key 304 1; c 1 key 304 0; c 1 abs 2 255; c 1 abs 2 0; c 1 abs 3 -32768; c 1 abs 3 0
w 'PAD cancelled'; sleep 0.5
(cd $D/leds; echo player \$(cat pad0:white:player{1,2,3,4}/brightness | tr '\\n' ' ') rgb \$(cat pad0:rgb:indicator/multi_intensity) \$(cat pad0:rgb:indicator/brightness)) > $O/leds.txt
sleep 0.5; rm $O/dev/input/event-ahl1; w 'PAD removed'
EOF
AHL_GUI_DRIVE="bash $O/drive.sh" bash $B/gui.sh $T $O/gui $B/gamepad.apk io.github.jimbambuli.ahl.gamepad 10130 "" > $O/gui.txt 2>&1
# the same pad 0 to a native app (NativeActivity, AInputQueue)
cat > $O/drive2.sh <<EOF
c() { echo "\$*" > $O/ctl; sleep 0.15; }
sleep 1
c 0 key 304 1; c 0 key 304 0; c 0 abs 0 32767; c 0 abs 0 0; c 0 abs 2 255; c 0 abs 2 0; c 0 abs 16 1; c 0 abs 16 0; sleep 0.5
EOF
AHL_HWUI_RENDERER=skiagl AHL_GUI_DRIVE="bash $O/drive2.sh" bash $B/gui.sh $T $O/native $B/nattest.apk io.github.jimbambuli.ahl.nattest 10151 "" > $O/native.txt 2>&1
echo quit >&7; exec 7>&-; wait $UP; cat $O/uinput.log
A=$O/gui/app.log BL=$O/gui/broker.log; ok=0
# the reader's ids of the pads (InputReader numbers the devices in the order EventHub reports them)
P0=$(grep -oE '\[[0-9]+ "ahl test gamepad" 045e:028e' $BL | head -1 | grep -oE '^.[0-9]+' | tr -d '[')
P1=$(grep -oE 'PAD added id [0-9]+ "ahl test gamepad generic"' $A | head -1 | grep -oE '[0-9]+' | head -1)
: ${P0:=none} ${P1:=none}   # not found: the checks of that pad fail
chk() { local f=$1; shift; if grep -qE "$1" $f; then echo "ok   $2"; else echo "FAIL $2   ($1)"; ok=1; fi; }
{
chk $BL "input: devices .*\[$P0 \"ahl test gamepad\" 045e:028e" "broker InputReader: pad 0"
chk $BL 'wlfocus: uid 10130 got the keyboard' "focus as the broker sees it (the compositor's wl_keyboard.enter on the app's connection)"
chk $A "PAD list id $P0 \"ahl test gamepad\" 045e:028e desc [0-9a-f]{40} sources 0x1000511 gamepad=true joystick=true controller 1 external true kbdtype 1 A=true" "device list: Xbox pad"
chk $A "PAD list id $P0 .* X\[-1.000..1.000 flat 0.1250 fuzz 0.0005\]" "Xbox X range: flat 4096 from its .kl"
chk $A "PAD list id $P0 .* LTRIGGER\[0.000..1.000 flat 0.0000" "Xbox ABS_Z as LTRIGGER 0..1"
chk $A "PAD added id [0-9]+ \"ahl test gamepad generic\" 1209:7a77 .* controller 2 .* X\[-1.000..1.000 flat 0.0039" "hotplug added: generic pad (Generic.kl, flat from evdev)"
chk $A "PAD key down KEYCODE_BUTTON_A scan 304 dev $P0 source 0x501 flags 0x8" "key BUTTON_A down (gamepad source, FLAG_FROM_SYSTEM)"
chk $A "PAD key up KEYCODE_BUTTON_A scan 304 dev $P0" "key BUTTON_A up"
chk $A "PAD motion ACTION_MOVE dev $P0 source 0x1000010 X=1.000" "joystick X=1.0 (normalised)"
chk $A "PAD motion ACTION_MOVE dev $P0 source 0x1000010 .*LTRIGGER=1.000" "Xbox ABS_Z -> LTRIGGER 1.0"
chk $A "PAD motion ACTION_MOVE dev $P0 source 0x1000010( .*)? Z=-1.000" "Xbox ABS_RX -> Z -1.0"
chk $A "PAD motion ACTION_MOVE dev $P0 source 0x1000010 .*HAT_X=1.000" "HAT_X 1.0"
chk $A 'PAD sensor id [0-9]+ ".*" type 1$' "sensors of an input device: the motion node's accelerometer (InputSensorInfo)"
chk $A 'PAD sensor listening true' "... enabled through the broker's reader (one listener per process)"
chk $A 'PAD sensor event type 1 x [0-9.-]+ y [0-9.-]+ z -[1-9]' "... its events (z negative as sent)"
chk $A 'PAD key down KEYCODE_DPAD_RIGHT' "DPAD_RIGHT synthesised by ViewRootImpl from the joystick"
chk $A "PAD key down KEYCODE_BUTTON_A scan 304 dev $P1" "generic pad BUTTON_A"
chk $A "PAD motion ACTION_MOVE dev $P1 source 0x1000010( .*)? Z=1.000" "generic ABS_Z -> Z 1.0"
chk $A "PAD motion ACTION_MOVE dev $P1 source 0x1000010 .*RX=-1.000" "generic ABS_RX -> RX -1.0"
chk $A "PAD removed id $P1" "hotplug removed"
N=$O/native/app.log
chk $N 'NAT key down code 96 scan 304 .* source 501 flags 8' "native app: BUTTON_A"
chk $N 'NAT motion action 2 source 1000010 .* axes 1.00,0.00,0.00,0.00' "native app: joystick X"
chk $N 'NAT motion action 2 source 1000010 .* axes 0.00,0.00,1.00,0.00' "native app: LTRIGGER"
chk $N 'NAT motion action 2 source 1000010 .* axes 0.00,0.00,0.00,1.00' "native app: HAT_X"
chk $A "PAD vibrators id $P0 \[0, 1\] default true amplitude true" "rumble: two vibrators"
chk $O/uinput.log 'ff 0 strong 32768 weak 32768 ms 300' "rumble: one shot with amplitude 128"
chk $O/uinput.log 'ff 0 strong 65280 weak 16384 ms 200' "rumble: stereo (strong, weak)"
chk $O/uinput.log 'ff 0 stop' "rumble: cancel"
chk $A 'PAD lights ( \\[[^]]*type 1000[12] [^]]*\\])*' "lights: player id and RGB"
chk $A 'PAD battery present true capacity 0.57 status 3' "battery"
chk $O/leds.txt 'player 025500 rgb 255 128 0 255' "lights set"
chk $A 'PAD system vibrator true amplitude true' "a device that only vibrates is the system vibrator"
chk $O/uinput.log 'ff 2 strong 49152 weak 49152 ms 120' "system vibrator vibrates"
} > $O/summary.txt
cat $O/summary.txt
exit $ok
