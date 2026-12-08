#!/bin/bash
# Smoke test "bt": Bluetooth on a fake BlueZ (btfake.py on its own bus as the system bus), apps io.github.jimbambuli.ahl.bt (targetSdk 36,
# neverForLocation), .bt2 (without it), .bt3 (targetSdk 30) in a private headless KWin
#   main    state, discovery, LE scans, bonding, GATT client and server, advertising, RFCOMM, profiles, broadcasts
#   rights  without permissions; location for scans; old permissions
#   two     two apps at once, one ends in the middle of a scan and of GATT, then the other; scan with a PendingIntent
#   fail    adapter off and on, BlueZ ends and comes back, a device that never appears, no BlueZ
#   ask     ACTION_REQUEST_ENABLE: the user is asked
#   prof    LE audio, coordinated set, hearing aid (support, state, group, broadcasts), the HID device role (a host's requests)
# usage: bt.sh TREE OUTDIR [PART...]   env AHL_BOX as gui.sh (flatpak/fprun.sh: inside the Flatpak)   exit 0 if all pass; OUTDIR/summary.txt
T=$(readlink -f $1); O=$2; shift 2; PARTS=${*:-main rights two fail ask prof}
[ -d $O ] && weg $O > /dev/null; mkdir -p $O; O=$(readlink -f $O); B=$(readlink -f $T/broker); G=$(cd $(dirname $0) && pwd -P); : > $O/summary.txt
export AHL_A=$(readlink -f $T/art) AHL_S=$(readlink -f $T/system) AHL_B=$B AHL_J=$(readlink -f $T/java) AHL_N=$(readlink -f $T/own)
export AHL_BIO=$(readlink -f $T/bionic) AHL_DGT=$(readlink -f $T/digitalis)
P=android.permission; ALL="$P.BLUETOOTH_SCAN=granted $P.BLUETOOTH_CONNECT=granted $P.BLUETOOTH_ADVERTISE=granted"; LOC="$P.ACCESS_FINE_LOCATION=granted $P.ACCESS_COARSE_LOCATION=granted"
chk() { local f=$1; shift; if grep -qE -- "$1" $f 2>/dev/null; then echo "ok   $2"; else echo "FAIL $2   ($1)"; fi >> $O/summary.txt; }
no() { local f=$1; shift; if grep -qE -- "$1" $f 2>/dev/null; then echo "FAIL $2   ($(grep -E -- "$1" $f | head -1))"; else echo "ok   $2"; fi >> $O/summary.txt; }

