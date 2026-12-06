#!/bin/bash
# Windowed broker test on an assembled tree: private headless KWin (own HOME/XDG dirs, private D-Bus), the broker, the
# shell client "am" (startActivity of the package's launcher activity); the broker starts the app in its own sandbox
# with the window layer (Wayland socket only). appdrive.py then clicks/types through the compositor. A test notification
# service (notifyd.py) stands in for the desktop's: notifications in OUTDIR/notify.log, clicks by appdrive notify-click.
# usage: gui.sh TREE OUTDIR APK PACKAGE UID "PERMS" [ACTION...]   (PERMS: "perm=granted ..." or "", ACTION see appdrive.py)
#   env AHL_SCALE=1.5: the desktop's display scale before the app starts (kscreen-doctor; fractional: density 160 * scale).
#   env AHL_COMPOSITOR=mutter|phoc: that guest compositor (headless) instead of KWin; AHL_COMPOSITOR_ENV: a file sourced for it
#     alone (an own prefix; AHL_MUTTER_ARGS). Without KWin no screenshot and no ACTIONs (fake input and screenshot are KWin's).
#   env AHL_COMPOSITOR=tablet: the stylus test compositor AHL_TABLET_COMP (tests/tablet/comp.c); the drive writes its stylus
#     lines into OUTDIR/run/tablet.in.
#   env AHL_XKB=ch,us: KWin's keyboard layouts (the first is active).
#   env AHL_HZ=120000: the refresh rate of the desktop's output, in mHz (a custom mode).
#   env AHL_OUTPUT2="1920x1080@50000 2": KWin with a second output right of the first: its mode (a custom one) and scale.
#   env AHL_KEEP=1: keep the broker's and the apps' data of an earlier run in OUTDIR (a restart: persisted state).
#   env AHL_HWUI_RENDERER=skiagl: GPU path. AHL_WEBVIEW=1: WebView provider installed. AHL_SYSAPPS=1: AOSP system apps. AHL_GUI_DRIVE: command run with OUTDIR APPLOG after the actions. exit 0 if the app showed its first frame and every action passed.
#   env AHL_EXTRA: another installed app (below). AHL_USER_DIRS: a user-dirs.dirs for the test's HOME (the desktop's folders).
#   env AHL_USER_ICONS: a directory of icon themes, as the user's own ($XDG_DATA_HOME/icons) in the test's HOME.
#   env AHL_GUI_HELPER: command run beside the broker on the session bus (a fake desktop service; output helper.log).
#   env AHL_GUI_HELPER_READY: a bus name the helper owns when it is ready: the app starts then (at most 15 s later).
#   env AHL_BOX: command for box.sh (default bash TREE/broker/box.sh; flatpak/fprun.sh: inside the Flatpak)
#   OUTDIR: broker.log, am.log, app.log, shot-*.png, drive.txt
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); APK=$3; PKG=$4; UID_=$5; PERMS=$6; shift 6
export AHL_SYSTEM_BUS=${AHL_SYSTEM_BUS:-unix:path=/nonexistent/system_bus}   # never the machine's own
W=${AHL_W:-1280} H=${AHL_H:-800}
export AHL_A=$(readlink -f $T/art) AHL_S=$(readlink -f $T/system) AHL_B=$(readlink -f $T/broker)
export AHL_BIO=$(readlink -f $T/bionic) AHL_DGT=$(readlink -f $T/digitalis)   # native libraries of apps
export AHL_J=$(readlink -f $T/java) AHL_N=$(readlink -f $T/own)
RUN=$O/run; export AHL_RUN=$RUN/b AHL_REG=$RUN/reg AHL_OUT=$O/hooks
if [ "$AHL_KEEP" = 1 ]; then CLEAR="$RUN/xdg $RUN/reg $AHL_RUN/sock $AHL_OUT"; else CLEAR="$RUN $AHL_OUT"; fi
for d in $CLEAR; do [ -d $d ] && weg $d > /dev/null; done
[ "$AHL_KEEP" = 1 ] && rm -f ${AHL_RUN%/*}/log/*.log   # the logs of this run only (the apps' data stays)
mkdir -p $AHL_RUN $AHL_REG/$PKG $AHL_OUT $RUN/xdg $RUN/home/.config; chmod 700 $RUN/xdg
[ -n "$AHL_USER_DIRS" ] && cp $AHL_USER_DIRS $RUN/home/.config/user-dirs.dirs   # the desktop's folders of a test (box.sh link_xdg)
[ -n "$AHL_USER_ICONS" ] && mkdir -p $RUN/home/.local/share && cp -r $AHL_USER_ICONS $RUN/home/.local/share/icons
rm -f $O/shot-*.png $O/drive.txt $O/*.log
cp $APK $AHL_REG/$PKG/base.apk
[ -n "$AHL_APP_CONFIG" ] && mkdir -p ${AHL_RUN%/*}/broker/system && echo "$PKG $AHL_APP_CONFIG" > ${AHL_RUN%/*}/broker/system/app-config   # a setting of the app (AppConfig "KEY VALUE")
echo "$PKG $UID_ $PERMS" > $AHL_REG/packages.conf
# AHL_WEBVIEW=1: the WebView provider installed too (system package com.android.webview)
if [ "$AHL_WEBVIEW" = 1 ]; then
  mkdir -p $AHL_REG/com.android.webview; cp -a --reflink=auto $T/webview/webview.apk $AHL_REG/com.android.webview/base.apk
  echo "com.android.webview 10050" >> $AHL_REG/packages.conf
fi
# AHL_EXTRA="APK PACKAGE UID [PERM=granted...]": another app installed (not started)
if [ -n "$AHL_EXTRA" ]; then
  read -r xa xp xu xr <<< "$AHL_EXTRA"; mkdir -p $AHL_REG/$xp; cp $xa $AHL_REG/$xp/base.apk; echo "$xp $xu $xr" >> $AHL_REG/packages.conf
fi
# AHL_SYSAPPS=1: the AOSP system apps of the tree too (file picker: DocumentsUI + ExternalStorageProvider; permission
# dialogs: PermissionController; the SMS database: TelephonyProvider; Telecom; the carrier configurations: CarrierConfig; MediaStore: MediaProvider; contacts and calendar: ContactsProvider,
# CalendarProvider and the apps Contacts, Calendar; Credential Manager's selector: CredentialManager; the companion device dialogs:
# CompanionDeviceManager; the camera extensions' proxy: CameraExtensionsProxy; the ringtone player: AhlRingtonePlayer), signed as on
# a device, privileged as apk-starter seeds them
if [ "$AHL_SYSAPPS" = 1 ]; then
  for e in "com.android.documentsui DocumentsUI 10060" "com.android.externalstorage ExternalStorageProvider 10061" \
           "com.android.permissioncontroller PermissionController 10062" "com.android.intentresolver IntentResolver 10063" "com.android.providers.telephony TelephonyProvider 1001" "com.android.server.telecom Telecom 1000" \
           "com.android.carrierconfig CarrierConfig 10072" \
           "com.android.providers.media.module MediaProvider 10065" "com.android.providers.downloads DownloadProvider 10066" \
           "com.android.providers.contacts ContactsProvider 10067" "com.android.providers.blockednumber BlockedNumberProvider 10067" "com.android.providers.calendar CalendarProvider 10068" \
           "com.android.contacts Contacts 10069" "com.android.calendar ../app/Calendar 10071" \
           "com.android.credentialmanager CredentialManager 10072" "com.android.companiondevicemanager ../app/CompanionDeviceManager 10073" \
           "com.android.cameraextensions ../app/CameraExtensionsProxy 10074" "io.github.jimbambuli.ahl.ringtoneplayer AhlRingtonePlayer 10075"; do
    read -r sp sa su <<< "$e"; mkdir -p $AHL_REG/$sp; cp -a --reflink=auto $T/system/priv-app/$sa.apk $AHL_REG/$sp/base.apk; echo "$sp $su priv" >> $AHL_REG/packages.conf
  done
  mkdir -p $AHL_REG/io.github.jimbambuli.apkstarter.desktop; cp -a --reflink=auto $T/broker/desktop.apk $AHL_REG/io.github.jimbambuli.apkstarter.desktop/base.apk
  echo "io.github.jimbambuli.apkstarter.desktop 10064" >> $AHL_REG/packages.conf
fi
export HOME=$RUN/home XDG_RUNTIME_DIR=$RUN/xdg XDG_DATA_HOME=$RUN/home/.local/share XDG_CONFIG_HOME=$RUN/home/.config
export XDG_CACHE_HOME=$RUN/home/.cache LANG=C.UTF-8 QT_QPA_PLATFORM=wayland
# AHL_XKB=ch,us: the desktop's keyboard layouts (KWin's kxkbrc; Meta+Alt+K switches to the next)
[ -n "$AHL_XKB" ] && mkdir -p $XDG_CONFIG_HOME && printf '[Layout]\nLayoutList=%s\nUse=true\n' "$AHL_XKB" > $XDG_CONFIG_HOME/kxkbrc
GK=${AHL_COMPOSITOR:-kwin}   # the guest compositor
ACTIONS=$(printf '%q ' "$@")   # quoted into inner.sh
cat > $RUN/inner.sh <<IN
case $GK in
  kwin) KWIN_SCREENSHOT_NO_PERMISSION_CHECKS=1 kwin_wayland --virtual --no-lockscreen --socket ahl --width $W --height $H ${AHL_OUTPUT2:+--output-count 2} > $O/kwin.log 2>&1 & ;;
  mutter) ( [ -n "$AHL_COMPOSITOR_ENV" ] && . "$AHL_COMPOSITOR_ENV"; exec mutter \$AHL_MUTTER_ARGS --headless --wayland --no-x11 --wayland-display ahl --virtual-monitor ${W}x$H ) > $O/kwin.log 2>&1 & ;;
  phoc) printf "[output:HEADLESS-1]\\nmode = ${W}x$H\\n" > $RUN/phoc.ini   # wlroots names its socket wayland-N itself: linked as ahl
    ( [ -n "$AHL_COMPOSITOR_ENV" ] && . "$AHL_COMPOSITOR_ENV"; WLR_BACKENDS=headless exec phoc -C $RUN/phoc.ini ) > $O/kwin.log 2>&1 &
    for i in \$(seq 50); do [ -S $XDG_RUNTIME_DIR/wayland-0 ] && break; sleep 0.2; done; ln -s wayland-0 $XDG_RUNTIME_DIR/ahl;;
  tablet) mkfifo $RUN/tablet.in   # the stylus test compositor (tests/tablet, AHL_TABLET_COMP): its stylus from lines into $RUN/tablet.in
    $AHL_TABLET_COMP $W $H < $RUN/tablet.in > $O/kwin.log 2>&1 &
    exec 9<> $RUN/tablet.in;;
esac
KP=\$!; for i in \$(seq 50); do [ -S $XDG_RUNTIME_DIR/ahl ] && break; sleep 0.2; done
export WAYLAND_DISPLAY=ahl
[ -n "$AHL_HZ" ] && { kscreen-doctor output.1.addCustomMode.$W.$H.$AHL_HZ.full; kscreen-doctor output.1.mode.${W}x$H@\$((AHL_HZ / 1000)); kscreen-doctor -o; } > $O/kscreen-hz.log 2>&1
[ -n "$AHL_OUTPUT2" ] && { read -r o2m o2s <<< "$AHL_OUTPUT2"; o2w=\${o2m%%x*} o2r=\${o2m#*@} o2h=\${o2m#*x}; o2h=\${o2h%@*}
  kscreen-doctor output.Virtual-1.addCustomMode.\$o2w.\$o2h.\$o2r.full; kscreen-doctor output.Virtual-1.mode.\${o2w}x\$o2h@\$((o2r / 1000))
  kscreen-doctor output.Virtual-1.scale.\$o2s output.Virtual-1.position.$W,0;   # also where custom modes are missing (Plasma 6.3)
  kscreen-doctor -o | sed 's/\x1b\[[0-9;]*m//g'; } > $O/kscreen-2.log 2>&1
[ -n "$AHL_SCALE" ] && kscreen-doctor output.1.scale.$AHL_SCALE > $O/kscreen.log 2>&1   # as the desktop's display settings
python3 -I $AHL_B/notifyd.py $O/notify.log > $O/notifyd.log 2>&1 &   # test notification service (desktop stand-in)
NP=\$!
[ -n "$AHL_GUI_HELPER" ] && { $AHL_GUI_HELPER > $O/helper.log 2>&1 & HP=\$!; }   # a desktop service of the test
${AHL_BOX:-bash $AHL_B/box.sh} broker 2> $O/broker.log &
BP=\$!
for i in \$(seq 300); do [ -S $AHL_RUN/sock/shell.sock ] && grep -q 'broker: serving /' $O/broker.log && break; kill -0 \$BP 2>/dev/null || break; sleep 0.1; done
[ -n "$AHL_GUI_HELPER_READY" ] && for i in \$(seq 150); do gdbus call --session --dest org.freedesktop.DBus --object-path /org/freedesktop/DBus --method org.freedesktop.DBus.NameHasOwner $AHL_GUI_HELPER_READY 2>/dev/null | grep -q true && break; sleep 0.1; done
${AHL_BOX:-bash $AHL_B/box.sh} am $PKG 1 2> $O/am.log
for i in \$(seq 600); do [ -f $AHL_OUT/ready ] && break; kill -0 \$BP 2>/dev/null || break; sleep 0.1; done
sleep 1; [ $GK = kwin ] && spectacle -b -n -f -o $O/shot-start.png > /dev/null 2>&1   # screenshot and fake input: KWin's
[ $GK = kwin ] && [ -f $AHL_OUT/ready ] && python3 -I $AHL_B/appdrive.py $O ${AHL_RUN%/*}/log/$PKG.log $AHL_OUT $AHL_N/bin/fakein $PKG $ACTIONS > $O/drive.txt 2>&1
[ -f $AHL_OUT/ready ] && [ -n "$AHL_GUI_DRIVE" ] && $AHL_GUI_DRIVE $O ${AHL_RUN%/*}/log/$PKG.log > $O/drive-extra.txt 2>&1   # caller's own steps (input.sh)
touch $AHL_OUT/quit; sleep 1
kill \$BP 2>/dev/null; wait \$BP 2>/dev/null; kill \$KP \$NP \$HP; wait
IN
nice -n 19 ionice -c3 dbus-run-session --config-file=$T/data/bus.conf -- bash $RUN/inner.sh
cp ${AHL_RUN%/*}/log/$PKG.log $O/app.log 2>/dev/null; for f in ${AHL_RUN%/*}/log/$PKG.*.log; do [ -f $f ] && cp $f $O/isolated-${f##*/$PKG.}; done
grep -E 'TIME first_frame|EGL window|first frame|FATAL|SIGSEGV|Exception' $O/app.log | head -12 | cut -c1-220; cat $O/drive.txt 2>/dev/null
grep -q 'TIME first_frame' $O/app.log && { [ $GK != kwin ] || [ -s $O/shot-start.png ]; } && ! grep -q '^FAIL' $O/drive.txt 2>/dev/null
