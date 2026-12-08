# Smoke test "starterplus" (sourced by pkg.sh, AHL_STARTER_APK: the starter's stand-in): what the starter app and the command
# line need beyond startertest.sh, open on the device-ART path (tests/smoke/new-path-open.txt): recordings of a start
# (debug), an installer's session confirmed by the starter, a web link to the desktop's browser, pinned shortcuts.
# Results in $O/summary.txt.
ok=0
chk() { if eval "$2"; then echo "ok   $1"; else echo "FAIL $1   ($2)"; ok=1; fi >> $O/summary.txt; }
rm -f $O/summary.txt
P=io.github.jimbambuli.ahl.st S=io.github.jimbambuli.apkstarter B=$T/broker BL=$AHL_HOME/log/broker.log L=$APPSLOG/io.github.jimbambuli.ahl.st.log SL=$APPSLOG/io.github.jimbambuli.apkstarter.log
python3 -I $B/portalfake.py $O/no > $O/portal.log 2>&1 & PP=$!
rc() { "$@" > $O/last.txt 2>&1 < /dev/null; echo $?; }
new() { wc -l < $1 2> /dev/null || echo 0; }
since() { tail -n +$(($2 + 1)) $1 2> /dev/null; }
swait() { for i in $(seq $(($4 * 10))); do since $1 $2 | grep -qaE "$3" && return 0; sleep 0.1; done; echo "timeout: $3"; return 1; }
$CLI $B/st.apk > $O/install.txt 2>&1; swait $L 0 "ST create" 20
$CLI $S > /dev/null 2>&1; swait $SL 0 'ST starter up' 20
# --- debug: every start of the app recorded (AppConfig debug), here one that crashes
$CLI shell config put $P debug debug > /dev/null; $CLI $P > /dev/null; $CLI $P -- --es cmd crash > /dev/null; sleep 2
for i in $(seq 100); do ls $AHL_HOME/log/debug/*.zip > /dev/null 2>&1 && break; sleep 0.1; done
for Z in $(ls $AHL_HOME/log/debug/$P-*.zip 2> /dev/null); do unzip -l $Z | grep -q Main/activity && break; done
chk "debug: a recording of the start" '[ -n "$Z" ] && unzip -l $Z | grep -q manifest.json && unzip -l $Z | grep -qE "0[0-9]-Main/(activity.txt|views.zip)" && unzip -p $Z "*/log*.txt" | grep -q "ST intent" && unzip -p $Z "*Main/activity.txt" | grep -q "View Hierarchy"'
chk "debug: personal data removed" '! unzip -p $Z "*/log*.txt" "*/activity.txt" | grep -qF "$HOME/" && unzip -p $Z "*/CONTENTS.txt" | grep -q Removed'
chk "debug: listed" '[ -n "$Z" ] && $CLI debug $P | grep -q "$(basename "$Z")"'
$CLI shell config put $P debug > /dev/null
# --- 6: an installer without INSTALL_PACKAGES
# (the APK in its own files directory, as an app store downloads it: shared storage is not part of this test)
D=$APPS/$P/ce/files; mkdir -p $D && cp $B/mod.apk $D/
$CLI $S > /dev/null 2>&1; sleep 1
SN=$(new $SL); n=$(new $L); $CLI $P -- --es cmd install > /dev/null
chk "another app installs: the starter asks, yes" 'swait $L $n "ST session 0 io.github.jimbambuli.ahl.mod" 20 && since $L $n | grep -q "ST session -1 " && swait $SL $SN "ST confirm io.github.jimbambuli.ahl.mod Mod 1.0 from io.github.jimbambuli.ahl.st" 5 && $CLI --list | grep -q "^io.github.jimbambuli.ahl.mod"'
n=$(new $L); $CLI $P -- --es cmd install > /dev/null
chk "... no" 'swait $L $n "ST session 3 " 20'
# an update of an app it installed, asked without user action (USER_ACTION_NOT_REQUIRED, UPDATE_PACKAGES_WITHOUT_USER_ACTION)
SN=$(new $SL); n=$(new $L); $CLI $P -- --es cmd install --ez silent true > /dev/null
chk "its own installed app updated without asking the user" 'swait $L $n "ST session 0 io.github.jimbambuli.ahl.mod" 20 && ! since $L $n | grep -q "ST session -1 " && ! since $SL $SN | grep -q "ST confirm"'
n=$(new $L); $CLI $P -- --es cmd install --ez silent true > /dev/null
chk "... again within 30 s: the user is asked (here: no)" 'swait $L $n "ST session 3 " 20 && since $L $n | grep -q "ST session -1 "'
cp $B/st_old.apk $D/
n=$(new $L); BN=$(new $BL); $CLI $P -- --es cmd install --es apk st_old.apk --ez bypass true > /dev/null
chk "an app cannot give itself the bypass of the low target SDK block" 'swait $BL $BN "io.github.jimbambuli.ahl.st uid [0-9]+ may not bypass the low target SDK block: dropped" 20 && swait $L $n "ST session (3|7) " 20 && ! $CLI list | grep -q io.github.jimbambuli.ahl.stold'
n=$(new $L); chk "a web link of an app: the desktop's browser" '$CLI $P -- --es cmd web > /dev/null; for i in $(seq 50); do grep -q "OpenURI https://example.org/web" $O/portal.log && break; sleep 0.1; done; grep -q "OpenURI https://example.org/web" $O/portal.log'
# --- pinned shortcuts (ahl.Shortcuts): the app asks, the default launcher (the starter) confirms, the shortcut gets a desktop entry that starts it
n=$(new $L); SN=$(new $SL); ES=$DATA/applications/io.github.Jimbambuli.ApkStarter.$P.shortcut.pinned.desktop
chk "requestPinShortcut: the starter confirms, the app gets the result" '$CLI $P -- --es cmd pin > /dev/null; swait $L $n "ST pin supported true requested true" 20 && swait $SL $SN "ST pin shortcut pinned Pinned one valid true accepted true" 20 && swait $L $n "ST pin result 1" 20'
chk "... its desktop entry starts the shortcut" 'for i in $(seq 50); do [ -f $ES ] && break; sleep 0.1; done; grep -qx "Name=Pinned one" $ES && grep -q "^Exec=.* shortcut $P pinned$" $ES && n=$(new $L) && eval "$(sed -n "s/^Exec=//p" $ES)" > /dev/null 2>&1 && swait $L $n "ST intent android.intent.action.VIEW data ahlst://pinned" 10'
kill $PP
cat $O/summary.txt
[ $ok = 0 ]