# run NAME "PERMS of bt" "PERMS of bt2" "PERMS of bt3", body on stdin ($L $L2 $L3 logs, F fake's log; am N CMD, c FAKECMD, has SECONDS PATTERN FILE, hasn COUNT SECONDS PATTERN FILE)
run() {
  local D=$O/$1 n; mkdir -p $D/run $D/reg $D/home $D/xdg; chmod 700 $D/xdg
  for n in "" 2 3; do mkdir -p $D/reg/io.github.jimbambuli.ahl.bt$n; cp $B/bt$n.apk $D/reg/io.github.jimbambuli.ahl.bt$n/base.apk; done
  mkdir -p $D/reg/com.android.companiondevicemanager; cp $T/system/app/CompanionDeviceManager.apk $D/reg/com.android.companiondevicemanager/base.apk   # the companion device dialogs
  # the permission controller, which CompanionDeviceManagerService needs at its start, as on every device
  mkdir -p $D/reg/com.android.permissioncontroller; cp $T/system/priv-app/PermissionController.apk $D/reg/com.android.permissioncontroller/base.apk
  printf '%s\n' "com.android.permissioncontroller 10062 priv" "com.android.companiondevicemanager 10073 priv" "io.github.jimbambuli.ahl.bt 10160 started $2" "io.github.jimbambuli.ahl.bt2 10161 $3" "io.github.jimbambuli.ahl.bt3 10162 $4" > $D/reg/packages.conf
  mkfifo $D/ctl
  { cat <<IN
D=$D; B=$B; export AHL_RUN=$D/run AHL_REG=$D/reg HOME=$D/home XDG_RUNTIME_DIR=$D/xdg XDG_DATA_HOME=$D/home/d XDG_CONFIG_HOME=$D/home/c XDG_CACHE_HOME=$D/home/k LANG=C.UTF-8 QT_QPA_PLATFORM=wayland
unset PULSE_SERVER DISPLAY AHL_PULSE AHL_INPUT AHL_PIPEWIRE AHL_DESKTOP_DATA
kwin_wayland --virtual --no-lockscreen --socket ahl > $D/kwin.log 2>&1 & KP=\$!
for i in \$(seq 50); do [ -S $D/xdg/ahl ] && break; sleep 0.2; done; export WAYLAND_DISPLAY=ahl AHL_HWUI_RENDERER=skiagl
python3 -I $G/btfake.py $D/sysbus < $D/ctl > $D/fake.log 2>&1 & FP=\$!
exec 7> $D/ctl; F=$D/fake.log BL=$D/broker.log L=$D/log/io.github.jimbambuli.ahl.bt.log L2=$D/log/io.github.jimbambuli.ahl.bt2.log L3=$D/log/io.github.jimbambuli.ahl.bt3.log
# the fake owns its names before the broker probes the host (L1-1 dev under load: python ready after 8 s, no modem)
for i in \$(seq 300); do grep -q '^bus ' \$F && break; sleep 0.1; done
export AHL_SYSTEM_BUS=unix:path=$D/sysbus
broker() { ${AHL_BOX:-bash $B/box.sh} broker 2> \$BL & BP=\$!; for i in \$(seq 300); do grep -q 'broker: serving /' \$BL && break; sleep 0.1; done; }
am() { AHL_AM_URL=\$2 ${AHL_BOX:-bash $B/box.sh} am io.github.jimbambuli.ahl.bt\$1 1 2>> $D/am.log; }
c() { echo "\$*" >&7; }
# ART's thread dump of the broker into its log on the first wait that times out of a broker, for the cause (as dev.sh)
dump() { local vm n; vm=\$(grep -ao 'broker pid [0-9]*' \$BL | tail -1 | cut -d' ' -f3); [ -n "\$vm" ] && [ "\$vm" != "\$DUMPED" ] || return; DUMPED=\$vm
  n=\$(grep -ac -- '----- end ' \$BL); kill -QUIT \$vm 2>/dev/null; for i in \$(seq 300); do [ \$(grep -ac -- '----- end ' \$BL) -gt \$n ] && break; sleep 0.1; done; }
has() { for i in \$(seq \$((\$1 * 10))); do grep -qE "\$2" \$3 2>/dev/null && return 0; sleep 0.1; done; echo "timeout: \$2"; dump; return 1; }
hasn() { for i in \$(seq \$((\$2 * 10))); do [ \$(grep -cE "\$3" \$4 2>/dev/null) -ge \$1 ] && return 0; sleep 0.1; done; echo "timeout: \$3 (\$1 times)"; return 1; }   # hasn COUNT SECONDS PATTERN FILE
st() { c state; sleep 0.5; echo "\$1 \$(grep '^state' \$F | tail -1)"; }
broker
IN
    cat; echo 'kill $BP 2>/dev/null; wait $BP; kill $FP $KP 2>/dev/null; exec 7>&-; wait'; } > $D/inner.sh
  nice -n 19 ionice -c3 timeout 200 dbus-run-session --config-file=$T/data/bus.conf -- bash $D/inner.sh > $D/out.txt 2>&1
}
LE=/org/bluez/hci0/dev_C0_00_00_00_00_01 EAR=/org/bluez/hci0/dev_C0_00_00_00_00_05 AID=/org/bluez/hci0/dev_C0_00_00_00_00_06 CL=/org/bluez/hci0/dev_00_00_00_00_00_02 AD='set /org/bluez/hci0 org.bluez.Adapter1'

