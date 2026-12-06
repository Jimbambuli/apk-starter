# Smoke test "pkg" (sourced by pkg.sh, run with LANG=de_CH.UTF-8): the command line installs the split test app as one
# session (base + language split; the base alone is refused: it requires its splits), lists it, writes its desktop
# entry (Name and Name[de], icon); the entry's Exec starts it (label from the split, the desktop's language); the
# command line uninstalls it (entry, icon, data gone). The shell's debugging commands on the running app (apk-starter
# shell: dumpsys activity top, cmd window dump-visible-window-views, input). Results in $O/summary.txt.
ok=0
chk() { if eval "$2"; then echo "ok   $1"; else echo "FAIL $1   ($2)"; ok=1; fi; }
E=$DATA/applications/io.github.Jimbambuli.ApkStarter.io.github.jimbambuli.ahl.split.desktop
I=$DATA/icons/hicolor/256x256/apps/io.github.Jimbambuli.ApkStarter.io.github.jimbambuli.ahl.split.png
$CLI install $T/broker/split.apk > $O/install-base.txt 2>&1
$CLI install $T/broker/split.apk $T/broker/split_de.apk > $O/install.txt 2>&1
$CLI list > $O/list.txt 2>&1
$CLI shell cmd package install -p io.github.jimbambuli.ahl.split -S $(stat -c %s $T/broker/split_de.apk) < $T/broker/split_de.apk > $O/install-inherit.txt 2>&1
cp $E $O/entry.desktop 2>/dev/null; cp $I $O/icon.png 2>/dev/null
desktop_exec io.github.jimbambuli.ahl.split > $O/start.txt 2>&1
waitlog $APPSLOG/io.github.jimbambuli.ahl.split.log 'TIME first_frame' 90 > /dev/null
waitlog $APPSLOG/io.github.jimbambuli.ahl.split.log 'SPLIT label' 10 > /dev/null
spectacle -b -n -f -o $O/shot-split.png > /dev/null 2>&1
$CLI shell dumpsys activity top > $O/top.txt 2>&1
$CLI shell cmd window dump-visible-window-views > $O/views.zip 2> $O/views.err
$CLI shell input tap 10 12 > $O/input.txt 2>&1; $CLI shell input keyevent A >> $O/input.txt 2>&1
waitlog $APPSLOG/io.github.jimbambuli.ahl.split.log 'INPUT device .*KEYCODE_A' 10 > /dev/null; cp $APPSLOG/io.github.jimbambuli.ahl.split.log $O/app-shell.log 2>/dev/null
cp $APPSLOG/io.github.jimbambuli.ahl.split.log $O/app.log 2>/dev/null
$CLI install $T/broker/web.apk > $O/web.txt 2>&1; $CLI start io.github.jimbambuli.ahl.web >> $O/web.txt 2>&1
waitlog $APPSLOG/io.github.jimbambuli.ahl.web.log 'WEB TARGET link' 30 > /dev/null
$CLI shell cmd window dump-visible-window-views > $O/views-web.zip 2> $O/views-web.err
$CLI install $T/broker/split_m.apk $T/broker/split_de.apk > $O/install-missing.txt 2>&1; $CLI list > $O/list-missing.txt 2>&1
$CLI uninstall io.github.jimbambuli.ahl.split > $O/uninstall.txt 2>&1
$CLI list > $O/list-after.txt 2>&1
$CLI install $T/broker/split_o.apk $T/broker/split_de.apk > $O/install-old.txt 2>&1; : > $APPSLOG/io.github.jimbambuli.ahl.split.log; $CLI start io.github.jimbambuli.ahl.split > $O/start-old.txt 2>&1
waitlog $APPSLOG/io.github.jimbambuli.ahl.split.log 'SPLIT libs app' 30 > /dev/null; cp $APPSLOG/io.github.jimbambuli.ahl.split.log $O/app-old.log; $CLI uninstall io.github.jimbambuli.ahl.split > /dev/null 2>&1
{
J=/system/framework
chk "uses-library: required, optional, a library's dependencies; not the one nobody has" "grep -q 'SPLIT libs app lib lib lib lib' $O/app.log"
chk "... in an isolated process" "cat $APPSLOG/io.github.jimbambuli.ahl.split.*.log $O/app.log | grep -q 'SPLIT libs iso lib lib lib lib'"
chk "... ApplicationInfo, PackageManager" "grep -qF 'SPLIT files [$J/android.test.base.jar, $J/android.test.mock.jar, $J/android.test.runner.jar, $J/org.apache.http.legacy.jar] queried null [$J/android.test.base.jar, $J/android.test.mock.jar, $J/android.test.runner.jar, $J/org.apache.http.legacy.jar] system true used by [android.test.base, android.test.mock, android.test.runner, org.apache.http.legacy]' $O/app.log"
chk "a required library is missing: refused, the installed one stays" "grep -q 'Failure \\[INSTALL_FAILED_MISSING_SHARED_LIBRARY.*io.github.jimbambuli.ahl.none' $O/install-missing.txt && grep -q '^io.github.jimbambuli.ahl.split 1.0 (1) uid 1' $O/list-missing.txt"
chk "an app for Android 8 has org.apache.http.legacy and android.test.base" "grep -q 'SPLIT libs app lib none none lib' $O/app-old.log"
chk "base alone refused (required split missing)" "grep -q 'Failure \[INSTALL_FAILED_MISSING_SPLIT' $O/install-base.txt"
chk "base + split installed in one session" "grep -qx Success $O/install.txt"
chk "a split alone into the installed package (install -p: the base inherited)" "grep -qx Success $O/install-inherit.txt"
chk "listed" "grep -q '^io.github.jimbambuli.ahl.split 1.0 (1) uid 1' $O/list.txt"
chk "desktop entry: Name, Name[de] from the split, Exec start, StartupWMClass" "grep -qx 'Name=Split test' $O/entry.desktop && grep -qx 'Name\[de\]=Teilungstest' $O/entry.desktop && grep -q '^Exec=.*apk-starter start io.github.jimbambuli.ahl.split$' $O/entry.desktop && grep -qx 'StartupWMClass=io.github.jimbambuli.ahl.split' $O/entry.desktop"
chk "icon written (PNG)" "grep -qx 'Icon=io.github.Jimbambuli.ApkStarter.io.github.jimbambuli.ahl.split' $O/entry.desktop && head -c 8 $O/icon.png | grep -q PNG"
chk "started by the entry: first frame" "grep -q 'TIME first_frame' $O/app.log"
chk "label from the language split, desktop language de-CH" "grep -q 'SPLIT label Teilungstest locale \[de_CH.*splits \[config.de\]' $O/app.log"
chk "shell: dumpsys activity top (the app's own dump, view hierarchy)" "grep -q '^  ACTIVITY io.github.jimbambuli.ahl.split/' $O/top.txt && grep -q 'View Hierarchy:' $O/top.txt"
chk "shell: cmd window dump-visible-window-views (encoded views of its window)" "unzip -l $O/views.zip | grep -q ' io.github.jimbambuli.ahl.split/' && unzip -p $O/views.zip | grep -qa DecorView"
chk "... read on their own thread (a WebView throws on another)" "unzip -p $O/views-web.zip | grep -qa webview:contentHeight && ! grep -q 'WebView method was called on thread' $APPSLOG/io.github.jimbambuli.ahl.web.log"
chk "shell: input tap/keyevent reach the app's window" "grep -q 'INPUT device -1 -> 1(toplevel.*ACTION_DOWN.*x\\[0\\]=10.0, y\\[0\\]=12.0' $O/app-shell.log && grep -q 'INPUT device .*KEYCODE_A' $O/app-shell.log"
chk "uninstalled" "grep -qx Success $O/uninstall.txt && ! grep -q '^io.github.jimbambuli.ahl.split ' $O/list-after.txt"
chk "entry, icon and data removed" "[ ! -e $E ] && [ ! -e $I ] && [ ! -e $APPS/io.github.jimbambuli.ahl.split ]"
} > $O/summary.txt
cat $O/summary.txt
[ $ok = 0 ]
