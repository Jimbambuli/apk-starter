#!/bin/bash
# Smoke test "app": the app hello on the device world in a desktop session of the test's own (world.sh):
#  - installed through PackageManagerService and started through ActivityManagerService (am start -W: its first frame, the
#    time to it), a window of the desktop (an xdg_toplevel of the Wayland bridge named as the app) whose frames its renderer
#    draws (dumpsys gfxinfo);
#  - a tap into its text field and typed text arrive (InputManager: cmd input tap, cmd input text), a tap on its button too;
#  - its JNI library is loaded from its native library directory (x86_64);
#  - its notification reaches NotificationManagerService (dumpsys notification). The desktop's notification service and a
#    click there: with the argument notify (part notify) the notification reaches the desktop's notification service (a test
#    one on the session bus, notifyd.py) and a click on it there opens the activity it names (Hidden).
# usage: app.sh TREE OUTDIR [notify]    exit 0 if all checks hold (OUTDIR/summary.txt)
. $(dirname $(readlink -f $0))/world.sh; world_init "$1" "$2" desktop -- "$@"
P=io.github.jimbambuli.ahl.hello; MODE=$3
[ "$MODE" = notify ] && { python3 -I $B/notifyd.py $O/notify.log > $O/notifyd.log 2>&1 & NP=$!; }   # the desktop's notification service
world_start
install_apks $B/hello.apk; sh package grant $P android.permission.POST_NOTIFICATIONS > $O/grant.txt 2>&1   # the user's decision
start main $P/.Main
waitfor 'HELLO onResume' 30
TK=$(grep -oE "hwc3-wayland: task [0-9]+: app $P " $L | head -1 | awk '{print $3}' | tr -d :)
waitfor "hwc3-wayland: -> broker: shown $TK( |\$)" 20
tap EditText "$P/" && text abc; waitfor 'HELLO text "abc"' 10
tap Button#1 "$P/"; waitfor 'HELLO click 1' 10
tap Button#2 "$P/"; waitfor 'HELLO notified' 10; sleep 1
if [ "$MODE" = notify ]; then   # a click on it on the desktop
  for i in $(seq 100); do grep -q '^NOTIFY .*Hello note' $O/notify.log 2>/dev/null && break; sleep 0.1; done
  NI=$(grep -m1 '^NOTIFY .*Hello note' $O/notify.log | awk '{print $2}')
  [ -n "$NI" ] && gdbus call --session --dest org.freedesktop.Notifications --object-path /org/freedesktop/Notifications --method io.github.jimbambuli.ahl.TestNotify.Click $NI > /dev/null 2>&1
  waitfor 'HELLO Hidden onCreate' 10
fi
views "$P/" > $O/views.txt 2>&1
dumpsys notification --noredact > $O/notification.txt 2>&1
F=$(frames $P)
world_stop
{ applog $P; grep -a "HELLO " $L; } > $O/app.log
chk "hello is installed through PackageManagerService, started through ActivityManagerService: its first frame (am start -W)" "grep -q '^Success' $O/install.txt && grep -q '^Status: ok' $O/start-main.txt && grep -q '^TotalTime: [0-9]' $O/start-main.txt"
chk "... a window of the desktop: an xdg_toplevel named as the app, shown" "[ -n '$TK' ] && grep -q 'hwc3-wayland: task $TK: xdg_toplevel \"Hello\" app id $P ' $L && grep -q 'hwc3-wayland: -> broker: shown $TK' $L"
chk "... its renderer draws its frames ($F, dumpsys gfxinfo)" "[ '${F:-0}' -gt 0 ]"
chk "WindowManager's view dump has its views (EditText, two Buttons)" "grep -q ' android.widget.EditText ' $O/views.txt && [ \$(grep -c ' android.widget.Button ' $O/views.txt) -ge 2 ]"
chk "a tap into its text field and typed text arrive" "grep -q 'HELLO text \"abc\"' $O/app.log"
chk "a tap on its button arrives (its click listener)" "grep -q 'HELLO click 1' $O/app.log"
chk "its JNI library (x86_64) from its native library directory" "grep -qE 'HELLO native x86_64 .*add 42 dir /data/app/.*/lib/x86_64' $O/app.log"
chk "its notification reaches NotificationManagerService" "grep -q 'HELLO notified' $O/app.log && grep -qE 'NotificationRecord.*pkg=$P' $O/notification.txt"
if [ "$MODE" = notify ]; then
  kill $NP 2>/dev/null
  chk "... and the desktop's notification service" "grep -q '^NOTIFY .*Hello note' $O/notify.log"
  chk "... a click on it there opens the activity it names" "grep -q 'HELLO Hidden onCreate' $O/app.log"
fi
world_end