main() {
  run main "$ALL" "" "" <<IN
am "" state,recv,disc; has 15 'done disc' \$L; has 20 'recv DISCOVERY_FINISHED' \$L
am "" scan; has 10 'BT scan C0' \$L; am "" scanstop; has 5 'done scanstop' \$L; sleep 0.5; st scanned
c reject; am "" bond; has 8 'recv BOND_STATE_CHANGED .* 11 10' \$L; am "" bond; has 8 'recv BOND_STATE_CHANGED .* 11 12' \$L
am "" unbond; has 8 'recv BOND_STATE_CHANGED .* 12 10' \$L
am "" gatt; has 30 'done gatt\$' \$L; sleep 1; st gatt
am "" spp; has 15 'done spp\$' \$L; am "" sppfail; has 15 'done sppfail' \$L; sleep 0.5; st spp
am "" srv; has 8 'srv listening' \$L; c incoming 12345678-0000-4000-8000-000000000001 eins; has 8 'srv .* eins' \$L; c incoming 12345678-0000-4000-8000-000000000001 zwei; has 8 'srv closed' \$L; sleep 0.5; st srv
am "" adv; has 8 'adv started' \$L; st adv; am "" advstop; has 8 'done advstop' \$L; sleep 0.5; st advstop
am "" server; has 8 'server added' \$L; c link $LE true; has 8 'server state C0.* 2' \$L
for x in read desc write command offset notify; do c central \$x; sleep 0.4; done; has 5 'server sent' \$L; sleep 0.5
c link $LE false; has 5 'server state C0.* 0' \$L
c link $CL true; has 8 'recv CONNECTION_STATE_CHANGED a2dp .* 0 2' \$L; am "" state; sleep 2; c link $CL false; has 8 'recv CONNECTION_STATE_CHANGED a2dp .* 2 0' \$L
c $AD Alias "'Neu'"; has 5 'recv LOCAL_NAME' \$L; c $AD Discoverable true; has 5 'recv SCAN_MODE' \$L
IN
  local L=$O/main/log/io.github.jimbambuli.ahl.bt.log F=$O/main/fake.log U=$O/main/out.txt
  chk $L 'BT features true true adapter true' "features, adapter"
  chk $L 'BT state 12 enabled true' "state on"
  chk $L 'BT permission BLUETOOTH_SCAN granted true neverForLocation true' "neverForLocation in PackageInfo"
  chk $L 'BT try name = Rechner' "adapter name"
  chk $L 'BT try address = 02:00:00:00:00:00' "own address hidden"
  chk $L 'BT try bonded = \[C0:00:00:00:00:01 Puls type 2 class 1f00 bond 12 uuids 1\]|BT try bonded = \[.*C0:00:00:00:00:01 Puls type 2 .* bond 12 uuids 1\]' "bonded devices"
  chk $L 'BT try le = true 2m true coded false batch false max 251' "LE abilities"
  chk $L 'BT startDiscovery true' "startDiscovery"
  chk $F "SetDiscoveryFilter .*'auto'" "discovery with both transports"
  chk $L 'BT recv DISCOVERY_STARTED' "DISCOVERY_STARTED"
  chk $L 'BT recv FOUND 00:00:00:00:00:02 name Kopfhörer rssi -7[01] class 240404' "FOUND (classic)"
  chk $L 'BT recv FOUND C0:00:00:00:00:03 name Fremd rssi -80' "FOUND (LE, new)"
  chk $L 'BT recv DISCOVERY_FINISHED' "DISCOVERY_FINISHED"
  chk $L 'BT scan C0:00:00:00:00:01 rssi -6[01] name Puls uuids \[0000180d-.*\] manufacturer \[1, 2, 3\] data \[9\] type 1 legacy true' "LE scan result with its record"
  no $L 'BT scan C0:00:00:00:00:03' "scan filter"
  no $L 'BT scan C0:00:00:00:00:04' "neverForLocation: no beacons"
  chk $U 'scanned state discovery 0' "scan stopped in BlueZ"
  chk $L 'recv BOND_STATE_CHANGED 00:00:00:00:00:02 10 11$' "bonding"
  chk $L 'recv BOND_STATE_CHANGED 00:00:00:00:00:02 11 10 2' "bonding refused by the user"
  chk $L 'recv BOND_STATE_CHANGED 00:00:00:00:00:02 11 12' "bonded"
  chk $L 'recv BOND_STATE_CHANGED 00:00:00:00:00:02 12 10 9' "bond removed"
  for x in 'state 0 2' 'services 0 3' 'properties 18 14' 'mtu 185 0' 'read alt 0' 'write 0' 'read neu 0' 'read cmd 0' 'read  15' 'rssi ' 'descriptor 0' 'notifications true' 'state 0 0'; do chk $L "BT gatt $x" "GATT client: $x"; done
  chk $F "WriteValue .*'type': 'command'" "write without response"
  chk $L 'BT gatt reconnect after [0-9]+ refusals' "GATT client: connect() again after a disconnect"
  chk $L 'BT try restricted = SecurityException' "FIDO attributes are restricted"
  chk $L 'BT notify 00002a37-.* \[0, (130|131)\]|BT notify 00002a37' "notification"
  chk $U "gatt state discovery 0 notify 0 .* connected \[\]" "GATT link and subscription closed"
  chk $L 'BT spp HALLO connected true to 00:00:00:00:00:02' "RFCOMM client"
  chk $L 'BT spp (eof|end)' "RFCOMM closed by the peer"
  chk $L 'BT spp IOException .*(read failed|-1)' "RFCOMM without such a service"
  chk $U 'spp state .* profiles 0' "profiles unregistered"
  chk $L 'BT srv 00:00:00:00:00:02 eins' "RFCOMM server"
  chk $L 'BT srv 00:00:00:00:00:02 zwei' "RFCOMM server, second connection"
  chk $F 'peer got antwort1' "RFCOMM server answers"
  chk $U 'srv state .* profiles 0' "server closed"
  chk $L 'BT adv started' "advertising"
  chk $F "advertisement .*'Includes', \['local-name'\].*'ManufacturerData', \{4660: \[7, 8\]\}.*'ServiceUUIDs', \['0000180d" "advertisement data"
  chk $U 'adv state .* adverts 1' "advertised"
  chk $U 'advstop state .* adverts 0' "advertising stopped"
  chk $L 'BT server true true' "GATT server"
  chk $L 'BT server added 0 true' "service added"
  chk $F "application .*'Flags': \['read', 'write', 'notify'\]" "service in BlueZ"
  chk $L 'BT server state C0:00:00:00:00:01 2' "server: central connected"
  chk $F 'central read b.wert' "server: read"
  chk $F 'central desc b.text' "server: descriptor"
  chk $L 'BT server write hin response true' "server: write"
  chk $L 'BT server write weg response false' "server: write without response"
  chk $F 'central offset .*InvalidOffset' "server: error"
  chk $L 'BT server config true \[1, 0\]' "server: subscription"
  chk $F "central notified \{'Value': \[42\]\}" "server: notification"
  chk $L 'BT recv ACL_CONNECTED 00:00:00:00:00:02' "ACL_CONNECTED"
  chk $L 'BT manifest io.github.jimbambuli.ahl.bt .*ACL_CONNECTED' "ACL_CONNECTED for a manifest receiver"
  no $L 'BT manifest io.github.jimbambuli.ahl.bt .*BOND_STATE' "BOND_STATE_CHANGED not for manifest receivers of API 26+"
  chk $L 'BT recv ACL_DISCONNECTED 00:00:00:00:00:02' "ACL_DISCONNECTED"
  chk $L 'BT recv CONNECTION_STATE_CHANGED headset 00:00:00:00:00:02 0 2' "headset connected"
  chk $L 'BT try profile 2 = \[00:00:00:00:00:02\] playing true' "A2DP proxy"
  chk $L 'BT try profile 1 = \[00:00:00:00:00:02\]' "headset proxy"
  chk $L 'BT recv LOCAL_NAME_CHANGED' "LOCAL_NAME_CHANGED"
  chk $L 'BT recv SCAN_MODE_CHANGED' "SCAN_MODE_CHANGED"
  no $L 'FAILED|FATAL' "no failure"
  no $O/main/broker.log 'UNIMPLEMENTED|bluetooth: .*Exception|FATAL' "no unimplemented call"
}

