# AHL check of the starter app (sourced by the runtime's tests/smoke/pkg.sh, LANG=de_CH.UTF-8): «install unknown apps» of an
# app store (Aurora Store asks PackageManager.canRequestPackageInstalls before it installs). The test app io.github.jimbambuli.ahl.st
# (REQUEST_INSTALL_PACKAGES) may not, opens Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES: the starter's page with the switch;
# switched on, the app gets RESULT_OK and may; its session install asks only the install question; the choice stays when
# the broker starts again; the switch in the app's details turns it off. env: AHL_STARTER_APK. Results: $O/summary.txt
ST=io.github.jimbambuli.apkstarter P=io.github.jimbambuli.ahl.st SL=$APPS/io.github.jimbambuli.apkstarter.log L=$APPS/io.github.jimbambuli.ahl.st.log B=$AHL_HOME/broker.log
ok=0; R=$O/summary.txt; : > $R
chk() { if eval "$2"; then echo "ok   $1" >> $R; else echo "FAIL $1   ($2)" >> $R; ok=1; fi; }
n() { wc -l < $1 2> /dev/null || echo 0; }
swait() { for i in $(seq $(($4 * 10))); do tail -n +$(($2 + 1)) $1 2> /dev/null | grep -qaE "$3" && return 0; sleep 0.1; done; echo "timeout: $3"; return 1; }
$CLI --install $T/broker/st.apk > $O/install.txt 2>&1
for d in storage media/0; do [ -d $AHL_HOME/run/$d ] && mkdir -p $AHL_HOME/run/$d/Android/data/$P/files && cp $T/broker/mod.apk $AHL_HOME/run/$d/Android/data/$P/files/; done
c=$(n $L); $CLI $P -- --es cmd unknown > /dev/null 2>&1
chk "before: canRequestPackageInstalls false" "swait $L $c 'ST unknown false' 20"
c=$(n $L); $CLI $P -- --es cmd sources > /dev/null 2>&1; waitlog $SL 'TIME first_frame' 60; sleep 2
drive $ST dump shot:1-page > $O/d1.txt
chk "ACTION_MANAGE_UNKNOWN_APP_SOURCES: the starter's page, title and switch (off)" "grep -q 'Installieren unbekannter Apps' $O/d1.txt && grep -q 'MaterialSwitch:Dieser Quelle vertrauen' $O/d1.txt && grep -q 'Start test' $O/d1.txt"
drive $ST "click:Dieser Quelle vertrauen" wait:1 shot:2-on > $O/d2.txt
grep -a "appops" $B | tail -3 > $O/appops.txt
chk "switched on: the app op allowed (by the starter)" "grep -q 'io.github.jimbambuli.ahl.st uid .* REQUEST_INSTALL_PACKAGES = allow' $O/appops.txt"
drive $ST close: wait:2 > $O/d3.txt
chk "page closed: the app gets RESULT_OK and may install" "swait $L $c 'ST result 1 -1 unknown true' 15"
c=$(n $L); $CLI $P -- --es cmd install > /dev/null 2>&1; sleep 4
drive $ST dump shot:3-install > $O/d4.txt
chk "session install: only the install question, no unknown source question" "grep -q 'Mod installieren?' $O/d4.txt && ! grep -qi 'unbekannt' $O/d4.txt"
drive $ST "click:Installieren" wait:3 > $O/d5.txt
chk "... installed" "swait $L $c 'ST session 0 io.github.jimbambuli.ahl.mod' 20"
$CLI stop > /dev/null 2>&1; sleep 1
c=$(n $L); $CLI $P -- --es cmd unknown > /dev/null 2>&1
chk "the broker started again: still allowed" "swait $L $c 'ST unknown true' 30"
c=$(n $SL); $CLI > /dev/null 2>&1; for i in $(seq 100); do [ $(n $SL) -gt $c ] && grep -q first_frame $SL && break; sleep 0.2; done; sleep 3
drive $ST "click:Start test" wait:2 dump shot:4-details > $O/d6.txt
chk "details of the app: the switch, on" "grep -q 'MaterialSwitch,checked:Installieren unbekannter Apps' $O/d6.txt"
drive $ST "click:Installieren unbekannter Apps" wait:1 dump > $O/d7.txt
c=$(n $L); $CLI $P -- --es cmd unknown > /dev/null 2>&1
chk "switched off in the details: false" "grep -q 'MaterialSwitch:Installieren unbekannter Apps' $O/d7.txt && swait $L $c 'ST unknown false' 20"
cat $R
[ $ok = 0 ]
