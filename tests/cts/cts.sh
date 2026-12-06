#!/bin/bash
# Selected CTS packages (data/cts.txt) on an assembled tree through `am instrument`; known failures: data/cts-exceptions.txt. Not part of the
# tree or the package: `bau --cts` builds the APKs and runs this.
# Lines "netns APK RUNNER CLASS..." run afterwards in a second session in a network namespace of its own (no network of the
# machine is touched or used directly); their results are added to OUTDIR/results.txt. Its networks:
# - a Wi-Fi network, as a device under test has one: pasta (user-mode networking, as for rootless containers) gives the
#   namespace the interface wlan0 (10.0.2.15/24 via 10.0.2.2, 2001:db8::3/64 via fe80::1, DNS 10.0.2.3 forwarded to the
#   machine's resolver), whose
#   connections pasta makes as sockets of the user; the fake NetworkManager (nmfake.py, state "wifi") describes it as the
#   connected, saved Wi-Fi network; a Wi-Fi device of the kernel (FEATURE_WIFI) is a phy in the broker's /sys (the rest of
#   /sys is the real one). No port of the machine is forwarded into the namespace or out of it; pasta ends when killed
#   (--no-netns-quit: it cannot watch the namespace from outside).
# - persistent TAP devices testtap0-3 made beforehand for the broker's uid, which it attaches to without capabilities
#   (probe.TestNetworks: TestNetworkManager).
# usage: WEGC_CTS=DIR cts.sh TREE OUTDIR    env ONLY="APK ...", CTSLIST, LIMIT (s for a class)
T=$(readlink -f $1); mkdir -p $2; O=$(readlink -f $2); export CTSD=$(cd "$(dirname "$0")" && pwd -P)
# the starter app is the home screen (HOME role; tests go home with `am start -c HOME`): in a tree without it (no Flatpak) its stand-in
export WEGC_STARTER_APK=${WEGC_STARTER_APK-$T/broker/ststarter.apk}
if [ "$3" = netns ]; then   # inside: a user namespace of our own (our uid, its capabilities until setpriv below) with its network namespace
  ip link set lo up
  for i in 0 1 2 3; do ip tuntap add mode tap user $(id -u) group $(id -g) name testtap$i && ip link set testtap$i up || exit 1; done
  export WEGC_TEST_TAPS=4
  for i in $(seq 100); do ip -4 addr show wlan0 2>/dev/null | grep -q 10.0.2.15 && break; sleep 0.1; done
  ip -4 addr show wlan0 | grep -q 10.0.2.15 || { echo "cts: no Wi-Fi (pasta)"; exit 1; }
  mkdir -p $O/sys/class/ieee80211/phy0
  for f in /sys/*; do [ "$f" = /sys/class ] || ln -s /run/wegc/sys/${f#/sys/} $O/sys/; done
  for f in /sys/class/*; do [ "$f" = /sys/class/ieee80211 ] || ln -s /run/wegc/sys/class/${f#/sys/class/} $O/sys/class/; done
  export WEGC_SYSFS=$O/sys
  python3 -I $T/broker/nmfake.py $O/nm.ctl > $O/nmfake.txt 2>&1 & NM=$!
  for i in $(seq 50); do grep -q "^bus " $O/nmfake.txt && break; sleep 0.1; done
  export WEGC_SYSTEM_BUS=$(sed -n "s/^bus //p" $O/nmfake.txt)
  echo wifi > $O/nm.ctl
  for i in $(seq 50); do grep -q "^state wifi" $O/nmfake.txt && break; sleep 0.1; done
  setpriv --inh-caps=-all --ambient-caps=-all bash -c 'WEGC_HWUI_RENDERER=${WEGC_HWUI_RENDERER-skiagl} bash $0/broker/pkg.sh $0 $1 $2/ctstest.sh' $T $O $CTSD; r=$?
  kill $NM; wait $NM
  exit $r
fi
WEGC_HWUI_RENDERER=${WEGC_HWUI_RENDERER-skiagl} bash $T/broker/pkg.sh $T $O $CTSD/ctstest.sh > $O.txt 2>&1; r=$?
grep -E "^(FAIL|cts:)" $O.txt
if grep -q '^netns ' ${CTSLIST:-$CTSD/../../data/cts.txt}; then
  unshare -n -U --map-user=$(id -u) --map-group=$(id -g) --keep-caps bash $0 $T $O-netns netns > $O-netns.txt 2>&1 & NS=$!
  for i in $(seq 50); do [ "$(readlink /proc/$NS/ns/net)" != "$(readlink /proc/self/ns/net)" ] && break; sleep 0.1; done
  pasta -q -f --no-netns-quit --config-net -I wlan0 -a 10.0.2.15 -n 24 -g 10.0.2.2 -a 2001:db8::3 -g fe80::1 --dns-forward 10.0.2.3 --no-map-gw -t none -u none -T none -U none $NS \
    > $O-pasta.txt 2>&1 & PA=$!
  wait $NS || r=1
  kill $PA 2>/dev/null; wait $PA 2>/dev/null
  grep -E "^(FAIL|cts:)" $O-netns.txt; cat $O-netns/results.txt >> $O/results.txt 2>/dev/null
fi
exit $r