rights() {
  run rights "" "$ALL" "$LOC" <<IN
am "" state,perm; has 20 'done perm' \$L; st none
am 2 recv,scan,disc,3000,scanstop,state; has 20 'done state' \$L2
am 3 state,recv,scan,disc,4000,scanstop,scan,200,scanstop,scan,200,scanstop,scan,200,scanstop,scan,200,scanstop,scan,200,legacy; has 20 'recv FOUND' \$L3; has 15 'done legacy' \$L3
IN
  local D=$O/rights; local L=$D/log/io.github.jimbambuli.ahl.bt.log
  for x in getName bonded startDiscovery isDiscovering scan gatt bond server; do chk $L "BT try $x = SecurityException" "without permission: $x"; done
  chk $L 'BT try listen = (IOException|SecurityException)' "without permission: listen"
  chk $L 'BT try socket = SecurityException' "without permission: socket"
  chk $L 'BT try advertise = SecurityException' "without permission: advertise"
  chk $L 'BT try socket 0 = ErrnoException .*EAFNOSUPPORT' "no Bluetooth socket (L2CAP) past the broker"
  chk $L 'BT try socket 3 = ErrnoException .*EAFNOSUPPORT' "... (RFCOMM)"
  chk $L 'BT state 12' "the state needs none"
  chk $D/out.txt 'none state discovery 0 notify 0 adverts 0 profiles 0' "nothing reached BlueZ"
  L=$D/log/io.github.jimbambuli.ahl.bt2.log
  chk $L 'BT startDiscovery false' "API 31+ without neverForLocation: no discovery without the location"
  no $L 'BT (scan C0|recv FOUND)' "... and no scan results"
  chk $L 'BT permission BLUETOOTH_SCAN granted true neverForLocation false' "not neverForLocation"
  L=$D/log/io.github.jimbambuli.ahl.bt3.log
  chk $L 'BT permission BLUETOOTH_CONNECT granted true' "targetSdk 30: BLUETOOTH gives BLUETOOTH_CONNECT"
  chk $L 'BT startDiscovery true' "targetSdk 30 with location: discovery"
  chk $L 'BT scan C0:00:00:00:00:01' "... scan results"
  chk $L 'BT scan C0:00:00:00:00:04' "... beacons too"
  chk $D/broker.log 'io.github.jimbambuli.ahl.bt3 is scanning too frequently' "more than 5 scans in 30 s: SCANNING_TOO_FREQUENTLY"
  chk $L 'BT recv FOUND 00:00:00:00:00:02' "... FOUND"
  chk $L 'BT legacy enable true disable true' "targetSdk 30: enable() and disable()"
}

