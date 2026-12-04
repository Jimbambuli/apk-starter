#!/bin/bash
# dndportal.sh DIR COMMAND...: (gui.sh WEGC_GUI_HELPER) COMMAND (testdnd --ft) beside the test session's permission store and
# document portal, as portalimpl.sh documents starts them (FUSE at $XDG_RUNTIME_DIR/doc of the test, unmounted at the end);
# never the machine's system bus. Ends them on TERM. Logs in DIR.
D=$(mkdir -p $1 && readlink -f $1); shift
export DBUS_SYSTEM_BUS_ADDRESS=unix:path=/nonexistent/system_bus
. $(dirname $(readlink -f $0))/docguard.sh; doc_guard || exit 2
/usr/libexec/xdg-permission-store > $D/permission-store.log 2>&1 & P=($!)
/usr/libexec/xdg-document-portal > $D/document-portal.log 2>&1 & P+=($!)
for i in $(seq 50); do findmnt -rn $XDG_RUNTIME_DIR/doc > /dev/null && break; sleep 0.1; done
"$@" & P+=($!)
end() {
  kill ${P[@]} 2> /dev/null; wait
  findmnt -rn $XDG_RUNTIME_DIR/doc > /dev/null && fusermount3 -u $XDG_RUNTIME_DIR/doc
  exit 0
}
trap end TERM INT
wait
