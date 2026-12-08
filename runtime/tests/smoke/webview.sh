#!/bin/bash
# Smoke test "webview": a WebView in an app on the device-ART path (AHL draft 7.2 §4, model L), the broker started as
# apk-starter starts it (broker/device-world.sh, in a sandbox like the one of part sysserv):
#  - the WebView provider is AOSP's prebuilt Chromium WebView of the device build (/product/app/webview), which the
#    unchanged PackageManagerService scanned, and the unchanged WebViewUpdateService (step webview of the list) names it;
#  - the shell installs the test app web through the PackageManagerService and starts it through the
#    ActivityManagerService; its WebView loads the local page of its assets: onPageFinished with the page's title, and
#    the page drawn (View.draw into a bitmap: the page's background colour #e0f2f1);
#  - the page's renderer is an isolated process of the app (AOSP: of the WebView zygote; here forked by the app's zygote,
#    AOSP's, with its own broker socket and under Landlock, AHL draft 7.2 §3, §6), the provider's own process runs;
#  - every process ends with the broker.
# usage: webview.sh TREE OUTDIR    exit 0 if all checks hold (OUTDIR/summary.txt)
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); ok=0; : > $O/summary.txt; B=$T/broker
rm -f $O/done   # of an earlier run in this OUTDIR: the sandbox would end at once
H=$(mktemp -d /tmp/ahl-webview.XXXXXX)   # short: its sockets' paths have at most 108 bytes
mkdir -p $O/xdg $O/home; chmod 700 $O/xdg
export HOME=$O/home XDG_RUNTIME_DIR=$O/xdg
export DBUS_SYSTEM_BUS_ADDRESS=unix:path=/nonexistent/system_bus DBUS_SESSION_BUS_ADDRESS=unix:path=/nonexistent/session_bus
unset PULSE_SERVER WAYLAND_DISPLAY DISPLAY AHL_RUN
SB=(bwrap --unshare-pid --unshare-ipc --die-with-parent --cap-drop ALL --tmpfs / --dev /dev --tmpfs /dev/shm --proc /proc --ro-bind /usr /usr
  --symlink usr/lib /lib --symlink usr/lib64 /lib64 --symlink usr/bin /bin --symlink usr/sbin /sbin --ro-bind /etc /etc --tmpfs /tmp
  --dev-bind-try /dev/udmabuf /dev/udmabuf --dev-bind-try /dev/dri /dev/dri --ro-bind /sys /sys --bind $O $O --bind $H $H --setenv AHL_TREE /app/ahl --setenv AHL_HOME $H)   # udmabuf, /dev/dri (the render servers), /sys: as apk-starter (world_sandbox)
for e in $T/*; do SB+=(--ro-bind $(readlink -f $e) /app/ahl/${e##*/}); [ -L $e ] && SB+=(--ro-bind $(readlink -f $e) $(readlink -f $e)); done
setsid nice -n 19 "${SB[@]}" bash -c 'bash /app/ahl/broker/device-world.sh & w=$!
  for i in $(seq 300); do [ -S /dev/socket/logdr ] && break; sleep 0.1; done
  env -i /system/bin/logcat -b all > '$O'/logcat.txt 2>&1 &
  for i in $(seq 1800); do [ -e '$O'/done ] && break; kill -0 $w || break; sleep 0.1; done
  kill $w; wait $w' > $O/broker.log 2>&1 & BW=$!
