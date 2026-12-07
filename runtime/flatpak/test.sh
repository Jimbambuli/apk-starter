#!/bin/bash
# test.sh TREE OUTDIR CASE... : the installed Flatpak (FP_REF) on the test scripts of the tree (host side: appdrive,
#   notifyd, KWin); every app runs in the Flatpak's portal sub-sandboxes. TREE: the tree the Flatpak was built from.
#   calc     Calculator You (FP_CALC_APK), window and first frame on the GPU path
#   wiki     WebView test app on https://www.mediawiki.org/ (Wikipedia pushes its donation banner in late; the link is then elsewhere): load, scroll, link, search; isolated renderer
#   notify   io.github.jimbambuli.ahl.hello: typing, click, notification and its click (as bau's app smoke)
#   arm64    io.github.jimbambuli.ahl.hello as arm64-v8a: its library and Vulkan through Digitalis (as bau's arm64 smoke)
#   sound    tests/smoke/sys.sh: network, audio into a private PipeWire (frequencies), jobs/alarms, WorkManager
#   iso      isolated processes: what they reach (tests/smoke/iso.sh; with Landlock if this kernel has it)
#   isoapp   isolation between apps and towards the platform (tests/smoke/isoapp.sh)
#   camera   the camera portal (a fake one): asked once, refused, denied; stream from its remote (camera.sh)
#   life     the broker in its own instance: outlives its command, double starts, stop, idle end, update, autostart (life.sh)
#   bt       Bluetooth with a fake BlueZ as the system bus Flatpak proxies (tests/smoke/bt.sh)
#   dev      fingerprint, NFC and telephony with fakes, likewise (tests/smoke/dev.sh)
#   menu     desktop entries through the DynamicLauncher portal (a fake one), the command line of 0.9.5 (menu.sh)
#   sign     whose APKs are verified when (tests/smoke/signtest.sh)
#   ndk      the NDK, the framework's native methods, what is there works (tests/smoke/ndk.sh); display and keyboard focus as the broker sees them
#   native   a native app (NativeActivity) x86_64 and arm64, vsync at rest (tests/smoke/native.sh)
#   texture  TextureView/SurfaceTexture without its camera checks (tests/smoke/texture.sh)
#   files    MediaStore (MediaProvider): own files, what another app sees of them (tests/smoke/files.sh)
#   pim      contacts, call log, calendar (ContactsProvider, CalendarProvider), PICK in the Contacts app (tests/smoke/pim.sh)
#   win      windows of an app (tests/smoke/win.sh): dialogs, panels, translucent activities, scales 1/1.5/2, minimize
#   starter  the starter app (command apk-starter in the Flatpak) installs FP_CALC_APK picked in DocumentsUI
#   hal      the unchanged light HAL in its portal sub-sandbox, AOSP's LightsService on it (tests/smoke/modules.sh hal)
#   docportal the desktop's document portal (a real one, private) outlives an app, sys.sh beside it and stop (docportal.sh)
#   Results: OUTDIR/CASE/ (as gui.sh/sys.sh) and OUTDIR/CASE.txt; one line per case "CASE ok|FAILED"
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); shift 2; F=$(cd $(dirname $0) && pwd -P)
export AHL_BOX="bash $F/fprun.sh" AHL_HWUI_RENDERER=skiagl
export KWIN_WAYLAND_NO_PERMISSION_CHECKS=1   # fake input for appdrive (KWin in a container offers it only so)
G=$F/../tests/smoke   # the test scripts of this checkout (TREE: their apps and tools)
export AHL_DEXOPT=$O/dexopt; mkdir -p $O/dexopt   # the boot image the first case makes serves all
CALC=${FP_CALC_APK:-$HOME/wfp/calc.apk}
res() { if [ $1 = 0 ]; then echo "$2 ok"; else echo "$2 FAILED"; fi; }
for c in "$@"; do case $c in
  calc) bash $G/gui.sh $T $O/calc $CALC com.marktka.calculatorYou 10200 "" > $O/calc.txt 2>&1; res $? calc;;
  wiki) AHL_WEBVIEW=1 AHL_AM_URL=https://www.mediawiki.org/ bash $G/gui.sh $T $O/wiki $T/broker/web.apk io.github.jimbambuli.ahl.web 10123 "" \
      "waitlog:WEB TARGET link" shot:loaded "scroll:6=>WEB scroll" "scroll:-12" wait:1 "tap:WEB TARGET link (\d+) (\d+)=>WEB page_finished" wait:2 \
      shot:article "tap:WEB TARGET search (\d+) (\d+)=>FOCUS INPUT" wait:1 "type:android=>INPUT android" shot:typed > $O/wiki.txt 2>&1 \
      && grep -q "broker: isolated process com.android.webview:sandboxed_process0" $O/wiki/broker.log; res $? wiki;;
  notify) bash $G/gui.sh $T $O/notify $T/broker/hello.apk io.github.jimbambuli.ahl.hello 10123 "android.permission.POST_NOTIFICATIONS=granted" \
      "click:Type here" "type:abc=>text .abc." "click:Press me=>HELLO click 1" shot:after \
      "click:Notify=>HELLO notified" "notify-click:Hello note=>HELLO Hidden onCreate" shot:notified > $O/notify.txt 2>&1 \
      && grep -q 'HELLO native x86_64 via snprintf add 42' $O/notify/app.log; res $? notify;;
  arm64) bash $G/gui.sh $T $O/arm64 $T/broker/hello.apk io.github.jimbambuli.ahl.hello 10123 "abi=arm64-v8a" "click:Vulkan=>HELLO vulkan .* 30 frames" > $O/arm64.txt 2>&1 \
      && grep -q 'HELLO native arm64 via snprintf add 42' $O/arm64/app.log; res $? arm64;;
  sound) SYS_SOUND=${SYS_SOUND-$(command -v pipewire > /dev/null || echo pulseaudio)} bash $G/sys.sh $T $O/sound > $O/sound.txt 2>&1; res $? sound;;
  iso) ISO_MODES=kernel bash $G/iso.sh $T $O/iso > $O/iso.txt 2>&1; res $? iso;;
  isoapp) bash $G/isoapp.sh $T $O/isoapp > $O/isoapp.txt 2>&1; res $? isoapp;;
  camera) bash $F/camera.sh $T $O/camera > $O/camera.txt 2>&1; res $? camera;;
  life) bash $F/life.sh $T $O/life > $O/life.txt 2>&1; res $? life;;
  menu) bash $F/menu.sh $T $O/menu > $O/menu.txt 2>&1; res $? menu;;
  sign) bash $F/sign.sh $T $O/sign > $O/sign.txt 2>&1; res $? sign;;
  bt) bash $G/bt.sh $T $O/bt > $O/bt.txt 2>&1; res $? bt;;
  dev) bash $G/dev.sh $T $O/dev > $O/dev.txt 2>&1; res $? dev;;
  ndk) bash $G/ndk.sh $T $O/ndk ndk arm64 jni works > $O/ndk.txt 2>&1 && grep -q 'wlfocus: uid 10150 output 1280x800 scale 1' $O/ndk/ndk/broker.log \
      && grep -q 'wlfocus: uid 10150 got the keyboard' $O/ndk/ndk/broker.log; res $? ndk;;
  native) bash $G/native.sh $T $O/native > $O/native.txt 2>&1; res $? native;;
  texture) bash $G/texture.sh $T $O/texture > $O/texture.txt 2>&1; res $? texture;;
  files) bash $G/files.sh $T $O/files > $O/files.txt 2>&1; res $? files;;
  pim) bash $G/pim.sh $T $O/pim > $O/pim.txt 2>&1; res $? pim;;
  win) bash $G/win.sh $T $O/win > $O/win.txt 2>&1; res $? win;;
  hal) bash $G/modules.sh $T $O/hal hal > $O/hal.txt 2>&1; res $? hal;;
  docportal) bash $F/docportal.sh $T $O/docportal > $O/docportal.txt 2>&1; res $? docportal;;
  starter) AHL_DEXOPT= bash $F/test-starter.sh $T $O/starter $CALC > $O/starter.txt 2>&1; res $? starter;;
  *) echo "case? $c"; exit 2;;
esac
  l=$(pgrep -c -u $(id -u) -f "ahl.D (zygote|broker)"); [ "$l" = 0 ] || echo "$c: $l VM processes left"; done
