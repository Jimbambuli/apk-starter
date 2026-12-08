#!/bin/bash
# Smoke test of a VPN of the host (headless, netlink, no NetworkManager): the broker and io.github.jimbambuli.ahl.systest (step vpn) in a
# network namespace of their own (unshare -rn): eth0 192.0.2.10/24 to a router namespace with the default route (main
# table, metric 100), and a TUN device tun0 10.66.0.2 that takes everything else by a rule of its own (table 51820,
# as wg-quick does). The app sees two networks: tun0 as TRANSPORT_VPN over eth0 (its transport too, no NOT_VPN,
# VpnTransportInfo) and eth0; the default network is the VPN, getActiveNetworkInfo the underlying network's.
# Nothing of the machine's networks is touched.
# usage: vpn.sh TREE OUTDIR    exit 0 if the checks pass; OUTDIR/{broker.log,app.log,summary.txt}
T=$1; O=$2
if [ "$3" != in ]; then
  export AHL_SYSTEM_BUS=unix:path=/nonexistent/system_bus   # never the machine's own: the kernel's networks (netlink)
  [ -d $O ] && weg $O > /dev/null
  mkdir -p $O; O=$(readlink -f $O)
  export AHL_A=$(readlink -f $T/art) AHL_S=$(readlink -f $T/system) AHL_B=$(readlink -f $T/broker)
  export AHL_RUN=$O/run AHL_REG=$O/reg LANG=C.UTF-8 HOME=$O/home XDG_RUNTIME_DIR=$O/xdg XDG_CONFIG_HOME=$O/cfg
  export DBUS_SYSTEM_BUS_ADDRESS=unix:path=/nonexistent/system_bus AHL_AM_STEPS=vpn
  P=io.github.jimbambuli.ahl.systest
  mkdir -p $AHL_RUN $AHL_REG/$P $O/xdg $O/home; chmod 700 $O/xdg
  cp $AHL_B/systest.apk $AHL_REG/$P/base.apk
  echo "$P 10130" > $AHL_REG/packages.conf
  unset PULSE_SERVER WAYLAND_DISPLAY DISPLAY
  nice -n 19 timeout 120 unshare -rn dbus-run-session --config-file=$(readlink -f $T)/data/bus.conf -- bash $0 $T $O in   # the test's own bus (data/bus.conf): it activates none of the desktop's services
  cp ${AHL_RUN%/*}/log/$P.log $O/app.log 2>/dev/null
  { grep -E '^D broker: net|UNIMPLEMENTED|Exception' $O/broker.log | grep -v Aconfig | head -30; grep -E 'SYS |FATAL|Exception|Caused by' $O/app.log | head -40
    cat $O/net.txt; } | cut -c1-300 > $O/summary.txt
  ok() { grep -q "$1" $O/app.log || { echo "FAIL $2" >> $O/summary.txt; r=1; }; }
  r=0
  ok 'SYS vpn networks \[eth0 ethernet notvpn internet, tun0 ethernet vpn internet info=VpnTransportInfo\]$' "the VPN beside its underlying network, with its transport"
  ok 'SYS vpn default tun0 info ETHERNET$' "the VPN is the default network; getActiveNetworkInfo: the underlying network's"
  grep FAIL $O/summary.txt
  exit $r
fi
# --- inside: root of a user namespace of our own with its own network namespace; the router in another one
B=$AHL_B P=io.github.jimbambuli.ahl.systest
ip link set lo up
unshare -n sleep 600 & RP=$!
for i in $(seq 50); do [ "$(readlink /proc/$RP/ns/net)" != "$(readlink /proc/self/ns/net)" ] && break; sleep 0.1; done
ip link add eth0 type veth peer name eth0r netns $RP
ip addr add 192.0.2.10/24 dev eth0; ip link set eth0 up
ip route add default via 192.0.2.1 dev eth0 metric 100
nsenter -t $RP -n bash -c 'ip link set lo up; ip addr add 192.0.2.1/24 dev eth0r; ip link set eth0r up'
ip tuntap add mode tun name tun0; python3 -I $B/tunhold.py tun0 > $O/tunhold.log 2>&1 & TH=$!   # attached, as a VPN program keeps it
ip addr add 10.66.0.2/32 dev tun0; ip link set tun0 up
ip route add default dev tun0 table 51820; ip rule add not fwmark 0xca6c table 51820 priority 100
{ ip -br addr; ip route; ip rule; ip route show table 51820; } > $O/net.txt
bash $B/box.sh broker 2> $O/broker.log & BP=$!
for i in $(seq 300); do [ -S $AHL_RUN/sock/shell.sock ] && grep -q 'broker: serving /' $O/broker.log && break; kill -0 $BP 2>/dev/null || break; sleep 0.1; done
bash $B/box.sh am $P 1 headless 2> $O/am.log
for i in $(seq 300); do grep -q 'SYS done' ${AHL_RUN%/*}/log/$P.log 2>/dev/null && break; sleep 0.1; done
kill $BP 2>/dev/null; wait $BP 2>/dev/null
kill $RP $TH 2>/dev/null; wait 2>/dev/null
