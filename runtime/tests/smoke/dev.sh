#!/bin/bash
# Smoke test "dev": fingerprint, NFC and telephony on a fake fprintd, neard and ModemManager (devfake.py on its own bus as the system bus), apps io.github.jimbambuli.ahl.dev and .dev2
# (without permissions) in a private headless KWin
#   bio     capabilities, BiometricPrompt, FingerprintManager, lockout (kept over the broker's end), cancel, an app that ends
#   bioui   the dialog's buttons
#   nfc     state, reader mode, foreground dispatch, start by the manifest (a package without NFC too), NDEF, polling only with a window
#   tel     SIM, network, permissions, SMS sent and received (also without a process), calls to the desktop's dialer; telnosim, telnone
#   telrole the SMS database (AOSP's TelephonyProvider), the default SMS app
#   telecom a VoIP app's self-managed calls (ConnectionService, conference, transactional) and the default dialer's InCallService
#   call    the SIM's calls over ModemManager's Modem.Voice: PSTN account, dialing, DTMF, waiting call, hold, conference, call
#           state, call log, a missed call without a dialer
#   none    nothing of it on the bus
# usage: dev.sh TREE OUTDIR [PART...]   env AHL_BOX as gui.sh (flatpak/fprun.sh: inside the Flatpak)   exit 0 if all pass; OUTDIR/summary.txt
T=$(readlink -f $1); O=$2; shift 2; PARTS=${*:-bio bioui nfc tel telrole telnosim telnone telecom call none}
[ -d $O ] && weg $O > /dev/null; mkdir -p $O; O=$(readlink -f $O); B=$(readlink -f $T/broker); G=$(cd $(dirname $0) && pwd -P); : > $O/summary.txt
export AHL_A=$(readlink -f $T/art) AHL_S=$(readlink -f $T/system) AHL_B=$B AHL_J=$(readlink -f $T/java) AHL_N=$(readlink -f $T/own)
export AHL_BIO=$(readlink -f $T/bionic) AHL_DGT=$(readlink -f $T/digitalis)
P=android.permission DESK=io.github.jimbambuli.apkstarter.desktop
chk() { local f=$1; shift; if grep -qE -- "$1" $f 2>/dev/null; then echo "ok   $2"; else echo "FAIL $2   ($1)"; fi >> $O/summary.txt; }
no() { local f=$1; shift; if grep -qE -- "$1" $f 2>/dev/null; then echo "FAIL $2   ($(grep -E -- "$1" $f | head -1))"; else echo "ok   $2"; fi >> $O/summary.txt; }
# nofail APPLOG TEXT: no FAILED and no crash, except DeadSystemException: the test ends the broker while apps run (at the end
# of each part, and in bio on purpose), and an app in a binder call then dies with it, as on Android when system_server dies
nofail() { local x; x=$(awk '/FAILED/ {print; exit} /FATAL EXCEPTION/ {f = NR; l = $0; next} f && NR == f + 2 {if ($0 !~ /^DeadSystemException/) {print l; exit} f = 0} /FATAL/ && !/FATAL EXCEPTION/ {print; exit}' $1 2>/dev/null)
  if [ -n "$x" ]; then echo "FAIL $2   ($x)"; else echo "ok   $2"; fi >> $O/summary.txt; }

