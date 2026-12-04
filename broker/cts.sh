#!/bin/bash
# Selected CTS packages (data/cts.txt) on an assembled tree through `am instrument`; known failures: data/cts-exceptions.txt. Not part of the
# tree or the package: `bau --cts` builds the APKs and runs this.
# Lines "netns APK RUNNER CLASS..." (test networks: TestNetworkManager) run afterwards in a second session in a network namespace
# of its own (no network of the machine), with persistent TAP devices testtap0-3 made beforehand for the broker's uid, which it
# attaches to without capabilities (probe.TestNetworks); their results are added to OUTDIR/results.txt.
# usage: WEGC_CTS=DIR cts.sh TREE OUTDIR    env ONLY="APK ...", CTSLIST, LIMIT (s for a class)
T=$(readlink -f $1); mkdir -p $2; O=$(readlink -f $2); export CTSD=$(cd "$(dirname "$0")" && pwd -P)
# the starter app is the home screen (HOME role; tests go home with `am start -c HOME`): in a tree without it (no Flatpak) its stand-in
export WEGC_STARTER_APK=${WEGC_STARTER_APK-$T/broker/ststarter.apk}
if [ "$3" = netns ]; then   # inside: a user namespace of our own (our uid, its capabilities until the exec below) with its network namespace
  ip link set lo up
  for i in 0 1 2 3; do ip tuntap add mode tap user $(id -u) group $(id -g) name testtap$i && ip link set testtap$i up || exit 1; done
  export WEGC_TEST_TAPS=4
  exec setpriv --inh-caps=-all --ambient-caps=-all bash -c 'WEGC_HWUI_RENDERER=${WEGC_HWUI_RENDERER-skiagl} bash $0/broker/pkg.sh $0 $1 $2/ctstest.sh' $T $O $CTSD
fi
WEGC_HWUI_RENDERER=${WEGC_HWUI_RENDERER-skiagl} bash $T/broker/pkg.sh $T $O $CTSD/ctstest.sh > $O.txt 2>&1; r=$?
grep -E "^(FAIL|cts:)" $O.txt
if grep -q '^netns ' ${CTSLIST:-$CTSD/../data/cts.txt}; then
  unshare -n -U --map-user=$(id -u) --map-group=$(id -g) --keep-caps bash $0 $T $O-netns netns > $O-netns.txt 2>&1 || r=1
  grep -E "^(FAIL|cts:)" $O-netns.txt; cat $O-netns/results.txt >> $O/results.txt 2>/dev/null
fi
exit $r
