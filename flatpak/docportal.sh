#!/bin/bash
# docportal.sh TREE OUTDIR : the desktop's document portal outlives everything the Flatpak and its tests do. In a private
#   headless session a real xdg-document-portal stands for the desktop's (mounted on $XDG_RUNTIME_DIR/doc); an app runs
#   through the broker in its instance (which holds the portal's mount as /run/flatpak/doc), sys.sh (a test bus with
#   service activation) runs beside it, then stop ends the broker. After each step the same portal process runs and its
#   mount is the same one (mount id). The broker's pid namespace (its kill -9 -1 at the end): only its instance's processes.
#   OUTDIR/summary.txt
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); F=$(cd $(dirname $0) && pwd -P)
RUN=$O/run; [ -d $RUN ] && weg $RUN > /dev/null; mkdir -p $RUN/xdg $RUN/home/.config; chmod 700 $RUN/xdg; R=$O/summary.txt; : > $R
export HOME=$RUN/home XDG_RUNTIME_DIR=$RUN/xdg XDG_DATA_HOME=$RUN/home/.local/share XDG_CONFIG_HOME=$RUN/home/.config XDG_CACHE_HOME=$RUN/home/.cache
. $F/../tests/smoke/docguard.sh; doc_guard || exit 2   # the document portal below: never the session's
export LANG=C.UTF-8 AHL_HOME=$RUN/w T O F R W=$RUN/w AHL_INPUT= AHL_PIPEWIRE= AHL_PULSE= AHL_DESKTOP_DATA= AHL_AUTOSTART= AHL_STARTER_APK=/nonexistent
mkdir -p $W; cp $T/broker/mod.apk $W/; cat > $RUN/inner.sh <<'IN'
kwin_wayland --virtual --no-lockscreen --socket ahl --width 1280 --height 800 > $O/kwin.log 2>&1 & KP=$!
for i in $(seq 50); do [ -S $XDG_RUNTIME_DIR/ahl ] && break; sleep 0.2; done; export WAYLAND_DISPLAY=ahl
export DBUS_SYSTEM_BUS_ADDRESS=$DBUS_SESSION_BUS_ADDRESS   # of the instances the portal starts: never the machine's own
/usr/libexec/flatpak-portal > $O/flatpak-portal.log 2>&1 & PP=$!
/usr/libexec/xdg-permission-store > $O/permission-store.log 2>&1 & DP1=$!; /usr/libexec/xdg-document-portal > $O/document-portal.log 2>&1 & DP2=$!
for i in $(seq 50); do findmnt -rn $XDG_RUNTIME_DIR/doc > /dev/null && break; sleep 0.1; done
mid() { awk -v m=$XDG_RUNTIME_DIR/doc '$5 == m { print $1 }' /proc/self/mountinfo | tail -1; }
M=$(mid); echo "portal $DP2 mount $M" > $O/doc.txt
chk() { if eval "$2"; then echo "ok   $1"; else echo "FAIL $1"; fi >> $R; }
same() { echo "$1: portal $(kill -0 $DP2 2>/dev/null && echo runs || echo gone) mount $(mid)" >> $O/doc.txt; kill -0 $DP2 2>/dev/null && [ "$(mid)" = "$M" ]; }
cli() { FP_COMMAND=apk-starter FP_PORTAL=1 bash $F/fprun.sh "$@"; }
chk "the portal stands, mounted" "[ -n '$M' ] && same start"
x=$(cli install $W/mod.apk 2> $O/install.err); chk "install" "[ '$x' = Success ]"
cli start io.github.jimbambuli.ahl.mod > $O/start.txt 2>&1
for i in $(seq 100); do grep -q activityResumed $W/log/broker.log 2>/dev/null && break; sleep 0.2; done
bp=$(pgrep -u $(id -u) -f "dalvikvm64.*ahl.D broker /data/app $W/run/sock" | head -1)
chk "the app runs through the broker" "[ -n '$bp' ] && grep -q activityResumed $W/log/broker.log"
# every process in the broker's pid namespace: one top (its parent outside it), the instance's bwrap; all others below it
ns=$(readlink /proc/$bp/ns/pid); : > $O/pidns.txt
for p in /proc/[0-9]*; do [ "$(readlink $p/ns/pid 2>/dev/null)" = "$ns" ] || continue
  pp=$(awk '/^PPid:/ { print $2 }' $p/status 2>/dev/null); top=; [ "$(readlink /proc/$pp/ns/pid 2>/dev/null)" = "$ns" ] || top=top
  echo "${p#/proc/} $pp $(cat $p/comm 2>/dev/null) $top" >> $O/pidns.txt; done
chk "the broker's pid namespace: only its instance (one top, bwrap)" "[ \$(grep -c ' top$' $O/pidns.txt) = 1 ] && grep -q ' bwrap top$' $O/pidns.txt"
AHL_BOX="bash $F/fprun.sh" SYS_SOUND=${SYS_SOUND-$(command -v pipewire > /dev/null || echo pulseaudio)} bash $F/../tests/smoke/sys.sh $T $O/sys > $O/sys.txt 2>&1
chk "after a test bus with service activation beside it (sys.sh)" "same sys"
# its activated services (xdg-desktop-portal, the document portal) live in its own runtime dir: none names this one (a
# document portal there unmounts the one it finds, then mounts its own; 1.20 fails to mount instead)
chk "... none of its services on this session's runtime dir" "! grep -q '$XDG_RUNTIME_DIR' $O/sys.txt"
cli stop > $O/stop.txt 2>&1; sleep 2
chk "the broker ended (stop)" "grep -q '^stopped' $O/stop.txt"
chk "after the broker's end" "same stop"
kill $KP $PP $DP1 $DP2; wait $DP2; echo "portal_exit=$?" >> $O/doc.txt; wait
findmnt -rn $XDG_RUNTIME_DIR/doc > /dev/null && fusermount3 -u $XDG_RUNTIME_DIR/doc
IN
nice -n 19 dbus-run-session --config-file=$T/data/bus.conf -- bash $RUN/inner.sh
cat $R $O/doc.txt; ! grep -q '^FAIL' $R
