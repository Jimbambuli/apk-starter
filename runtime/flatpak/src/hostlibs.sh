# hostlibs.sh SRC DEST : the desktop bridge's D-Bus library (ahl.DesktopBridge, libahl_dbusbridge: GIO), built against the
#   Flatpak runtime (SDK) from SRC = the broker component's flatpak-src (same source and flags as components/broker.sh), into
#   DEST (replacing the build machine's)
set -e
S=$1 D=$2
cc -O2 -shared -fPIC -Wall $(pkg-config --cflags gio-unix-2.0) -o $D/libahl_dbusbridge.so $S/jni/dbus_bridge.c $(pkg-config --libs gio-unix-2.0)
