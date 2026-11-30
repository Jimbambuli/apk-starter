#!/bin/bash
# fprun.sh ROLE ARGS... : box.sh ROLE inside the installed Flatpak; for the test scripts: WEGC_BOX="bash flatpak/fprun.sh"
#   (broker/gui.sh, broker/sys.sh). Passes the WEGC_* run settings but not the tree paths (inside: /app/wegc), the run
#   dirs as --filesystem, a test system bus (WEGC_SYSTEM_BUS) as the host system bus (Flatpak proxies it), the test
#   sound socket (WEGC_PULSE) as PULSE_SERVER; starts flatpak-portal on the session bus when it is missing (private
#   test buses have no service activation). env FP_REF (default io.github.Jimbambuli.ApkStarter//test099)
a=(--user --die-with-parent --command=wegc-box)
for v in $(compgen -e | grep '^WEGC_'); do
  case $v in WEGC_A|WEGC_S|WEGC_B|WEGC_J|WEGC_N|WEGC_BIO|WEGC_DGT|WEGC_TREE|WEGC_PULSE|WEGC_SYSTEM_BUS|WEGC_BOX) continue;; esac
  a+=("--env=$v=${!v}")
done
for p in "$WEGC_RUN" "$WEGC_REG" "$WEGC_OUT" "$WEGC_DESKTOP_DATA"; do [ -d "$p" ] && a+=("--filesystem=$p"); done
[ -n "$WEGC_SYSTEM_BUS" ] && export DBUS_SYSTEM_BUS_ADDRESS=$WEGC_SYSTEM_BUS
[ -n "$WEGC_PULSE" ] && export PULSE_SERVER=unix:$WEGC_PULSE
has() { dbus-send --session --print-reply --dest=org.freedesktop.DBus /org/freedesktop/DBus org.freedesktop.DBus.NameHasOwner string:$1 2>/dev/null | grep -q 'boolean true'; }
if [ "$1" = broker ] && ! has org.freedesktop.portal.Flatpak; then
  /usr/libexec/flatpak-portal > "${WEGC_RUN:-/tmp}/../flatpak-portal.log" 2>&1 &
  for i in $(seq 50); do has org.freedesktop.portal.Flatpak && break; sleep 0.1; done
fi
exec flatpak run "${a[@]}" ${FP_REF:-io.github.Jimbambuli.ApkStarter//test099} "$@"
