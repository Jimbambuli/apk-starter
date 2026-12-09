# devcase-in.sh O HOME CASE: (inside the Flatpak's main sandbox, devcase.sh) the device-ART broker as apk-starter starts it (device-world.sh),
# the world's log, then the steps of CASE through the shell (box.sh am: its own portal sub-sandbox); then every process ends
O=$1; export AHL_TREE=/app/ahl AHL_HOME=$2; C=$3; B=/app/ahl/broker; A=$O/apk   # A: the test apps (devcase.sh)
[ "$C" = starter ] || export AHL_STARTER_APK=$A/ststarter.apk   # the starter app: its stand-in, as the smoke parts (case starter: the real one)
[ "$C" = starter ] && [ -f $A/starter.apk ] && export AHL_STARTER_APK=$A/starter.apk   # another real one (FP_STARTER_APK)
bash $B/device-world.sh > $O/broker.log 2>&1 & w=$!
for i in $(seq 300); do [ -S /dev/socket/logdr ] && break; sleep 0.1; done
env -i /system/bin/logcat -b all > $O/logcat.txt 2>&1 &
for i in $(seq 1200); do grep -q 'broker: serving /' $O/broker.log && break; kill -0 $w || break; sleep 0.1; done
. $B/layout.sh; ahl_layout $AHL_HOME   # the shell finds the layout as apk-starter gives it
sh() { timeout 120 bash $B/box.sh am cmd cmd "$@"; }
app() {   # app APK PACKAGE: installed through PackageManagerService, started through ActivityManagerService
  sh package install -S $(stat -c %s $1) < $1 >> $O/install.txt 2>&1
  sh activity start-activity -W -n $2/.Main >> $O/start.txt 2>&1
}
case $C in
  zyg)
    app $A/hello.apk io.github.jimbambuli.ahl.hello
    for i in $(seq 300); do grep -qs 'HELLO onResume' $O/logcat.txt && break; sleep 0.1; done
    sleep 2; timeout 60 bash $B/box.sh am cmd dumpsys SurfaceFlinger > $O/sf.txt 2>&1
    ls -la $AHL_HOME/run/sock/ > $O/sock.txt 2>&1; ls -la $AHL_HOME/run/sock/*.dev >> $O/sock.txt 2>&1
    for p in /proc/[0-9]*; do tr '\0' ' ' < $p/cmdline | grep -q '^zygote64' && grep -E '^(Uid|NSpid|CapEff)' $p/status > $O/zygote-status.txt; done;;
  net)
    sh package install -S $(stat -c %s $A/systest.apk) < $A/systest.apk > $O/install.txt 2>&1
    sh activity start-activity -W -n io.github.jimbambuli.ahl.systest/.Main --es io.github.jimbambuli.ahl.steps net > $O/start.txt 2>&1
    for i in $(seq 600); do grep -qs 'SYS net https' $O/logcat.txt && break; sleep 0.1; done
    grep -h 'SYS ' $O/logcat.txt > $O/app.txt;;
  audio)   # systest's step audio: an AudioTrack plays 1.5 s; the PipeWire graph while it plays (devcase.sh)
    sh package install -S $(stat -c %s $A/systest.apk) < $A/systest.apk > $O/install.txt 2>&1
    sh activity start-activity -W -n io.github.jimbambuli.ahl.systest/.Main --es io.github.jimbambuli.ahl.steps audio > $O/start.txt 2>&1
    for i in $(seq 300); do grep -qs 'SYS audio track state' $O/logcat.txt && break; sleep 0.1; done; sleep 0.5; : > $O/audio-now
    for i in $(seq 300); do grep -qs 'SYS audio track wrote' $O/logcat.txt && break; sleep 0.1; done
    grep -h 'SYS audio' $O/logcat.txt > $O/app.txt;;   # the PipeWire graph now (devcase.sh)
  web)
    sh package list packages -f com.android.webview > $O/provider.txt 2>&1
    app $A/web.apk io.github.jimbambuli.ahl.web
    for i in $(seq 600); do grep -qs 'WEB pixels' $O/logcat.txt && break; sleep 0.1; done
    grep -h 'WEB ' $O/logcat.txt > $O/web.txt
    ls /dev/socket/zygote_child > $O/zygote-child.txt 2>&1; grep -o '@com.android.internal.os.WebViewZygoteInit/[^ ]*' /proc/net/unix > $O/abstract.txt;;
  session)   # the session ends as KDE ends it: its services stop, flatpak-portal among them (devcase.sh on portal-end-now)
    app $A/hello.apk io.github.jimbambuli.ahl.hello
    for i in $(seq 300); do grep -qs 'HELLO onResume' $O/logcat.txt && break; sleep 0.1; done
    : > $O/portal-end-now
    for i in $(seq 300); do kill -0 $w 2> /dev/null || break; sleep 0.1; done; kill -0 $w 2> /dev/null || : > $O/world-ended;;
  win)   # hello's window on the test session's desktop (devcase.sh: KWin); the screenshot while it is shown
    # a second app (gamepad) first, then hello: hello's window is the newest, the desktop's top one. Then gamepad's task is
    # resized over hello's place on the display: each window shows the layers of its task only
    task() { grep -oE "hwc3-wayland: task [0-9]+: app $1 " $O/logcat.txt | head -1 | awk '{print $3}' | tr -d :; }
    shown() { for i in $(seq 300); do t=$(task $1); [ -n "$t" ] && grep -qsE "hwc3-wayland: -> broker: shown $t\$" $O/logcat.txt && break; sleep 0.1; done; }
    app $A/gamepad.apk io.github.jimbambuli.ahl.gamepad; shown io.github.jimbambuli.ahl.gamepad
    app $A/hello.apk io.github.jimbambuli.ahl.hello; shown io.github.jimbambuli.ahl.hello
    t=$(task io.github.jimbambuli.ahl.gamepad)
    sh activity task resize $t 0 0 600 700 > $O/resize.txt 2>&1
    for i in $(seq 100); do grep -qsE "hwc3-wayland: task $t at 0,0 600x700" $O/logcat.txt && break; sleep 0.1; done
    sleep 2; : > $O/shot-now; for i in $(seq 150); do [ -e $O/shot-done ] && break; sleep 0.1; done;;
  starter) sleep 10;;   # the system services' steps (broker.log), the roles (logcat)
  dex)
    for a in hello; do p=io.github.jimbambuli.ahl.$a
      sh package install -S $(stat -c %s $A/$a.apk) < $A/$a.apk > $O/install-$a.txt 2>&1
      sh package art dump $p > $O/status-$a.txt 2>&1
      find $AHL_HOME -path '*/oat/x86_64/base.*' -printf '%p %s\n' > $O/oat-$a.txt 2>&1
      sh activity start-activity -W -n $p/.Main > $O/start-$a.txt 2>&1; done;;
esac
grep -h 'HELLO on' $O/logcat.txt > $O/hello.txt
cp -r $AHL_HOME/log $O/ 2>/dev/null; ps -eo pid,args > $O/ps.txt 2>&1
kill $(cat /proc/$w/task/$w/children)   # the world's processes: the broker ends, device-world.sh ends the sandbox as with apk-starter
for i in $(seq 100); do kill -0 $w 2> /dev/null || break; sleep 0.1; done; kill -KILL -1
