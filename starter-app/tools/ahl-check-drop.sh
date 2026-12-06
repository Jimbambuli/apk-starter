# AHL check of the starter app (sourced by the runtime's tests/smoke/pkg.sh): an APK dragged from another client (the
# runtime's testdnd, as a file manager) onto the starter's window is installed (MainActivity.onDrag, as 0.9.5; W10 15d).
# env: AHL_STARTER_APK. Results: $O/summary.txt, screenshots $O/shot-*.png
ST=io.github.jimbambuli.apkstarter HP=io.github.jimbambuli.ahl.hello
DL=$AHL_HOME/run/storage/Download; mkdir -p $DL; cp $T/broker/hello.apk $DL/
ok=0; R=$O/summary.txt; : > $R
chk() { if eval "$2"; then echo "ok   $1" >> $R; else echo "FAIL $1   ($2)" >> $R; ok=1; fi; }
B=$AHL_HOME/broker.log
$CLI > $O/cli-start.txt 2>&1
waitlog $APPS/$ST.log 'TIME first_frame' 120; sleep 4
$(readlink -f $T/own)/bin/testdnd file://$DL/hello.apk > $O/testdnd.log 2>&1 & TD=$!
sleep 2
drive $ST shot:1-start "dragin:testdnd,50%,60" wait:2 shot:2-dropped > $O/drive1.txt
waitlog $B "installed $HP uid" 60
sleep 2; kill $TD
grep -a "took a drop\|drop for\|installed $HP" $B > $O/broker-drop.txt
chk "starter: an APK dropped on its window from a file manager is installed by the starter, no question (as 0.9.5)" "grep -q 'installed $HP uid .* by $ST' $B"
chk "... the broker gave it from what the desktop offered (text/uri-list read along), the drop taken" "grep -q 'drop for $ST: 1 of 1 file' $B && grep -q 'testdnd .* finished' $O/testdnd.log"
chk "no crash" "! grep -aqE 'FATAL EXCEPTION|Fatal signal' $APPS/$ST.log"
