#!/bin/bash
# Smoke test "hw": the hardware bridges with fake services (hwfake.py on its own bus as the system bus, a fake /sys) and io.github.jimbambuli.ahl.hwtest in gui.sh (private headless KWin, whose output is turned meanwhile).
# usage: hw.sh TREE OUTDIR    exit 0 if every expected line is in the logs (OUTDIR/summary.txt)
trap "" PIPE
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); B=$(readlink -f $T/broker); ok=0
[ -d $O/sys ] && weg $O/sys > /dev/null
IIO=$O/sys/bus/iio/devices/iio:device0; mkdir -p $IIO; rm -f $O/ctl $O/summary.txt $O/sysbus $O/mpris.txt
( cd $IIO; echo ahl-accel > name; echo 0.0098 > in_accel_scale; echo 0 > in_accel_x_raw; echo 100 > in_accel_y_raw; echo -1000 > in_accel_z_raw )
# a Wi-Fi device (FEATURE_WIFI); a USB device (vendor-specific, one interface, two bulk endpoints) as the kernel shows it
mkdir -p $O/sys/class/ieee80211/phy0
U=$O/sys/bus/usb/devices/1-1; mkdir -p $U/1-1:1.0
( cd $U; echo 1 > busnum; echo 2 > devnum; echo AHL > manufacturer; echo Testgerät > product; echo S123 > serial; echo 1 > bConfigurationValue
  printf '\x12\x01\x00\x02\x00\x00\x00\x40\x34\x12\x78\x56\x00\x01\x01\x02\x03\x01\x09\x02\x20\x00\x01\x01\x00\x80\x32\x09\x04\x00\x00\x02\xff\x00\x00\x00\x07\x05\x81\x02\x00\x02\x00\x07\x05\x02\x02\x00\x02\x00' > descriptors
  echo Daten > 1-1:1.0/interface )
