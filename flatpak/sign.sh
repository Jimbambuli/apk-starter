#!/bin/bash
# sign.sh TREE OUTDIR : tests/smoke/signtest.sh in the Flatpak (the command line; the registry on the host side). OUTDIR/summary.txt
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); F=$(cd $(dirname $0) && pwd -P)
RUN=$O/run; [ -d $RUN ] && weg $RUN > /dev/null
mkdir -p $RUN/xdg $RUN/home/.config $RUN/apk $RUN/ahl/run; chmod 700 $RUN/xdg; cp $T/broker/st*.apk $RUN/apk/
export HOME=$RUN/home XDG_RUNTIME_DIR=$RUN/xdg XDG_DATA_HOME=$RUN/home/.local/share XDG_CONFIG_HOME=$RUN/home/.config
export XDG_CACHE_HOME=$RUN/home/.cache LANG=C.UTF-8 AHL_HOME=$RUN/ahl FP_FILESYSTEMS=$RUN/apk AHL_INPUT= AHL_PIPEWIRE= AHL_PULSE= AHL_DESKTOP_DATA= AHL_AUTOSTART=
cat > $RUN/inner.sh <<IN
kwin_wayland --virtual --no-lockscreen --socket ahl --width 1280 --height 800 > $O/kwin.log 2>&1 &
KP=\$!; for i in \$(seq 50); do [ -S $XDG_RUNTIME_DIR/ahl ] && break; sleep 0.2; done; export WAYLAND_DISPLAY=ahl
export DBUS_SYSTEM_BUS_ADDRESS=\$DBUS_SESSION_BUS_ADDRESS   # never the machine's own
/usr/libexec/flatpak-portal > $O/portal.log 2>&1 & PP=\$!; sleep 1
T=$T O=$O APPS=$RUN/ahl/apps APPSLOG=$RUN/ahl/log SA=$RUN/apk CLI="env FP_COMMAND=apk-starter FP_PORTAL=1 bash $F/fprun.sh"
. $F/../tests/smoke/signtest.sh; RC=\$?
\$CLI stop > /dev/null 2>&1; kill \$PP \$KP; wait; exit \$RC
IN
nice -n 19 dbus-run-session --config-file=$T/data/bus.conf -- bash $RUN/inner.sh
