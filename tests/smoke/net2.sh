#!/bin/bash
# Smoke test of several networks (headless): the broker and io.github.jimbambuli.ahl.systest (step multinet) in a network namespace of
# their own (unshare -rn) with two networks to a router namespace: eth0 192.0.2.10/24 (default route, metric 100) and
# wlan0 198.51.100.20/24 (default route, metric 600), each with its own DNS server (.53 of its subnet) that answers
# who.test differently; a server behind the router (203.0.113.1/.2) answers with the address a connection came from.
# The fake NetworkManager (nmfake.py, state "both") describes the two as ethernet (default) and metered Wi-Fi.
# A device in the Wi-Fi network announces _ahltest._tcp over mDNS (mdnsfake.py): NsdManager finds it there.
# Nothing of the machine's networks is touched. Apps keep their sandbox and no capabilities (the netd client binds
# sockets with SO_BINDTOIFINDEX, which needs none on a socket not yet bound to an interface).
# usage: net2.sh TREE OUTDIR    exit 0 if the checks pass; OUTDIR/{broker.log,app.log,netsrv.log,summary.txt}
T=$1; O=$2
if [ "$3" != in ]; then
  export AHL_SYSTEM_BUS=unix:path=/nonexistent/system_bus   # never the machine's own
  [ -d $O ] && weg $O > /dev/null
  mkdir -p $O; O=$(readlink -f $O)
  export AHL_A=$(readlink -f $T/art) AHL_S=$(readlink -f $T/system) AHL_B=$(readlink -f $T/broker)
  export AHL_RUN=$O/run AHL_REG=$O/reg LANG=C.UTF-8 HOME=$O/home XDG_RUNTIME_DIR=$O/xdg XDG_CONFIG_HOME=$O/cfg
  export DBUS_SYSTEM_BUS_ADDRESS=unix:path=/nonexistent/system_bus AHL_AM_STEPS=multinet
  P=io.github.jimbambuli.ahl.systest
  mkdir -p $AHL_RUN $AHL_REG/$P $O/xdg $O/home $O/sys/class/ieee80211/phy0; chmod 700 $O/xdg
  export AHL_SYSFS=$O/sys   # a Wi-Fi device of the kernel (HostHardware: FEATURE_WIFI); NetworkManager's wlan0 is it
  cp $AHL_B/systest.apk $AHL_REG/$P/base.apk
  echo "$P 10130" > $AHL_REG/packages.conf
  unset PULSE_SERVER WAYLAND_DISPLAY DISPLAY
  nice -n 19 timeout 120 unshare -rn dbus-run-session --config-file=$(readlink -f $T)/data/bus.conf -- bash $0 $T $O in   # the test's own bus (data/bus.conf): it activates none of the desktop's services
  cp ${AHL_RUN%/*}/log/$P.log $O/app.log 2>/dev/null
  { grep -E '^D broker: net|UNIMPLEMENTED|Exception' $O/broker.log | grep -v Aconfig | head -30; grep -E 'SYS |FATAL|Exception|Caused by' $O/app.log | head -40
    cat $O/net.txt; cat $O/netsrv.log; tail -5 $O/mdns.log; } | cut -c1-300 > $O/summary.txt
  ok() { grep -q "$1" $O/app.log || { echo "FAIL $2" >> $O/summary.txt; r=1; }; }
  r=0
  ok 'SYS multinet networks wifi [0-9]* ethernet [0-9]* default ' "two networks"
  ok 'SYS multinet dns wifi 203.0.113.2 ethernet 203.0.113.1$' "each network's DNS server (Network.getAllByName)"
  ok 'SYS multinet default peer 192.0.2.10$' "an unbound socket over the default network"
  ok 'SYS multinet socket wifi peer 198.51.100.20$' "Network.getSocketFactory/bindSocket: over the Wi-Fi network"
  ok 'SYS multinet rebind allowed peer 192.0.2.10$' "an unconnected socket bound to another network again: over that one (Network.bindSocket allows it, as on Android)"
  ok 'SYS multinet loopback from wifi true$' "a socket of the Wi-Fi network reaches 127.0.0.1 (Android: the local table before the networks' rules)"
  ok 'SYS multinet connection wifi peer 198.51.100.20$' "Network.openConnection: lookup and connection on the Wi-Fi network"
  ok 'SYS multinet process bound true ' "bindProcessToNetwork"
  ok 'SYS multinet process wifi peer 198.51.100.20 lookup 203.0.113.2$' "the process's sockets and lookups on the Wi-Fi network"
  ok 'SYS multinet process none peer 192.0.2.10$' "unbound process: the default network again"
  ok 'SYS multinet request wifi true peer 198.51.100.20$' "requestNetwork Wi-Fi without INTERNET beside the default network"
  ok 'SYS multinet nsd all \[ahl-far@101\] resolved \[/198.51.100.1\]:7000 ethernet \[\] wifi \[ahl-far@101\]' "NsdManager: a device in the Wi-Fi network, found on all networks and on that one"
  ok 'SYS multinet wifi dhcp 198.51.100.20 info 198.51.100.20 ssid .* transport WifiInfo ethernet null$' "WifiManager: the Wi-Fi network's addresses and WifiInfo, though ethernet is the default network"
  ok 'SYS multinet testnet denied .*MANAGE_TEST_NETWORKS' "TestNetworkManager: refused to an app (SecurityException)"
  ok 'SYS multinet wifi saved 0 enable false vpn com.android.vpndialogs/.ConfirmDialog$' "an app (target Q+): no saved networks, no radio switch; VpnService.prepare asks for consent"
  grep FAIL $O/summary.txt
  exit $r
fi
# --- inside: root of a user namespace of our own with its own network namespace; the router in another one
B=$AHL_B P=io.github.jimbambuli.ahl.systest
ip link set lo up
unshare -n sleep 600 & RP=$!
for i in $(seq 50); do [ "$(readlink /proc/$RP/ns/net)" != "$(readlink /proc/self/ns/net)" ] && break; sleep 0.1; done
ip link add eth0 type veth peer name eth0r netns $RP
ip link add wlan0 type veth peer name wlan0r netns $RP
ip addr add 192.0.2.10/24 dev eth0; ip link set eth0 up
ip addr add 198.51.100.20/24 dev wlan0; ip link set wlan0 up
ip route add default via 192.0.2.1 dev eth0 metric 100
ip route add default via 198.51.100.1 dev wlan0 metric 600
nsenter -t $RP -n bash -c 'ip link set lo up; ip addr add 203.0.113.1/32 dev lo; ip addr add 203.0.113.2/32 dev lo
  ip addr add 192.0.2.1/24 dev eth0r; ip addr add 192.0.2.53/24 dev eth0r; ip link set eth0r up
  ip addr add 198.51.100.1/24 dev wlan0r; ip addr add 198.51.100.53/24 dev wlan0r; ip link set wlan0r up'
{ ip -br addr; ip route; } > $O/net.txt
nsenter -t $RP -n python3 -I $B/netsrv.py 192.0.2.53=203.0.113.1 198.51.100.53=203.0.113.2 > $O/netsrv.log 2>&1 & SRV=$!
nsenter -t $RP -n python3 -I $B/mdnsfake.py wlan0r 198.51.100.1 ahl-far > $O/mdns.log 2>&1 & MD=$!   # a device in the Wi-Fi network
python3 -I $B/nmfake.py $O/nm.ctl > $O/nmfake.log 2>&1 & NM=$!
for i in $(seq 50); do grep -q '^bus ' $O/nmfake.log && grep -q serving $O/netsrv.log && break; sleep 0.1; done
export AHL_SYSTEM_BUS=$(sed -n 's/^bus //p' $O/nmfake.log)
echo both > $O/nm.ctl; sleep 1   # ethernet (default) and Wi-Fi beside it
bash $B/box.sh broker 2> $O/broker.log & BP=$!
for i in $(seq 300); do [ -S $AHL_RUN/sock/shell.sock ] && grep -q 'broker: serving /' $O/broker.log && break; kill -0 $BP 2>/dev/null || break; sleep 0.1; done
bash $B/box.sh am $P 1 headless 2> $O/am.log
for i in $(seq 300); do grep -q 'SYS done' ${AHL_RUN%/*}/log/$P.log 2>/dev/null && break; sleep 0.1; done
kill $BP 2>/dev/null; wait $BP 2>/dev/null
kill $NM $SRV $MD $RP 2>/dev/null; wait 2>/dev/null
