# AHL check of the starter app (sourced by the runtime's tests/smoke/pkg.sh, LANG=de_CH.UTF-8): an app built for an old
# Android version (target SDK 22, below the minimum Android installs) is installed only when the user says so. Opened from
# outside (VIEW) the question says it and offers «Trotzdem installieren»; Cancel installs nothing. Dropped on the window:
# a question of its own. A 32-bit app is refused with a message that says so (a Snackbar: shot-3-32bit).
# env: AHL_STARTER_APK. Results: $O/summary.txt, screenshots $O/shot-*.png
ST=io.github.jimbambuli.apkstarter M=io.github.jimbambuli.ahl.stold B=$AHL_HOME/broker.log
mkdir -p $O/files; cp $T/broker/st_old.apk $T/broker/st_arm.apk $O/files/
DL=$AHL_HOME/run/storage/Download; mkdir -p $DL; cp $T/broker/st_old.apk $DL/
ok=0; R=$O/summary.txt; : > $R
chk() { if eval "$2"; then echo "ok   $1" >> $R; else echo "FAIL $1   ($2)" >> $R; ok=1; fi; }
TEXT="Diese App wurde für eine alte Android-Version gebaut. Sie kann unsicher sein oder nicht richtig funktionieren."
$CLI > $O/cli-start.txt 2>&1
waitlog $APPS/$ST.log 'TIME first_frame' 120; sleep 4
$CLI --uri file://$O/files/st_old.apk $ST > $O/view1.txt 2>&1
drive $ST wait:4 "see:Old test installieren?" "see:Trotzdem installieren" shot:1-frage "click:Abbrechen" wait:3 > $O/drive1.txt
$CLI --list > $O/list1.txt 2>&1
$CLI --uri file://$O/files/st_old.apk $ST > $O/view2.txt 2>&1
drive $ST wait:4 "see:Old test installieren?" "click:Trotzdem installieren" > $O/drive2.txt
waitlog $B "installed $M uid" 60
drive $ST wait:3 "see:Old test installiert" "click:Öffnen" > $O/drive3.txt
waitlog $APPS/$M.log 'ST create' 60; sleep 2
$CLI uninstall $M > $O/uninstall.txt 2>&1
$(readlink -f $T/own)/bin/testdnd file://$DL/st_old.apk > $O/testdnd.log 2>&1 & TD=$!
sleep 2
drive $ST "dragin:testdnd,50%,60" wait:3 "see:Old test trotzdem installieren?" "see:$TEXT" shot:2-drop "click:Trotzdem installieren" > $O/drive4.txt
for i in $(seq 60); do [ $(grep -c "installed $M uid" $B) -ge 2 ] && break; sleep 1; done
kill $TD 2> /dev/null
c=$(grep -c "created by $ST" $B)
$CLI --uri file://$O/files/st_arm.apk $ST > $O/view32.txt 2>&1
drive $ST wait:1 shot:3-32bit dump > $O/drive5.txt; sleep 3   # the message is a Snackbar, not in the views appdrive sees: the shot shows it
$CLI --list > $O/list2.txt 2>&1
chk "VIEW of an old app: the question says so (Trotzdem installieren), Cancel installs nothing" "grep -q 'PASS see:Old test installieren?' $O/drive1.txt && grep -q 'PASS see:Trotzdem installieren' $O/drive1.txt && grep -q 'PASS click:Abbrechen' $O/drive1.txt && ! grep -q '^$M' $O/list1.txt"
chk "... the broker refused nothing before the question (no session)" "! grep -q 'app $M targets deprecated sdk version' $B"
chk "Trotzdem installieren: installed by the starter, Open starts it" "grep -q 'PASS click:Trotzdem installieren' $O/drive2.txt && grep -q 'installed $M uid .* by $ST' $B && grep -q 'PASS click:Öffnen' $O/drive3.txt && grep -q 'ST create' $APPS/$M.log"
chk "dropped on the window: its own question, then installed" "grep -q 'PASS see:Old test trotzdem installieren?' $O/drive4.txt && grep -q 'PASS see:Diese App' $O/drive4.txt && [ \$(grep -c 'installed $M uid .* by $ST' $B) -ge 2 ]"
chk "a 32-bit app: refused before a question or session (the message: shot-3-32bit), not installed" "! grep -q 'Start test installieren?' $O/drive5.txt && [ \$(grep -c 'created by $ST' $B) = $c ] && ! grep -q '^io.github.jimbambuli.ahl.starm' $O/list2.txt"
chk "no crash" "! grep -aqE 'FATAL EXCEPTION|Fatal signal' $APPS/$ST.log"
cat $R
[ $ok = 0 ]
