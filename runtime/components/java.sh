# Java side of the runtime: window layer, service stand-ins, process start (wegc.dex, on the boot class path next to
# framework.jar) + the demo app (demo.apk: classes.dex only, loaded by its LoadedApk like an installed app).
DEPS="aosp"
keytext() { hashfiles java; $JDK/bin/javac -version 2>&1; }
build() {
  local S=$D_aosp/sdk W=$OUT/.w; mkdir -p $W/cls $W/dcls $W/demo
  $JDK/bin/javac --release 11 -nowarn -cp $S/framework-classes.jar -d $W/cls $(find $R/java/src -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --lib $S/framework-classes.jar \
    --output $W $(find $W/cls -name '*.class')
  mv $W/classes.dex $OUT/wegc.dex
  $JDK/bin/javac --release 11 -nowarn -cp $S/framework-classes.jar -d $W/dcls $(find $R/java/demo -name '*.java')
  $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --lib $S/framework-classes.jar \
    --output $W/demo $(find $W/dcls -name '*.class')
  (cd $W/demo && $JDK/bin/jar --create --no-manifest --file $OUT/demo.apk classes.dex)
  weg $W > /dev/null
}