mkfifo $O/ctl
python3 -I $B/hwfake.py $O/sysbus < $O/ctl > $O/fake.log 2>&1 &
FP=$!
exec 7> $O/ctl
for i in $(seq 100); do grep -q 'bus ready' $O/fake.log && break; sleep 0.05; done
export AHL_SYSTEM_BUS=unix:path=$O/sysbus AHL_SYSFS=$O/sys
cat > $O/drive.sh <<EOF
L=\$2; c() { echo "\$*" > $O/ctl; }
w() { for i in \$(seq 80); do grep -qE "\$1" \$L && return; sleep 0.1; done; echo "timeout: \$1"; }
w 'HW event 5 120'; c set /net/hadess/SensorProxy net.hadess.SensorProxy LightLevel 300.5; w 'HW event 5 300.5'
echo 500 > $IIO/in_accel_x_raw; w 'HW event 1 -4.90'
w 'HW ndk event'
c set /net/hadess/SensorProxy net.hadess.SensorProxy ProximityNear true; w 'HW unregistered'
w 'HW location network'; c fix 47.0 8.0 30; w 'HW location network 47.0'
w 'HW wifi results after scan'
sh() { bash \$AHL_B/box.sh am cmd cmd "\$@"; }
sh location set-location-enabled false; w 'HW location mode changed: enabled false'; w 'wifi results mode changed'
c fix 48.0 9.0 30; sleep 1; sh location set-location-enabled true; w 'HW location mode changed: enabled true'
c set /org/freedesktop/NetworkManager org.freedesktop.NetworkManager WirelessEnabled false; w 'HW wifi state changed 1'; c set /org/freedesktop/NetworkManager org.freedesktop.NetworkManager WirelessEnabled true; w 'HW wifi state changed 3'
P=org.mpris.MediaPlayer2.io.github.Jimbambuli.ApkStarter.io_github_jimbambuli_ahl_hwtest.instance1; Q=org.mpris.MediaPlayer2.Player
w 'HW media onSkipToNext'
m() { gdbus call --session --dest \$P --object-path /org/mpris/MediaPlayer2 --method "\$@" >> $O/mpris.txt 2>&1; }
m org.freedesktop.DBus.Properties.GetAll org.mpris.MediaPlayer2; m org.freedesktop.DBus.Properties.GetAll \$Q
m \$Q.Play; w 'HW media onPlay'; w 'HW media controller state 3'; m org.freedesktop.DBus.Properties.Get \$Q PlaybackStatus; m \$Q.PlayPause; w 'HW media onPause'
m \$Q.Seek 4000000; w 'HW media onSeekTo'; w 'HW media controller state 2 position 10000'; m org.freedesktop.DBus.Properties.Get \$Q Position
m \$Q.Stop; w 'HW media onStop'; sleep 0.5; m \$Q.Play
kscreen-doctor output.1.rotation.left; w 'HW display changed 0 rotation [13]'; sleep 1
kscreen-doctor output.1.rotation.none; sleep 1
EOF
run() {   # run NAME PERMS [apk abi]
  AHL_GUI_DRIVE="bash $O/drive.sh" bash $B/gui.sh $T $O/$1 $B/hwtest.apk io.github.jimbambuli.ahl.hwtest 10150 "$2" > $O/$1.txt 2>&1
}
# MIDI: a test program's port on the ALSA sequencer (AHL_MIDI); the machine's other ports are only listed, never opened
SE=; if [ -r /dev/snd/seq ] && [ -w /dev/snd/seq ]; then $B/test/seqecho 120 > $O/seqecho.txt 2>&1 & SE=$!; export AHL_MIDI=/dev/snd/seq; fi
run granted "android.permission.ACCESS_FINE_LOCATION=granted android.permission.ACCESS_COARSE_LOCATION=granted"
[ -n "$SE" ] && { kill $SE; wait $SE 2>/dev/null; unset AHL_MIDI; }
A=$O/granted/app.log
run() {   # denied: the same app without the permissions, only until its window is there
  bash $B/gui.sh $T $O/$1 $B/hwtest.apk io.github.jimbambuli.ahl.hwtest 10150 "$2" "waitlog:HW wifi dhcp" > $O/$1.txt 2>&1
}
run denied ""
kill $FP; wait $FP 2>/dev/null; exec 7>&-
N=$O/denied/app.log
chk() { local f=$1; shift; if grep -qE -- "$1" $f; then echo "ok   $2: $(grep -oE -- "$1" $f | head -1 | cut -c1-160)"; else echo "FAIL $2   ($1)"; ok=1; fi; }
{
chk $A 'HW sensor 1 android.sensor.accelerometer "ahl-accel" range 39.2[0-9]* delay 10000..1000000 mode 0' "IIO accelerometer in the list"
chk $A 'HW sensor 8 android.sensor.proximity .* mode 1 wakeup true' "proximity (iio-sensor-proxy) in the list"
chk $A 'HW sensor gyroscope null feature accelerometer true gyroscope false' "no gyroscope, features follow"
chk $A 'HW event 1 -?0.00 -0.98 9.80 accuracy 3' "accelerometer values in m/s2"
chk $A 'HW event 1 -4.90 -0.98 9.80' "accelerometer follows"
chk $A 'HW event 5 300.5' "light changes"
chk $A 'HW event 8 5.0' "proximity far"
chk $A 'HW event 8 0.0' "proximity near"
chk $A 'HW flushed 1' "flush complete"
chk $A 'HW ndk 4 sensors: .*type 5 android.sensor.light.* enable 0' "NDK sensor list"
chk $A 'HW ndk event sensor type 5 value (120.000|300.500)' "NDK event queue"
chk $O/fake.log 'SensorProxy.ClaimProximity' "proximity claimed"
chk $O/fake.log 'SensorProxy.ReleaseProximity' "proximity released when unregistered"
chk $A 'HW display rotation 0 size 1280x800' "display"
chk $A 'HW display changed 0 rotation [13] size 800x1280' "display follows the turned output"
chk $A 'HW location enabled true providers .passive, network, fused. enabled .* feature true' "location providers (no gps)"
chk $A 'HW location gps java.lang.IllegalArgumentException: provider "gps" does not exist' "no gps provider"
chk $A 'HW location network 46.94809 7.44744 accuracy 25 altitude false' "GeoClue position"
chk $A 'HW location last fused 46.94809' "last fused location"
chk $A 'HW location network 47.00000' "GeoClue update"
chk $A 'HW location mode changed: enabled false' "location switched off"
if sed -n '/mode changed: enabled false/,/mode changed: enabled true/p' $A | grep -q 'HW location network'; then echo "FAIL position while location is off"; ok=1; else echo "ok   no position while location is off"; fi
chk $A 'HW location mode changed: enabled true' "location switched on"
chk $O/fake.log 'GeoClue2.Client.Stop' "GeoClue session ended"
chk $N 'HW location denied uid 10150 does not have .*ACCESS_(FINE|COARSE)_LOCATION' "no permission: SecurityException"
chk $A 'HW media controller title Titel ä state 2 volume [0-9]+' "media session and controller"
chk $A 'HW media onSkipToNext' "media key to the session"
chk $O/mpris.txt "'Identity': <'Hwtest'>.*'DesktopEntry': <'io.github.Jimbambuli.ApkStarter.io.github.jimbambuli.ahl.hwtest'>" "MPRIS player"
chk $O/mpris.txt "'PlaybackStatus': <'Paused'>.*'xesam:title': <'Titel ä'>.*'xesam:artist': <\['Künstlerin'\]>.*'mpris:length': <int64 90000000>.*'mpris:artUrl': <'file://.*'CanGoNext': <true>, 'CanGoPrevious': <false>" "MPRIS state and metadata"
chk $A 'HW media onPlay' "MPRIS Play"
chk $O/mpris.txt "<'Playing'>" "MPRIS playing"
chk $A 'HW media onPause' "MPRIS PlayPause"
chk $A 'HW media onSeekTo 10000' "MPRIS Seek"
chk $O/mpris.txt "<int64 10000000>" "MPRIS position"
chk $O/mpris.txt 'ServiceUnknown|NoReply|was not provided' "player gone with the inactive session"
if [ "$(file -b --mime-type "$(grep -oE "file://[^']*" $O/mpris.txt | head -1 | sed 's,file://,,')")" = image/png ]; then echo "ok   MPRIS cover"; else echo "FAIL MPRIS cover"; ok=1; fi
chk $A 'HW wifi info ssid "AHL-Netz" bssid 02:11:22:33:44:01 rssi -52 freq 5180 speed 433 mac 02:00:00:00:00:00' "connection info"
chk $A 'HW wifi results start: .*\[Offenes Netz 02:11:22:33:44:02 -76 2437 \[ESS\] width 2\]' "scan results"
chk $A 'HW wifi results start: .*\[AHL-Netz 02:11:22:33:44:01 -52 5180 \[WPA2-PSK-CCMP-128\]\[RSN-PSK-CCMP-128\]\[ESS\]' "security"
chk $A 'HW wifi startScan true' "startScan"
chk $A 'HW wifi android.net.wifi.SCAN_RESULTS updated true' "scan results broadcast"
chk $A 'HW wifi transport <unknown ssid> -52' "network capabilities: redacted WifiInfo"
chk $A 'HW wifi dhcp 198.51.100.20' "DhcpInfo"
chk $A 'HW wifi state changed 1 enabled false' "WIFI_STATE_CHANGED: radio off"
chk $A 'HW wifi results mode changed:$' "no scan results while location is off"
chk $N 'HW wifi info ssid <unknown ssid> bssid 02:00:00:00:00:00 rssi -52' "no permission: redacted connection info"
chk $N 'HW wifi results start:$' "no permission: no scan results"
chk $N 'HW wifi startScan false' "no permission: no scan"
chk $A 'HW usb 1 devices' "USB device of /sys"
chk $A 'HW usb first /dev/bus/usb/001/002 4660:22136 class 0 AHL Testgerät 1.00 config 1 \[0 255 Daten 129/2/512 2/2/512\] same true' "USB device as UsbHostManager has it"
chk $A 'HW usb permission false open gave null serial refused' "USB: no permission, openDevice null (UsbManager catches the SecurityException), no serial"
chk $A 'HW usb answer granted false device true' "USB permission request answered: not granted"
chk $A 'HW cas plugins 1 f6d8 Clear Key CAS supported true session true other UnsupportedCasException' "MediaCas with the ClearKey plugin of the CAS HAL"
if [ -n "$SE" ]; then
chk $A 'HW midi device ahl-echo type 2 in 1 out 1 port echo' "MIDI: a program's ALSA sequencer port as a device"
chk $O/seqecho.txt 'got type 6 from' "MIDI: an app's note on the port"
chk $A 'HW midi got 90 3d 64' "MIDI: the port's answer to the app"
else echo "skip MIDI: no ALSA sequencer here"; fi
} > $O/summary.txt
cat $O/summary.txt
exit $ok
