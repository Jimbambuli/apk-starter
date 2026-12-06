# AHL check of the starter app's permission switches (sourced by the runtime's tests/smoke/pkg.sh, LANG=de_CH.UTF-8): a switch
# in the details grants or revokes the group at the broker, and shows the broker's state after another app was chosen and
# after the broker started again. env: AHL_STARTER_APK. Results: $O/summary.txt, screenshots $O/shot-*.png
ST=io.github.jimbambuli.apkstarter P=io.github.jimbambuli.ahl.st SL=$APPS/io.github.jimbambuli.apkstarter.log L=$APPS/io.github.jimbambuli.ahl.st.log B=$AHL_HOME/broker.log
ok=0; R=$O/summary.txt; : > $R
chk() { if eval "$2"; then echo "ok   $1" >> $R; else echo "FAIL $1   ($2)" >> $R; ok=1; fi; }
n() { wc -l < $1 2> /dev/null || echo 0; }
swait() { for i in $(seq $(($4 * 10))); do tail -n +$(($2 + 1)) $1 2> /dev/null | grep -qaE "$3" && return 0; sleep 0.1; done; echo "timeout: $3"; return 1; }
on() { grep -q 'MaterialSwitch,checked:Kamera' $1; }
off() { grep -q 'MaterialSwitch:Kamera' $1; }
back() { drive $ST "click:Mod" wait:2 "click:Start test" wait:3 "scrollto:Kamera" dump "$@"; }   # another app chosen, then this one again (the list beside the details: a window wide enough)
$CLI --install $T/broker/st.apk > $O/install.txt 2>&1; $CLI --install $T/broker/mod.apk >> $O/install.txt 2>&1
$CLI --size 1400x760 $ST > $O/start.txt 2>&1
waitlog $SL 'TIME first_frame' 60; sleep 3
drive $ST "click:Start test" wait:3 "scrollto:Kamera" dump shot:1-before > $O/d1.txt
chk "before: Kamera off" "off $O/d1.txt"
c=$(n $B); drive $ST "click:Kamera" wait:2 > $O/d2.txt
chk "switched on: granted at the broker" "swait $B $c 'granted android.permission.CAMERA to $P uid' 10"
chk "another app and back: on" "back shot:2-on > $O/d3.txt && on $O/d3.txt"
c=$(n $B); drive $ST "click:Kamera" wait:2 > $O/d4.txt
chk "switched off: revoked at the broker" "swait $B $c 'revoked android.permission.CAMERA to $P uid' 10"
chk "another app and back: off" "back shot:3-off > $O/d5.txt && off $O/d5.txt"
c=$(n $B); drive $ST "click:Kamera" wait:2 > $O/d6.txt
chk "on again" "swait $B $c 'granted android.permission.CAMERA to $P uid' 10"
$CLI --install $T/broker/work.apk > $O/install2.txt 2>&1   # an app with a permission of its own: the grants are restored, a decision stays
chk "another app with its own permission installed: still on" "back shot:4-work > $O/d6b.txt && on $O/d6b.txt"
$CLI stop > /dev/null 2>&1; sleep 1
c=$(n $SL); $CLI > /dev/null 2>&1; for i in $(seq 100); do [ $(n $SL) -gt $c ] && grep -q first_frame $SL && break; sleep 0.2; done; sleep 3
drive $ST "click:Start test" wait:3 "scrollto:Kamera" dump shot:5-restart > $O/d7.txt
chk "the broker started again: on" "on $O/d7.txt"
c=$(n $L); $CLI $P > /dev/null 2>&1
chk "... and the app has it" "swait $L $c 'camera true' 20"
cat $R
