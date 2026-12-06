#!/bin/bash
# fprun.sh ROLE ARGS... : box.sh ROLE inside the installed Flatpak; for the test scripts: AHL_BOX="bash flatpak/fprun.sh"
#   (tests/smoke/gui.sh, tests/smoke/sys.sh). Passes the AHL_* run settings but not the tree paths (inside: /app/ahl), the run
#   dirs as --filesystem, a test system bus (AHL_SYSTEM_BUS, default the private session bus: never the machine's own) as the host system bus (Flatpak proxies it), the test
#   sound socket (AHL_PULSE) as PULSE_SERVER; starts flatpak-portal on the session bus when it is missing (private
#   test buses have no service activation). env FP_REF (default io.github.Jimbambuli.ApkStarter//test099),
#   FP_COMMAND (default ahl-box; apk-starter: the command line, FP_PORTAL=1), FP_FILESYSTEMS (more dirs)
a=(--user --die-with-parent --command=${FP_COMMAND:-ahl-box})
[ -z "$FP_FORWARD" ] || a+=(--file-forwarding)   # FP_FORWARD: files and Uris between @@ / @@u through the document portal
# flatpak run passes the environment on: not the host tree's paths (inside: /app/ahl) nor what is translated below
unset AHL_A AHL_S AHL_B AHL_J AHL_N AHL_BIO AHL_DGT AHL_TREE AHL_BOX AHL_CLI AHL_STARTER_APK
SB=${AHL_SYSTEM_BUS:-$DBUS_SESSION_BUS_ADDRESS} PS=$AHL_PULSE; unset AHL_SYSTEM_BUS AHL_PULSE
D="$AHL_RUN $AHL_REG"   # in one mount, as in the app's own data dir (box-flatpak.sh makes hard links between them)
[ -n "$AHL_REG" ] && [ "$(dirname "$AHL_RUN")" = "$(dirname "$AHL_REG")" ] && D=$(dirname "$AHL_REG")
for p in $D "$AHL_OUT" "$AHL_DESKTOP_DATA" "$AHL_HOME" "$AHL_DEXOPT" $FP_FILESYSTEMS; do [ -d "$p" ] && a+=("--filesystem=$p"); done
export DBUS_SYSTEM_BUS_ADDRESS=$SB
[ -n "$PS" ] && export PULSE_SERVER=unix:$PS
has() { dbus-send --session --print-reply --dest=org.freedesktop.DBus /org/freedesktop/DBus org.freedesktop.DBus.NameHasOwner string:$1 2>/dev/null | grep -q 'boolean true'; }
if { [ "$1" = broker ] || [ -n "$FP_PORTAL" ]; } && ! has org.freedesktop.portal.Flatpak; then
  /usr/libexec/flatpak-portal $FP_PORTAL_ARGS > "${AHL_RUN:-$AHL_HOME}/../flatpak-portal.log" 2>&1 &   # FP_PORTAL_ARGS: e.g. --verbose
  for i in $(seq 50); do has org.freedesktop.portal.Flatpak && break; sleep 0.1; done
fi
exec flatpak run "${a[@]}" ${FP_REF:-io.github.Jimbambuli.ApkStarter//test099} "$@"
