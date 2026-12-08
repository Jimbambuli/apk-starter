#!/bin/bash
# Smoke test "web": a WebView in the app web as a user meets it, on the device world in a desktop session of the test's own
# (world.sh; the provider, the page's load and the isolated renderer alone are part webview):
#  - its page on the desktop (the screenshot has the page's background #e0f2f1);
#  - a tap into the page's search field focuses it, typed text arrives in the page (InputManager: cmd input tap, text);
#  - a swipe scrolls the page; a tap on its link follows it;
#  - the renderer is an isolated process of the app; the provider schedules its job (AwComponentUpdateService) with
#    JobSchedulerService.
# The places come from the app's own log (TARGET NAME X Y: window pixels of the page's elements) and the window's place
# from WindowManager's view dump.
# usage: web.sh TREE OUTDIR    exit 0 if all checks hold (OUTDIR/summary.txt)
. $(dirname $(readlink -f $0))/world.sh; world_init "$1" "$2" desktop -- "$@"
P=io.github.jimbambuli.ahl.web
world_start
install_apks $B/web.apk
start main $P/.Main
waitfor 'WEB TARGET link' 60; sleep 1
spectacle -b -n -f -o $O/shot.png > /dev/null 2>&1; python3 -I $B/windowshot.py $O/shot.png e0f2f1 > $O/areas.txt 2>&1
dumpsys window windows > $O/windows.txt 2>&1
read -r WX WY < <(winpos $P)   # the window's place on the display (its views are not in WindowManager's dump: a WebView's
# properties are read on the UI thread only, ViewDebug.dumpEncoded runs on a binder thread)
echo "window at $WX $WY" >> $O/drive.txt
at() { applog $P | sed -n "s/.*WEB TARGET $1 \([0-9]*\) \([0-9]*\).*/\1 \2/p" | tail -1 | awk -v x=$WX -v y=$WY '{print x + $1, y + $2}'; }   # TARGET NAME X Y
tap_at() { echo "tap $1 at $2" >> $O/drive.txt; sh input tap $2 >> $O/drive.txt 2>&1; }
[ -n "$WX" ] && tap_at search "$(at search)"; waitfor 'FOCUS INPUT' 10; sleep 0.5
text abc; waitfor 'INPUT abc' 10
read -r CX CY < <(at link)
[ -n "$CY" ] && sh input swipe $CX $((CY + 300)) $CX $((CY + 20)) 300 >> $O/drive.txt 2>&1; waitfor 'WEB scroll y=[1-9]' 10
[ -n "$CY" ] && sh input swipe $CX $((CY + 20)) $CX $((CY + 600)) 300 >> $O/drive.txt 2>&1; waitfor 'WEB scroll y=0' 10; sleep 1
[ -n "$WX" ] && tap_at link "$(at link)"; waitfor 'CLICK link' 10
dumpsys jobscheduler > $O/jobs.txt 2>&1
world_stop
{ applog $P; grep -a 'WEB \|AhlWeb\|chromium.*CLICK\|INPUT \|FOCUS ' $L; } > $O/app.log
chk "the app is installed through PackageManagerService, started through ActivityManagerService: its first frame (am start -W)" "grep -q '^Success' $O/install.txt && grep -q '^Status: ok' $O/start-main.txt"
chk "its page on the desktop: the screenshot has the page's background (#e0f2f1)" "grep -q '^area ' $O/areas.txt"
chk "a tap into the page's search field focuses it" "grep -q 'FOCUS INPUT' $O/app.log"
chk "... typed text arrives in the page" "grep -q 'INPUT abc' $O/app.log"
chk "a swipe scrolls the page" "grep -q 'WEB scroll y=[1-9]' $O/app.log"
chk "a tap on the link follows it" "grep -q 'CLICK link' $O/app.log"
chk "the renderer is an isolated process of the app" "grep -q 'system zygote: com.android.webview:sandboxed_process0:[^ ]* isolated uid 99[0-9]* of $P ' $O/broker.log"
chk "the provider's job (AwComponentUpdateService) runs through JobSchedulerService" "grep -qE 'START: #u0a[0-9]+/[0-9]+ com.android.webview/org.chromium.android_webview.nonembedded.AwComponentUpdateService' $O/jobs.txt"
world_end
