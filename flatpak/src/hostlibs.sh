# hostlibs.sh AHL : our glibc code that links libraries of the desktop's side, built against the Flatpak runtime (SDK) instead
#   of the build machine's, whose libraries have other sonames (same sources as there), replacing the build machine's in AHL
#   (/app/ahl):
#   - the desktop bridge's D-Bus library (ahl.DesktopBridge, libahl_dbusbridge: GIO) from broker/flatpak-src
#     (components/broker.sh)
#   - the Codec2 HAL's VA-API helper (ahl_vaapi: FFmpeg, libva) from own/flatpak-src (components/native.sh, native/meson.build):
#     the Platform's FFmpeg, whose decoders and encoders of every codec come with the Platform's extension
#     org.freedesktop.Platform.codecs-extra (installed with the runtime, on its library path)
set -e
A=$1
cc -O2 -shared -fPIC -Wall $(pkg-config --cflags gio-unix-2.0) -o $A/broker/libahl_dbusbridge.so $A/broker/flatpak-src/jni/dbus_bridge.c $(pkg-config --libs gio-unix-2.0)
cc -O2 -Wall -pthread $(pkg-config --cflags libavcodec libavutil libva) -I$A/own/flatpak-src -o $A/own/bin/ahl_vaapi $A/own/flatpak-src/vaapi.c $(pkg-config --libs libavcodec libavutil libva)
