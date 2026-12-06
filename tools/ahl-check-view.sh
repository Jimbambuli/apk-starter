# AHL check of the starter app (sourced by the runtime's tests/smoke/pkg.sh, LANG=de_CH.UTF-8): an APK opened from
# outside (double click: `apk-starter --uri file://… STARTER`, VIEW content://) is not installed at once; the starter asks
# first, as Android's PackageInstaller: name, icon and version, Install/Cancel (Update when installed), then Done/Open.
# env: AHL_STARTER_APK. Results: $O/summary.txt, screenshots $O/shot-*.png
ST=io.github.jimbambuli.apkstarter M=io.github.jimbambuli.ahl.mod B=$AHL_HOME/broker.log
mkdir -p "$O/else where"; cp $T/broker/mod.apk "$O/else where/mod.apk"; U="file://${O// /%20}/else%20where/mod.apk"
ok=0; R=$O/summary.txt; : > $R
chk() { if eval "$2"; then echo "ok   $1" >> $R; else echo "FAIL $1   ($2)" >> $R; ok=1; fi; }
$CLI > $O/cli-start.txt 2>&1
waitlog $APPS/$ST.log 'TIME first_frame' 120; sleep 4
$CLI --uri "$U" $ST > $O/view1.txt 2>&1
drive $ST wait:4 "see:Mod installieren?" "see:Version 1.0" shot:1-frage "click:Abbrechen" wait:3 > $O/drive1.txt
$CLI --list > $O/list1.txt 2>&1
$CLI --uri "$U" $ST > $O/view2.txt 2>&1
drive $ST wait:4 "see:Mod installieren?" "click:Installieren" > $O/drive2.txt
waitlog $B "installed $M uid" 60
drive $ST wait:3 "see:Mod installiert" shot:2-oeffnen "see:Fertig" "click:Öffnen" > $O/drive3.txt
waitlog $APPS/$M.log 'TIME first_frame' 60; sleep 2
spectacle -b -n -f -o $O/shot-3-geoeffnet.png > /dev/null 2>&1
$(readlink -f $T/own)/bin/fakein key 56 1 key 62 1 sleep 50 key 62 0 key 56 0; sleep 3
$CLI --uri "$U" $ST > $O/view3.txt 2>&1
drive $ST wait:4 "see:Mod aktualisieren?" shot:4-aktualisieren "see:Aktualisieren" "click:Abbrechen" wait:2 > $O/drive4.txt
chk "VIEW from outside: the question first (name, version), Cancel installs nothing" "grep -q 'PASS see:Mod installieren?' $O/drive1.txt && grep -q 'PASS see:Version 1.0' $O/drive1.txt && grep -q 'PASS click:Abbrechen' $O/drive1.txt && ! grep -q '^$M' $O/list1.txt"
chk "Install: installed by the starter" "grep -q 'PASS click:Installieren' $O/drive2.txt && grep -q 'installed $M uid .* by $ST' $B"
chk "afterwards Done/Open; Open starts the app" "grep -q 'PASS click:Öffnen' $O/drive3.txt && grep -q 'TIME first_frame' $APPS/$M.log"
chk "installed already: Update" "grep -q 'PASS see:Mod aktualisieren?' $O/drive4.txt && grep -q 'PASS see:Aktualisieren' $O/drive4.txt"
cat $R
[ $ok = 0 ]
