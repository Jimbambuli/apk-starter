#!/bin/bash
# Smoke test "dev": fingerprint on a fake fprintd (devfake.py on its own bus as the system bus), apps org.wegc.dev and .dev2
# (without permissions) in a private headless KWin
#   bio     capabilities, BiometricPrompt, FingerprintManager, lockout (kept over the broker's end), cancel, an app that ends
#   bioui   the dialog's buttons
#   none    nothing of it on the bus
# usage: dev.sh TREE OUTDIR [PART...]   env WEGC_BOX as gui.sh (flatpak/fprun.sh: inside the Flatpak)   exit 0 if all pass; OUTDIR/summary.txt
T=$(readlink -f $1); O=$2; shift 2; PARTS=${*:-bio bioui none}
[ -d $O ] && weg $O > /dev/null; mkdir -p $O; O=$(readlink -f $O); B=$(readlink -f $T/broker); G=$(cd $(dirname $0) && pwd -P); : > $O/summary.txt
export WEGC_A=$(readlink -f $T/art) WEGC_S=$(readlink -f $T/system) WEGC_B=$B WEGC_J=$(readlink -f $T/java) WEGC_N=$(readlink -f $T/own)
export WEGC_BIO=$(readlink -f $T/bionic) WEGC_DGT=$(readlink -f $T/digitalis)
P=android.permission DESK=io.github.jimbambuli.apkstarter.desktop
chk() { local f=$1; shift; if grep -qE -- "$1" $f 2>/dev/null; then echo "ok   $2"; else echo "FAIL $2   ($1)"; fi >> $O/summary.txt; }
no() { local f=$1; shift; if grep -qE -- "$1" $f 2>/dev/null; then echo "FAIL $2   ($(grep -E -- "$1" $f | head -1))"; else echo "ok   $2"; fi >> $O/summary.txt; }

# run NAME "SERVICES of devfake.py" "PERMS of dev" "PERMS of dev2", body on stdin ($L $L2 logs, F fake's log; am N CMD, c FAKECMD, has SECONDS PATTERN FILE)
run() {
  local D=$O/$1 n; mkdir -p $D/run $D/reg/$DESK $D/home $D/xdg; chmod 700 $D/xdg
  for n in "" 2; do mkdir -p $D/reg/org.wegc.dev$n; cp $B/dev$n.apk $D/reg/org.wegc.dev$n/base.apk; done
  cp $B/desktop.apk $D/reg/$DESK/base.apk
  printf '%s\n' "org.wegc.dev 10170 started $3" "org.wegc.dev2 10171 started $4" "$DESK 10064" > $D/reg/packages.conf
  mkfifo $D/ctl
  { cat <<IN
D=$D; B=$B; export WEGC_RUN=$D/run WEGC_REG=$D/reg HOME=$D/home XDG_RUNTIME_DIR=$D/xdg XDG_DATA_HOME=$D/home/d XDG_CONFIG_HOME=$D/home/c XDG_CACHE_HOME=$D/home/k LANG=C.UTF-8 QT_QPA_PLATFORM=wayland
unset PULSE_SERVER DISPLAY WEGC_PULSE WEGC_INPUT WEGC_PIPEWIRE WEGC_DESKTOP_DATA
kwin_wayland --virtual --no-lockscreen --socket wegc > $D/kwin.log 2>&1 & KP=\$!
for i in \$(seq 50); do [ -S $D/xdg/wegc ] && break; sleep 0.2; done; export WAYLAND_DISPLAY=wegc WEGC_HWUI_RENDERER=skiagl
python3 -I $G/devfake.py $D/sysbus $2 < $D/ctl > $D/fake.log 2>&1 & FP=\$!
exec 7> $D/ctl; F=$D/fake.log BL=$D/broker.log L=$D/run/apps/org.wegc.dev.log L2=$D/run/apps/org.wegc.dev2.log
for i in \$(seq 50); do grep -q '^bus ' \$F && break; sleep 0.1; done
export WEGC_SYSTEM_BUS=unix:path=$D/sysbus
broker() { ${WEGC_BOX:-bash $B/box.sh} broker 2>> \$BL & BP=\$!; for i in \$(seq 300); do grep -q 'broker: serving /' \$BL && break; sleep 0.1; done; }
am() { WEGC_AM_URL=\$2 ${WEGC_BOX:-bash $B/box.sh} am org.wegc.dev\$1 1 2>> $D/am.log; }
c() { echo "\$*" >&7; }
has() { for i in \$(seq \$((\$1 * 10))); do grep -qE "\$2" \$3 2>/dev/null && return 0; sleep 0.1; done; echo "timeout: \$2"; return 1; }
# more SECONDS PATTERN FILE: one more line than at "mark FILE"
mark() { M=\$(wc -l < \$1); }
more() { for i in \$(seq \$((\$1 * 10))); do tail -n +\$((M + 1)) \$3 | grep -qE "\$2" && return 0; sleep 0.1; done; echo "timeout: more \$2"; return 1; }
st() { c state; sleep 0.5; echo "\$1 \$(grep '^state' \$F | tail -1)"; }
broker
IN
    cat; echo 'kill $BP 2>/dev/null; wait $BP; kill $FP $KP 2>/dev/null; exec 7>&-; wait'; } > $D/inner.sh
  nice -n 19 ionice -c3 timeout 200 dbus-run-session --config-file=$T/data/bus.conf -- bash $D/inner.sh > $D/out.txt 2>&1
}

