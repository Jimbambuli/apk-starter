#!/bin/bash
# devcase.sh OUTDIR CASE: a case in the installed Flatpak (FP_REF, default io.github.Jimbambuli.ApkStarter//test099),
#   with the manifest's permissions, on the caller's (private) session bus with its own flatpak-portal: the broker as apk-starter
#   starts it (broker/device-world.sh, AHL_HOME a short /tmp dir: socket paths), then devcase-in.sh's steps of CASE (AHL draft 7.2 §13, §18):
#   zyg    hello installed through PackageManagerService, started through ActivityManagerService: AOSP's zygote in the app's portal
#          sub-sandbox (box.sh appzygote) forks it, onResume, its window has a buffer in SurfaceFlinger (Venus render servers)
#   net    systest's step net on a fake NetworkManager (tests/smoke/nmfake.py) as the system bus: DnsResolver in ahl_resolv, https
#   web    the WebView test app: AOSP's WebView provider, its renderer an isolated process of the app
#   dex    hello's install dexopt by artd (dex2oat), its odex/vdex
#   audio  audioserver, AudioService and the audio HAL on a private PipeWire (through the manifest right xdg-run/pipewire-0, named to the
#          broker as AHL_PIPEWIRE), an app's bus, its AudioTrack plays (systest's step audio) through its own node of the
#          PipeWire graph; the session's Realtime portal never answers (tests/smoke/portalhung.py) and the HAL does not wait for it
#   starter the real starter app as the world's privileged app of /product (the Flatpak's, or FP_STARTER_APK): the
#          PackageManagerService comes up beside AOSP's PackageInstaller, the starter holds the role HOME
#   win    hello's window on a desktop: a test session of KWin (kwin_wayland --virtual) or, with FP_COMPOSITOR=mutter, of
#          Mutter (mutter --headless, its screenshot a frame of its screen cast: tests/smoke/mutterseat.py over a PipeWire of
#          the session) on the caller's runtime directory, which must be a private one (never the user's session); the
#          Flatpak's composer3 with the Wayland bridge is the world's display, ActivityManagerService starts hello (am start
#          -W: Status ok), its task is an xdg_toplevel named as the app and shown, the screenshot shows hello's pixels (AHL
#          draft 7.3 §8, §18)
#   session the session ends as KDE ends it (its services stop, flatpak-portal.service among them) while hello runs: the
#          broker ends at once (ahl.SessionEnd: its sandboxes are gone) and starts no sandbox after it (AHL draft 7.3 §4)
#   Results OUTDIR/summary.txt; exit 0 if all checks hold. Every process of the Flatpak must have ended afterwards.
#   env FP_APKS: the test apps (the broker directory of the bau tree the Flatpak was built from; the product has none of them)
O=$(mkdir -p $1 && readlink -f $1); C=$2; F=$(cd $(dirname $0) && pwd -P); S=$F/../tests/smoke
REF=${FP_REF:-io.github.Jimbambuli.ApkStarter//test099}; ID=${REF%//*} BR=${REF#*//}
mkdir -p $O/apk; for a in hello gamepad systest web ststarter; do cp ${FP_APKS:?the test apps}/$a.apk $O/apk/ || exit 2; done
[ -n "$FP_STARTER_APK" ] && cp $FP_STARTER_APK $O/apk/starter.apk
[ $C = win ] && [ "$XDG_RUNTIME_DIR" = /run/user/$(id -u) ] && { echo "devcase.sh win: a private XDG_RUNTIME_DIR, not the session's" >&2; exit 2; }
COMP=${FP_COMPOSITOR:-kwin}; case $COMP in kwin|mutter) ;; *) echo "devcase.sh: FP_COMPOSITOR kwin or mutter" >&2; exit 2;; esac
cp $F/devcase-in.sh $O/in.sh; HT=$(mktemp -d /tmp/ahl-dev.XXXXXX)
rm -f $O/shot-now $O/shot-done $O/shot.png $O/areas.txt $O/portal-end-now $O/world-ended $O/portal-end-now $O/world-ended   # an earlier run's in the same directory
t0=$(date +%s)
timeout -k 5 ${FMAX:-400} dbus-run-session -- bash -c '
  if [ '$C' = net ]; then   # a fake NetworkManager on a test system bus (sysnet.sh), which Flatpak proxies as the system bus
    python3 -I '$S'/nmfake.py '$O'/nm.ctl host > '$O'/nmfake.log 2>&1 &
    for i in $(seq 50); do grep -q "^bus " '$O'/nmfake.log && break; sleep 0.1; done
    export DBUS_SYSTEM_BUS_ADDRESS=$(sed -n "s/^bus //p" '$O'/nmfake.log); fi
  if [ '$C' = audio ]; then   # a private PipeWire (devaudio.sh) in the private runtime dir, which the manifest shares (xdg-run/pipewire-0)
    export PIPEWIRE_RUNTIME_DIR=$XDG_RUNTIME_DIR XDG_CONFIG_HOME='$O'/cfg PULSE_RUNTIME_PATH=$XDG_RUNTIME_DIR/pulse; mkdir -p '$O'/cfg
    pipewire > '$O'/pipewire.log 2>&1 & for i in $(seq 100); do [ -S $XDG_RUNTIME_DIR/pipewire-0 ] && break; sleep 0.1; done
    wireplumber > '$O'/wireplumber.log 2>&1 & pipewire-pulse > '$O'/pipewire-pulse.log 2>&1 & sleep 1
    export AHL_PIPEWIRE=$XDG_RUNTIME_DIR/pipewire-0   # where the manifest right xdg-run/pipewire-0 shares it (a runtime dir other than /run/user/UID: at its own path)
    python3 -I '$S'/portalhung.py > '$O'/portalhung.log 2>&1 &   # a Realtime portal that never answers (a hung xdg-desktop-portal)
    for i in $(seq 50); do grep -q "^owned" '$O'/portalhung.log && break; sleep 0.1; done
    ( for i in $(seq 1200); do [ -e '$O'/audio-now ] && break; sleep 0.25; done; pw-dump > '$O'/pwdump.json 2>/dev/null ) & fi   # while the app runs (in.sh)
  if [ '$C' = win ]; then   # the desktop: the compositor of this session; its screenshot when in.sh asks (hello shown)
    if [ '$COMP' = kwin ]; then
      KWIN_SCREENSHOT_NO_PERMISSION_CHECKS=1 kwin_wayland --virtual --no-lockscreen --socket ahlwin --width 1600 --height 1400 > '$O'/compositor.log 2>&1 &
    else   # a PipeWire of the session for the screen cast; WirePlumber leaves the computer'"'"'s devices alone (as window.sh)
      mkdir -p '$O'/cfg/wireplumber/wireplumber.conf.d
      printf "wireplumber.profiles = {\n  main = {\n%s  }\n}\n" "$(for m in alsa alsa-midi bluez bluez-midi v4l2 libcamera; do echo "    monitor.$m = disabled"; done)" \
        > '$O'/cfg/wireplumber/wireplumber.conf.d/no-devices.conf
      pipewire > '$O'/pipewire.log 2>&1 & for i in $(seq 50); do [ -S $XDG_RUNTIME_DIR/pipewire-0 ] && break; sleep 0.1; done
      XDG_CONFIG_HOME='$O'/cfg wireplumber > '$O'/wireplumber.log 2>&1 &
      GSETTINGS_BACKEND=memory mutter --headless --wayland --no-x11 --wayland-display ahlwin --virtual-monitor 1600x1400@60 > '$O'/compositor.log 2>&1 & fi
    for i in $(seq 50); do [ -S $XDG_RUNTIME_DIR/ahlwin ] && break; sleep 0.2; done; export WAYLAND_DISPLAY=ahlwin
    ( for i in $(seq 1200); do [ -e '$O'/shot-now ] && break; sleep 0.25; done
      if [ '$COMP' = kwin ]; then QT_QPA_PLATFORM=wayland spectacle -b -n -f -o '$O'/shot.png > /dev/null 2>&1
      else { echo "shot '$O'/shot.png"; for i in $(seq 150); do grep -qs "^done shot" '$O'/seat.txt && break; sleep 0.1; done; } \
        | AHL_SEAT_SCREEN=1 python3 -I '$S'/mutterseat.py > '$O'/seat.txt 2>&1; fi
      python3 -I '$S'/windowshot.py '$O'/shot.png 2a7f62 > '$O'/areas.txt 2>&1; : > '$O'/shot-done ) & fi
  /usr/libexec/flatpak-portal > '$O'/portal.log 2>&1 & PP=$!
  [ '$C' = session ] && ( for i in $(seq 1200); do [ -e '$O'/portal-end-now ] && break; sleep 0.25; done; kill $PP ) &
  for i in $(seq 50); do dbus-send --session --print-reply --dest=org.freedesktop.DBus /org/freedesktop/DBus org.freedesktop.DBus.NameHasOwner string:org.freedesktop.portal.Flatpak 2>/dev/null | grep -q "boolean true" && break; sleep 0.1; done
  flatpak run --user --die-with-parent --branch='$BR' --filesystem='$HT' --filesystem='$O' --command=bash '$ID' '$O'/in.sh '$O' '$HT' '$C'
  kill $(jobs -p) 2>/dev/null; true' > $O/run.txt 2>&1