# run NAME "SERVICES of devfake.py" "PERMS of dev" "PERMS of dev2", body on stdin ($L $L2 logs, F fake's log; am N CMD, c FAKECMD, has SECONDS PATTERN FILE)
run() {
  local D=$O/$1 n; mkdir -p $D/run $D/reg/$DESK $D/home $D/xdg; chmod 700 $D/xdg
  for n in "" 2; do mkdir -p $D/reg/io.github.jimbambuli.ahl.dev$n; cp $B/dev$n.apk $D/reg/io.github.jimbambuli.ahl.dev$n/base.apk; done
  cp $B/desktop.apk $D/reg/$DESK/base.apk
  for n in "com.android.permissioncontroller PermissionController" "com.android.providers.telephony TelephonyProvider" "com.android.carrierconfig CarrierConfig" "com.android.server.telecom Telecom" "com.android.providers.contacts ContactsProvider" "com.android.providers.blockednumber BlockedNumberProvider"; do mkdir -p $D/reg/${n% *}; cp $T/system/priv-app/${n#* }.apk $D/reg/${n% *}/base.apk; done
  printf '%s\n' "io.github.jimbambuli.ahl.dev 10170 ${DEVSTATE-started} $3" "io.github.jimbambuli.ahl.dev2 10171 started $4" "$DESK 10064" "com.android.permissioncontroller 10062 priv" "com.android.providers.telephony 1001 priv" "com.android.carrierconfig 10072 priv" "com.android.server.telecom 1000 priv" "com.android.providers.contacts 10067 priv" "com.android.providers.blockednumber 10067 priv" > $D/reg/packages.conf
  mkfifo $D/ctl
  { cat <<IN
D=$D; B=$B; export AHL_RUN=$D/run AHL_REG=$D/reg HOME=$D/home XDG_RUNTIME_DIR=$D/xdg XDG_DATA_HOME=$D/home/d XDG_CONFIG_HOME=$D/home/c XDG_CACHE_HOME=$D/home/k LANG=C.UTF-8 QT_QPA_PLATFORM=wayland
unset PULSE_SERVER DISPLAY AHL_PULSE AHL_INPUT AHL_PIPEWIRE AHL_DESKTOP_DATA
kwin_wayland --virtual --no-lockscreen --socket ahl > $D/kwin.log 2>&1 & KP=\$!
for i in \$(seq 50); do [ -S $D/xdg/ahl ] && break; sleep 0.2; done; export WAYLAND_DISPLAY=ahl AHL_HWUI_RENDERER=skiagl
python3 -I $G/devfake.py $D/sysbus $2 < $D/ctl > $D/fake.log 2>&1 & FP=\$!
exec 7> $D/ctl; F=$D/fake.log BL=$D/broker.log L=$D/log/io.github.jimbambuli.ahl.dev.log L2=$D/log/io.github.jimbambuli.ahl.dev2.log
# the fake owns its names before the broker probes the host (L1-1 dev under load: python ready after 8 s, no modem)
for i in \$(seq 300); do grep -q '^bus ' \$F && break; sleep 0.1; done
export AHL_SYSTEM_BUS=unix:path=$D/sysbus
[ -z "$AHL_BOX" ] && mkdir -p $D/autostart && export AHL_AUTOSTART=$D/autostart AHL_CLI=apk-starter
python3 -I $B/portalfake.py > $D/portal.log 2>&1 & PF=\$!
broker() { ${AHL_BOX:-bash $B/box.sh} broker 2>> \$BL & BP=\$!; for i in \$(seq 300); do grep -q 'broker: serving /' \$BL && break; sleep 0.1; done; }
am() { AHL_AM_URL=\$2 ${AHL_BOX:-bash $B/box.sh} am io.github.jimbambuli.ahl.dev\$1 1 2>> $D/am.log; }
c() { echo "\$*" >&7; }
# a wait that times out: the broker's threads (ART's SIGQUIT dump) to the broker's log, for the cause
# ART's thread dump of the broker into its log; waits for its end (mn f2 under load: the second given was not enough, the dump was cut)
dump() { local vm n; vm=\$(grep -ao 'broker pid [0-9]*' \$BL | tail -1 | cut -d' ' -f3); [ -n "\$vm" ] || return; n=\$(grep -ac -- '----- end ' \$BL)
  kill -QUIT \$vm 2>/dev/null; for i in \$(seq 300); do [ \$(grep -ac -- '----- end ' \$BL) -gt \$n ] && break; sleep 0.1; done; }
has() { for i in \$(seq \$((\$1 * 10))); do grep -qE "\$2" \$3 2>/dev/null && return 0; sleep 0.1; done; echo "timeout: \$2"; dump; return 1; }
# more SECONDS PATTERN FILE: one more line than at "mark FILE"
mark() { M=\$(wc -l < \$1); }
more() { for i in \$(seq \$((\$1 * 10))); do tail -n +\$((M + 1)) \$3 | grep -qE "\$2" && return 0; sleep 0.1; done; echo "timeout: more \$2"; dump; return 1; }
st() { c state; sleep 0.5; echo "\$1 \$(grep '^state' \$F | tail -1)"; }
broker
IN
    cat; echo 'kill $BP 2>/dev/null; wait $BP; kill $FP $KP $PF 2>/dev/null; exec 7>&-; wait'; } > $D/inner.sh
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
  local L=$O/bio/log/io.github.jimbambuli.ahl.dev.log L2=$O/bio/log/io.github.jimbambuli.ahl.dev2.log F=$O/bio/fake.log U=$O/bio/out.txt
  chk $L 'bio feature true manager true fingerprint true' "feature and managers"
  for x in 'strong = 0' 'weak = 0' 'credential = 11' 'both = 0' 'invalid = SecurityException'; do chk $L "bio can $x" "canAuthenticate $x"; done
  chk $L 'bio label = Use fingerprint' "strings"
  chk $L 'bio detected = true' "fingerprint: hardware"; chk $L 'bio enrolled = true' "fingerprint: enrolled"
  chk $L 'bio secure = false locked false' "no screen lock"
  for x in 'can strong' label detected enrolled; do chk $L2 "bio $x = SecurityException" "without permission: $x"; done
  chk $L2 'reach /run/ahl/system_bus_socket false' "apps do not have the system bus"; no $L2 'reach .* true' "... nor another"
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
  nofail $L "no failure"; no $U 'timeout' "nothing missing"
  no $O/bio/broker.log 'UNIMPLEMENTED|FATAL' "no unimplemented call"
}

bioui() {
  mkdir -p $O/bioui; mkfifo $O/bioui.ctl
  python3 -I $G/devfake.py $O/bioui.bus fprint < $O/bioui.ctl > $O/bioui.log 2>&1 & local FP=$!; exec 8> $O/bioui.ctl; sleep 1
  AHL_SYSTEM_BUS=unix:path=$O/bioui.bus AHL_SYSAPPS=1 AHL_AM_URL=bioprompt,bioafternegative,bioprompt AHL_HWUI_RENDERER=skiagl bash $G/gui.sh $T $O/bioui $B/dev.apk io.github.jimbambuli.ahl.dev 10170 "" "waitlog:done bioprompt" wait:3 \
    app:$DESK "see:Titel" shot:prompt "click:Passwort" app:io.github.jimbambuli.ahl.dev "waitlog:bio negative" \
    "waitlog:(?s)bio negative.*bio prompt = shown" app:$DESK "see:Titel" app:io.github.jimbambuli.ahl.dev wait:1 key:1 "waitlog:bio error 10" > $O/bioui.txt 2>&1
  kill $FP; exec 8>&-
  chk $O/bioui/app.log 'bio negative -2' "the dialog's negative button"
  chk $O/bioui/app.log 'bio error 10 ' "Escape: cancelled by the user"
}

nfc() {
  run nfc neard "" "" <<'IN'
sleep 1; c nfcstate; sleep 0.5; echo "nobody $(grep '^state' $F | tail -1) $(grep -c 'nfc created' $BL)"
am "" nfcstate; has 20 'done nfcstate' $L; has 5 'StartPollLoop' $F
T='{"type":"Type 2","uid":"04a1b2c3","records":[{"Type":"URI","URI":"ahldev://eins?x=1"},{"Type":"Text","Encoding":"UTF-8","Language":"de","Representation":"Grüezi"}]}'
c tag $T; has 8 'manifest io.github.jimbambuli.ahl.dev NDEF' $L; sleep 1; has 5 'manifest io.github.jimbambuli.ahl.dev write' $L; am "" nfcagain; has 5 'nfc again' $L; c untag; sleep 1; am "" nfcagain; sleep 1
c tag '{"records":[{"Type":"URI","URI":"ahldev2://zwei"}]}'; has 8 'manifest io.github.jimbambuli.ahl.dev2 NDEF' $L2; sleep 0.5; c untag; sleep 1
c tag '{"type":"Type 4","records":[]}'; has 8 'manifest io.github.jimbambuli.ahl.dev TECH' $L; has 5 'transceive' $L; c untag; sleep 1
c tag '{"type":"Type 3"}'; has 8 'manifest io.github.jimbambuli.ahl.dev TAG' $L; c untag; sleep 1
c tag '{"records":[{"Type":"URI","URI":"https://x.invalid/"},{"Type":"AAR","AAR":"io.github.jimbambuli.ahl.dev2"}]}'; has 8 'dev2 pid' $L2; sleep 0.5; c untag; sleep 1
mark $L; am "" nfcreader; more 8 'done nfcreader' $L; sleep 0.5; c tag $T; has 8 'nfc reader tag' $L; has 5 'reader write' $L; c untag; sleep 1; c tag '{"type":"Type 3","uid":"0555"}'; sleep 1; c untag
mark $L; am 2 nfcstate,nfcreader,nfcfg; has 8 'done nfcfg' $L2; am "" nfcreaderf; sleep 1.5; c tag '{"type":"Type 3","uid":"0666","records":[{"Type":"MIME","MIME":"text/plain","MIMEPayload":"4142"}]}'; has 8 'reader tag 0666' $L; c untag; sleep 1
mark $L; am "" nfcreaderoff,nfcfgmime; more 8 'done nfcfgmime' $L; sleep 0.5; c tag '{"uid":"0777","records":[{"Type":"MIME","MIME":"text/plain","MIMEPayload":"4142"}]}'; has 8 'new NDEF' $L; c untag; sleep 1
c tag $T; more 8 'manifest io.github.jimbambuli.ahl.dev NDEF' $L; c untag; sleep 1
mark $L; am "" nfcfg,nfcenable; more 8 'done nfcenable' $L; sleep 0.5; c tag '{"uid":"0888"}'; more 8 'new TAG' $L; c untag; sleep 0.5
mark $L; c power 0; more 5 'nfc state 1' $L; c power 1; more 5 'nfc state 3' $L; sleep 0.5; c nfcstate; sleep 0.5; echo "on $(grep '^state' $F | tail -1)"
am "" kill; am 2 kill; sleep 2; c nfcstate; sleep 0.5; echo "left $(grep '^state' $F | tail -1) $(grep -c 'nfc: no users' $BL)"
IN
  local L=$O/nfc/log/io.github.jimbambuli.ahl.dev.log L2=$O/nfc/log/io.github.jimbambuli.ahl.dev2.log F=$O/nfc/fake.log U=$O/nfc/out.txt
  chk $U 'nobody state polling False 0' "no app: nothing is loaded, no polling"
  chk $L 'nfc feature true adapter true' "feature and adapter"; chk $L 'nfc enabled = true' "enabled"; chk $L 'nfc secure = false false' "no secure NFC"
  chk $L 'manifest io.github.jimbambuli.ahl.dev NDEF_DISCOVERED ahldev://eins.x=1 null messages 1' "NDEF by the manifest"
  chk $L 'manifest io.github.jimbambuli.ahl.dev tag 04a1b2c3 \[NfcA, Ndef\] ndef ahldev://eins.x=1 text/plain:.deGrüezi' "the tag and its message"
  chk $L 'manifest io.github.jimbambuli.ahl.dev read = ahldev://eins' "read by connecting"; chk $L 'manifest io.github.jimbambuli.ahl.dev write = (IOException|FormatException)' "no writing"
  chk $L 'nfc again = NdefMessage' "a tag in the field, from another activity"; chk $L 'nfc again = (TagLost|IOException|SecurityException.*out of date)' "a tag that left"
  chk $L2 'manifest io.github.jimbambuli.ahl.dev2 NDEF_DISCOVERED ahldev2://zwei' "another package"
  chk $L 'manifest io.github.jimbambuli.ahl.dev TECH_DISCOVERED null null messages 0' "tech-list"; chk $L 'transceive = IOException' "no raw access"; chk $L 'nfc timeout 700' "timeout"
  chk $L 'manifest io.github.jimbambuli.ahl.dev TAG_DISCOVERED' "any tag"
  chk $L2 'DEV io.github.jimbambuli.ahl.dev2 pid .* cmd null' "Android Application Record"
  chk $L 'nfc reader tag 04a1b2c3 \[NfcA, Ndef\]' "reader mode"; no $L 'reader tag 0555' "... only the technologies asked for"; chk $L 'reader tag 0666 \[NfcF\] ndef none' "... without the NDEF check"
  for x in 'exception java.lang.SecurityException: NFC permission required'; do chk $L2 "nfc $x" "without permission"; done
  no $L2 'nfc (reader|new) ' "... and no tags"
  chk $L 'nfc new NDEF_DISCOVERED null text/plain messages 1' "foreground dispatch with a filter"; chk $L 'nfc new TAG_DISCOVERED' "... without one"
  chk $L 'nfc enable = (InvocationTargetException|false)' "enable() is not for apps"
  chk $L 'nfc state 1' "ACTION_ADAPTER_STATE_CHANGED off"; chk $L 'nfc state 3' "... on"; chk $U 'on state polling True' "... polls again"
  chk $U 'left state polling False [1-9]' "no polling without a window"
  nofail $L "no failure"; no $U 'timeout' "nothing missing"; no $O/nfc/broker.log 'UNIMPLEMENTED|FATAL|nfc: .*Exception' "no unimplemented call"
}

TEL="$P.READ_PHONE_STATE=granted $P.READ_PHONE_NUMBERS=granted $P.SEND_SMS=granted $P.RECEIVE_SMS=granted $P.CALL_PHONE=granted $P.ACCESS_FINE_LOCATION=granted $P.ACCESS_COARSE_LOCATION=granted"
tel() {
  run tel mm "$TEL" "" <<'IN'
has 30 'New phone account registered: .*com.android.services.telephony.TelephonyConnectionService' $BL; sleep 0.5   # the phone is up
c sms +41790000009 vorher; has 30 'received io.github.jimbambuli.ahl.dev pid' $L
am "" telstate; has 20 'done telstate' $L; am 2 telstate; has 20 'done telstate' $L2
am "" telwatch; has 8 'subs changed' $L; has 8 'cb signal 3' $L; c rsrp -120; has 5 'cb signal 0' $L; c gpp RegistrationState 5; has 5 'cb service 0 .*roaming true' $L; c gpp OperatorName Anderes; has 5 'cb service 0 Anderes' $L; mark $L; am "" telstate; more 8 'tel netop' $L; sleep 1
c gpp RegistrationState 0; has 5 'cb service 1' $L; mark $L; am "" telsend; more 8 'answer eins' $L; c modem State 3; has 5 'cb service 3' $L; mark $L; am "" telsend; more 8 'answer eins' $L
c modem State 11; c gpp RegistrationState 1; has 5 'cb data 2' $L; sleep 0.3; mark $L; am "" telsend,telmulti,teldatasms,telreport; more 8 'answer data' $L; more 8 'answer teil1' $L; more 8 'answer eins' $L; more 8 'report zugestellt' $L
c fail 1; mark $L; am "" telsend; more 8 'answer eins' $L; c fail 0
am "" teltoken; has 8 'tel token = ' $L; c sms +41790000009 "Code $(grep -o 'tel token = [^ ]*' $L | tail -1 | cut -d' ' -f4)"; has 8 'answer token' $L
am 2 telsend,telcall,telaction,telwatch,telrecv; has 8 'done telrecv' $L2
am "" telussd,telpin; has 8 'ussd ok' $L
am "" telcall,teldial,telaction,telincall; has 8 'done telincall' $L; has 8 'tel:.41791111111' $D/portal.log; has 8 'Call Start' $F; c far hangup
mark $L; c sms +41790000009 "$(printf 'lang%.0s' $(seq 60))"; more 20 'received' $L; mark $L; c sms Absender "Ελλάδα 😀 $(printf 'ж%.0s' $(seq 80))"; more 20 'received' $L   # two parts each: under load later than 5 s (stab2 L1-2)
am "" kill; am 2 kill; sleep 2; mark $L; c sms +41790000009 nachher; more 10 'received io.github.jimbambuli.ahl.dev pid .*nachher' $L; sleep 1; echo "stays $(grep -c 'phone: no users' $BL)"
c modem State 2; c modem UnlockRequired 2; sleep 0.5; mark $L; am "" telstate; more 8 'tel sim =' $L; [ -d $D/autostart ] && has 12 Exec $D/autostart/io.github.Jimbambuli.ApkStarter.desktop
IN
  local L=$O/tel/log/io.github.jimbambuli.ahl.dev.log L2=$O/tel/log/io.github.jimbambuli.ahl.dev2.log F=$O/tel/fake.log U=$O/tel/out.txt
  chk $L 'tel received io.github.jimbambuli.ahl.dev pid .* parts 1 from \+41790000009 at 1796036400000 length 6 sub 1 smsc \+41794999000 text vorher' "SMS starts an app without a process"
  chk $L 'tel features true true true true false' "features"
  for x in 'sim = 5' 'icc = true' 'phonetype = 1' 'simop = 22801/Testnetz SIM/ch' 'netop = 22801/Testnetz, Schweiz/ch' 'roaming = false' 'datatype = 13' 'voicetype = 13' 'data = 0' 'service = 0 22801' 'line1 = \+41790000001' 'imei = SecurityException' \
    'imsi = SecurityException' 'iccid = SecurityException' 'capable = true true true' 'emergency = 1:112 1:117 1:144 1:911' 'is112 = true false' 'callstate = 0' 'count = 1 1' 'privileges = false' 'config = true' 'subs = 1 0 Testnetz SIM 22801 ch num \+41790000001 icc $' 'default = 1 1 1 0 1 1' 'number = \+41790000001' 'smsub = 1 1'; do chk $L "tel $x" "state: $x"; done
  for x in 'sim = 5' 'simop = 22801' 'datatype = SecurityException' 'service = SecurityException' 'line1 = SecurityException' 'imei = SecurityException' 'emergency = SecurityException' 'subs = SecurityException' 'number = SecurityException' 'cells = SecurityException' 'send = SecurityException' 'call = SecurityException' 'action = SecurityException' 'watchcall = SecurityException'; do chk $L2 "tel $x" "without permission: $x"; done
  no $L2 'tel (received|cb call)' "... no SMS, no call state"; no $L2 'cb service . Anderes' "... the operator in the service state needs the location"
  chk $L 'cb service 0 Testnetz, Schweiz roaming true manager Testnetz, Schweiz' "callback: roaming"; chk $L 'cb service 0 Anderes roaming true manager Anderes' "callback: operator, the manager's name too"
  chk $L 'tel signal = 3 .*CellSignalStrengthLte: rssi=-70 rsrp=-95 rsrq=-10 rssnr=12' "signal strength: Modem.Signal's LTE values, level"; chk $F 'Signal Setup 5' "... refreshed (Signal.Setup)"
  chk $F "Ussd Initiate \*130#" "USSD: Modem3gpp.Ussd.Initiate"; chk $L 'tel ussd ok \*130# Guthaben: CHF 12.50' "... the network's answer"; chk $F 'Ussd Cancel' "... a session that asks for more is ended"
  chk $L 'tel pin = .*SecurityException|tel pin = InvocationTargetException' "SIM PIN: only with MODIFY_PHONE_STATE"
  chk $L 'tel carrier = 2366 Swisscom 2366 Swisscom 2366' "carrier id: AOSP's carrier list (CarrierResolver: MCC/MNC 22801, the SPN of the SIM is not Swisscom's)"
  chk $O/tel/broker.log 'carrier config [0-9]+ keys for 22801' "carrier config: the CarrierService of AOSP's CarrierConfig app for the SIM"
  chk $L 'tel cells = CellInfoLte true ci 1752286 tac 12345 22801 pci 501 earfcn 1300; CellInfoLte false ci 2147483647 tac 2147483647 nullnull pci 18 earfcn 1300; ' "cell info: the serving cell and a neighbour of Modem.GetCellInfo"
  chk $F 'Location Setup 1 False' "... Modem.Location's 3GPP source on, not signalled"
  chk $L 'cb signal 3 ' "callback: signal strength"; chk $L 'cb signal 0 .*rsrp=-120' "... its change"; chk $L 'cb cells \[CellInfoLte' "callback: cell info"
  chk $L 'tel netop = 22801/Anderes/ch' "... and from another activity"; chk $L 'cb call 0' "callback: call state"; chk $L 'cb data 2 13' "callback: data"; chk $L 'listener service 0' "PhoneStateListener"; chk $L 'subs changed 1' "subscriptions listener"
  chk $L 'answer eins result 4 3gpp' "SMS without a network"; chk $L 'answer eins result 2 3gpp' "SMS without the radio"
  chk $F "sms Send .* \+41791234567 'Grüezi €'" "SMS sent"; chk $L 'answer eins result -1 3gpp next false' "... answer"; chk $F "sms Send .* '(x{200})'" "long SMS sent"; chk $L 'answer teil0 result -1 3gpp next false' "... answer of the first part"; chk $L 'answer teil1 result -1 3gpp next true' "... and the last"
  chk $L 'answer data result 1' "data SMS: not with ModemManager"; chk $L 'answer eins result 1 ' "ModemManager fails"
  chk $L 'tel answer token result' "an SMS with an app's token goes to its intent (AppSmsManager)"; no $L 'tel received .* text Code' "... and to no receiver"
  chk $F "Create .*'delivery-report-request': True" "a delivery intent asks for a status report"; chk $L 'answer bericht result -1' "... sent"
  chk $L 'tel report zugestellt result -1 status 0 report true' "... the delivery intent gets the SMS-STATUS-REPORT (TP-Status 0: received)"
  chk $F "Voice CreateCall .*'\+41791234567'" "placeCall: the SIM dials (Modem.Voice)"; chk $O/tel/portal.log 'OpenURI tel:\+41791111111 ' "ACTION_DIAL"; no $F "CreateCall .*'117'" "ACTION_CALL of an emergency number: not placed for an app (Telecom: the system dialer's)"; chk $L 'incall = (true|false) null' "isInCall, no default dialer"
  chk $L 'received .* parts 2 from \+41790000009 .* length 240' "long SMS received (7 bit)"; chk $L 'received .* parts 2 from Absender .* text Ελλάδα 😀 (ж){80}' "long SMS received (UCS-2, alphanumeric sender)"
  chk $L 'received io.github.jimbambuli.ahl.dev pid .* text nachher' "after the processes ended"; chk $U 'stays 0' "the connection stays for it"
  [ -n "$AHL_BOX" ] || chk $O/tel/autostart/io.github.Jimbambuli.ApkStarter.desktop 'Exec=.*boot' "the broker starts with the session"
  chk $L 'tel sim = 2' "PIN"
  nofail $L "no failure"; nofail $L2 "no failure (2)"; no $U 'timeout' "nothing missing"; no $O/tel/broker.log 'UNIMPLEMENTED|FATAL|phone: .*Exception' "no unimplemented call"
}

telrole() {
  run telrole mm "$TEL $P.READ_SMS=granted" "$P.READ_SMS=granted $P.SEND_SMS=granted" <<'IN'
am "" telrole,telinbox,telwrite,telthreads; has 30 'done telthreads' $L; am 2 telgrab,telrole,telinbox; has 10 'done telinbox' $L2
mark $L; am "" telsend; more 15 'answer eins' $L; mark $L; am "" telinbox; more 8 'tel inbox' $L
IN
  local L=$O/telrole/log/io.github.jimbambuli.ahl.dev.log L2=$O/telrole/log/io.github.jimbambuli.ahl.dev2.log
  chk $L 'tel role = true true io.github.jimbambuli.ahl.dev' "the SMS role is there (a modem for SMS), no system SMS app: the app that qualifies holds it from the start (SmsRoleBehavior's fallback)"; chk $L 'tel inbox = $' "the SMS database"; chk $L 'tel write = content://sms/1' "... the default SMS app writes"; chk $L 'tel threads = 1' "conversations"
  chk $L2 'tel inbox = SecurityException' "without READ_SMS"; chk $L2 'tel grab = (InvocationTarget|NoSuchMethod)' "an app cannot take the role"; chk $L2 'tel role = true false io.github.jimbambuli.ahl.dev' "... the holder stays"
  chk $L 'answer eins result -1' "sent"; chk $L 'tel inbox = 1 \+41790000002 geschrieben io.github.jimbambuli.ahl.dev; $' "... not stored for the default SMS app (it stores what it sends itself)"
  nofail $L "no failure"; no $O/telrole/out.txt 'timeout' "nothing missing"; no $O/telrole/broker.log 'UNIMPLEMENTED|FATAL|phone: .*Exception' "no unimplemented call"
  # it asks for the role it holds (PermissionController's RequestRoleActivity: already a role holder, RESULT_OK at once)
  local D=$O/teldef; mkdir -p $D; mkfifo $D.ctl
  python3 -I $G/devfake.py $D.bus mm < $D.ctl > $D.log 2>&1 & local FP=$!; exec 9> $D.ctl; sleep 1
  AHL_SYSTEM_BUS=unix:path=$D.bus AHL_SYSAPPS=1 AHL_AM_URL=telaskrole,12000,telrole,telwrite,telsend,5000,telinbox AHL_HWUI_RENDERER=skiagl AHL_GUI_DRIVE="sh -c 'echo sms +41790000009 zugestellt > $D.ctl; sleep 4'" bash $G/gui.sh $T $D $B/dev.apk io.github.jimbambuli.ahl.dev 10170 "$TEL $P.READ_SMS=granted" \
    "waitlog:DEV result 7 -1" "waitlog:done telinbox" > $D.txt 2>&1
  kill $FP; exec 9>&-
  chk $D/app.log 'DEV result 7 -1' "REQUEST_ROLE of the holder: OK"; chk $D/app.log 'tel role = true true io.github.jimbambuli.ahl.dev' "... the role is held"; chk $D/app.log 'tel write = content://sms/1' "... it may write"
  chk $D/app.log 'tel inbox = 1 \+41790000002 geschrieben io.github.jimbambuli.ahl.dev; $' "... and stores what it sends itself"; chk $D/app.log 'tel delivered = \+41790000009 zugestellt content://sms/' "SMS_DELIVER"
  no $D/broker.log 'FATAL' "no failure"
  # a second SMS app (io.github.jimbambuli.ahl.dev03 holds the role: SmsRoleBehavior's fallback takes the first qualifying package, Role's ArrayMap
  # orders them by the name's hash): not the default one; the user makes it the default (PermissionController), in a window
  D=$O/teldef2; mkdir -p $D; mkfifo $D.ctl
  python3 -I $G/devfake.py $D.bus mm < $D.ctl > $D.log 2>&1 & FP=$!; exec 9> $D.ctl; sleep 1
  AHL_SYSTEM_BUS=unix:path=$D.bus AHL_SYSAPPS=1 AHL_EXTRA="$B/dev3.apk io.github.jimbambuli.ahl.dev03 10172" AHL_AM_URL=telrole,telwrite,telsend,5000,telinbox,telaskrole,12000,telrole,telwrite AHL_HWUI_RENDERER=skiagl \
    bash $G/gui.sh $T $D $B/dev.apk io.github.jimbambuli.ahl.dev 10170 "$TEL $P.READ_SMS=granted" "waitlog:done telinbox" wait:3 \
    app:com.android.permissioncontroller shot:role "click:Devtest" wait:1 "click:Set as default" app:io.github.jimbambuli.ahl.dev "waitlog:DEV result 7 -1" "waitlog:done telwrite[\s\S]*done telwrite" > $D.txt 2>&1
  kill $FP; exec 9>&-
  chk $D/app.log 'tel role = true false io.github.jimbambuli.ahl.dev03' "a second SMS app: the other one holds the role"; chk $D/app.log 'tel write = (null|content://sms/inbox/0)' "... written only by the default SMS app"
  chk $D/app.log 'answer eins result -1' "... sent"; chk $D/app.log 'tel inbox = 2 \+41791234567 Grüezi € io.github.jimbambuli.ahl.dev; ' "... and stored for an app that is not the default one"
  chk $D/app.log 'DEV result 7 -1' "REQUEST_ROLE: the user agrees"; chk $D/app.log 'tel role = true true io.github.jimbambuli.ahl.dev$' "... the role is held"; chk $D/app.log 'tel write = content://sms/[0-9]' "... it may write"
  no $D/broker.log 'FATAL' "no failure"
  # the default SMS app while it is stopped (never started): SMS_DELIVER names its receiver as a component, which reaches a
  # stopped app (InboundSmsHandler, ResolveIntentHelper); SMS_RECEIVED follows when it is done, to the app that runs now
  DEVSTATE= run telstop mm "$TEL" "" <<'IN'
sleep 2; c sms +41790000009 gestoppt; has 15 'tel received' $L
IN
  L=$O/telstop/log/io.github.jimbambuli.ahl.dev.log
  chk $O/telstop/broker.log 'SMS_DELIVER .*cmp=io.github.jimbambuli.ahl.dev/.Deliver .*-> 1 candidate' "SMS_DELIVER to the stopped default SMS app"
  chk $L 'tel delivered = \+41790000009 gestoppt content://sms/' "... it stores the SMS"; chk $L 'tel received io.github.jimbambuli.ahl.dev pid .* text gestoppt' "... then SMS_RECEIVED"
  no $O/telstop/broker.log 'UNIMPLEMENTED|FATAL' "no failure"
}

telnosim() {
  run telnosim mmnosim "$TEL" "" <<'IN'
am "" telstate,telsend; has 20 'done telsend' $L; has 8 'answer eins' $L
IN
  local L=$O/telnosim/log/io.github.jimbambuli.ahl.dev.log
  for x in 'features true true true true false' 'sim = 1' 'icc = false' 'simop = //' 'netop = //' 'line1 = null' 'subs = $' 'default = -1 -1 -1' 'answer eins result 32'; do chk $L "tel $x" "no SIM: $x"; done
  chk $L 'tel emergency = -1:112 -1:911 -1:000' "... emergency numbers"
  nofail $L "no failure"; no $O/telnosim/broker.log 'UNIMPLEMENTED|FATAL|phone: .*Exception' "no unimplemented call"
}

telnone() {
  run telnone mmnone "$TEL" "" <<'IN'
am "" telstate,telsend,telwatch; has 20 'done telwatch' $L; sleep 1
IN
  local L=$O/telnone/log/io.github.jimbambuli.ahl.dev.log
  chk $L 'tel features false false false false false' "no modem: no features"; chk $L 'tel sim = 0' "... SIM unknown"
  no $O/telnone/broker.log 'phone: first user' "... nothing connected"; nofail $L "no failure"
}

telecom() {
  run telecom "" "" "" <<'IN'
kill $BP; wait $BP; : > $BL; : > $D/pulse; export AHL_PULSE=$D/pulse; broker   # a sound server named: microphone, and with it android.software.telecom
${AHL_BOX:-bash $B/box.sh} am cmd cmd telecom set-default-dialer io.github.jimbambuli.ahl.dev > $D/dialer.txt 2>&1
am "" tcacct; has 20 'done tcacct' $L
am "" tcin; has 15 'incall state 4 sip:anna' $L; has 8 'cs in extras hallo' $L; has 8 'incall rtt failed' $L
am "" tcout; has 10 'incall (added|state) 4 sip:bert' $L
am "" tcconf; has 10 'incall children 2' $L
am "" tcend; has 10 'incall removed 7 .*conference true' $L; sleep 3
am "" tctx; has 10 'tx disconnect ok' $L; sleep 1
IN
  local L=$O/telecom/log/io.github.jimbambuli.ahl.dev.log
  chk $O/telecom/dialer.txt 'Success' "telecom set-default-dialer"
  chk $L 'tc feature true' "android.software.telecom with a microphone"
  chk $L 'tc register = 2 true' "self-managed account registered, enabled"; chk $L 'tc permitted = true true' "... calls permitted"
  chk $L 'tc cs incoming' "incoming call: the app's ConnectionService"
  chk $L 'tc incall added 2 sip:anna@example.org self true' "... in the default dialer's InCallService, ringing"
  chk $L 'tc cs in answer' "... answered there"; chk $L 'tc incall state 4 sip:anna@example.org self true .*hold true' "... active, capabilities of the connection"
  # no sound server here, so no output device: Telecom's audio state has no route (with the desktop's sound server: its speaker)
  chk $L 'tc cs in audio route [0-9]' "... audio state to the connection"; chk $L 'tc incall audio [0-9]' "... and to the in-call service"
  chk $L 'tc cs in extras hallo' "extras from the in-call service"; chk $L 'tc incall rtt failed' "RTT request, the connection refuses"
  chk $L 'tc incall (added|state) 4 sip:bert@example.org' "outgoing call"
  chk $L 'tc conference = 2 calls' "conference of both calls"; chk $L 'tc incall added 4 null .*conference true' "... in the in-call service"; chk $L 'tc incall children 2' "... with its children"
  chk $L 'tc incall parent true' "... the calls know their conference"
  chk $L 'tc incall removed 7 .*conference true' "... disconnected"
  for x in 'tx control' 'tx active ok' 'tx disconnect ok'; do chk $L "tc $x" "transactional call: $x"; done
  nofail $L "no failure"; no $O/telecom/broker.log 'UNIMPLEMENTED|FATAL' "no unimplemented call"
}

call() {
  run call mm "$TEL $P.READ_CALL_LOG=granted $P.ANSWER_PHONE_CALLS=granted" "" <<'IN'
# the SIM's PhoneAccount, as TelephonyConnectionService registers it once the modem is there: waited for, not timed
has 30 'New phone account registered: .*com.android.services.telephony.TelephonyConnectionService' $BL; sleep 0.5
${AHL_BOX:-bash $B/box.sh} am cmd cmd telecom set-default-dialer io.github.jimbambuli.ahl.dev > $D/dialer.txt 2>&1
am "" tcpstn,telwatch; has 10 'done telwatch' $L
am "" telcall; has 10 'Call Start' $F; has 10 'incall (added|state) 1 tel:' $L
c far answer; has 10 'incall state 4 tel:' $L; am "" tcdtmf,tcstate; has 10 'Call SendDtmf' $F; has 10 'tc state' $L
c ring +41790000077; has 10 'Voice HoldAndAccept' $F; has 10 'incall state 3 tel:' $L
am "" tcmerge; has 10 'Call JoinMultiparty' $F; has 10 'incall children 2' $L
c far hangup; has 10 'incall removed 7 tel:.*41790000077' $L; sleep 1; c calls; mark $L; am "" tcstate; more 8 'tc state' $L
${AHL_BOX:-bash $B/box.sh} am cmd cmd telecom set-default-dialer com.example.none > /dev/null 2>&1; sleep 3   # the in-call service is unbound 2 s after the last call
c ring +41790000088; has 10 'setCallState NEW -> RINGING' $BL; sleep 1; c far hangup; has 10 'showMissedCallNotification' $BL; sleep 1
IN
  local L=$O/call/log/io.github.jimbambuli.ahl.dev.log F=$O/call/fake.log BL=$O/call/broker.log
  chk $L 'tc pstn = 1 com.android.phone/com.android.services.telephony.TelephonyConnectionService 1 sim true default .*TelephonyConnectionService.* role true' "PSTN account of the SIM, default for tel:, dialer role available"
  chk $F "Voice CreateCall .*'\+41791234567'" "placeCall: Modem.Voice.CreateCall"; chk $F 'Call Start' "... Call.Start"
  chk $L 'incall (added|state) 1 tel:.*41791234567 self false' "... dialing, a managed call in the default dialer's InCallService"; chk $L 'incall state 4 tel:.*41791234567 self false .* hold true' "... active when the other end answers, can hold"
  chk $F 'Call SendDtmf .* 5' "DTMF"; chk $L 'tc state = true 2 1' "call state off hook (Telecom, TelephonyManager)"
  chk $L 'incall added 2 tel:.*41790000077' "waiting call rings"; chk $F 'Voice HoldAndAccept' "... answered: the active call is held (HoldAndAccept)"; chk $L 'incall state 3 tel:.*41791234567' "... held"
  chk $F 'Call JoinMultiparty' "merge: multiparty"; chk $L 'incall (added|state) 4 null .*conference true' "... a conference, active"; chk $L 'incall children 2' "... with both calls"
  chk $L 'incall removed 7 tel:.*41790000077' "the other end hangs up: removed"; chk $F 'calls *$' "... deleted from ModemManager"; chk $L 'tc state = false 0 0' "... idle again"
  chk $L 'cb call 2' "call state callback: off hook"; chk $L 'cb call 1' "... ringing"; chk $L 'cb call 0' "... idle"
  chk $BL 'LogCall; logged callId' "calls logged (Telecom's CallLogManager, ContactsProvider)"
  chk $BL 'showMissedCallNotification: posting' "missed call: Telecom's notification"
  chk $BL 'call audio: the modem has no audio port or sound card' "audio: the modem's way (none on the fake modem)"
  nofail $L "no failure"; no $O/call/out.txt 'timeout' "nothing missing"; no $BL 'UNIMPLEMENTED|FATAL|phone: .*Exception|telecom: .*Exception' "no unimplemented call"
}

none() {
  run none "" "" "" <<'IN'
am "" biocaps,nfcstate,bioprompt,biocredential; has 20 'done biocredential' $L; has 15 'bio error 12 ' $L   # the prompt's error comes after it was shown (L5-2: not within 1 s)
IN
  local L=$O/none/log/io.github.jimbambuli.ahl.dev.log
  chk $L 'bio feature false manager true fingerprint false' "no fprintd: no feature"
  chk $L 'nfc feature false adapter false' "no neard: no NFC"
  for x in 'strong = 12' 'credential = 11' 'both = 11'; do chk $L "bio can $x" "... canAuthenticate $x"; done
  chk $L 'bio error 12 ' "... prompt"
  no $O/none/broker.log 'UNIMPLEMENTED|FATAL' "no unimplemented call"
}

for p in $PARTS; do if [ -n "$AHL_BOX" ]; then $p; else $p & fi; done; wait   # instances of a Flatpak started at once disturb each other
cat $O/summary.txt
! grep -q '^FAIL' $O/summary.txt
