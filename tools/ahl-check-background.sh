# AHL check of the switch that keeps the Android services ready (sourced by the runtime's tests/smoke/pkg.sh, LANG=de_CH.UTF-8,
# AHL_AUTOSTART a directory). env: AHL_STARTER_APK (this app). Results: $O/summary.txt, screenshots $O/shot-*.png
ST=io.github.jimbambuli.apkstarter
ok=0; R=$O/summary.txt; : > $R
chk() { if eval "$2"; then echo "ok   $1" >> $R; else echo "FAIL $1   ($2)" >> $R; ok=1; fi; }
until_() { for i in $(seq 50); do eval "$1" && return 0; sleep 0.1; done; return 1; }
E=$AHL_AUTOSTART/io.github.Jimbambuli.ApkStarter.desktop
$CLI --size 480x640 $ST > $O/start.txt 2>&1
waitlog $APPS/$ST.log 'TIME first_frame' 60; sleep 3
chk "off" "$CLI shell config get $ST | grep -qx background=null && [ ! -e $E ]"
drive $ST tapxy:452,33 wait:2 "click:Android-Dienste…" wait:2 shot:1 "see:Apps starten schneller, braucht dauerhaft etwas mehr Arbeitsspeicher." "click:Android-Dienste im Hintergrund bereithalten" wait:3 shot:2 > $O/d1.txt
chk "switched on: kept, the entry" "until_ '[ -e $E ]' && $CLI shell config get $ST | grep -qx background=1"
drive $ST "click:Android-Dienste im Hintergrund bereithalten" wait:2 "click:Schliessen" > $O/d2.txt
chk "switched off: the entry gone" "until_ '[ ! -e $E ]' && $CLI shell config get $ST | grep -qx background=null"
cat $R
[ $ok = 0 ]
