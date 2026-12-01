# Weg C probe of the starter app (sourced by the runtime's broker/pkg.sh; a desktop of scale 1.5; build host): its activity is relaunched
# while its first work runs (the desktop's fractional scale comes with its window), from the third start on at once with
# an app selected; the set-up of Aurora Store, begun before the relaunch, downloads and installs it after that; then Aurora
# Store starts. env: WEGC_STARTER_APK. Results: $O/summary.txt
ST=io.github.jimbambuli.apkstarter AU=com.aurora.store L=$APPS/io.github.jimbambuli.apkstarter.log
ok=0; R=$O/summary.txt; : > $R
chk() { if eval "$2"; then echo "ok   $1" >> $R; else echo "FAIL $1   ($2)" >> $R; ok=1; fi; }
KSCREEN_BACKEND_INPROCESS=1 KSCREEN_BACKEND=KSC_KWayland.so timeout 20 kscreen-doctor output.1.scale.1.5 > $O/scale.txt 2>&1; sleep 1
for k in 1 2 3; do
  $CLI > $O/cli-$k.txt 2>&1; waitlog $L 'TIME first_frame' 60; sleep 3
  $CLI stop > /dev/null; cp $L $O/start-$k.log
done
chk "relaunched at the start" "grep -q 'relaunch $ST.MainActivity.*CONFIG_DENSITY' $L"
$CLI --setup-aurora > $O/setup.txt 2>&1
for i in $(seq 120); do $CLI list | grep -q "^$AU " && break; sleep 1; done
chk "Aurora Store set up" "$CLI list | grep -q '^$AU '"
for i in 1 2 3; do $CLI stop > /dev/null; $CLI > /dev/null 2>&1; sleep 4; done
chk "no crash of the starter" "! grep -q 'FATAL EXCEPTION' $L $O/start-*.log"
$CLI $AU > $O/aurora.txt 2>&1; waitlog $APPS/$AU.log 'TIME first_frame' 60; sleep 10
spectacle -b -n -f -o $O/shot-aurora.png > /dev/null 2>&1
chk "Aurora Store starts" "grep -q 'TIME first_frame' $APPS/$AU.log && ! grep -qE 'FATAL EXCEPTION|Fatal signal' $APPS/$AU.log && $CLI list > /dev/null && ! grep -q 'process $AU pid .* ended' $WEGC_HOME/broker.log"
cat $R
[ $ok = 0 ]