two() {
  run two "$ALL" "$ALL $LOC" "$ALL" <<IN
am "" scan,gattkeep; has 15 'done gattkeep' \$L; am 2 scan,recv,gattkeep; has 15 'done gattkeep' \$L2; has 5 'BT notify' \$L2; has 5 'BT scan C0' \$L2; st both
am "" kill; has 8 'process io.github.jimbambuli.ahl.bt pid .* ended' \$BL; sleep 1.5; n=\$(grep -c 'notify count' \$L2); sleep 4; echo "more \$((\$(grep -c 'notify count' \$L2) - n))"; st one
am 2 kill; has 8 'process io.github.jimbambuli.ahl.bt2 pid .* ended' \$BL; sleep 1; st gone; has 5 'client . gone' \$F
am "" adv,server,scanpi,srv; has 10 'srv listening' \$L; has 10 'server added' \$L; st all; has 8 'pending scan' \$L; am "" kill; sleep 2; st killed
am "" pistop,kill; sleep 2; st end
IN
  local D=$O/two; local L=$D/log/io.github.jimbambuli.ahl.bt.log L2=$D/log/io.github.jimbambuli.ahl.bt2.log U=$O/two/out.txt
  chk $U 'both state discovery 1 notify 1 .*01' "two apps share discovery, link and subscription"
  chk $L 'BT notify 00002a37' "the first gets notifications"
  chk $L2 'BT notify 00002a37' "the second gets notifications"
  chk $L2 'BT scan C0:00:00:00:00:01' "the second gets scan results (location)"
  chk $U 'more [1-9]' "one ends: the other goes on"
  chk $U 'one state discovery 1 notify 1 .*01' "... what it uses stays"
  chk $U "gone state discovery 0 notify 0 .* connected \[\]" "both ended: nothing is left in BlueZ"
  chk $D/fake.log 'client . gone' "... and the connection is closed"
  chk $U 'all state discovery 1 .* adverts 1 profiles 1 apps 1' "advertising, server socket, GATT server, pending scan"
  chk $U 'killed state discovery 1 .* adverts 0 profiles 0 apps 0' "killed: only the pending scan stays"
  chk $L 'BT pending scan pid .* C0:00:00:00:00:0[13] rssi' "scan with a PendingIntent"
  chk $U 'end state discovery 0' "pending scan stopped"
  if [ $(grep -c 'BT pending scan pid' $L) -ge 2 ]; then echo "ok   results start the app again"; else echo "FAIL results start the app again"; fi >> $O/summary.txt
}