bio() {
  run bio fprint "" "" <<'IN'
am "" biocaps; has 20 'done biocaps' $L; am 2 biocaps,reach; has 20 'done biocaps' $L2; st idle
am "" bioprompt; has 15 'VerifyStart' $F; c finger verify-no-match; has 5 'bio failed' $L; sleep 0.3; c finger verify-swipe-too-short; has 5 'bio help' $L; c finger verify-match; has 5 'bio succeeded' $L; sleep 0.5; st prompt
mark $F; am "" bioboth; more 10 VerifyStart $F; c finger verify-match; has 5 'bio succeeded.*' $L
am "" biocredential; has 10 'bio error 14' $L
mark $F; am "" bioprompt; more 10 VerifyStart $F; am 2 bioprompt,biofp; has 8 'bio (prompt|fp).*Security' $L2; am "" biocancel; has 8 'bio error 5' $L; sleep 0.5; st cancelled
mark $F; am "" biofp; more 10 VerifyStart $F; c finger verify-match; has 5 'fp succeeded' $L; sleep 0.5; st fp
mark $F; am "" biofp; more 10 VerifyStart $F; am "" biocancel; has 5 'fp error 5' $L
mark $F; am "" bioprompt; more 10 VerifyStart $F; am "" kill; sleep 1.5; st died
mark $F; am "" bioprompt; more 10 VerifyStart $F; mark $L; c die net.reactivated.Fprint; more 5 'bio error 1 ' $L; c back net.reactivated.Fprint; sleep 0.5
c reset; mark $F; am "" bioprompt; more 10 VerifyStart $F
for i in 1 2 3 4 5; do mark $F; c finger verify-no-match; [ $i = 5 ] || more 5 VerifyStart $F; sleep 0.2; done; has 5 'bio error 7' $L; sleep 0.5; st lockout
mark $L; am "" biocan,biofp; more 8 'bio can = 7' $L; more 5 'fp error 7' $L
kill $BP; wait $BP; : > $BL; broker; mark $L; am "" biocan; more 15 'bio can = 7' $L && echo "lockout kept"
c enrolled 0; sleep 32; mark $L; am "" biocan,bioprompt; more 8 'bio can = 11' $L && more 8 'bio error 11' $L && echo "not enrolled"
c reader 0; mark $L; am "" biocan; more 8 'bio can = 1$' $L && echo "reader gone"
IN
  local L=$O/bio/run/apps/org.wegc.dev.log L2=$O/bio/run/apps/org.wegc.dev2.log F=$O/bio/fake.log U=$O/bio/out.txt
  chk $L 'bio feature true manager true fingerprint true' "feature and managers"
  for x in 'strong = 0' 'weak = 0' 'credential = 11' 'both = 0' 'invalid = SecurityException'; do chk $L "bio can $x" "canAuthenticate $x"; done
  chk $L 'bio label = Use fingerprint' "strings"
  chk $L 'bio detected = true' "fingerprint: hardware"; chk $L 'bio enrolled = true' "fingerprint: enrolled"
  chk $L 'bio secure = false locked false' "no screen lock"
  for x in 'can strong' label detected enrolled; do chk $L2 "bio $x = SecurityException" "without permission: $x"; done
  chk $L2 'reach /run/wegc/system_bus_socket false' "apps do not have the system bus"; no $L2 'reach .* true' "... nor another"
  chk $U 'idle state claimed False' "asking claims nothing"
  chk $L 'bio failed' "no match"; chk $L 'bio help 5 ' "too fast"; chk $L 'bio succeeded 2' "match"
  chk $U 'prompt state claimed False verifying False' "the sensor is free again"
  chk $L 'bio error 14 ' "only a credential: none"
  chk $L2 'bio prompt = SecurityException' "without permission: prompt"; chk $L2 'bio fp = SecurityException' "without permission: fingerprint"
  chk $L 'bio error 5 ' "cancelled"; chk $U 'cancelled state claimed False verifying False' "... and the sensor free"
  chk $L 'bio fp succeeded' "FingerprintManager"; chk $L 'bio fp error 5' "... cancelled"
  chk $U 'died state claimed False verifying False' "an app that ends frees the sensor"
  chk $L 'bio error 1 ' "fprintd ends"
  chk $L 'bio error 7 ' "five failures: lockout"; chk $U 'lockout state claimed False verifying False' "... and the sensor free"
  chk $L 'bio can = 7' "canAuthenticate: lockout"; chk $L 'fp error 7' "FingerprintManager: lockout"
  chk $U '^lockout kept' "lockout kept over the broker's end"
  chk $U '^not enrolled' "lockout over after 30 s; no finger enrolled"
  chk $U '^reader gone' "the reader is gone"
  no $L 'FATAL|FAILED' "no failure"; no $U 'timeout' "nothing missing"
  no $O/bio/broker.log 'UNIMPLEMENTED|FATAL' "no unimplemented call"
}

