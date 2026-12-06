# AHL check of the starter app's About dialog (sourced by the runtime's tests/smoke/pkg.sh, LANG=de_CH.UTF-8): the build
# versions of the app and the runtime (ro.ahl.build.* of the tree's data/build.prop).
# env: AHL_STARTER_APK (this app), SA_COMMIT (optional: the app's expected commit). Results: $O/summary.txt, $O/shot-about.png
ST=io.github.jimbambuli.apkstarter P=$T/data/build.prop
ok=0; R=$O/summary.txt; : > $R
chk() { if eval "$2"; then echo "ok   $1" >> $R; else echo "FAIL $1   ($2)" >> $R; ok=1; fi; }
C=${SA_COMMIT:-'[0-9a-f]{12}'}
v() { sed -n "s/^ro.ahl.build.$1=//p" $P; }
$CLI --size 480x640 $ST > $O/start.txt 2>&1
waitlog $APPS/$ST.log 'TIME first_frame' 60; sleep 3
drive $ST tapxy:452,80 wait:2 "click:Über APK Starter" wait:2 shot:about dump "click:OK" > $O/d1.txt
chk "the tree records its build" "[ -n \"$(v runtime)\" ] && [ -n \"$(v art)\" ] && [ -n \"$(v digitalis)\" ]"
chk "starter app: version and commit" "grep -qE 'Starter-App: 0\.9\.9[^ ]* \($C\)' $O/d1.txt"
chk "runtime commit" "grep -q 'Laufzeit: $(v runtime)' $O/d1.txt"
chk "Digitalis" "grep -q 'Digitalis: $(v digitalis) (binary_translation $(v binary_translation))' $O/d1.txt"
chk "ART: AOSP build id and art's revision" "grep -qE 'ART: [A-Z0-9.]+ \(art $(v art)\)' $O/d1.txt"
cat $P >> $R
cat $R
[ $ok = 0 ]
