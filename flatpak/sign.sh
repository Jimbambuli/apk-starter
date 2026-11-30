#!/bin/bash
# sign.sh TREE OUTDIR : broker/signtest.sh in the Flatpak (the command line; the registry on the host side). OUTDIR/summary.txt
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); F=$(cd $(dirname $0) && pwd -P)
RUN=$O/run; [ -d $RUN ] && weg $RUN > /dev/null
mkdir -p $RUN/xdg $RUN/home/.config $RUN/apk $RUN/wegc/run; chmod 700 $RUN/xdg; cp $T/broker/st*.apk $RUN/apk/
export HOME=$RUN/home XDG_RUNTIME_DIR=$RUN/xdg XDG_DATA_HOME=$RUN/home/.local/share XDG_CONFIG_HOME=$RUN/home/.config
export DBUS_SYSTEM_BUS_ADDRESS=unix:path=/nonexistent/system_bus   # of the instances the portal starts: never the machine's own
export XDG_CACHE_HOME=$RUN/home/.cache LANG=C.UTF-8 WEGC_HOME=$RUN/wegc FP_FILESYSTEMS=$RUN/apk WEGC_INPUT= WEGC_PIPEWIRE= WEGC_PULSE= WEGC_DESKTOP_DATA= WEGC_AUTOSTART=
cat > $RUN/inner.sh <<IN
kwin_wayland --virtual --no-lockscreen --socket wegc --width 1280 --height 800 > $O/kwin.log 2>&1 &
KP=\$!; for i in \$(seq 50); do [ -S $XDG_RUNTIME_DIR/wegc ] && break; sleep 0.2; done; export WAYLAND_DISPLAY=wegc
/usr/libexec/flatpak-portal > $O/portal.log 2>&1 & PP=\$!; sleep 1
T=$T O=$O APPS=$RUN/wegc/run/apps SA=$RUN/apk CLI="env FP_COMMAND=apk-starter FP_PORTAL=1 bash $F/fprun.sh"
. $F/../broker/signtest.sh; RC=\$?
\$CLI stop > /dev/null 2>&1; kill \$PP \$KP; wait; exit \$RC
IN
nice -n 19 dbus-run-session --config-file=$T/data/bus.conf -- bash $RUN/inner.sh