for i in $(seq 1200); do grep -q 'broker: serving /' $O/broker.log && break; kill -0 $BW 2>/dev/null || break; sleep 0.1; done
export AHL_B=$B; . $B/layout.sh; ahl_layout $H
sh() { timeout 120 bash $B/box.sh am cmd cmd "$@"; }   # the shell's cmd SERVICE ARGS
sh package list packages -f com.android.webview > $O/provider.txt 2>&1
sh package dump com.android.webview 2>&1 | grep -a -m3 'codePath=\|legacyNativeLibraryDir=\|primaryCpuAbi=' >> $O/provider.txt 2>&1
sh package install -S $(stat -c %s $B/web.apk) < $B/web.apk > $O/install.txt 2>&1
sh activity start-activity -W -n io.github.jimbambuli.ahl.web/.Main > $O/start.txt 2>&1
# the app's lines: System.err of a device-ART app goes to logd
for i in $(seq 600); do grep -rqs 'WEB pixels' $H/log $O/logcat.txt && break; sleep 0.1; done
grep -rhos 'WEB .*' $H/log $O/logcat.txt > $O/web.txt
# the WebView zygote's socket: the world's socket directory, and the abstract sockets of the network namespace (the host's)
ls $H/run/device/socket/zygote_child > $O/zygote-child.txt 2>&1; grep -o '@com.android.internal.os.WebViewZygoteInit/[^ ]*' /proc/net/unix > $O/abstract.txt
# not drawn: the broker's threads (ART's dump on SIGQUIT goes to the log); the app logs its own after 20 s (tests/apps/web)
grep -q 'WEB pixels' $O/web.txt || { pkill -QUIT -s $BW -f 'ahl.D broker'; sleep 3; }
chk() { if eval "$2"; then echo "ok   $1" >> $O/summary.txt; else echo "FAIL $1" >> $O/summary.txt; ok=1; fi; }
chk "the broker serves in the device ART after the list's steps" "grep -q 'system services: [0-9]* steps after' $O/broker.log && ! grep -q 'system services: step [a-z_]* FAILED' $O/broker.log"
chk "the provider is AOSP's WebView of /product, prepared by WebViewUpdateService" "grep -qx 'package:/product/app/webview/webview.apk=com.android.webview' $O/provider.txt && grep -q 'Started executing WebViewFactoryPreparation' $O/logcat.txt && ! grep -q 'error preparing webview provider' $O/logcat.txt"
chk "the shell installs the app through PackageManagerService" "grep -q '^Success' $O/install.txt"
chk "the app's WebView uses the provider" "grep -q 'WEB new WebView .* provider com.android.webview' $O/web.txt"
chk "the local page loads (onPageFinished, its title)" "grep -q 'WEB page_finished file:///android_asset/test.html title=WebView test page' $O/web.txt"
chk "the page is drawn (its background colour)" "grep -q 'WEB pixels .* background #e0f2f1' $O/web.txt"
chk "the renderer is an isolated process of the app, forked by its zygote (AOSP's) for the WebView zygote, under Landlock" "grep -q 'system zygote: com.android.webview:sandboxed_process0:[^ ]* isolated uid 99[0-9]* of io.github.jimbambuli.ahl.web (code com.android.webview) seq [0-9]* forked by AOSP.s zygote' $O/broker.log && grep -q 'ahl-appzygote: pid [0-9]*: isolated uid 99[0-9]*: its own broker socket, under Landlock' $O/logcat.txt"
chk "the WebView zygote's socket is a filesystem socket of the world (/dev/socket/zygote_child, the name ZygoteProcess gave), no abstract one" "grep -qE '^[0-9a-f-]{36}\$' $O/zygote-child.txt && grep -qE 'system zygote: child zygote /dev/socket/zygote_child/[0-9a-f-]{36} served here' $O/broker.log && [ ! -s $O/abstract.txt ]"
chk "the provider's own process runs (its services)" "grep -q 'system zygote: com.android.webview:webview_service uid [0-9]* seq [0-9]* forked by AOSP.s zygote' $O/broker.log"
chk "the broker did not end on the way (no tombstone)" "! grep -q ' F DEBUG ' $O/logcat.txt"
chk "no linker refusal" "! grep -q 'not accessible for the namespace' $O/broker.log $H/log/*.log"
touch $O/done; for i in $(seq 100); do kill -0 $BW 2>/dev/null || break; sleep 0.1; done
kill -KILL -- -$BW 2>/dev/null; for i in $(seq 100); do pgrep -s $BW > /dev/null || break; sleep 0.1; done   # up to 10 s: under load a killed process takes a while to end (A1-1)
chk "every process ended with the broker" "! pgrep -s $BW > /dev/null"
mkdir -p $O/log; cp -r $H/log/. $O/log/ 2>/dev/null; findmnt -rn -o TARGET | grep -q "^$H" || rm -rf $H
cat $O/summary.txt; exit $ok