fail() {
  run fail "$ALL" "" "" <<IN
am "" recv,scan,gattkeep,gattgone; has 15 'done gattkeep' \$L; has 40 'gatt gone' \$L
c die; has 8 'kept state' \$L; has 8 'recv STATE_CHANGED 13 10' \$L; am "" state; has 8 'BT state 10' \$L
c back; has 8 'recv STATE_CHANGED 11 12' \$L; n=\$(grep -c 'BT state 12' \$L); am "" state,scan; sleep 2; echo "again \$((\$(grep -c 'BT state 12' \$L) - n)) scans \$(grep -c 'BT scan C0' \$L)"
c $AD Powered false; sleep 1.5; st off; c $AD Powered true; sleep 1; am "" scan,adv; has 8 'adv started' \$L; st on
kill \$BP; wait \$BP; kill \$FP; wait \$FP; BL=$O/fail/broker2.log; exec 7>&-
dbus-daemon --session --nofork --address=unix:path=$O/fail/empty & EP=\$!; sleep 0.5; export AHL_SYSTEM_BUS=unix:path=$O/fail/empty; broker
L0=\$(wc -l < \$L); am "" state; has 15 'adapter false' \$L; tail -n +\$L0 \$L | grep 'BT features' | sed 's/^/none /'; kill \$EP
IN
  local D=$O/fail; local L=$D/log/io.github.jimbambuli.ahl.bt.log U=$O/fail/out.txt
  chk $L 'BT kept state 22 0' "BlueZ ends: GATT disconnected"
  chk $L 'BT recv STATE_CHANGED 13 10' "... STATE_OFF"
  chk $L 'BT state 10 enabled false' "... the adapter is off"
  chk $L 'BT recv STATE_CHANGED 11 12' "BlueZ is back: STATE_ON"
  chk $U 'again 1 scans [2-9]' "... and works again"
  chk $U 'off state discovery 0' "switched off: scan ended"
  chk $U 'on state discovery 1 .* adverts 1' "switched on again"
  chk $L 'BT gatt gone (133|22|8) 0|BT gatt null' "a device that never appears"
  chk $U 'none .*BT features false false adapter false' "no BlueZ: no adapter"
  no $D/broker.log 'FATAL|bluetooth: .*Exception' "no failure"
}

ask() {
  mkdir -p $O/ask; mkfifo $O/ask.ctl
  python3 -I $G/btfake.py $O/ask.bus < $O/ask.ctl > $O/ask.log 2>&1 & local FP=$!; exec 8> $O/ask.ctl; sleep 1; echo "$AD Powered false" >&8
  AHL_SYSTEM_BUS=unix:path=$O/ask.bus AHL_SYSAPPS=1 AHL_AM_URL=recv,enable AHL_HWUI_RENDERER=skiagl bash $G/gui.sh $T $O/ask $B/bt.apk io.github.jimbambuli.ahl.bt 10160 "$ALL" "waitlog:BT done enable" wait:4 \
    app:io.github.jimbambuli.apkstarter.desktop "click:Allow" app:io.github.jimbambuli.ahl.bt "waitlog:BT result 1 -1" > $O/ask.txt 2>&1
  kill $FP; exec 8>&-
  chk $O/ask/app.log 'BT result 1 -1' "ACTION_REQUEST_ENABLE: the user allows it"
  chk $O/ask.log 'Set /org/bluez/hci0 Powered True' "... switched on"
}

