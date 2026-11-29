# Our own Java code: window layer (Win, WlIme, WlClipboard, ProbeRoot in android.view) + demo/stand-ins (A3, DemoViews).
# Compiled against the AOSP framework classes (incl. @hide) of the aosp component -> wegc.dex.
DEPS="aosp"
keytext() { hashfiles java; $JDK/bin/javac -version 2>&1; }
build() {
  local S=$D_aosp/sdk W=$OUT/.w; mkdir -p $W/cls
  $JDK/bin/javac --release 11 -nowarn -cp $S/framework-classes.jar -d $W/cls $(find $R/java/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --lib $S/framework-classes.jar \
    --output $W $(find $W/cls -name '*.class')
  mv $W/classes.dex $OUT/wegc.dex
  weg $W > /dev/null
}
