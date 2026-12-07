# hostlibs.sh SRC DEST : the broker's libraries that link GIO, FFmpeg, PulseAudio or PipeWire, built against the Flatpak
#   runtime (SDK) from SRC = the broker component's flatpak-src (same sources and flags as components/broker.sh), into DEST
#   (replacing the build machine's: its FFmpeg sonames are not in the runtime)
set -e
S=$1 D=$2; I=$S/inc; J="-I$I/jni"
AV="libavformat libavcodec libswresample libswscale libavutil"
NW="-D_Nonnull= -D_Nullable= -D__INTRODUCED_IN(x)= -D__INTRODUCED_IN_LLNDK(x)= -D__REMOVED_IN(x)= -I$I/nativewindow -I$I/nativebase -I$I/libcutils -I$I/libsystem -I$I/arect"
cc -O2 -shared -fPIC -Wall $J -I$S/jni $(pkg-config --cflags libpulse) -L$D -o $D/libahl_audio.so $S/jni/audio_jni.c $S/jni/sonic.c -lahl_audiosys $(pkg-config --libs libpulse) -lpthread
cc -O2 -shared -fPIC -Wall $J -I$S/jni $(pkg-config --cflags libpulse $AV) -L$D -o $D/libahl_player.so $S/jni/player_jni.c $S/jni/sonic.c -lahl_audiosys $(pkg-config --libs libpulse $AV) -lpthread -ldl -lm
cc -O2 -shared -fPIC -Wall $J $(pkg-config --cflags libpulse $AV) -o $D/libsoundpool.so $S/jni/soundpool.c $(pkg-config --libs libpulse $AV) -lpthread
cc -O2 -shared -fPIC -Wall $J $NW $(pkg-config --cflags $AV libva libdrm egl glesv2) -Wl,-soname,libahl_media.so -o $D/libahl_media.so \
  $S/jni/media_codec.c $S/jni/vaenc.c $S/jni/media_render.c $(pkg-config --libs $AV libva egl glesv2) -lpthread -ldl -lm
cc -O2 -Wall -rdynamic $(pkg-config --cflags libavcodec libavutil libva) -o $D/ahl-vaenc $S/jni/vaenc_main.c $(pkg-config --libs libavcodec libavutil libva) -ldl
CI="$NW -D__ANDROID_API__=10000 -I$I/cinc -I$I/camera -I$I/camera_private"
cc -O2 -fPIC -w $CI -c -o camera_metadata.o $S/jni/camera_metadata.c
cc -O2 -shared -fPIC -Wall -Wno-unused-parameter $J $CI $(pkg-config --cflags libpipewire-0.3) -D_GNU_SOURCE -o $D/libahl_camsvc.so \
  $S/jni/camera_svc.c camera_metadata.o $(pkg-config --libs libpipewire-0.3) -lpthread
cc -O2 -shared -fPIC -Wall -Wno-unused-parameter $J $CI $(pkg-config --cflags libpipewire-0.3 $AV) -D_GNU_SOURCE -o $D/libahl_camera.so \
  $S/jni/camera_jni.c $S/jni/screencast.c $(pkg-config --libs libpipewire-0.3 $AV) -lpthread
cc -O2 -shared -fPIC -Wall $J $(pkg-config --cflags gio-unix-2.0) -o $D/libahl_dbus.so $S/jni/dbus_jni.c $(pkg-config --libs gio-unix-2.0)
cc -O2 -shared -fPIC -Wall $(pkg-config --cflags gio-unix-2.0) -o $D/libahl_dbusbridge.so $S/jni/dbus_bridge.c $(pkg-config --libs gio-unix-2.0)   # the desktop bridge's D-Bus part (ahl.DesktopBridge)
