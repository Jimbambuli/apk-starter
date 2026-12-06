# AHL check of the starter app's details (sourced by the runtime's tests/smoke/pkg.sh, LANG=de_CH.UTF-8): menu entry, Android
# version, window bar, debug, permissions, data, the question of another installer, the message about an end.
# env: AHL_STARTER_APK (this app). Results: $O/summary.txt, screenshots $O/shot-*.png
ST=io.github.jimbambuli.apkstarter P=io.github.jimbambuli.ahl.st B=$T/broker L=$APPS/$P.log
E=$DATA/applications/io.github.Jimbambuli.ApkStarter.$P.desktop
ok=0; R=$O/summary.txt; : > $R
chk() { if eval "$2"; then echo "ok   $1" >> $R; else echo "FAIL $1   ($2)" >> $R; ok=1; fi; }
until_() { for i in $(seq 100); do eval "$1" && return 0; sleep 0.1; done; return 1; }
$CLI --install $B/st.apk > $O/install.txt 2>&1
$CLI --size 900x700 $ST > $O/start.txt 2>&1
waitlog $APPS/$ST.log 'TIME first_frame' 60; sleep 3
drive $ST shot:1-liste "click:Start test" wait:3 shot:2-details dump > $O/d1.txt
chk "menu entry shown" "grep -q 'PASS' $O/d1.txt && grep -q 'Aus dem Menü entfernen' $O/d1.txt"
chk "data size shown" "grep -qE '[0-9] (kB|B|MB)|[0-9],?[0-9]* (kB|B)' $O/d1.txt"
drive $ST "click:Aus dem Menü entfernen" wait:3 shot:3-entfernt > $O/d2.txt
chk "menu entry removed" "until_ '[ ! -e $E ]'"
drive $ST "click:Zum Menü hinzufügen" wait:3 > $O/d3.txt
chk "menu entry made" "until_ '[ -e $E ]'"
drive $ST "scrollto:Android 14 (SDK 34)" "click:Android 14 (SDK 34)" wait:2 > $O/d4.txt   # the window fits the screen (800 px): what is below its edge is scrolled to, as a user does
chk "Android version kept" "until_ '$CLI shell config get $P | grep -qx sdk=34'"
chk "window bar: none chosen shows the default, with back button (A3, as 0.9.5)" "grep -q 'RadioButton,checked:Mit Zurück-Knopf' $O/d1.txt"
drive $ST "scrollto:Vom System" "click:Vom System" wait:2 > $O/d4a.txt
chk "window bar kept (A3: from the system)" "until_ '$CLI shell config get $P | grep -qx bar=system'"
drive $ST "scrollto:Mit Zurück-Knopf" "click:Mit Zurück-Knopf" wait:2 > $O/d4b.txt
chk "window bar kept (A3: with back button)" "until_ '$CLI shell config get $P | grep -qx bar=back'"
drive $ST "scrollto:Debug ausführlich" "click:Debug" wait:2 "click:Debug ausführlich" wait:2 > $O/d5.txt
$CLI shell config get $P > $O/config.txt
$CLI --list > /dev/null
$CLI $P > /dev/null 2>&1; waitlog $L 'ST create sdk 34' 20 > /dev/null
chk "... and the app sees it" "grep -q 'ST create sdk 34' $L"
chk "permission of the app not granted" "grep -q 'camera false' $L"
$CLI $P -- --es cmd kill > /dev/null 2>&1; sleep 2   # its window lies over the details
drive $ST "click:Schliessen" wait:1 "scrollto:Kamera" shot:4 "click:Kamera" wait:2 > $O/d6.txt
chk "permission switched on" "grep -q 'granted android.permission.CAMERA to $P' $AHL_HOME/broker.log"
drive $ST "scrollto:Daten löschen…" "click:Daten löschen…" wait:2 shot:5-frage "click:Daten löschen" wait:3 > $O/d7.txt
chk "data deleted after the question" "grep -q 'data of $P cleared' $AHL_HOME/broker.log"
$CLI $P > /dev/null 2>&1; sleep 2; $CLI $P -- --es cmd exit > /dev/null 2>&1; sleep 2
drive $ST "see:Start test wurde unexpected" shot:6-ende dump > $O/d8.txt
chk "its end told" "grep -q 'wurde unerwartet beendet' $O/d8.txt"
drive $ST "click:Schliessen" wait:1 > /dev/null
for d in storage media/0; do [ -d $AHL_HOME/run/$d ] && mkdir -p $AHL_HOME/run/$d/Android/data/$P/files && cp $B/mod.apk $AHL_HOME/run/$d/Android/data/$P/files/; done   # where the test app reads it (its external files dir, as startertest.sh)
$CLI $P > /dev/null 2>&1; sleep 1; n=$(wc -l < $L); $CLI $P -- --es cmd install > /dev/null 2>&1; sleep 3
drive $ST shot:7-installieren "see:Mod installieren?" "click:Installieren" wait:4 > $O/d9.txt
chk "another app's install asked and done" "grep -q 'PASS see:Mod installieren' $O/d9.txt && tail -n +$n $L | grep -q 'ST session 0 io.github.jimbambuli.ahl.mod'"
cat $R
