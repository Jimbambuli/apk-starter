# AHL check of the starter app (sourced by the runtime's tests/smoke/pkg.sh, LANG=de_CH.UTF-8): a session install of an app
# store (the test app io.github.jimbambuli.ahl.st, no INSTALL_PACKAGES) as AOSP's installer does it. Op not decided: the starter blocks
# the unknown source (the op becomes errored), Abbrechen ends the session; Einstellungen -> the page with the switch, on,
# back -> the install question, installed. Allowed: only the update question. USER_ACTION_NOT_REQUIRED: no question.
# Op denied: blocked again. env: AHL_STARTER_APK. Results: $O/summary.txt
ST=io.github.jimbambuli.apkstarter P=io.github.jimbambuli.ahl.st SL=$APPS/io.github.jimbambuli.apkstarter.log L=$APPS/io.github.jimbambuli.ahl.st.log B=$AHL_HOME/broker.log
ok=0; R=$O/summary.txt; : > $R
chk() { if eval "$2"; then echo "ok   $1" >> $R; else echo "FAIL $1   ($2)" >> $R; ok=1; fi; }
n() { wc -l < $1 2> /dev/null || echo 0; }
swait() { for i in $(seq $(($4 * 10))); do tail -n +$(($2 + 1)) $1 2> /dev/null | grep -qaE "$3" && return 0; sleep 0.1; done; echo "timeout: $3"; return 1; }
$CLI --install $T/broker/st.apk > $O/install.txt 2>&1
for d in storage media/0; do [ -d $AHL_HOME/run/$d ] && mkdir -p $AHL_HOME/run/$d/Android/data/$P/files && cp $T/broker/mod.apk $AHL_HOME/run/$d/Android/data/$P/files/; done
c=$(n $L); $CLI $P -- --es cmd unknown > /dev/null 2>&1
chk "before: canRequestPackageInstalls false" "swait $L $c 'ST unknown false' 20"
# 1: not decided -> blocked, the op errored; Abbrechen ends the session
c=$(n $L); b=$(n $B); $CLI $P -- --es cmd install > /dev/null 2>&1; swait $L $c 'ST session -1 ' 20; sleep 4
drive $ST dump shot:1-blocked > $O/d1.txt
chk "unknown source: the starter blocks (source app, warning, Einstellungen), no install question" "grep -q 'Start test' $O/d1.txt && grep -q 'Aus Sicherheitsgründen' $O/d1.txt && grep -q 'Einstellungen' $O/d1.txt && ! grep -q 'Mod installieren?' $O/d1.txt"
chk "... the op not decided before: now errored, set by the starter" "swait $B $b 'appops io.github.jimbambuli.ahl.st uid [0-9]+ REQUEST_INSTALL_PACKAGES = (deny|errored)' 5"
drive $ST "click:Abbrechen" wait:2 > $O/d2.txt
chk "Abbrechen: the session ends (aborted), nothing installed" "swait $L $c 'ST session 3 ' 15 && ! $CLI --list | grep -q '^io.github.jimbambuli.ahl.mod'"
# 2: blocked -> Einstellungen -> the switch on -> back: the install question -> installed
c=$(n $L); $CLI $P -- --es cmd install > /dev/null 2>&1; swait $L $c 'ST session -1 ' 20; sleep 4
drive $ST "click:Einstellungen" wait:3 dump shot:2-page > $O/d3.txt
chk "Einstellungen: the page of the source app with the switch (off)" "grep -q 'MaterialSwitch:Dieser Quelle vertrauen' $O/d3.txt && grep -q 'Start test' $O/d3.txt"
drive $ST "click:Dieser Quelle vertrauen" wait:1 tapxy:28,80 wait:3 dump shot:3-question > $O/d4.txt
chk "switched on, back: the install question" "grep -q 'Mod installieren?' $O/d4.txt && ! grep -q 'Aus Sicherheitsgründen' $O/d4.txt"
drive $ST "click:Installieren" wait:3 > $O/d5.txt
chk "... installed" "swait $L $c 'ST session 0 io.github.jimbambuli.ahl.mod' 20"
# 3: allowed: an update asks only the update question
c=$(n $L); $CLI $P -- --es cmd install > /dev/null 2>&1; swait $L $c 'ST session -1 ' 20; sleep 4
drive $ST dump shot:4-update > $O/d6.txt
chk "allowed: only the update question" "grep -q 'Mod aktualisieren?' $O/d6.txt && ! grep -q 'Aus Sicherheitsgründen' $O/d6.txt"
drive $ST "click:Aktualisieren" wait:3 > $O/d7.txt
chk "... updated" "swait $L $c 'ST session 0 io.github.jimbambuli.ahl.mod' 20"
# 4: USER_ACTION_NOT_REQUIRED, its own installed app: no question; the second within 30 s asks
c=$(n $L); s=$(n $SL); $CLI $P -- --es cmd install --ez silent true > /dev/null 2>&1
chk "update without user action: no question" "swait $L $c 'ST session 0 io.github.jimbambuli.ahl.mod' 20 && ! tail -n +$((c + 1)) $L | grep -q 'ST session -1 '"
c=$(n $L); $CLI $P -- --es cmd install --ez silent true > /dev/null 2>&1; swait $L $c 'ST session -1 ' 20; sleep 4
drive $ST dump shot:5-again > $O/d8.txt
chk "... again within 30 s: the update question" "grep -q 'Mod aktualisieren?' $O/d8.txt"
drive $ST "click:Abbrechen" wait:2 > $O/d9.txt
chk "... Abbrechen: aborted" "swait $L $c 'ST session 3 ' 15"
# 5: switched off (the shell, as in the settings): blocked again
$CLI shell cmd appops set $P REQUEST_INSTALL_PACKAGES deny > $O/appops.txt 2>&1
c=$(n $L); $CLI $P -- --es cmd install > /dev/null 2>&1; swait $L $c 'ST session -1 ' 20; sleep 4
drive $ST dump shot:6-denied > $O/d10.txt
chk "denied: blocked again" "grep -q 'Aus Sicherheitsgründen' $O/d10.txt && ! grep -q 'Mod aktualisieren?' $O/d10.txt"
drive $ST "click:Abbrechen" wait:2 > $O/d11.txt
chk "... Abbrechen: aborted" "swait $L $c 'ST session 3 ' 15"
cat $R
[ $ok = 0 ]
