# AHL check of the starter app (sourced by the runtime's tests/smoke/pkg.sh, LANG=de_CH.UTF-8): the details of an app are
# complete right after it was installed, before it ever ran (version, data size, permission groups, «install unknown
# apps»), and an update shows at once what it asks for more, also on the open details (package broadcasts).
# env: AHL_STARTER_APK. Results: $O/summary.txt
ST=io.github.jimbambuli.apkstarter SL=$APPS/io.github.jimbambuli.apkstarter.log
ok=0; R=$O/summary.txt; : > $R
chk() { if eval "$2"; then echo "ok   $1" >> $R; else echo "FAIL $1   ($2)" >> $R; ok=1; fi; }
$CLI > $O/start.txt 2>&1; waitlog $SL 'TIME first_frame' 60; sleep 2
$CLI --install $T/broker/st.apk > $O/install.txt 2>&1; sleep 3
drive $ST "click:Start test" wait:2 dump shot:1-installed > $O/d1.txt
chk "installed, never started: listed, details with version and data size" "grep -q 'TextView:1.0 (1)' $O/d1.txt && grep -q 'Zuletzt gestartet | TextView:nie' $O/d1.txt && grep -qE 'Datengrösse \| TextView:[0-9]' $O/d1.txt"
chk "... the permission groups and «install unknown apps»" "grep -q 'MaterialSwitch:Kamera' $O/d1.txt && grep -q 'MaterialSwitch:Installieren unbekannter Apps' $O/d1.txt"
chk "... the app did not run" "[ ! -e $APPS/io.github.jimbambuli.ahl.st.log ] || ! grep -q 'ST create' $APPS/io.github.jimbambuli.ahl.st.log"
$CLI --install $T/broker/st3.apk > $O/update.txt 2>&1; sleep 3
drive $ST dump shot:2-updated > $O/d2.txt
chk "updated while its details are open: new version and the new permission (microphone) at once" "grep -q 'TextView:3.0 (3)' $O/d2.txt && grep -q 'MaterialSwitch:Mikrofon' $O/d2.txt && grep -q 'MaterialSwitch:Kamera' $O/d2.txt && grep -q 'MaterialSwitch:Installieren unbekannter Apps' $O/d2.txt"
cat $R
[ $ok = 0 ]
