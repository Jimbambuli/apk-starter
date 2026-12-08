# Smoke test "pkg" (sourced by pkg.sh, run with LANG=de_CH.UTF-8): the command line installs the split test app as one
# session (base + language split; the base alone is refused: it requires its splits), lists it, writes its desktop
# entry (Name and Name[de], icon); a split alone goes into the installed package (install -p: the session inherits the
# base); the entry's Exec starts it (label from the split, the desktop's language as the system's); the command line
# uninstalls it (entry, icon, data gone). The shell's debugging commands on the running app (apk-starter shell: dumpsys
# activity top, cmd window dump-visible-window-views, input). A WebView app; an app for Android 8 (its shared libraries).
# AOSP's means of the device world's driver world.sh (its functions on this world: sh, dumpsys, frames, winpos, chk): the start's
# first frame from am start -W (TotalTime, apk-starter start prints it) and the frames from dumpsys gfxinfo. Results in $O/summary.txt.
# Not here: uses-library in an isolated process of the app (open, see the part iso in new-path-open.txt).
B=$T/broker WL=$APPSLOG L=$AHL_HOME/log/system.log; export AHL_B=$B; . $B/layout.sh; ahl_layout $AHL_HOME   # as world_start
. $B/world.sh; ok=0; : > $O/summary.txt
P=io.github.jimbambuli.ahl.split
E=$DATA/applications/io.github.Jimbambuli.ApkStarter.io.github.jimbambuli.ahl.split.desktop
I=$DATA/icons/hicolor/256x256/apps/io.github.Jimbambuli.ApkStarter.io.github.jimbambuli.ahl.split.png
$CLI install $T/broker/split.apk > $O/install-base.txt 2>&1
$CLI install $T/broker/split.apk $T/broker/split_de.apk > $O/install.txt 2>&1
$CLI list > $O/list.txt 2>&1
$CLI shell cmd package install -p io.github.jimbambuli.ahl.split -S $(stat -c %s $T/broker/split_de.apk) < $T/broker/split_de.apk > $O/install-inherit.txt 2>&1
cp $E $O/entry.desktop 2>/dev/null; cp $I $O/icon.png 2>/dev/null
desktop_exec $P > $O/start.txt 2>&1
TT=$(sed -n 's/^TotalTime: //p' $O/start.txt); [ -n "$TT" ] && echo "time   started by the entry: first frame $TT ms after the start (am start -W TotalTime)" >> $O/times.txt
waitlog $APPSLOG/$P.log 'SPLIT label' 10 > /dev/null; sleep 1
spectacle -b -n -f -o $O/shot-split.png > /dev/null 2>&1
F=$(frames $P)
$CLI shell dumpsys activity top > $O/top.txt 2>&1
dumpsys window windows > $O/windows.txt 2>&1
$CLI shell cmd window dump-visible-window-views > $O/views.zip 2> $O/views.err
WP=$(winpos $P); set -- $WP
$CLI shell input tap $((${1:-0} + 10)) $((${2:-0} + 12)) > $O/input.txt 2>&1; $CLI shell input keyevent A >> $O/input.txt 2>&1
waitlog $APPSLOG/$P.log 'SPLIT key KEYCODE_A' 10 > /dev/null
cp $APPSLOG/$P.log $O/app.log 2>/dev/null
$CLI install $T/broker/web.apk > $O/web.txt 2>&1; $CLI start io.github.jimbambuli.ahl.web >> $O/web.txt 2>&1
waitlog $APPSLOG/io.github.jimbambuli.ahl.web.log 'WEB page_finished' 30 > /dev/null; FW=$(frames io.github.jimbambuli.ahl.web)
$CLI install $T/broker/split_m.apk $T/broker/split_de.apk > $O/install-missing.txt 2>&1; $CLI list > $O/list-missing.txt 2>&1
$CLI uninstall io.github.jimbambuli.ahl.split > $O/uninstall.txt 2>&1
$CLI list > $O/list-after.txt 2>&1
$CLI install $T/broker/split_o.apk $T/broker/split_de.apk > $O/install-old.txt 2>&1; : > $APPSLOG/io.github.jimbambuli.ahl.split.log; $CLI start io.github.jimbambuli.ahl.split > $O/start-old.txt 2>&1
waitlog $APPSLOG/io.github.jimbambuli.ahl.split.log 'SPLIT libs app' 30 > /dev/null; cp $APPSLOG/io.github.jimbambuli.ahl.split.log $O/app-old.log; $CLI uninstall io.github.jimbambuli.ahl.split > /dev/null 2>&1
J=/system/framework
# (ApplicationPackageManager asks with GET_SHARED_LIBRARY_FILES always: its sDefaultFlags, so flags 0 has the files too)
chk "uses-library: required, optional, a library's dependencies; not the one nobody has" "grep -q 'SPLIT libs app lib lib lib lib' $O/app.log"
chk "... ApplicationInfo, PackageManager" "grep -qF 'SPLIT files [$J/android.test.base.jar, $J/android.test.mock.jar, $J/android.test.runner.jar, $J/org.apache.http.legacy.jar] queried [$J/android.test.base.jar, $J/android.test.mock.jar, $J/android.test.runner.jar, $J/org.apache.http.legacy.jar] [$J/android.test.base.jar, $J/android.test.mock.jar, $J/android.test.runner.jar, $J/org.apache.http.legacy.jar] system true used by [android.test.base, android.test.mock, android.test.runner, org.apache.http.legacy]' $O/app.log"
chk "a required library is missing: refused, the installed one stays" "grep -q 'Failure \\[INSTALL_FAILED_MISSING_SHARED_LIBRARY.*io.github.jimbambuli.ahl.none' $O/install-missing.txt && grep -q '^io.github.jimbambuli.ahl.split 1.0 (1) uid 1' $O/list-missing.txt"
chk "an app for Android 8 has org.apache.http.legacy and android.test.base" "grep -q 'SPLIT libs app lib none none lib' $O/app-old.log"
chk "base alone refused (required split missing)" "grep -q 'Failure \[INSTALL_FAILED_MISSING_SPLIT' $O/install-base.txt"
chk "base + split installed in one session" "grep -qx Success $O/install.txt"
chk "a split alone into the installed package (install -p: the base inherited)" "grep -qx Success $O/install-inherit.txt"
chk "listed" "grep -q '^io.github.jimbambuli.ahl.split 1.0 (1) uid 1' $O/list.txt"
chk "desktop entry: Name, Name[de] from the split, Exec start, StartupWMClass" "grep -qx 'Name=Split test' $O/entry.desktop && grep -qx 'Name\[de\]=Teilungstest' $O/entry.desktop && grep -q '^Exec=.*apk-starter start io.github.jimbambuli.ahl.split$' $O/entry.desktop && grep -qx 'StartupWMClass=io.github.jimbambuli.ahl.split' $O/entry.desktop"
chk "icon written (PNG)" "grep -qx 'Icon=io.github.Jimbambuli.ApkStarter.io.github.jimbambuli.ahl.split' $O/entry.desktop && head -c 8 $O/icon.png | grep -q PNG"
chk "started by the entry: its first frame (am start -W), its frames ($F, dumpsys gfxinfo)" "grep -q '^Status: ok' $O/start.txt && [ -n '$TT' ] && [ '${F:-0}' -gt 0 ]"
chk "label from the language split, desktop language de-CH" "grep -q 'SPLIT label Teilungstest locale \[de_CH.*splits \[config.de\]' $O/app.log"
chk "shell: dumpsys activity top (the app's own dump, view hierarchy)" "grep -q '^  ACTIVITY io.github.jimbambuli.ahl.split/' $O/top.txt && grep -q 'View Hierarchy:' $O/top.txt"
chk "shell: cmd window dump-visible-window-views (encoded views of its window)" "unzip -l $O/views.zip | grep -q ' io.github.jimbambuli.ahl.split/' && unzip -p $O/views.zip | grep -qa DecorView"
chk "shell: input tap/keyevent reach the app's window" "grep -q 'SPLIT touch 10 12' $O/app.log && grep -q 'SPLIT key KEYCODE_A' $O/app.log"
chk "a WebView app: its page loaded, its frames ($FW, dumpsys gfxinfo)" "grep -q 'WEB page_finished file:///android_asset/test.html' $APPSLOG/io.github.jimbambuli.ahl.web.log && [ '${FW:-0}' -gt 0 ]"
chk "uninstalled" "grep -qx Success $O/uninstall.txt && ! grep -q '^io.github.jimbambuli.ahl.split ' $O/list-after.txt"
chk "entry, icon and data removed" "[ ! -e $E ] && [ ! -e $I ] && [ ! -e $APPS/io.github.jimbambuli.ahl.split ]"
cat $O/times.txt >> $O/summary.txt 2>/dev/null
cat $O/summary.txt
[ $ok = 0 ]
