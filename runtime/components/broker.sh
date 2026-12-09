# The broker (Vermittler) and what runs beside it on the desktop's side: broker.dex (the process of AOSP's unchanged system
# services in the device world, broker/src; compiled against the jars of components/aosp.sh), the sandbox launcher's helper
# (spawn), the glibc preload of the glibc HALs (libahlprio), the scripts, and the test apps of tests/apps with the smoke
# parts' scripts.
DEPS="aosp"
AAPT2=$X/prebuilts/sdk/tools/linux/bin/aapt2
CONN=$X/out/soong/.intermediates/packages/modules/Connectivity/framework/framework-connectivity.impl/android_common_apex31/combined/framework-connectivity.jar
CONNT=$X/out/soong/.intermediates/packages/modules/Connectivity/framework-t/framework-connectivity-t.impl/android_common_apex31/jarjar/framework-connectivity-t.jar
APKSIGNER=$X/prebuilts/sdk/tools/linux/lib/apksigner.jar TESTKEY=$X/build/make/target/product/security/testkey PLATKEY=$X/build/make/target/product/security/platform
keytext() { hashfiles broker tests tools/ndk-symbols.py data/system-services.txt; sha256sum $CONN $CONNT | cut -d' ' -f1; cc --version | head -1; head -2 $JDK/release; pkg-config --modversion gio-unix-2.0; }
build() {
  local S=$D_aosp/sdk W=$OUT/.w; mkdir -p $W/cls $W/hcls $W/hdex
  $JDK/bin/javac --release 11 -nowarn -cp $S/framework-classes.jar:$S/services-classes.jar:$CONN:$CONNT:$S/android.jar -d $W/cls \
    $(find $R/broker/stubs -name '*.java') $(find $R/broker/src -name '*.java')
  # the stubs (broker/stubs/README) only shadow framework classes for javac: not in the dex
  local STUBS="$(cd $R/broker/stubs && find . -name '*.java' | sed 's#^\./##; s#\.java$##')"
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --release --min-api 26 --lib $S/android.jar --output $W \
    $(find $W/cls -name '*.class' | grep -vE "^$W/cls/($(echo $STUBS | tr ' ' '|'))(\\$.*)?\.class$")
  mv $W/classes.dex $OUT/broker.dex
  cc -O2 -Wall -o $OUT/spawn $R/broker/jni/spawn.c   # starts a sandbox for the broker (box.sh)
  # the glibc HALs' preload (box.sh hal): thread priorities through rtkit or the Realtime portal, mount points (ahlpath.c)
  cc -O2 -Wall -shared -fPIC -o $OUT/libahlprio.so $R/broker/jni/ahlprio.c $R/broker/jni/prio.c $R/broker/jni/ahlpath.c -lpthread -ldl
  # the desktop bridge's D-Bus part (ahl.DesktopBridge, aosp/vendor/ahl/desktop loads it); its source for the Flatpak build,
  # which links the runtime's GIO (flatpak/src/hostlibs.sh)
  cc -O2 -shared -fPIC -Wall $(pkg-config --cflags gio-unix-2.0) -o $OUT/libahl_dbusbridge.so $R/broker/jni/dbus_bridge.c $(pkg-config --libs gio-unix-2.0)
  mkdir -p $OUT/flatpak-src/jni; cp $R/broker/jni/dbus_bridge.c $OUT/flatpak-src/jni/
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
  # display test app (io.github.jimbambuli.ahl.screentest, tests/smoke/screen.sh): a video on a SurfaceView; public SDK only
  mkdir -p $W/dcls $W/ddex
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/dcls $(find $R/tests/apps/screentest/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --output $W/ddex $(find $W/dcls -name '*.class')
  $AAPT2 link --manifest $R/tests/apps/screentest/AndroidManifest.xml -I $S/android.jar -o $W/screentest.apk
  (cd $W/ddex && $JDK/bin/jar -u -M -f $W/screentest.apk classes.dex)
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
  # what apps expect of the system beside their window (io.github.jimbambuli.ahl.contract, tests/smoke/contract.sh): public SDK only
  mkdir -p $W/ctcls $W/ctdex
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/ctcls $(find $R/tests/apps/contracttest/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 29 --lib $S/android.jar --output $W/ctdex $(find $W/ctcls -name '*.class')
  $AAPT2 link --manifest $R/tests/apps/contracttest/AndroidManifest.xml -I $S/android.jar -o $W/contract.apk
  (cd $W/ctdex && $JDK/bin/jar -u -M -f $W/contract.apk classes.dex)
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
  # st2: a newer version; st_arm: native code for armeabi-v7a only; st_key, st2_key: st and st2 of another signer;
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
  cp $W/st.apk $W/st_key.apk; cp $W/st2.apk $W/st2_key.apk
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
  for a in hello prov systest evtest screentest mediatest camtest casttest textest gamepad permtest gmstest hwtest sharetest isotest isoapp isoapp2 pidtest contract idtest ndktest nattest surf surf2 win mod mod2 files files2 pim pim2 af a11y bt bt2 bt3 dev dev2 dev3 st st2 st3 ststarter st_arm st_old; do   # signed (AOSP test key): the PackageManager verifies certificates as at install
    $JDK/bin/java -jar $APKSIGNER sign --key $TESTKEY.pk8 --cert $TESTKEY.x509.pem $W/$a.apk; done
  for a in st_key st2_key; do $JDK/bin/java -jar $APKSIGNER sign --key $PLATKEY.pk8 --cert $PLATKEY.x509.pem $W/$a.apk; done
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
  mv $W/split.apk $W/split_{de,m,o}.apk $OUT/
  mv $W/surf.apk $W/surf2.apk $W/win.apk $W/hello.apk $W/prov.apk $W/systest.apk $W/evtest.apk $W/screentest.apk $W/mediatest.apk $W/work.apk $W/camtest.apk $W/casttest.apk $W/textest.apk $W/gamepad.apk $W/permtest.apk $W/gmstest.apk $W/web.apk $W/hwtest.apk $W/sharetest.apk $W/isotest.apk $W/isoapp.apk $W/isoapp2.apk $W/pidtest.apk $W/contract.apk $W/idtest.apk $W/ndktest.apk $W/nattest.apk $W/st.apk $W/st2.apk $W/st3.apk $W/ststarter.apk $W/st_arm.apk $W/st_old.apk $W/st_key.apk $W/st2_key.apk $W/mod.apk $W/mod2.apk $W/files.apk $W/files2.apk $W/pim.apk $W/pim2.apk $W/af.apk $W/a11y.apk $W/bt.apk $W/bt2.apk $W/bt3.apk $W/dev.apk $W/dev2.apk $W/dev3.apk $OUT/
  cp $R/broker/box.sh $R/broker/device-world.sh $R/broker/render-server.sh $R/tests/smoke/device.sh $R/broker/layout.sh $R/tests/smoke/dexopt.sh $R/broker/apk-starter $R/tests/smoke/microgtest.sh $R/data/system-services.txt $OUT/
  # the smoke parts' scripts and helpers (files= of tests/smoke/parts/*.part); device and dexopt run before the parts
  cp $(sed -n 's/^files="\(.*\)"/\1/p' $R/tests/smoke/parts/*.part | tr ' ' '\n' | grep . | LC_ALL=C sort -u | sed "s#^#$R/tests/smoke/#") $OUT/
  cp -r $R/broker/etc $OUT/   # the starter app's privapp-permissions file (device-world.sh)
  cp -r $R/tests/tablet $OUT/   # the stylus test compositor's source (win.sh part stylus builds it)
  weg $W > /dev/null
}
