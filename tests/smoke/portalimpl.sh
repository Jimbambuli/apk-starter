#!/bin/bash
# portalimpl.sh DIR [documents]: in a test's private session (gui.sh WEGC_GUI_HELPER) a real xdg-desktop-portal on that
# session bus, with the fake backend portalimpl.py (FileChooser, AppChooser, Email, ScreenCast) chosen by portals.conf of the test's
# XDG_CONFIG_HOME; never the machine's system bus. "documents": the permission store and the document portal too (FUSE
# at $XDG_RUNTIME_DIR/doc of the test, unmounted at the end), as a Flatpak app needs them. Ends them on TERM. Logs in DIR.
D=$(mkdir -p $1 && readlink -f $1); B=$(dirname $(readlink -f $0)); DOCS=$2
export DBUS_SYSTEM_BUS_ADDRESS=unix:path=/nonexistent/system_bus XDG_DESKTOP_PORTAL_DIR=$D/portals XDG_CURRENT_DESKTOP=wegc
mkdir -p $D/portals $XDG_CONFIG_HOME/xdg-desktop-portal
# only test programs as targets (OpenURI, AppChooser): XDP sees the desktop entries of the test's XDG_DATA_HOME, none of the
# machine (no /usr/share/applications, no Flatpak exports in XDG_DATA_DIRS); the machine's MIME database (file types) and
# GSettings schemas (XDP needs them) stay
mkdir -p $D/share; ln -sfn /usr/share/mime $D/share/mime; ln -sfn /usr/share/glib-2.0 $D/share/glib-2.0; export XDG_DATA_DIRS=$D/share
printf '[portal]\nDBusName=org.freedesktop.impl.portal.desktop.wegc\nInterfaces=org.freedesktop.impl.portal.FileChooser;org.freedesktop.impl.portal.AppChooser;org.freedesktop.impl.portal.Email;org.freedesktop.impl.portal.ScreenCast;\nUseIn=wegc\n' > $D/portals/wegc.portal
printf '[preferred]\ndefault=wegc\n' > $XDG_CONFIG_HOME/xdg-desktop-portal/wegc-portals.conf
P=()
# WEGC_IMPL_OPENED=FILE: the test desktop's default program for links, mail and files (OpenURI starts it): it writes its
# arguments to FILE
if [ -n "$WEGC_IMPL_OPENED" ]; then
  mkdir -p $XDG_DATA_HOME/applications
  printf '#!/bin/sh\necho "OPENED $*" >> %s\n' "$WEGC_IMPL_OPENED" > $D/opener.sh
  printf '[Desktop Entry]\nType=Application\nName=Opener\nExec=sh %s %%u\nMimeType=x-scheme-handler/https;x-scheme-handler/mailto;image/png;text/plain;\n' $D/opener.sh > $XDG_DATA_HOME/applications/wegc-opener.desktop
  printf '[Default Applications]\nx-scheme-handler/https=wegc-opener.desktop\nx-scheme-handler/mailto=wegc-opener.desktop\nimage/png=wegc-opener.desktop\ntext/plain=wegc-opener.desktop\n' > $XDG_CONFIG_HOME/mimeapps.list
fi
python3 -I $B/portalimpl.py > $D/impl.log 2>&1 & P+=($!)
if [ "$DOCS" = documents ]; then
  . $B/docguard.sh; doc_guard || { kill ${P[@]}; exit 2; }
  /usr/libexec/xdg-permission-store > $D/permission-store.log 2>&1 & P+=($!)
  /usr/libexec/xdg-document-portal > $D/document-portal.log 2>&1 & P+=($!)
  for i in $(seq 50); do findmnt -rn $XDG_RUNTIME_DIR/doc > /dev/null && break; sleep 0.1; done
fi
{ echo "XDG_DATA_DIRS=$XDG_DATA_DIRS"; ls -d $XDG_DATA_HOME/applications/*.desktop $D/share/applications/*.desktop 2> /dev/null; } > $D/targets.txt   # what XDP can start
/usr/libexec/xdg-desktop-portal --verbose > $D/portal.log 2>&1 & P+=($!)
end() {
  kill ${P[@]} 2> /dev/null; wait
  [ "$DOCS" = documents ] && findmnt -rn $XDG_RUNTIME_DIR/doc > /dev/null && fusermount3 -u $XDG_RUNTIME_DIR/doc
  exit 0
}
trap end TERM INT
wait