bioui() {
  mkdir -p $O/bioui; mkfifo $O/bioui.ctl
  python3 -I $G/devfake.py $O/bioui.bus fprint < $O/bioui.ctl > $O/bioui.log 2>&1 & local FP=$!; exec 8> $O/bioui.ctl; sleep 1
  WEGC_SYSTEM_BUS=unix:path=$O/bioui.bus WEGC_SYSAPPS=1 WEGC_AM_URL=bioprompt,8000,bioprompt WEGC_HWUI_RENDERER=skiagl bash $G/gui.sh $T $O/bioui $B/dev.apk org.wegc.dev 10170 "" "waitlog:done bioprompt" wait:3 \
    app:$DESK "see:Titel" shot:prompt "click:Passwort" app:org.wegc.dev "waitlog:bio negative" wait:6 key:1 wait:1 "waitlog:bio error 10" > $O/bioui.txt 2>&1
  kill $FP; exec 8>&-
  chk $O/bioui/app.log 'bio negative -2' "the dialog's negative button"
  chk $O/bioui/app.log 'bio error 10 ' "Escape: cancelled by the user"
}

none() {
  run none "" "" "" <<'IN'
am "" biocaps,bioprompt,biocredential; has 20 'done biocredential' $L; sleep 1
IN
  local L=$O/none/run/apps/org.wegc.dev.log
  chk $L 'bio feature false manager true fingerprint false' "no fprintd: no feature"
  for x in 'strong = 12' 'credential = 11' 'both = 11'; do chk $L "bio can $x" "... canAuthenticate $x"; done
  chk $L 'bio error 12 ' "... prompt"
  no $O/none/broker.log 'UNIMPLEMENTED|FATAL' "no unimplemented call"
}

for p in $PARTS; do if [ -n "$WEGC_BOX" ]; then $p; else $p & fi; done; wait   # instances of a Flatpak started at once disturb each other
cat $O/summary.txt
! grep -q '^FAIL' $O/summary.txt
