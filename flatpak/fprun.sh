#!/bin/bash
# fprun.sh ROLE ARGS... : box.sh ROLE inside the installed Flatpak; for the test scripts: WEGC_BOX="bash flatpak/fprun.sh"
#   (tests/smoke/gui.sh, tests/smoke/sys.sh). Passes the WEGC_* run settings but not the tree paths (inside: /app/wegc), the run
#   dirs as --filesystem, a test system bus (WEGC_SYSTEM_BUS, default the private session bus: never the machine's own) as the host system bus (Flatpak proxies it), the test
#   sound socket (WEGC_PULSE) as PULSE_SERVER; starts flatpak-portal on the session bus when it is missing (private
#   test buses have no service activation). env FP_REF (default io.github.Jimbambuli.ApkStarter//test099),
#   FP_COMMAND (default wegc-box; apk-starter: the command line, FP_PORTAL=1), FP_FILESYSTEMS (more dirs)
a=(--user --die-with-parent --command=${FP_COMMAND:-wegc-box})
[ -z "$FP_FORWARD" ] || a+=(--file-forwarding)   # FP_FORWARD: files and Uris between @@ / @@u through the document portal
# flatpak run passes the environment on: not the host tree's paths (inside: /app/wegc) nor what is translated below
unset WEGC_A WEGC_S WEGC_B WEGC_J WEGC_N WEGC_BIO WEGC_DGT WEGC_TREE WEGC_BOX WEGC_CLI WEGC_STARTER_APK
SB=${WEGC_SYSTEM_BUS:-$DBUS_SESSION_BUS_ADDRESS} PS=$WEGC_PULSE; unset WEGC_SYSTEM_BUS WEGC_PULSE
D="$WEGC_RUN $WEGC_REG"   # in one mount, as in the app's own data dir (box-flatpak.sh makes hard links between them)
[ -n "$WEGC_REG" ] && [ "$(dirname "$WEGC_RUN")" = "$(dirname "$WEGC_REG")" ] && D=$(dirname "$WEGC_REG")
for p in $D "$WEGC_OUT" "$WEGC_DESKTOP_DATA" "$WEGC_HOME" "$WEGC_DEXOPT" $FP_FILESYSTEMS; do [ -d "$p" ] && a+=("--filesystem=$p"); done
export DBUS_SYSTEM_BUS_ADDRESS=$SB
[ -n "$PS" ] && export PULSE_SERVER=unix:$PS
has() { dbus-send --session --print-reply --dest=org.freedesktop.DBus /org/freedesktop/DBus org.freedesktop.DBus.NameHasOwner string:$1 2>/dev/null | grep -q 'boolean true'; }
if { [ "$1" = broker ] || [ -n "$FP_PORTAL" ]; } && ! has org.freedesktop.portal.Flatpak; then
  /usr/libexec/flatpak-portal $FP_PORTAL_ARGS > "${WEGC_RUN:-$WEGC_HOME}/../flatpak-portal.log" 2>&1 &   # FP_PORTAL_ARGS: e.g. --verbose
  for i in $(seq 50); do has org.freedesktop.portal.Flatpak && break; sleep 0.1; done
fi
exec flatpak run "${a[@]}" ${FP_REF:-io.github.Jimbambuli.ApkStarter//test099} "$@"
