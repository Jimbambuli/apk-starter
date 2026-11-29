# Our own broker (Vermittler): Android system services over RPC binder with the unchanged AIDL stubs of framework.jar,
# plus its sandbox launcher (box.sh), smoke test and the test app org.wegc.hello (hello.apk).
# broker/stubs only shadow AIDL interfaces for javac and are not put into the dex.
DEPS="aosp"
AAPT2=$X/prebuilts/sdk/tools/linux/bin/aapt2
APKSIGNER=$X/prebuilts/sdk/tools/linux/lib/apksigner.jar TESTKEY=$X/build/make/target/product/security/testkey
keytext() { hashfiles broker data/graphics_classes.txt; $JDK/bin/javac -version 2>&1; $AAPT2 version 2>&1; cc --version | head -1
  sha256sum $APKSIGNER $TESTKEY.pk8 $TESTKEY.x509.pem; }
build() {
  local S=$D_aosp/sdk W=$OUT/.w; mkdir -p $W/cls $W/hcls $W/hdex
  $JDK/bin/javac --release 11 -nowarn -cp $S/framework-classes.jar:$S/services-classes.jar:$S/android.jar -d $W/cls \
    $(find $R/broker/stubs -name '*.java') $R/broker/src/probe/*.java
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --output $W $W/cls/probe/*.class
  mv $W/classes.dex $OUT/broker.dex
  cc -O2 -shared -fPIC -Wall -I$JDK/include -I$JDK/include/linux -o $OUT/libwegc_app.so $R/broker/jni/app_jni.c
  cc -O2 -Wall -o $OUT/pidexec $R/broker/jni/pidexec.c   # app processes: own pid namespace with a chosen pid (box.sh)
  cc -O2 -shared -fPIC -Wall -I$JDK/include -I$JDK/include/linux -o $OUT/libframework-connectivity-tiramisu-jni.so $R/broker/jni/connectivity_jni.c
  ln -s libframework-connectivity-tiramisu-jni.so $OUT/libframework-connectivity-jni.so   # one source, both libraries
  # test app: public SDK only
  $JDK/bin/javac --release 11 -nowarn -cp $S/android.jar -d $W/hcls $(find $R/broker/hello/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --output $W/hdex $(find $W/hcls -name '*.class')
  $AAPT2 link --manifest $R/broker/hello/AndroidManifest.xml -I $S/android.jar -o $W/hello.apk
  $AAPT2 link --manifest $R/broker/prov/AndroidManifest.xml -I $S/android.jar -o $W/prov.apk   # same dex
  (cd $W/hdex && $JDK/bin/jar -u -M -f $W/hello.apk classes.dex && $JDK/bin/jar -u -M -f $W/prov.apk classes.dex)
  # hello's JNI test library for x86_64 and arm64-v8a, against bionic (AOSP clang, stub libc.so as the NDK's)
  local CL=$(ls -d $X/prebuilts/clang/host/linux-x86/clang-r574158)/bin/clang BI=$X/bionic/libc a t k
  for a in x86_64:x86_64:x86 arm64-v8a:aarch64:arm64; do IFS=: read a t k <<< $a; mkdir -p $W/lib/$t $W/apk/lib/$a
    $CL --target=$t-linux-android29 -shared -nostdlib -fuse-ld=lld -Wl,-soname,libc.so -Wl,--version-script=$R/broker/hello/jni/libc.map \
      -o $W/lib/$t/libc.so $R/broker/hello/jni/libc_stub.c
    $CL --target=$t-linux-android29 -O2 -fPIC -shared -nostdlib -fuse-ld=lld -isystem $BI/include -isystem $BI/kernel/uapi \
      -isystem $BI/kernel/uapi/asm-$k -isystem $BI/kernel/android/uapi -isystem $X/libnativehelper/include_jni \
      -o $W/apk/lib/$a/libhellojni.so $R/broker/hello/jni/hello_jni.c -L$W/lib/$t -lc
  done
  (cd $W/apk && $JDK/bin/jar -u -M -f $W/hello.apk lib)
  for a in hello prov; do   # signed (AOSP test key): the PackageManager verifies certificates as at install
    $JDK/bin/java -jar $APKSIGNER sign --key $TESTKEY.pk8 --cert $TESTKEY.x509.pem $W/$a.apk; done
  mv $W/hello.apk $W/prov.apk $OUT/
  cp $R/broker/settings-defaults.txt $R/broker/box.sh $R/broker/smoke.sh $R/broker/gui.sh $R/broker/appdrive.py $R/broker/notifyd.py $R/data/graphics_classes.txt $OUT/
  weg $W > /dev/null
}
