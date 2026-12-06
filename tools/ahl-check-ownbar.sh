# AHL check of the starter app's own window bar in its menu (sourced by the runtime's tests/smoke/pkg.sh, LANG=de_CH.UTF-8).
# env: AHL_STARTER_APK (this app). Results: $O/summary.txt, screenshots $O/shot-*.png
ST=io.github.jimbambuli.apkstarter
ok=0; R=$O/summary.txt; : > $R
chk() { if eval "$2"; then echo "ok   $1" >> $R; else echo "FAIL $1   ($2)" >> $R; ok=1; fi; }
$CLI --size 480x640 $ST > $O/start.txt 2>&1
waitlog $APPS/$ST.log 'TIME first_frame' 60; sleep 3
# the menu button below our header (A3 default, with Back: 48 px high in this window)
drive $ST tapxy:452,80 wait:2 "click:Fensterleiste…" wait:2 shot:1 "see:Gilt ab dem nächsten Start von APK Starter." dump "click:Vom System" wait:3 "click:Schliessen" > $O/d1.txt
chk "none chosen: with back button marked (the runtime's default)" "grep -q 'RadioButton,checked:Mit Zurück-Knopf' $O/d1.txt"
chk "chosen in the menu: the starter's own config" "grep -q 'PASS click:Vom System' $O/d1.txt && $CLI shell config get $ST | grep -qx bar=system"
drive $ST tapxy:452,80 wait:2 "click:Fensterleiste…" wait:2 dump "click:Mit Zurück-Knopf" wait:3 "click:Schliessen" > $O/d2.txt
chk "... shown as chosen, and back again" "grep -q 'RadioButton,checked:Vom System' $O/d2.txt && $CLI shell config get $ST | grep -qx bar=back"
cat $R
[ $ok = 0 ]