echo "flatpak run rc=$? $(( $(date +%s)-t0 )) s" >> $O/run.txt; sleep 6   # sub-sandboxes end with their spawn (box.sh, render-server.sh)
# the Flatpak's processes of this branch, and every process naming the case's data dir (portal sub-sandboxes)
L=$(for p in $(pgrep -u $(id -u)); do { grep -qs "name=$ID" /proc/$p/root/.flatpak-info && grep -qs "branch=$BR" /proc/$p/root/.flatpak-info; } \
  || tr '\0' ' ' < /proc/$p/cmdline 2>/dev/null | grep -q "$HT" && echo "$p $(tr '\0' ' ' < /proc/$p/cmdline | cut -c1-120)"; done)
echo "$L" | grep . > $O/left.txt; cp -r $HT/log $O/home-log 2>/dev/null
findmnt -rn -o TARGET | grep -q "^$HT" || rm -rf $HT
echo "leftover processes $(grep -c . $O/left.txt)" >> $O/run.txt
ok=0; : > $O/summary.txt
chk() { if eval "$2"; then echo "ok   $1" >> $O/summary.txt; else echo "FAIL $1" >> $O/summary.txt; ok=1; fi; }
chk "the broker serves in the device ART (Flatpak main sandbox)" "grep -q 'broker: serving /' $O/broker.log"
case $C in
  zyg)
    chk "the shell installs hello through PackageManagerService" "grep -q '^Success' $O/install.txt"
    chk "AMS starts its process through AHL's zygote socket, AOSP's zygote in a portal sub-sandbox forks it" "grep -q 'system zygote: io.github.jimbambuli.ahl.hello uid [0-9]* seq [0-9]* forked by AOSP.s zygote' $O/broker.log"
    chk "the activity reaches onResume" "grep -q 'HELLO onResume' $O/hello.txt"
    chk "the app's window has a buffer in SurfaceFlinger" "grep -A1 -E 'Layer \\[[0-9]+\\] .*io.github.jimbambuli.ahl.hello/io.github.jimbambuli.ahl.hello.Main#' $O/sf.txt | grep -qE '^ *visible reason=.*buffer=[0-9]+ frame=[1-9]'";;
  net)
    chk "the shell installs the app through PackageManagerService, ActivityManagerService starts it (AOSP's zygote)" "grep -q '^Success' $O/install.txt && grep -q 'system zygote: io.github.jimbambuli.ahl.systest uid [0-9]* seq [0-9]* forked' $O/broker.log"
    chk "NetworkManager's network is an agent, validated by its result" "grep -q 'broker: net: agent up: [0-9]* ethernet fake-eth0 default' $O/broker.log"
    chk "DnsResolver runs unchanged in ahl_resolv: no stand-in dnsresolver" "grep -q 'ahl_resolv: DnsResolver up' $O/logcat.txt && ! grep -q 'stand-in: dnsresolver ' $O/broker.log"
    chk "the app's active network: ethernet, internet, validated" "grep -q 'SYS net active [0-9]* wifi=false ethernet=true internet=true validated=true' $O/app.txt"
    chk "the app resolves names (InetAddress, the network's, DnsResolver)" "grep -q 'SYS net dns example.org -> [1-9][0-9]* addresses' $O/app.txt && grep -q 'SYS net dns via network [1-9][0-9]* addresses' $O/app.txt"
    chk "the app fetches https://example.org/ with 200" "grep -q 'SYS net https https://example.org/ -> 200 ' $O/app.txt";;
  audio)
    U=$(grep -o 'system zygote: io.github.jimbambuli.ahl.systest uid [0-9]*' $O/broker.log | head -1 | awk '{print $NF}')
    chk "audioserver starts as a native service of the list (uid audioserver)" "grep -q 'hals: started audioserver (/system/bin/audioserver) as uid 1041' $O/broker.log"
    chk "AudioService runs as the list's step audio, no stand-in audio" "grep -q 'system services: step audio ok' $O/broker.log && ! grep -q 'stand-in: audio ' $O/broker.log"
    chk "audioserver reaches the audio HAL on the private PipeWire (its modules)" "grep -q 'hals: started vendor.audio-hal-aidl' $O/broker.log && grep -q 'IModule/default added by uid 1041' $O/broker.log"
    chk "with a Realtime portal that never answers, AudioService's step is done within apk-starter's 30 s" "grep -q '^owned' $O/portalhung.log && grep -qE 'system services: step audio ok [0-9]{1,4} ms|system services: step audio ok [12][0-9]{4} ms' $O/broker.log"
    chk "the audio HAL is one client of the sound server (its streams and the graph's clock)" "[ \"\$(python3 -I -c 'import json,sys; print(sum(1 for o in json.load(open(sys.argv[1])) if o.get(\"type\") == \"PipeWire:Interface:Client\" and o[\"info\"][\"props\"].get(\"application.process.binary\") == \"ahl_audio_hal\"))' $O/pwdump.json)\" = 1 ]"
    chk "the app's uid gets a bus of the HAL (AOSP's dynamic audio policy, ahl.AppAudio)" "[ -n '$U' ] && grep -q 'app audio: uid $U on bus[0-9]*' $O/broker.log && grep -q 'setVendorParameters: bus[0-9]* is app uid $U' $O/log/vendor.audio-hal-aidl.log"
    chk "the app's AudioTrack plays (1.5 s written, its head moved)" "grep -qE 'SYS audio track wrote 72000 head [1-9]' $O/app.txt"
    chk "while it plays, the app's own PipeWire node android.app.UID" "[ -n '$U' ] && grep -q '\"node.name\": \"android.app.$U\"' $O/pwdump.json";;
  web)
    chk "the provider is AOSP's WebView of /product" "grep -qx 'package:/product/app/webview/webview.apk=com.android.webview' $O/provider.txt"
    chk "the shell installs the app through PackageManagerService" "grep -q '^Success' $O/install.txt"
    chk "the app's WebView uses the provider" "grep -q 'WEB new WebView .* provider com.android.webview' $O/web.txt"
    chk "the local page loads (onPageFinished, its title)" "grep -q 'WEB page_finished file:///android_asset/test.html title=WebView test page' $O/web.txt"
    chk "the page is drawn (its background colour)" "grep -q 'WEB pixels .* background #e0f2f1' $O/web.txt"
    chk "the renderer is an isolated process of the app, forked by its zygote for the WebView zygote" "grep -q 'system zygote: com.android.webview:sandboxed_process0:[^ ]* isolated uid 99[0-9]* of io.github' $O/broker.log"
    chk "the WebView zygote's socket is a filesystem socket of the world (/dev/socket/zygote_child), no abstract one" "grep -qE '^[0-9a-f-]{36}\$' $O/zygote-child.txt && [ ! -s $O/abstract.txt ]"
    chk "the provider's own process runs (its services)" "grep -q 'system zygote: com.android.webview:webview_service uid [0-9]* seq [0-9]* forked by AOSP.s zygote' $O/broker.log";;
  starter)
    chk "the PackageManagerService comes up with the starter app (one uninstaller: AOSP's PackageInstaller)" "grep -q 'system services: step pms ok' $O/broker.log"
    chk "every step of the system services ok" "grep -q 'system services: step' $O/broker.log && ! grep -q 'system services: step .* FAILED' $O/broker.log"
    chk "the starter app holds the role HOME" "grep -aq 'role holder, package: io.github.jimbambuli.apkstarter, role: android.app.role.HOME' $O/logcat.txt"
    chk "DeviceLockService runs (FEATURE_DEVICE_LOCK of its APEX): its controller app does not crash" "grep -q 'system services: step devicelock ok' $O/broker.log && ! grep -qs 'FATAL EXCEPTION' $O/log/com.android.devicelockcontroller.log";;
  win)
    T1=$(grep -oE 'hwc3-wayland: task [0-9]+: app io.github.jimbambuli.ahl.hello ' $O/logcat.txt | head -1 | awk '{print $3}' | tr -d :)
    chk "composer3 with the Wayland bridge is the display: connected to the test session's $COMP" "grep -q 'hwc3-wayland: connected' $O/logcat.txt"
    chk "the shell installs hello, ActivityManagerService starts it and waits for its window (am start -W: Status ok)" "grep -q '^Success' $O/install.txt && grep -q '^Status: ok' $O/start.txt"
    chk "hello's task is an xdg_toplevel of the desktop named as the app (app id = the package)" "[ -n '$T1' ] && grep -q 'hwc3-wayland: task $T1: xdg_toplevel \"Hello\" app id io.github.jimbambuli.ahl.hello ' $O/logcat.txt"
    chk "... and shown" "grep -qE 'hwc3-wayland: -> broker: shown $T1( |\$)' $O/logcat.txt"
    T2=$(grep -oE 'hwc3-wayland: task [0-9]+: app io.github.jimbambuli.ahl.gamepad ' $O/logcat.txt | head -1 | awk '{print $3}' | tr -d :)
    chk "$COMP's screenshot shows hello's pixels (#2a7f62)" "awk '\$1 == \"area\" && \$4 >= 64 && \$5 >= 64 {f = 1} END {exit !f}' $O/areas.txt"
    read -r X1 W1 < <(grep -oE "hwc3-wayland: task $T1 at [0-9]+,[0-9]+ [0-9]+x[0-9]+" $O/logcat.txt | tail -1 | awk '{split($5, p, ","); split($6, s, "x"); print p[1], s[1]}')
    chk "a second app (gamepad) is a second toplevel; its task, resized to 600x700 at 0,0, lies over hello's on the display (at $X1, $W1 wide)" "[ -n '$T2' ] && grep -q 'hwc3-wayland: task $T2 at 0,0 600x700' $O/logcat.txt && [ '${X1:-999}' -lt 600 ]"
    # hello's window is the desktop's top one: its pixels span its width; pixels of hello in gamepad's window would reach beyond
    chk "... each window shows the layers of its task only: hello's pixels span hello's window ($W1 wide) and no more" "awk -v w='$W1' '\$1 == \"area\" {if (!n++ || \$2 < l) l = \$2; if (\$2 + \$4 > r) r = \$2 + \$4} END {exit !(n && r - l > w - 16 && r - l <= w + 8)}' $O/areas.txt";;
  session)
    chk "hello runs (its process forked by AOSP's zygote in a portal sub-sandbox)" "grep -q 'system zygote: io.github.jimbambuli.ahl.hello uid [0-9]* seq [0-9]* forked by AOSP.s zygote' $O/broker.log"
    chk "the session's Flatpak portal ends: the broker ends at once, the world's sandbox with it (no abort of system_server)" \
      "grep -q 'session end: the session.s Flatpak portal ended.*: the broker ends' $O/broker.log && grep -q 'device-world: the broker ended' $O/broker.log && ! grep -q 'FATAL EXCEPTION IN SYSTEM PROCESS' $O/logcat.txt"
    chk "... and starts no sandbox after it (no new portal)" "! sed -n '/session end: /,\$p' $O/broker.log | grep -q 'hals: started\|zygote of .*: its socket'";;
  dex)
    chk "hello: installed through PackageManagerService" "grep -q '^Success' $O/install-hello.txt"
    chk "hello: its code next to the APK (oat/x86_64/base.odex, base.vdex)" "grep -q '/oat/x86_64/base.odex [1-9]' $O/oat-hello.txt && grep -q '/oat/x86_64/base.vdex [1-9]' $O/oat-hello.txt"
    chk "hello: ART Service reports the code of the install" "grep -qE '\\[status=(speed-profile|verify)\\] \\[reason=install' $O/status-hello.txt"
    chk "hello: started through ActivityManagerService" "grep -q '^Status: ok' $O/start-hello.txt"
    chk "artd started on its first lookup, dex2oat run by it" "grep -q 'hals: started artd' $O/broker.log && grep -aq 'artd *: Running dex2oat' $O/logcat.txt"
    chk "no dexopt failed" "! grep -aqE 'ArtService: (Unexpected package-level exception|Failed to dexopt)' $O/logcat.txt";;
esac
[ $C = session ] || chk "the Codec2 HAL stays up: its VA-API helper links the runtime's FFmpeg" "grep -q 'hals: started vendor.media.c2-ahl' $O/broker.log && ! grep -q 'vendor.media.c2-ahl exited' $O/broker.log"
chk "no linker refusal" "! grep -q 'not accessible for the namespace' $O/broker.log $O/logcat.txt"
chk "every process ended with the sandbox" "[ ! -s $O/left.txt ]"
cat $O/summary.txt; exit $ok