prof() {
  run prof "$ALL" "" "" <<IN
am "" recv,le; has 15 'done le' \$L
c link $EAR true; has 8 'recv CONNECTION_STATE_CHANGED leaudio C0:00:00:00:00:05 0 2' \$L; c link $AID true; has 8 'recv CONNECTION_STATE_CHANGED hearingaid C0:00:00:00:00:06 0 2' \$L
am "" le; hasn 2 15 'done le\$' \$L; c link $EAR false; has 8 'recv CONNECTION_STATE_CHANGED leaudio C0:00:00:00:00:05 2 0' \$L
am "" hid; has 8 'hid app true' \$L; c hid; has 8 'hid state 00:00:00:00:00:02 2' \$L; has 8 'hid data' \$L; sleep 1; c hidunplug; has 8 'hid unplug' \$L
am "" hidend; has 8 'hid app false' \$L; sleep 0.5; c state; sleep 0.5
am "" vdm,cdm; has 10 'cdm pending' \$L; has 10 'StartDiscovery' \$F; sleep 1
IN
  local L=$O/prof/log/io.github.jimbambuli.ahl.bt.log F=$O/prof/fake.log
  chk $L 'BT le supported 10 source 11 assistant 11' "LE audio supported as BlueZ's media UUIDs say"
  chk $L 'BT try leaudio = \[\]' "LE audio: none connected"
  chk $L 'BT try leaudio = \[C0:00:00:00:00:05 group 1 lead C0:00:00:00:00:05 state 2\]' "LE audio: connected, its set as the group"
  chk $L 'BT try hearingaid = \[C0:00:00:00:00:06\]' "hearing aid connected"
  chk $L 'BT try profilestate le = 2' "LE audio profile state"
  chk $L 'recv CONNECTION_STATE_CHANGED leaudio C0:00:00:00:00:05 2 0' "LE audio disconnected"
  chk $F "RegisterProfile .*00001124-0000-1000-8000-00805f9b34fb.*'PSM': 17.*ServiceRecord" "HID device: SDP record on PSM 17"
  chk $F "RegisterProfile .*'PSM': 19" "HID device: interrupt channel"
  chk $L 'BT hid state 00:00:00:00:00:02 2' "HID device: host connected"
  chk $F 'hid got 19 a10000040000000000' "HID device: input report on the interrupt channel"
  chk $L 'BT hid protocol 0' "HID device: SET_PROTOCOL"
  chk $F 'hid got 17 00' "HID device: handshake"
  chk $L 'BT hid get 1 0 8 reply true' "HID device: GET_REPORT"
  chk $F 'hid got 17 a10000000000000000' "HID device: report replied"
  chk $L 'BT hid data 0 \[2\]' "HID device: output report"
  chk $L 'BT hid unplug 00:00:00:00:00:02' "HID device: virtual cable unplug"
  chk $L 'BT hid unregister true' "HID device: unregistered"
  chk $F 'state discovery .* profiles 0' "HID device: profiles removed"
  chk $L 'BT vdm false id 0' "virtual devices: no manager (no VirtualDeviceManagerService), the default device"
  chk $L 'BT vdm sound' "sound effect with the device policy"
  chk $L 'BT cdm true associations 0' "companion devices: none associated"
  chk $L 'BT cdm pending' "association request: the dialog pending"
  chk $F 'StartDiscovery' "the dialog searches"
}
for p in $PARTS; do if [ -n "$AHL_BOX" ]; then $p; else $p & fi; done; wait   # instances of a Flatpak started at once disturb each other
cat $O/summary.txt
! grep -q '^FAIL' $O/summary.txt
