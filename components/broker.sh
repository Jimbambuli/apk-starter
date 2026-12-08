# Our own broker (Vermittler): Android system services over RPC binder with the unchanged AIDL stubs of framework.jar,
# plus its sandbox launcher (box.sh) and the command line apk-starter; also the test apps and smoke tests of tests/
# (hello.apk ..., gui.sh ...), which go into the same directory of the tree.
# broker/stubs only shadow AIDL interfaces for javac and are not put into the dex.
DEPS="aosp"
AAPT2=$X/prebuilts/sdk/tools/linux/bin/aapt2
# hidden connectivity API (ConnectivityService side): the module's classes as built in the tree (javac only)
CONN=$X/out/soong/.intermediates/packages/modules/Connectivity/framework/framework-connectivity.impl/android_common_apex31/combined/framework-connectivity.jar
CONNT=$X/out/soong/.intermediates/packages/modules/Connectivity/framework-t/framework-connectivity-t.impl/android_common_apex31/jarjar/framework-connectivity-t.jar   # TrafficStats's service (its internal classes as jarjar renamed them)
# hidden location and Wi-Fi API (LocationManagerService's and WifiServiceImpl's side), likewise
LOCJ=$X/out/soong/.intermediates/frameworks/base/location/framework-location.impl/android_common/combined/framework-location.jar
WIFIJ=$X/out/soong/.intermediates/packages/modules/Wifi/framework/framework-wifi.impl/android_common_apex31/jarjar/framework-wifi.jar
# hidden Bluetooth API (BluetoothManagerService's side), likewise
BTJ=$X/out/soong/.intermediates/packages/modules/Bluetooth/framework/framework-bluetooth.impl/android_common_apex36/combined/framework-bluetooth.jar
# hidden NFC API (NfcService's side), likewise
NFCJ=$X/out/soong/.intermediates/packages/modules/Nfc/framework/framework-nfc.impl/android_common_apex36/combined/framework-nfc.jar
# the phone process's classes of the bootclasspath (PDUs, countries), likewise
TELJ=$X/out/soong/.intermediates/frameworks/opt/telephony/telephony-common/android_common/javac/telephony-common.jar
# PulseAudio client headers (not installed on the build machine): those of the Flatpak SDK (architecture independent)
PULSE_INC=${AHL_PULSE_INC:-$C/flatpak-sdk/runtime/org.freedesktop.Sdk/aarch64/26.08/active/files/include}
# OpenSL ES: the ATL fork's libopensles-standalone (AOSP wilhelm, SDL audio), source tarball of commit 4f97c5c (fix-r1)
SLES_SRC=${AHL_SLES_SRC:-$C/src/libopensles-4f97c5c}
# camera: PipeWire client headers of the Flatpak SDK (not installed on the build machine; linked against the host's
# libpipewire-0.3.so.0); AOSP's libcamera_metadata (system/media/camera) and window headers from the tree
PW_INC=${AHL_PW_INC:-$C/flatpak-sdk/runtime/org.freedesktop.Sdk/aarch64/26.08/active/files/include}
CAMMD=$X/system/media/camera
EPA=$X/prebuilts/cmdline-tools/tools/lib/external/com/google/errorprone/error_prone_annotations/2.18.0/error_prone_annotations-2.18.0.jar   # libmonet's annotations (javac only)
APKSIGNER=$X/prebuilts/sdk/tools/linux/lib/apksigner.jar TESTKEY=$X/build/make/target/product/security/testkey PLATKEY=$X/build/make/target/product/security/platform
keytext() { hashfiles broker tests aosp/vendor/ahl/media/include/ahl_codec.h tools/ndk-symbols.py data/graphics_classes.txt data/system-services.txt native/stats_stub.c native/mediaparser_jni.c native/empty.c; (cd $X/system/ca-certificates && find files -type f | LC_ALL=C sort | xargs sha256sum); $JDK/bin/javac -version 2>&1; $AAPT2 version 2>&1; cc --version | head -1
  (cd $PULSE_INC && cat pulse/*.h | sha256sum); pkg-config --modversion libavformat libavcodec libswresample libswscale libva libdrm egl glesv2 gio-unix-2.0; sha256sum $C/src/libopensles-4f97c5c.tar.gz; pkg-config --modversion sdl2 sndfile;
  (cd $PW_INC && cat pipewire-0.3/pipewire/version.h | sha256sum); sha256sum $X/external/sonic/sonic.[ch] $CAMMD/src/camera_metadata.c $CAMMD/src/camera_metadata_tag_info.c $CAMMD/include/system/*.h; (cd $X && find external/libmonet frameworks/libs/systemui/monet/src -name '*.java' | LC_ALL=C sort | xargs sha256sum); sha256sum $EPA $CONN $CONNT $LOCJ $WIFIJ $BTJ $NFCJ $TELJ $APKSIGNER $TESTKEY.pk8 $TESTKEY.x509.pem $PLATKEY.pk8 $PLATKEY.x509.pem; }
build() {
  local S=$D_aosp/sdk W=$OUT/.w; mkdir -p $W/cls $W/hcls $W/hdex $W/mcls
  # Dynamic Color (ahl.DesktopAccent): AOSP's monet as SystemUI links it (frameworks/libs/systemui/monet with external/libmonet)
  local MONET="$(find $X/external/libmonet $X/frameworks/libs/systemui/monet/src -name '*.java' | LC_ALL=C sort)"
  $JDK/bin/javac --release 17 -nowarn -cp $S/framework-classes.jar:$EPA:$S/android.jar -d $W/mcls $MONET   # its switch expressions: 17
  $JDK/bin/javac --release 11 -nowarn -cp $S/framework-classes.jar:$S/services-classes.jar:$CONN:$CONNT:$LOCJ:$WIFIJ:$BTJ:$NFCJ:$TELJ:$W/mcls:$S/android.jar -d $W/cls \
    $(find $R/broker/stubs -name '*.java') $(find $R/broker/src -name '*.java')
  # stubs of services.jar's classes (com/android/server) stay out of the dex as well: services.jar has them
  local STUBS="$(cd $R/broker/stubs && find com -name '*.java' | sed 's#\.java$##')"
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --release --min-api 26 --lib $S/android.jar --output $W \
    $(find $W/cls/ahl $W/cls/com/android/server $W/mcls -name '*.class' | grep -vE "^$W/cls/($(echo $STUBS | tr ' ' '|'))(\\$.*)?\.class$")
  mv $W/classes.dex $OUT/broker.dex
  cc -O2 -shared -fPIC -Wall -I$JDK/include -I$JDK/include/linux -o $OUT/libahl_app.so $R/broker/jni/app_jni.c $R/broker/jni/camera1_jni.c $R/broker/jni/zygote.c
  # StrictJarFile natives (v1-signed APKs): AOSP's android_util_jar_StrictJarFile.cpp, unchanged, with a stand-in for
  # core_jni_helpers.h, built as the tree builds host code (its clang, libc++) against the tree's libziparchive
  local CL=$X/prebuilts/clang/host/linux-x86/clang-r563880c SJ=$W/strictjar   # ClangDefaultVersion (build/soong/cc/config/global.go)
  mkdir -p $SJ; cp $R/broker/jni/strictjar/* $X/frameworks/base/core/jni/android_util_jar_StrictJarFile.cpp $SJ/
  $CL/bin/clang++ -std=c++20 -O2 -shared -fPIC -Wall -Wno-unknown-attributes -nostdinc++ -isystem $CL/include/c++/v1 \
    -isystem $CL/include/x86_64-unknown-linux-gnu/c++/v1 -I$SJ -I$X/libnativehelper/include_jni -I$X/libnativehelper/include \
    -I$X/libnativehelper/include_platform -I$X/libnativehelper/include_platform_header_only -I$X/libnativehelper/header_only_include \
    -I$X/system/libziparchive/include -I$X/system/libbase/include -I$X/system/logging/liblog/include -o $OUT/libahl_strictjar.so \
    $SJ/android_util_jar_StrictJarFile.cpp $SJ/onload.cpp -nostdlib++ -L$D_aosp/art/lib64 -l:libc++.so -l:libziparchive.so -l:libnativehelper.so -l:liblog.so
  cc -O2 -shared -fPIC -Wall -I$JDK/include -I$JDK/include/linux $(pkg-config --cflags gio-unix-2.0) -o $OUT/libahl_dbus.so $R/broker/jni/dbus_jni.c $(pkg-config --libs gio-unix-2.0)
  # the desktop bridge's D-Bus part for the device-ART broker (ahl.DesktopBridge, aosp/vendor/ahl/desktop: ahl_desktop_bridge loads it)
  cc -O2 -shared -fPIC -Wall $(pkg-config --cflags gio-unix-2.0) -o $OUT/libahl_dbusbridge.so $R/broker/jni/dbus_bridge.c $(pkg-config --libs gio-unix-2.0)
  # the desktop's MIDI ports in MidiService (ahl.AlsaMidi): the ALSA sequencer (libasound.so.2, as in the Flatpak runtime); a test port
  cc -O2 -shared -fPIC -Wall -I$JDK/include -I$JDK/include/linux -o $OUT/libahl_alsamidi.so $R/broker/jni/alsamidi.c -lasound
  mkdir -p $OUT/test; cc -O2 -Wall -o $OUT/test/seqecho $R/tests/native/seqecho.c -lasound
  # ... and its test build (AHL_TESTHOOKS: kernels without or with an older Landlock), not used by box.sh
  mkdir -p $OUT/test; cc -DAHL_TESTHOOKS -O2 -shared -fPIC -Wall -I$JDK/include -I$JDK/include/linux -o $OUT/test/libahl_app.so $R/broker/jni/app_jni.c $R/broker/jni/camera1_jni.c $R/broker/jni/zygote.c
  cc -O2 -Wall -o $OUT/spawn $R/broker/jni/spawn.c   # starts the app's sandbox (box.sh)
  cc -O2 -Wall -o $OUT/dexrun $R/broker/jni/dexrun.c   # runs dex2oat in its sandbox (box.sh)
  cc -O2 -Wall -o $OUT/boxfilter $R/broker/jni/boxfilter.c   # the seccomp filter of the sandboxes (box.sh)
  # getuid() of isolated processes, of all in a Flatpak; setpriority() of apps (thread priority over the broker)
  cc -O2 -Wall -shared -fPIC -o $OUT/libahluid.so $R/broker/jni/ahluid.c $R/broker/jni/ahlprio.c $R/broker/jni/ahlpath.c -ldl
  cc -O2 -Wall -shared -fPIC -o $OUT/libahlprio.so $R/broker/jni/ahlprio.c $R/broker/jni/prio.c $R/broker/jni/ahlpath.c -lpthread -ldl   # ... of the broker (rtkit/portal); mount points of the shared storage (ahlpath.c)
  cc -O2 -Wall -shared -fPIC -I$JDK/include -I$JDK/include/linux -o $OUT/libdrmframework_jni.so $R/broker/jni/drm_jni.c   # DrmManagerClient: a device without DRM plug-ins
  cc -O2 -shared -fPIC -Wall -I$JDK/include -I$JDK/include/linux -o $OUT/libframework-connectivity-tiramisu-jni.so $R/broker/jni/connectivity_jni.c
  cc -O2 -shared -fPIC -Wall -I$JDK/include -I$JDK/include/linux -o $OUT/libandroid_servers.so $R/broker/jni/servers_jni.c   # natives of the services.jar services in the broker
  cc -O2 -shared -fPIC -Wall -I$JDK/include -I$JDK/include/linux -o $OUT/libvintf_jni.so $R/broker/jni/vintf_jni.c   # VintfRuntimeInfo: the running kernel
  # sound of app processes: AudioSystem and the entry points (audio_sys.c); on first use AudioTrack/AudioRecord (PulseAudio
  # protocol: PipeWire), MediaPlayer (with FFmpeg)
  mkdir -p $W/inc; ln -s $PULSE_INC/pulse $W/inc/pulse
  cc -O2 -shared -fPIC -Wall -I$JDK/include -I$JDK/include/linux -Wl,-soname,libahl_audiosys.so -o $OUT/libahl_audiosys.so $R/broker/jni/audio_sys.c
  cc -O2 -shared -fPIC -Wall -I$JDK/include -I$JDK/include/linux -I$W/inc -I$X/external/sonic -L$OUT -o $OUT/libahl_audio.so $R/broker/jni/audio_jni.c $X/external/sonic/sonic.c -lahl_audiosys -l:libpulse.so.0 -lpthread
  cc -O2 -shared -fPIC -Wall -I$JDK/include -I$JDK/include/linux -I$W/inc $(pkg-config --cflags libavformat libavcodec libswresample) -L$OUT \
    -I$X/external/sonic -o $OUT/libahl_player.so $R/broker/jni/player_jni.c $X/external/sonic/sonic.c -lahl_audiosys -l:libpulse.so.0 $(pkg-config --libs libavformat libavcodec libswresample libavutil) -lpthread -ldl -lm
  # SoundPool (SoundPool.<clinit> loads "soundpool"): its natives on the same sound streams, samples decoded by FFmpeg
  cc -O2 -shared -fPIC -Wall -I$JDK/include -I$JDK/include/linux -I$W/inc $(pkg-config --cflags libavformat libavcodec libswresample) \
    -o $OUT/libsoundpool.so $R/broker/jni/soundpool.c -l:libpulse.so.0 $(pkg-config --libs libavformat libavcodec libswresample libavutil) -lpthread
  # keyboard focus as the broker sees it: Wayland proxy per app process, reading the compositor's wl_keyboard events along
  cc -O2 -shared -fPIC -Wall -I$JDK/include -I$JDK/include/linux -o $OUT/libahl_wlfocus.so $R/broker/jni/wlfocus.c -lpthread
  # the app header in the desktop's style (W2b): icons of its icon theme (librsvg), its font's file (fontconfig), opened on use
  cc -O2 -shared -fPIC -Wall -I$JDK/include -I$JDK/include/linux -o $OUT/libahl_look.so $R/broker/jni/look.c -ldl
  # system features from the desktop's Vulkan devices and Wayland seats (HostHardware), opened at the broker's start
  cc -O2 -shared -fPIC -Wall -I$JDK/include -I$JDK/include/linux -I$X/external/vulkan-headers/include -o $OUT/libahl_hosthw.so $R/broker/jni/hosthw.c -ldl
  # the sound server's socket as apps get it (RECORD_AUDIO, no administration): PulseAudio protocol proxy in the broker
  cc -O2 -shared -fPIC -Wall -I$JDK/include -I$JDK/include/linux -o $OUT/libahl_pulse.so $R/broker/jni/pulseguard.c -lpthread
  # codec layer of app processes (FFmpeg, VA-API) under AOSP's media stack (libahl_stagefright); picture of MediaPlayer to
  # the window layer's Surfaces (EGL/GLES, dmabuf import); ANativeWindow from AOSP's nativewindow headers
  local NW="-D_Nonnull= -D_Nullable= -D__INTRODUCED_IN(x)= -D__INTRODUCED_IN_LLNDK(x)= -D__REMOVED_IN(x)="
  NW="$NW -I$X/frameworks/native/libs/nativewindow/include -I$X/frameworks/native/libs/nativebase/include -I$X/system/core/libcutils/include"
  NW="$NW -I$X/system/core/libsystem/include -I$X/frameworks/native/libs/arect/include"
  cc -O2 -shared -fPIC -Wall -I$JDK/include -I$JDK/include/linux $NW -I$R/aosp/vendor/ahl/media/include $(pkg-config --cflags libavformat libavcodec libswscale libva libdrm egl glesv2) \
    -Wl,-soname,libahl_media.so -o $OUT/libahl_media.so $R/broker/jni/media_codec.c $R/broker/jni/vaenc.c $R/broker/jni/media_render.c \
    $(pkg-config --libs libavformat libavcodec libswresample libswscale libavutil libva egl glesv2) -lpthread -ldl -lm
  # the process of a VA-API encoder, beside the library that starts it (libahl_media)
  cc -O2 -Wall -rdynamic $(pkg-config --cflags libavcodec libavutil libva) -o $OUT/ahl-vaenc $R/broker/jni/vaenc_main.c $(pkg-config --libs libavcodec libavutil libva) -ldl
  # AAudio (NDK libaaudio) on the same streams; aaudio_test: test tool of sys.sh
  local AI=$X/frameworks/av/media/libaaudio/include
  cc -O2 -shared -fPIC -Wall -Wno-unused-function -I$JDK/include -I$JDK/include/linux -I$W/inc -I$AI -I$X/external/sonic -o $OUT/libaaudio.so $R/broker/jni/aaudio.c \
    $X/external/sonic/sonic.c -l:libpulse.so.0 -ldl -lpthread -lm
  cc -O2 -Wall -I$AI -o $OUT/aaudio_test $R/tests/native/aaudio_test.c -ldl -lm
  # OpenSL ES (libOpenSLES.so for native code of apps; SDL takes the PulseAudio socket); sles_test: test tool of sys.sh
  local SB=$BUILD/opensles-$ARCH
  [ -d $SB ] || JAVA_HOME=$JDK PATH=$JDK/bin:$PATH meson setup $SB $SLES_SRC > $LOG.sles-setup
  nice -n 19 ninja -C $SB -j 10 > $LOG.sles
  cp -P $SB/libOpenSLES.so $SB/libOpenSLES.so.1 $SB/libOpenSLES.so.1.0.1 $OUT/
  cc -O2 -Wall -shared -fPIC -Wl,-soname,libahl_sles.so -o $OUT/libahl_sles.so $R/broker/jni/sles_iid.c -Wl,--no-as-needed $OUT/libOpenSLES.so.1
  cc -O2 -Wall -I$SLES_SRC/include -o $OUT/sles_test $R/tests/native/sles_test.c -Wl,-rpath,'$ORIGIN' $OUT/libOpenSLES.so.1 -lm
  # camera: CameraMetadataNative/SurfaceUtils natives, CameraService's PipeWire side (broker), the provider (apps); camera_metadata.c with a log shim (ALOGE to stderr)
  local NW=$X/frameworks/native/libs
  mkdir -p $W/cinc/log; printf '#include <stddef.h>\n#include <stdio.h>\n#define ALOGE(...) (fprintf(stderr, "camera_metadata: " __VA_ARGS__), fputc(10, stderr))\n#define android_errorWriteLog(t, s) ((void)0)\n' > $W/cinc/log/log.h
  local CI="-D_Nonnull= -D_Nullable= -D__INTRODUCED_IN(x)= -D__REMOVED_IN(x)= -D__ANDROID_API__=10000 -I$W/cinc -I$CAMMD/include -I$X/system/media/private/camera/include -I$NW/nativewindow/include -I$NW/nativebase/include -I$NW/arect/include -I$X/system/core/libcutils/include -I$X/system/core/libsystem/include"
  cc -O2 -fPIC -w $CI -c -o $W/camera_metadata.o $CAMMD/src/camera_metadata.c
  cc -O2 -shared -fPIC -Wall -Wno-unused-parameter -I$JDK/include -I$JDK/include/linux $CI -I$PW_INC/pipewire-0.3 -I$PW_INC/spa-0.2 -D_GNU_SOURCE \
    -o $OUT/libahl_camsvc.so $R/broker/jni/camera_svc.c $W/camera_metadata.o -l:libpipewire-0.3.so.0 -lpthread
  cc -O2 -shared -fPIC -Wall -Wno-unused-parameter -I$JDK/include -I$JDK/include/linux $CI -I$PW_INC/pipewire-0.3 -I$PW_INC/spa-0.2 -D_GNU_SOURCE \
    $(pkg-config --cflags libavcodec libswscale) -o $OUT/libahl_camera.so $R/broker/jni/camera_jni.c $R/broker/jni/screencast.c \
    -l:libpipewire-0.3.so.0 $(pkg-config --libs libavcodec libswscale libavutil) -lpthread
  # sources and headers of the FFmpeg/PulseAudio/PipeWire-linked libraries above, for a build against another system's
  # libraries (the Flatpak runtime: flatpak/src/hostlibs.sh); headers from the AOSP tree, read only
  local FS=$OUT/flatpak-src; mkdir -p $FS/jni $FS/inc/jni $FS/inc/cinc
  cp $R/broker/jni/{dbus_jni.c,dbus_bridge.c,audio_sys.c,audio_sys.h,audio_jni.c,player_jni.c,soundpool.c,media_codec.c,media_render.c,media.h,vaenc.h,vaenc.c,vaenc_main.c,hevc_params.h,seal.h,audio_stream.h,audio_params.h,audio_ports.h,camera.h,camera_svc.c,camera_jni.c,screencast.c} $X/external/sonic/sonic.{c,h} $CAMMD/src/camera_metadata.c $CAMMD/src/camera_metadata_tag_info.c $FS/jni/
  cp $R/aosp/vendor/ahl/media/include/ahl_codec.h $FS/jni/; cp -r $W/cinc/log $FS/inc/cinc/; cp $JDK/include/jni.h $JDK/include/linux/jni_md.h $FS/inc/jni/
  for d in nativewindow:$NW/nativewindow/include nativebase:$NW/nativebase/include arect:$NW/arect/include libcutils:$X/system/core/libcutils/include \
      libsystem:$X/system/core/libsystem/include camera:$CAMMD/include camera_private:$X/system/media/private/camera/include; do
    cp -rL ${d#*:} $FS/inc/${d%%:*}; done
  # android.util.StatsLog (conscrypt metrics on every TLS handshake) without a desktop: the native component's stand-in
  cc -O2 -shared -fPIC -Wall -I$JDK/include -I$JDK/include/linux -o $OUT/libstats_jni.so $R/native/stats_stub.c
  cc -O2 -shared -fPIC -Wall -I$JDK/include -I$JDK/include/linux -o $OUT/libmediaparser-jni.so $R/native/mediaparser_jni.c   # MediaParser.<clinit>
  # MediaPlayer/MediaCodec.<clinit> load media_jni; their natives come from libahl_audiosys, libahl_player and libahl_stagefright
  cc -O2 -shared -fPIC -o $OUT/libmedia_jni.so $R/native/empty.c
  ln -s libframework-connectivity-tiramisu-jni.so $OUT/libframework-connectivity-jni.so   # one source, both libraries
  # test app: public SDK only
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/hcls $(find $R/tests/apps/hello/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --output $W/hdex $(find $W/hcls -name '*.class')
  $AAPT2 link --manifest $R/tests/apps/hello/AndroidManifest.xml -I $S/android.jar -o $W/hello.apk
  $AAPT2 link --manifest $R/tests/apps/prov/AndroidManifest.xml -I $S/android.jar -o $W/prov.apk   # same dex
  (cd $W/hdex && $JDK/bin/jar -u -M -f $W/hello.apk classes.dex && $JDK/bin/jar -u -M -f $W/prov.apk classes.dex)
  # hello's JNI test library for x86_64 and arm64-v8a, against bionic (AOSP clang, stub libc.so as the NDK's)
  local CL=$(ls -d $X/prebuilts/clang/host/linux-x86/clang-r574158)/bin/clang BI=$X/bionic/libc a t k
  for a in x86_64:x86_64:x86 arm64-v8a:aarch64:arm64; do IFS=: read a t k <<< $a; mkdir -p $W/lib/$t $W/apk/lib/$a
    $CL --target=$t-linux-android29 -shared -nostdlib -fuse-ld=lld -Wl,-soname,libc.so -Wl,--version-script=$R/tests/apps/hello/jni/libc.map \
      -o $W/lib/$t/libc.so $R/tests/apps/hello/jni/libc_stub.c
    $CL --target=$t-linux-android29 -shared -nostdlib -fuse-ld=lld -Wl,-soname,libvulkan.so -o $W/lib/$t/libvulkan.so $R/tests/apps/hello/jni/vk_stub.c
    $CL --target=$t-linux-android29 -shared -nostdlib -fuse-ld=lld -Wl,-soname,libandroid.so -DSTUB_ANDROID -o $W/lib/$t/libandroid.so $R/tests/apps/hello/jni/vk_stub.c
    $CL --target=$t-linux-android29 -O2 -fPIC -shared -nostdlib -fuse-ld=lld -isystem $BI/include -isystem $BI/kernel/uapi \
      -isystem $BI/kernel/uapi/asm-$k -isystem $BI/kernel/android/uapi -isystem $X/libnativehelper/include_jni \
      -isystem $X/external/vulkan-headers/include -isystem $X/frameworks/native/include -isystem $X/frameworks/native/libs/nativewindow/include -isystem $X/frameworks/native/libs/arect/include \
      -o $W/apk/lib/$a/libhellojni.so $R/tests/apps/hello/jni/hello_jni.c $R/tests/apps/hello/jni/hello_vk.c -L$W/lib/$t -lc -lvulkan -landroid
  done
  (cd $W/apk && $JDK/bin/jar -u -M -f $W/hello.apk lib)
  # system test app (network, audio, background work): public SDK only, assets for MediaPlayer
  mkdir -p $W/scls $W/sdex
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/scls $(find $R/tests/apps/systest/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --output $W/sdex $(find $W/scls -name '*.class')
  $AAPT2 link --manifest $R/tests/apps/systest/AndroidManifest.xml -I $S/android.jar -A $R/tests/apps/systest/assets -0 ogg -0 mp3 -o $W/systest.apk
  (cd $W/sdex && $JDK/bin/jar -u -M -f $W/systest.apk classes.dex)
  # system broadcasts test app (io.github.jimbambuli.ahl.evtest, tests/smoke/events.sh): public SDK only
  mkdir -p $W/ecls $W/edex
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/ecls $(find $R/tests/apps/evtest/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --output $W/edex $(find $W/ecls -name '*.class')
  $AAPT2 link --manifest $R/tests/apps/evtest/AndroidManifest.xml -I $S/android.jar -o $W/evtest.apk
  (cd $W/edex && $JDK/bin/jar -u -M -f $W/evtest.apk classes.dex)
  # media test app (MediaCodec/MediaExtractor/MediaMuxer/MediaPlayer with a SurfaceView): public SDK only
  mkdir -p $W/mcls $W/mdex
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/mcls $(find $R/tests/apps/mediatest/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --output $W/mdex $(find $W/mcls -name '*.class')
  $AAPT2 link --manifest $R/tests/apps/mediatest/AndroidManifest.xml -I $S/android.jar -o $W/mediatest.apk
  (cd $W/mdex && $JDK/bin/jar -u -M -f $W/mediatest.apk classes.dex)
  # camera test app (io.github.jimbambuli.ahl.camtest): public SDK only
  mkdir -p $W/ccls $W/cdex
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/ccls $(find $R/tests/apps/camtest/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --output $W/cdex $(find $W/ccls -name '*.class')
  $AAPT2 link --manifest $R/tests/apps/camtest/AndroidManifest.xml -I $S/android.jar -o $W/camtest.apk
  (cd $W/cdex && $JDK/bin/jar -u -M -f $W/camtest.apk classes.dex)
  # screen capture test app (io.github.jimbambuli.ahl.casttest): public SDK only
  mkdir -p $W/castcls $W/castdex
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/castcls $(find $R/tests/apps/casttest/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 29 --lib $S/android.jar --output $W/castdex $(find $W/castcls -name '*.class')
  $AAPT2 link --manifest $R/tests/apps/casttest/AndroidManifest.xml -I $S/android.jar -o $W/casttest.apk
  (cd $W/castdex && $JDK/bin/jar -u -M -f $W/casttest.apk classes.dex)
  # TextureView/SurfaceTexture test app (io.github.jimbambuli.ahl.textest): public SDK only
  mkdir -p $W/tcls $W/tdex
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/tcls $(find $R/tests/apps/textest/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --output $W/tdex $(find $W/tcls -name '*.class')
  $AAPT2 link --manifest $R/tests/apps/textest/AndroidManifest.xml -I $S/android.jar -o $W/textest.apk
  (cd $W/tdex && $JDK/bin/jar -u -M -f $W/textest.apk classes.dex)
  # input test app (io.github.jimbambuli.ahl.gamepad): public SDK only
  mkdir -p $W/gcls $W/gdex
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/gcls $(find $R/tests/apps/gamepad/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --output $W/gdex $(find $W/gcls -name '*.class')
  $AAPT2 link --manifest $R/tests/apps/gamepad/AndroidManifest.xml -I $S/android.jar -o $W/gamepad.apk
  (cd $W/gdex && $JDK/bin/jar -u -M -f $W/gamepad.apk classes.dex)
  # chooser test app (io.github.jimbambuli.ahl.share): public SDK only
  mkdir -p $W/ocls $W/odex
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/ocls $(find $R/tests/apps/sharetest/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --output $W/odex $(find $W/ocls -name '*.class')
  $AAPT2 link --manifest $R/tests/apps/sharetest/AndroidManifest.xml -I $S/android.jar -o $W/sharetest.apk
  (cd $W/odex && $JDK/bin/jar -u -M -f $W/sharetest.apk classes.dex)
  # permission, configuration and toast test app (io.github.jimbambuli.ahl.permtest): public SDK only
  mkdir -p $W/pcls $W/pdex
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/pcls $(find $R/tests/apps/permtest/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --output $W/pdex $(find $W/pcls -name '*.class')
  $AAPT2 link --manifest $R/tests/apps/permtest/AndroidManifest.xml -I $S/android.jar -o $W/permtest.apk
  (cd $W/pdex && $JDK/bin/jar -u -M -f $W/permtest.apk classes.dex)
  # microG test app (io.github.jimbambuli.ahl.gmstest: Play Services signature, accounts, push, licensing, location): public SDK only
  mkdir -p $W/mscls $W/msdex
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/mscls $(find $R/tests/apps/gmstest/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --output $W/msdex $(find $W/mscls -name '*.class')
  $AAPT2 link --manifest $R/tests/apps/gmstest/AndroidManifest.xml -I $S/android.jar -o $W/gmstest.apk
  (cd $W/msdex && $JDK/bin/jar -u -M -f $W/gmstest.apk classes.dex)
  # hardware test app (io.github.jimbambuli.ahl.hwtest: sensors, location, Wi-Fi ...): public SDK, NDK sensors for x86_64 and arm64
  mkdir -p $W/kcls $W/kdex
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/kcls $(find $R/tests/apps/hwtest/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --output $W/kdex $(find $W/kcls -name '*.class')
  $AAPT2 link --manifest $R/tests/apps/hwtest/AndroidManifest.xml -I $S/android.jar -o $W/hwtest.apk
  (cd $W/kdex && $JDK/bin/jar -u -M -f $W/hwtest.apk classes.dex)
  for a in x86_64:x86_64:x86 arm64-v8a:aarch64:arm64; do IFS=: read a t k <<< $a; mkdir -p $W/kapk/lib/$a
    $CL --target=$t-linux-android29 -O2 -fPIC -shared -nostdlib -nostdlibinc -fuse-ld=lld -isystem $BI/include -isystem $BI/kernel/uapi \
      -isystem $BI/kernel/uapi/asm-$k -isystem $BI/kernel/android/uapi -isystem $X/libnativehelper/include_jni \
      -isystem $X/frameworks/native/include -isystem $X/frameworks/native/libs/nativewindow/include -isystem $X/frameworks/native/libs/arect/include \
      -o $W/kapk/lib/$a/libhwtest.so $R/tests/apps/hwtest/jni/hwtest.c -L$W/lib/$t -lc -landroid
  done
  (cd $W/kapk && $JDK/bin/jar -u -M -f $W/hwtest.apk lib)
  # NDK and JNI inventory (io.github.jimbambuli.ahl.ndktest, tests/smoke/ndk.sh): a table library for each NDK library, x86_64 and arm64
  mkdir -p $W/ncls $W/ndex
  $JDK/bin/javac --release 11 -nowarn -cp $S/framework-classes.jar:$S/android.jar -d $W/ncls $(find $R/tests/apps/ndktest/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 29 --lib $S/android.jar --output $W/ndex $(find $W/ncls -name '*.class')
  $AAPT2 link --manifest $R/tests/apps/ndktest/AndroidManifest.xml -I $S/android.jar -o $W/ndktest.apk
  (cd $W/ndex && $JDK/bin/jar -u -M -f $W/ndktest.apk classes.dex)
  for a in x86_64:x86_64:x86 arm64-v8a:aarch64:arm64; do IFS=: read a t k <<< $a; mkdir -p $W/napk/lib/$a $W/nt/$a
    python3 -I $R/tools/ndk-symbols.py $X $W/nt/$a ${a%-v8a}
    for f in $W/nt/$a/*.c; do l=$(basename $f .c); [ $l = libc ] || [ -f $W/lib/$t/$l.so ] || $CL --target=$t-linux-android29 -shared -nostdlib -fuse-ld=lld -Wl,-soname,$l.so -x c /dev/null -o $W/lib/$t/$l.so
      $CL --target=$t-linux-android29 -O1 -w -fPIC -shared -nostdlib -fuse-ld=lld -Wl,--no-as-needed -o $W/napk/lib/$a/libt_${l#lib}.so $f -L$W/lib/$t -lc -l${l#lib}; done
    $CL --target=$t-linux-android29 -O2 -fPIC -shared -nostdlib -nostdlibinc -fuse-ld=lld -isystem $BI/include -isystem $BI/kernel/uapi -isystem $BI/kernel/uapi/asm-$k \
      -isystem $BI/kernel/android/uapi -isystem $X/libnativehelper/include_jni -o $W/napk/lib/$a/libndktest.so $R/tests/apps/ndktest/jni/ndktest.c $R/tests/apps/ndktest/jni/works.c -L$W/lib/$t -lc -ldl
  done
  (cd $W/napk && $JDK/bin/jar -u -M -f $W/ndktest.apk lib)
  # native app (io.github.jimbambuli.ahl.nattest, tests/smoke/native.sh): NativeActivity through the NDK's glue, x86_64 and arm64
  $AAPT2 link --manifest $R/tests/apps/nattest/AndroidManifest.xml -I $S/android.jar -A $R/tests/apps/nattest/assets -o $W/nattest.apk
  local GL=$X/prebuilts/ndk/current/sources/android/native_app_glue
  for a in x86_64:x86_64:x86 arm64-v8a:aarch64:arm64; do IFS=: read a t k <<< $a; mkdir -p $W/natapk/lib/$a
    $CL --target=$t-linux-android33 -O2 -w -fPIC -shared -nostdlib -nostdlibinc -fuse-ld=lld -Wl,--no-as-needed -Wl,-u,ANativeActivity_onCreate -isystem $BI/include -isystem $BI/kernel/uapi \
      -isystem $BI/kernel/uapi/asm-$k -isystem $BI/kernel/android/uapi -isystem $X/libnativehelper/include_jni -isystem $X/frameworks/native/include -isystem $X/frameworks/native/opengl/include \
      -isystem $X/frameworks/native/libs/nativewindow/include -isystem $X/frameworks/native/libs/arect/include -isystem $X/system/logging/liblog/include -I$GL \
      -o $W/natapk/lib/$a/libnattest.so $R/tests/apps/nattest/jni/nattest.c $GL/android_native_app_glue.c -L$W/lib/$t -lc -landroid -lEGL -lGLESv2 -llog
  done
  (cd $W/natapk && $JDK/bin/jar -u -M -f $W/nattest.apk lib)
  # isolated processes (io.github.jimbambuli.ahl.isotest, tests/smoke/iso.sh): JNI library with direct system calls
  mkdir -p $W/icls $W/idex $W/iapk/lib/x86_64
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/icls $(find $R/tests/apps/isotest/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 29 --lib $S/android.jar --output $W/idex $(find $W/icls -name '*.class')
  $AAPT2 link --manifest $R/tests/apps/isotest/AndroidManifest.xml -I $S/android.jar -o $W/isotest.apk
  (cd $W/idex && $JDK/bin/jar -u -M -f $W/isotest.apk classes.dex)
  $CL --target=x86_64-linux-android29 -O2 -fPIC -shared -nostdlib -fuse-ld=lld -isystem $BI/include -isystem $BI/kernel/uapi -isystem $BI/kernel/uapi/asm-x86 \
    -isystem $BI/kernel/android/uapi -isystem $X/libnativehelper/include_jni -o $W/iapk/lib/x86_64/libiso.so $R/tests/apps/isotest/jni/iso.c
  (cd $W/iapk && $JDK/bin/jar -u -M -f $W/isotest.apk lib)
  # isolation between apps (io.github.jimbambuli.ahl.isoapp, isoapp2: dex and library of isotest; tests/smoke/isoapp.sh)
  for a in isoapp isoapp2; do $AAPT2 link --manifest $R/tests/apps/isotest/$a/AndroidManifest.xml -I $S/android.jar -o $W/$a.apk
    (cd $W/idex && $JDK/bin/jar -u -M -f $W/$a.apk classes.dex); (cd $W/iapk && $JDK/bin/jar -u -M -f $W/$a.apk lib); done
  # a process with the broker's pid in the app's pid namespace (io.github.jimbambuli.ahl.pidtest, tests/smoke/pid.sh): JNI library with vfork/execve
  mkdir -p $W/pcls $W/pdex $W/papk/lib/x86_64
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/pcls $(find $R/tests/apps/pidtest/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 29 --lib $S/android.jar --output $W/pdex $(find $W/pcls -name '*.class')
  $AAPT2 link --manifest $R/tests/apps/pidtest/AndroidManifest.xml -I $S/android.jar -o $W/pidtest.apk
  (cd $W/pdex && $JDK/bin/jar -u -M -f $W/pidtest.apk classes.dex)
  $CL --target=x86_64-linux-android29 -O2 -fPIC -shared -nostdlib -nostdlibinc -fuse-ld=lld -isystem $BI/include -isystem $BI/kernel/uapi -isystem $BI/kernel/uapi/asm-x86 \
    -isystem $BI/kernel/android/uapi -isystem $X/libnativehelper/include_jni -o $W/papk/lib/x86_64/libpidtest.so $R/tests/apps/pidtest/jni/pid.c -L$W/lib/x86_64 -lc
  (cd $W/papk && $JDK/bin/jar -u -M -f $W/pidtest.apk lib)
  # identity of an app's processes (io.github.jimbambuli.ahl.idtest, tests/smoke/id.sh): JNI library with the uid as libc and the kernel answer it
  mkdir -p $W/idcls $W/iddex $W/idapk/lib/x86_64
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/idcls $(find $R/tests/apps/idtest/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 29 --lib $S/android.jar --output $W/iddex $(find $W/idcls -name '*.class')
  $AAPT2 link --manifest $R/tests/apps/idtest/AndroidManifest.xml -I $S/android.jar -o $W/idtest.apk
  (cd $W/iddex && $JDK/bin/jar -u -M -f $W/idtest.apk classes.dex)
  $CL --target=x86_64-linux-android29 -O2 -fPIC -shared -nostdlib -nostdlibinc -fuse-ld=lld -isystem $BI/include -isystem $BI/kernel/uapi -isystem $BI/kernel/uapi/asm-x86 \
    -isystem $BI/kernel/android/uapi -isystem $X/libnativehelper/include_jni -o $W/idapk/lib/x86_64/libidtest.so $R/tests/apps/idtest/jni/id.c -L$W/lib/x86_64 -lc
  (cd $W/idapk && $JDK/bin/jar -u -M -f $W/idtest.apk lib)
  # broker modules and life cycle (io.github.jimbambuli.ahl.mod, io.github.jimbambuli.ahl.mod2: the same dex; tests/smoke/modules.sh): public SDK only
  mkdir -p $W/vcls $W/vdex; $AAPT2 compile --dir $R/tests/apps/devtest/res -o $W/vres.zip
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/vcls $(find $R/tests/apps/modtest/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 23 --lib $S/android.jar --output $W/vdex $(find $W/vcls -name '*.class')
  $AAPT2 link --manifest $R/tests/apps/modtest/AndroidManifest.xml -I $S/android.jar -o $W/mod.apk
  sed -e 's/package="io.github.jimbambuli.ahl.mod"/package="io.github.jimbambuli.ahl.mod2"/' -e 's/Version="\(26\|36\)"/Version="23"/g' -e 's/android:name="\.\([A-Z]\)/android:name="io.github.jimbambuli.ahl.mod.\1/' \
    $R/tests/apps/modtest/AndroidManifest.xml > $W/mod2.xml
  $AAPT2 link --manifest $W/mod2.xml -I $S/android.jar -o $W/mod2.apk
  (cd $W/vdex && $JDK/bin/jar -u -M -f $W/mod.apk classes.dex && $JDK/bin/jar -u -M -f $W/mod2.apk classes.dex)
  # files (io.github.jimbambuli.ahl.files, io.github.jimbambuli.ahl.files2 with READ_MEDIA_IMAGES: the same dex; tests/smoke/files.sh): public SDK only
  mkdir -p $W/flcls $W/fldex
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/flcls $(find $R/tests/apps/filetest/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 29 --lib $S/android.jar --output $W/fldex $(find $W/flcls -name '*.class')
  $AAPT2 link --manifest $R/tests/apps/filetest/AndroidManifest.xml -I $S/android.jar -o $W/files.apk
  sed -e 's/package="io.github.jimbambuli.ahl.files"/package="io.github.jimbambuli.ahl.files2"/' -e 's/android:name="\.\([A-Z]\)/android:name="io.github.jimbambuli.ahl.files.\1/' \
    -e 's|<!-- files2 only: READ_MEDIA_IMAGES.*-->|<uses-permission android:name="android.permission.READ_MEDIA_IMAGES" />|' $R/tests/apps/filetest/AndroidManifest.xml > $W/files2.xml
  $AAPT2 link --manifest $W/files2.xml -I $S/android.jar -o $W/files2.apk
  (cd $W/fldex && $JDK/bin/jar -u -M -f $W/files.apk classes.dex && $JDK/bin/jar -u -M -f $W/files2.apk classes.dex)
  # contacts and calendar (io.github.jimbambuli.ahl.pim, io.github.jimbambuli.ahl.pim2 without its permissions granted: the same dex; tests/smoke/pim.sh): public SDK only
  mkdir -p $W/pimcls $W/pimdex
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/pimcls $(find $R/tests/apps/pimtest/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --output $W/pimdex $(find $W/pimcls -name '*.class')
  $AAPT2 link --manifest $R/tests/apps/pimtest/AndroidManifest.xml -I $S/android.jar -o $W/pim.apk
  sed -e 's/package="io.github.jimbambuli.ahl.pim"/package="io.github.jimbambuli.ahl.pim2"/' -e 's/android:name="\.\([A-Z]\)/android:name="io.github.jimbambuli.ahl.pim.\1/' \
    $R/tests/apps/pimtest/AndroidManifest.xml > $W/pim2.xml
  $AAPT2 link --manifest $W/pim2.xml -I $S/android.jar -o $W/pim2.apk
  (cd $W/pimdex && $JDK/bin/jar -u -M -f $W/pim.apk classes.dex && $JDK/bin/jar -u -M -f $W/pim2.apk classes.dex)
  # accessibility service test app (io.github.jimbambuli.ahl.a11y; tests/smoke/a11y.sh): public SDK only
  mkdir -p $W/a11cls $W/a11dex; $AAPT2 compile --dir $R/tests/apps/a11ytest/res -o $W/a11res.zip
  $AAPT2 link --manifest $R/tests/apps/a11ytest/AndroidManifest.xml -I $S/android.jar -o $W/a11y.apk $W/a11res.zip
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/a11cls $(find $R/tests/apps/a11ytest/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --output $W/a11dex $(find $W/a11cls -name '*.class')
  (cd $W/a11dex && $JDK/bin/jar -u -M -f $W/a11y.apk classes.dex)
  # autofill (io.github.jimbambuli.ahl.af: a login form and its own autofill service; tests/smoke/af.sh): public SDK only
  mkdir -p $W/afcls $W/afdex
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/afcls $(find $R/tests/apps/aftest/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --output $W/afdex $(find $W/afcls -name '*.class')
  $AAPT2 link --manifest $R/tests/apps/aftest/AndroidManifest.xml -I $S/android.jar -o $W/af.apk
  (cd $W/afdex && $JDK/bin/jar -u -M -f $W/af.apk classes.dex)
  # Surfaces and layers between processes (io.github.jimbambuli.ahl.surf, io.github.jimbambuli.ahl.surf2: the same dex; tests/smoke/surf.sh): public SDK only
  mkdir -p $W/sucls $W/sudex
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/sucls $(find $R/tests/apps/surftest/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 29 --lib $S/android.jar --output $W/sudex $(find $W/sucls -name '*.class')
  sed -e 's/package="io.github.jimbambuli.ahl.surf"/package="io.github.jimbambuli.ahl.surf2"/' $R/tests/apps/surftest/AndroidManifest.xml > $W/surf2.xml
  $AAPT2 link --manifest $R/tests/apps/surftest/AndroidManifest.xml -I $S/android.jar -o $W/surf.apk
  $AAPT2 link --manifest $W/surf2.xml -I $S/android.jar -o $W/surf2.apk
  (cd $W/sudex && $JDK/bin/jar -u -M -f $W/surf.apk classes.dex && $JDK/bin/jar -u -M -f $W/surf2.apk classes.dex)
  # windows on the desktop (io.github.jimbambuli.ahl.win; tests/smoke/win.sh): public SDK only
  mkdir -p $W/wicls $W/widex; $AAPT2 compile --dir $R/tests/apps/wintest/res -o $W/wires.zip
  $AAPT2 link --manifest $R/tests/apps/wintest/AndroidManifest.xml -I $S/android.jar --java $W/wigen -o $W/win.apk $W/wires.zip
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/wicls $(find $R/tests/apps/wintest/src $W/wigen -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 29 --lib $S/android.jar --output $W/widex $(find $W/wicls -name '*.class')
  (cd $W/widex && $JDK/bin/jar -u -M -f $W/win.apk classes.dex)
  # starts and what the starter may (io.github.jimbambuli.ahl.st, the starter's stand-in: the same dex; tests/smoke/startertest.sh): public SDK only.
  # st2: a newer version; st_arm: native code for armeabi-v7a only; st_key: another signer;
  # st_old: built for an old Android version (target SDK 22, below the minimum the PackageManager installs)
  mkdir -p $W/stcls $W/stdex $W/stapk/lib/armeabi-v7a
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/stcls $(find $R/tests/apps/starttest/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --output $W/stdex $(find $W/stcls -name '*.class')
  $AAPT2 link --manifest $R/tests/apps/starttest/AndroidManifest.xml -I $S/android.jar -o $W/st.apk
  $AAPT2 link --manifest $R/tests/apps/starttest/AndroidManifest.xml -I $S/android.jar --version-code 2 --version-name 2.0 --replace-version -o $W/st2.apk
  # st3: an update that asks for one more permission (the microphone; the starter app's details show it at once)
  sed 's|<uses-permission android:name="android.permission.CAMERA" />|&<uses-permission android:name="android.permission.RECORD_AUDIO" />|' $R/tests/apps/starttest/AndroidManifest.xml > $W/st3.xml
  $AAPT2 link --manifest $W/st3.xml -I $S/android.jar --version-code 3 --version-name 3.0 --replace-version -o $W/st3.apk
  $AAPT2 link --manifest $R/tests/apps/starttest/starter.xml -I $S/android.jar -o $W/ststarter.apk
  sed 's/package="io.github.jimbambuli.ahl.st"/package="io.github.jimbambuli.ahl.starm"/' $R/tests/apps/starttest/AndroidManifest.xml > $W/starm.xml
  $AAPT2 link --manifest $W/starm.xml -I $S/android.jar -o $W/st_arm.apk; echo x > $W/stapk/lib/armeabi-v7a/libx.so
  sed -e 's/package="io.github.jimbambuli.ahl.st"/package="io.github.jimbambuli.ahl.stold"/; s/minSdkVersion="26" android:targetSdkVersion="36"/minSdkVersion="21" android:targetSdkVersion="22"/; s/label="Start test"/label="Old test"/' $R/tests/apps/starttest/AndroidManifest.xml > $W/stold.xml
  $AAPT2 link --manifest $W/stold.xml -I $S/android.jar -o $W/st_old.apk
  for a in st st2 st3 ststarter st_arm st_old; do (cd $W/stdex && $JDK/bin/jar -u -M -f $W/$a.apk classes.dex); done; (cd $W/stapk && $JDK/bin/jar -u -M -f $W/st_arm.apk lib)
  cp $W/st.apk $W/st_key.apk
  # WorkManager test app (io.github.jimbambuli.ahl.work): androidx.work and its libraries from the tree's prebuilts, signed there
  bash $R/tests/apps/work/mkwork.sh $X $JDK $S $W/work.apk
  # Bluetooth test app (tests/smoke/bt.sh): io.github.jimbambuli.ahl.bt (neverForLocation), .bt2 (without it), .bt3 (targetSdk 30), the same dex
  mkdir -p $W/bcls $W/bdex
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/bcls $(find $R/tests/apps/bttest/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --output $W/bdex $(find $W/bcls -name '*.class')
  for n in "" 2 3; do
    sed -e "s/package=\"io.github.jimbambuli.ahl.bt\"/package=\"io.github.jimbambuli.ahl.bt$n\"/" -e 's/android:name="\.\([A-Z]\)/android:name="io.github.jimbambuli.ahl.bt.\1/' -e "s/label=\"Bttest\"/label=\"Bttest$n\"/" $R/tests/apps/bttest/AndroidManifest.xml > $W/bt$n.xml
    [ "$n" = 2 ] && sed -i 's/ android:usesPermissionFlags="neverForLocation"//' $W/bt$n.xml
    [ "$n" = 3 ] && sed -i -e 's/Version="36"/Version="30"/' -e 's/ android:maxSdkVersion="30"//' -e '/BLUETOOTH_\(SCAN\|CONNECT\|ADVERTISE\)/d' $W/bt$n.xml
    $AAPT2 link --manifest $W/bt$n.xml -I $S/android.jar -o $W/bt$n.apk; (cd $W/bdex && $JDK/bin/jar -u -M -f $W/bt$n.apk classes.dex)
  done
  # devices test app (tests/smoke/dev.sh): io.github.jimbambuli.ahl.dev, .dev2 (requests no permissions), .dev03 (a second SMS app,
  # named so that its name's hash orders before .dev's: dev.sh), the same dex
  mkdir -p $W/vcls $W/vdex; $AAPT2 compile --dir $R/tests/apps/devtest/res -o $W/vres.zip
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/vcls $(find $R/tests/apps/devtest/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --output $W/vdex $(find $W/vcls -name '*.class')
  for n in "" 2 3; do
    sed -e "s/package=\"io.github.jimbambuli.ahl.dev\"/package=\"io.github.jimbambuli.ahl.dev$n\"/" -e 's/android:name="\.\([A-Z]\)/android:name="io.github.jimbambuli.ahl.dev.\1/' $R/tests/apps/devtest/AndroidManifest.xml > $W/dev$n.xml
    [ "$n" = 2 ] && sed -i -e '/<uses-permission/d' -e '/<!-- dev only/,/<!-- .dev only/d' -e 's/ahldev"/ahldev2"/' $W/dev$n.xml
    [ "$n" = 3 ] && sed -i -e 's/package="io.github.jimbambuli.ahl.dev3"/package="io.github.jimbambuli.ahl.dev03"/' -e 's/android:label="Devtest"/android:label="Devthree"/' -e 's/ahldev"/ahldev3"/' $W/dev$n.xml
    $AAPT2 link --manifest $W/dev$n.xml -I $S/android.jar -o $W/dev$n.apk $W/vres.zip; (cd $W/vdex && $JDK/bin/jar -u -M -f $W/dev$n.apk classes.dex)
  done
  for a in hello prov systest evtest mediatest camtest casttest textest gamepad permtest gmstest hwtest sharetest isotest isoapp isoapp2 pidtest idtest ndktest nattest surf surf2 win mod mod2 files files2 pim pim2 af a11y bt bt2 bt3 dev dev2 dev3 st st2 st3 ststarter st_arm st_old; do   # signed (AOSP test key): the PackageManager verifies certificates as at install
    $JDK/bin/java -jar $APKSIGNER sign --key $TESTKEY.pk8 --cert $TESTKEY.x509.pem $W/$a.apk; done
  $JDK/bin/java -jar $APKSIGNER sign --key $PLATKEY.pk8 --cert $PLATKEY.x509.pem $W/st_key.apk
  # WebView test app (web.apk)
  mkdir -p $W/wcls $W/wdex
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/wcls $(find $R/tests/apps/web/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --output $W/wdex $(find $W/wcls -name '*.class')
  $AAPT2 link --manifest $R/tests/apps/web/AndroidManifest.xml -I $S/android.jar -A $R/tests/apps/web/assets -o $W/web.apk
  (cd $W/wdex && $JDK/bin/jar -u -M -f $W/web.apk classes.dex)
  $JDK/bin/java -jar $APKSIGNER sign --key $TESTKEY.pk8 --cert $TESTKEY.x509.pem $W/web.apk
  # split test app (io.github.jimbambuli.ahl.split): base + language split (aapt2 --split), the base requires it; public SDK only
  mkdir -p $W/xcls $W/xdex
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/xcls $(find $R/tests/apps/splittest/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --output $W/xdex $(find $W/xcls -name '*.class')
  $AAPT2 compile --dir $R/tests/apps/splittest/res -o $W/xres.zip
  $AAPT2 link --manifest $R/tests/apps/splittest/AndroidManifest.xml -I $S/android.jar -o $W/split.apk --split $W/split_de.apk:de $W/xres.zip
  (cd $W/xdex && $JDK/bin/jar -u -M -f $W/split.apk classes.dex)
  mkdir -p $W/xfcls $W/xfdex   # the split has code, too (dexopt)
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/xfcls $(find $R/tests/apps/splittest/feature -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --output $W/xfdex $(find $W/xfcls -name '*.class')
  (cd $W/xfdex && $JDK/bin/jar -u -M -f $W/split_de.apk classes.dex)
  # its base again: one that requires a library nobody has, one for Android 8 that names none
  sed 's/android.test.runner/io.github.jimbambuli.ahl.none/; /io.github.jimbambuli.ahl.none.*false/d' $R/tests/apps/splittest/AndroidManifest.xml > $W/xm.xml
  sed 's/targetSdkVersion="36"/targetSdkVersion="27"/; /uses-library/d' $R/tests/apps/splittest/AndroidManifest.xml > $W/xo.xml
  for a in m o; do $AAPT2 link --manifest $W/x$a.xml -I $S/android.jar -o $W/x$a.apk --split $W/x${a}_de.apk:de $W/xres.zip; (cd $W/xdex && $JDK/bin/jar -u -M -f $W/x$a.apk classes.dex); mv $W/x$a.apk $W/split_$a.apk; done
  for a in split split_de split_m split_o; do $JDK/bin/java -jar $APKSIGNER sign --key $TESTKEY.pk8 --cert $TESTKEY.x509.pem $W/$a.apk; done
  # system package "desktop" (choosers' desktop targets, the framework's open-with chooser): platform-signed as framework-res
  $AAPT2 compile --dir $R/broker/desktop/res -o $W/dres.zip
  $AAPT2 link --manifest $R/broker/desktop/AndroidManifest.xml -I $D_aosp/system/framework/framework-res.apk --java $W/dgen -o $OUT/desktop.apk $W/dres.zip
  mkdir -p $W/dcls $W/ddex
  $JDK/bin/javac --release 11 -nowarn -cp $S/framework-classes.jar:$BTJ:$S/android.jar -d $W/dcls $(find $R/broker/desktop/src $W/dgen -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 36 --lib $S/android.jar --output $W/ddex $(find $W/dcls -name '*.class')
  (cd $W/ddex && $JDK/bin/jar -u -M -f $OUT/desktop.apk classes.dex)
  $JDK/bin/java -jar $APKSIGNER sign --key $PLATKEY.pk8 --cert $PLATKEY.x509.pem $OUT/desktop.apk
  # system package "phone" (com.android.phone: the SIM's ConnectionService is the broker's ahl.Pstn), platform-signed, no code
  # (a directory of its own: PackageParser takes a package's directory as the cluster of its APKs)
  mkdir -p $OUT/phone; $AAPT2 link --manifest $R/broker/phone/AndroidManifest.xml -I $D_aosp/system/framework/framework-res.apk -o $OUT/phone/phone.apk
  $JDK/bin/java -jar $APKSIGNER sign --v4-signing-enabled false --key $PLATKEY.pk8 --cert $PLATKEY.x509.pem $OUT/phone/phone.apk   # no .idsig beside it (PackageParser would check it with fs-verity)
  mv $W/split.apk $W/split_{de,m,o}.apk $OUT/
  mv $W/surf.apk $W/surf2.apk $W/win.apk $W/hello.apk $W/prov.apk $W/systest.apk $W/evtest.apk $W/mediatest.apk $W/work.apk $W/camtest.apk $W/casttest.apk $W/textest.apk $W/gamepad.apk $W/permtest.apk $W/gmstest.apk $W/web.apk $W/hwtest.apk $W/sharetest.apk $W/isotest.apk $W/isoapp.apk $W/isoapp2.apk $W/pidtest.apk $W/idtest.apk $W/ndktest.apk $W/nattest.apk $W/st.apk $W/st2.apk $W/st3.apk $W/ststarter.apk $W/st_arm.apk $W/st_old.apk $W/st_key.apk $W/mod.apk $W/mod2.apk $W/files.apk $W/files2.apk $W/pim.apk $W/pim2.apk $W/af.apk $W/a11y.apk $W/bt.apk $W/bt2.apk $W/bt3.apk $W/dev.apk $W/dev2.apk $W/dev3.apk $OUT/
  cp -r $X/system/ca-certificates/files $OUT/cacerts   # AOSP CA store (apps: /apex/com.android.conscrypt/cacerts)
  cp $R/broker/settings-defaults.txt $R/broker/shell-permissions.txt $R/broker/box.sh $R/broker/box-flatpak.sh $R/broker/device-world.sh $R/broker/render-server.sh $R/tests/smoke/device.sh $R/tests/smoke/sysserv.sh $R/tests/smoke/sysnet.sh $R/tests/smoke/devaudio.sh $R/tests/smoke/media2.sh $R/tests/smoke/webview.sh $R/broker/layout.sh $R/tests/smoke/dexopt.sh $R/tests/smoke/dexopttest.sh $R/tests/smoke/dexruntest.sh $R/tests/smoke/smoke.sh $R/tests/smoke/surf.sh $R/tests/smoke/win.sh $R/tests/smoke/startertest.sh $R/tests/smoke/signtest.sh $R/tests/smoke/gui.sh $R/tests/smoke/appdrive.py $R/tests/smoke/notifyd.py $R/tests/smoke/sys.sh $R/tests/smoke/net2.sh $R/tests/smoke/vpn.sh $R/tests/smoke/tunhold.py $R/tests/smoke/netsrv.py $R/tests/smoke/mdnsfake.py $R/tests/smoke/media.sh $R/tests/smoke/pim.sh $R/tests/smoke/af.sh $R/tests/smoke/a11y.sh $R/tests/smoke/mediabroken.py $R/tests/smoke/cam.sh $R/tests/smoke/cast.sh $R/tests/smoke/texture.sh $R/tests/smoke/nmfake.py $R/tests/smoke/bt.sh $R/tests/smoke/btfake.py $R/tests/smoke/dev.sh $R/tests/smoke/devfake.py $R/tests/smoke/hwfake.py $R/tests/smoke/hw.sh $R/tests/smoke/evfake.py $R/tests/smoke/events.sh $R/tests/smoke/share.sh $R/tests/smoke/files.sh $R/tests/smoke/iso.sh $R/tests/smoke/isoapp.sh $R/tests/smoke/isodrive.sh $R/tests/smoke/pid.sh $R/tests/smoke/id.sh $R/tests/smoke/ndk.sh $R/tests/smoke/native.sh $R/tests/smoke/ndkcheck.py $R/tests/smoke/modules.sh $R/tests/smoke/modcheck.py $R/tests/smoke/portalfake.py $R/tests/smoke/portalimpl.py $R/tests/smoke/portalimpl.sh $R/tests/smoke/dndportal.sh $R/tests/smoke/docguard.sh $R/tests/smoke/atspibus.sh $R/tests/smoke/atspidrive.py $R/tests/smoke/input.sh $R/tests/smoke/uinput.py $R/broker/apk-starter $R/tests/smoke/pkg.sh $R/tests/smoke/pkgtest.sh $R/tests/smoke/microgtest.sh $R/data/graphics_classes.txt $R/data/system-services.txt $OUT/
  cp $R/tests/smoke/devhal.sh $OUT/   # the device world's HALs (smoke part devhal)
  cp -r $R/broker/etc $OUT/   # privapp-permissions (Pm.privappAllowlist)
  cp -r $R/tests/tablet $OUT/   # the stylus test compositor's source (win.sh part stylus builds it, W15)
  weg $W > /dev/null
}
