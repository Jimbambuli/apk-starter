# Our own broker (probe d): Android system services over RPC binder with the unchanged AIDL stubs of framework.jar.
# broker/stubs only shadow AIDL interfaces for javac and are not put into the dex.
DEPS="aosp"
keytext() { hashfiles broker; $JDK/bin/javac -version 2>&1; }
build() {
  local S=$D_aosp/sdk W=$OUT/.w; mkdir -p $W/cls
  $JDK/bin/javac --release 11 -nowarn -cp $S/framework-classes.jar:$S/services-classes.jar -d $W/cls \
    $(find $R/broker/stubs -name '*.java') $R/broker/src/probe/*.java
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --output $W $W/cls/probe/*.class
  mv $W/classes.dex $OUT/broker.dex
  weg $W > /dev/null
}
