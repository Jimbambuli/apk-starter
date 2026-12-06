#!/bin/bash
# Packages through the command line on an assembled tree: a private headless KWin session (own HOME and XDG dirs, so
# desktop entries land in OUTDIR/run/home/.local/share; private D-Bus; the test notification service), in which SCRIPT
# (bash, sourced) runs with
#   CLI        the tree's apk-starter (it starts the broker; WEGC_HOME=OUTDIR/run/wegc)
#   O          OUTDIR;  APPS: the apps' data (APPS/PACKAGE/), APPSLOG: their logs (APPSLOG/PACKAGE.log);  DATA: the session's XDG_DATA_HOME
#   drive PACKAGE ACTION...   appdrive.py on that app's windows (OUTDIR/drive-PACKAGE.txt; returns 1 on a FAIL)
#   waitlog FILE REGEX [S]    wait until REGEX is in FILE (default 60 s)
#   desktop_exec PACKAGE      run the Exec line of the app's desktop entry, as the desktop's menu does
# The broker gets no input devices, MIDI, sound or camera of this machine unless the caller names them (WEGC_INPUT, WEGC_MIDI, PULSE_SERVER,
# WEGC_PIPEWIRE). env: WEGC_STARTER_APK (the starter app), WEGC_HWUI_RENDERER, LANG are passed on.
# usage: pkg.sh TREE OUTDIR SCRIPT    exit status of SCRIPT; at the end the broker is stopped (apk-starter stop)
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); S=$(readlink -f $3)
export WEGC_SYSTEM_BUS=${WEGC_SYSTEM_BUS:-unix:path=/nonexistent/system_bus}   # never the machine's own
W=${WEGC_W:-1280} H=${WEGC_H:-800}
RUN=$O/run; [ -d $RUN ] && weg $RUN > /dev/null
mkdir -p $RUN/xdg $RUN/home/.config $O/hooks; chmod 700 $RUN/xdg
rm -f $O/*.log $O/shot-*.png $O/drive-*.txt
export HOME=$RUN/home XDG_RUNTIME_DIR=$RUN/xdg XDG_DATA_HOME=$RUN/home/.local/share XDG_CONFIG_HOME=$RUN/home/.config
export XDG_CACHE_HOME=$RUN/home/.cache QT_QPA_PLATFORM=wayland LANG=${LANG:-C.UTF-8}
export WEGC_HOME=$RUN/wegc WEGC_OUT=$O/hooks WEGC_INPUT=${WEGC_INPUT-} WEGC_MIDI=${WEGC_MIDI-} WEGC_PIPEWIRE=${WEGC_PIPEWIRE-}
cat > $RUN/inner.sh <<IN
KWIN_SCREENSHOT_NO_PERMISSION_CHECKS=1 kwin_wayland --virtual --no-lockscreen --socket wegc --width $W --height $H > $O/kwin.log 2>&1 &
KP=\$!; for i in \$(seq 50); do [ -S $XDG_RUNTIME_DIR/wegc ] && break; sleep 0.2; done
export WAYLAND_DISPLAY=wegc
python3 -I $T/broker/notifyd.py $O/notify.log > $O/notifyd.log 2>&1 &
NP=\$!
T=$T CLI=$T/broker/apk-starter O=$O APPS=$RUN/wegc/apps APPSLOG=$RUN/wegc/log DATA=$XDG_DATA_HOME
drive() { local p=\$1; shift; python3 -I $T/broker/appdrive.py $O $RUN/wegc/log/\$p.log $O/hooks $(readlink -f $T/own)/bin/fakein \$p "\$@" > $O/drive-\$p.txt 2>&1; local r=\$?; cat $O/drive-\$p.txt; [ \$r = 0 ] && ! grep -q '^FAIL' $O/drive-\$p.txt; }
waitlog() { for i in \$(seq \$(( \${3:-60} * 10 ))); do grep -qaE "\$2" "\$1" 2>/dev/null && return 0; sleep 0.1; done; echo "timeout: \$2 in \$1"; return 1; }
desktop_exec() { local e=$XDG_DATA_HOME/applications/io.github.Jimbambuli.ApkStarter.\$1.desktop; [ -f \$e ] || { echo "no desktop entry \$e"; return 1; }
  eval "\$(sed -n 's/^Exec=//p' \$e)"; }
. $S; RC=\$?
\$CLI stop > /dev/null 2>&1
kill \$KP \$NP; wait
exit \$RC
IN
nice -n 19 ionice -c3 dbus-run-session --config-file=$T/data/bus.conf -- bash $RUN/inner.sh
