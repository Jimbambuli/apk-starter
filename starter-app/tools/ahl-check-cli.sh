# AHL check of the command line (sourced by the runtime's tests/smoke/pkg.sh, LANG=C.UTF-8): a test game pad
# (uinput, private /dev/input dir as the runtime's input.sh) is passed on by apk-starter to the broker; the command
# line installs io.github.jimbambuli.ahl.gamepad (one APK), the desktop entry starts it, the app sees the pad and a button; the
# starter app (English) lists it; the command line uninstalls it.
# env: AHL_INPUT, AHL_INPUT_NODES (set by the caller with the pad), AHL_STARTER_APK. Results: $O/summary.txt
ST=io.github.jimbambuli.apkstarter GP=io.github.jimbambuli.ahl.gamepad
E=$DATA/applications/io.github.Jimbambuli.ApkStarter.$GP.desktop
ok=0; R=$O/summary.txt; : > $R
chk() { if eval "$2"; then echo "ok   $1" >> $R; else echo "FAIL $1   ($2)" >> $R; ok=1; fi; }
B=$AHL_HOME/broker.log
$CLI install $T/broker/gamepad.apk > $O/install.txt 2>&1
$CLI list > $O/list.txt 2>&1
cp $E $O/entry.desktop 2>/dev/null
desktop_exec $GP > $O/start.txt 2>&1
waitlog $APPS/$GP.log 'PAD list' 60; sleep 1
echo "0 key 304 1" > $PAD_CTL; sleep 0.2; echo "0 key 304 0" > $PAD_CTL; sleep 1
spectacle -b -n -f -o $O/shot-1-gamepad.png > /dev/null 2>&1
$CLI > $O/cli-starter.txt 2>&1
waitlog $APPS/$ST.log 'TIME first_frame' 120; sleep 4
drive $ST shot:2-starter-englisch dump > $O/drive1.txt
$CLI uninstall $GP > $O/uninstall.txt 2>&1
$CLI list > $O/list-after.txt 2>&1
sleep 3; drive $ST shot:3-starter-nach-cli-deinstallation dump > $O/drive2.txt
chk "CLI install (one APK)" "grep -qx Success $O/install.txt && grep -q '^$GP ' $O/list.txt"
chk "desktop entry, started by it" "grep -q 'apk-starter start $GP' $O/entry.desktop && grep -q 'TIME first_frame' $APPS/$GP.log"
chk "game pad passed on (AHL_INPUT -> broker EventHub -> app)" "grep -q 'PAD list id .* \"ahl test gamepad\"' $APPS/$GP.log && grep -q 'PAD key down KEYCODE_BUTTON_A' $APPS/$GP.log"
chk "starter (English) lists the CLI-installed app" "grep -q 'VIEWS.*Install APK' $O/drive1.txt && grep -q 'VIEWS.*Gamepad' $O/drive1.txt"
chk "CLI uninstall; entry gone; the starter's list updated (package broadcast)" "grep -qx Success $O/uninstall.txt && ! grep -q '^$GP ' $O/list-after.txt && [ ! -e $E ] && ! grep -q 'VIEWS.*Gamepad' $O/drive2.txt"
cat $R
[ $ok = 0 ]
