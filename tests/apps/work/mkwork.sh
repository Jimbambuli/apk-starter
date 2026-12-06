#!/bin/bash
# Builds the WorkManager test app io.github.jimbambuli.ahl.work without Gradle/soong from the AOSP prebuilts.
# usage: mkwork.sh X JDK SDKDIR OUTAPK   (X = AOSP tree, JDK = JDK 21 home, SDKDIR = dir with android.jar + r8.jar)
set -e
[ $# = 4 ] || { echo "usage: $0 X JDK SDKDIR OUTAPK" >&2; exit 2; }
X=$(cd "$1" && pwd) JDK=$(cd "$2" && pwd) S=$(cd "$3" && pwd)
OUT=$(cd "$(dirname "$4")" && pwd)/$(basename "$4")
H=$(cd "$(dirname "$0")" && pwd)
AAPT2=$X/prebuilts/sdk/tools/linux/bin/aapt2
APKSIGNER=$X/prebuilts/sdk/tools/linux/lib/apksigner.jar TESTKEY=$X/build/make/target/product/security/testkey
APP=io.github.jimbambuli.ahl.work
W=$(dirname "$OUT")/.mkwork
cleanup() { [ -d "$W" ] || return 0
  if command -v weg > /dev/null; then weg "$W" > /dev/null
  elif [ -x "$HOME/claude-arbeit/bin/weg" ]; then "$HOME/claude-arbeit/bin/weg" "$W" > /dev/null
  else rm -r "$W"; fi; }
cleanup
trap cleanup EXIT
mkdir -p $W/aar $W/jars $W/cls $W/res $W/gen $W/dex
LOG=$W/log
run() { "$@" > $LOG 2>&1 || { cat $LOG >&2; echo "FAILED: $*" >&2; exit 1; }; }

# 1. transitive static_libs of androidx.work_work-runtime
python3 -I $H/resolve.py $X androidx.work_work-runtime > $W/libs.tsv
cut -f1 $W/libs.tsv | sort | uniq -c | tr '\n' ' ' >&2; echo >&2
if grep -q '^missing' $W/libs.tsv; then grep '^missing' $W/libs.tsv >&2; echo "unresolved libraries" >&2; exit 1; fi

# 2. AARs: classes.jar, res, package; jars as they are; sources built here
PKGS= RES= n=0 CP=$S/android.jar
while IFS=$'\t' read -r kind name path; do
  n=$((n+1)); id=$(printf %02d $n)
  case $kind in
  aar) mkdir $W/aar/$id; (cd $W/aar/$id && unzip -q $X/$path)
       cp $W/aar/$id/classes.jar $W/jars/$id-$name.jar
       for l in $W/aar/$id/libs/*.jar; do [ -f "$l" ] && cp $l $W/jars/$id-$name-$(basename $l); done || true
       pkg=$(sed -n 's/.*[[:space:]]package="\([^"]*\)".*/\1/p' $W/aar/$id/AndroidManifest.xml | head -1)
       PKGS=$PKGS:$pkg
       if [ -d $W/aar/$id/res ] && [ -n "$(ls $W/aar/$id/res)" ]; then
         run $AAPT2 compile --dir $W/aar/$id/res -o $W/res/$id.zip; RES="$RES -R $W/res/$id.zip"; fi ;;
  jar) cp $X/$path $W/jars/$id-$name.jar ;;
  src) mkdir $W/cls-$id; run $JDK/bin/javac --release 11 -nowarn -d $W/cls-$id $(find $X/$path -name '*.java' ! -name module-info.java | sort)
       (cd $W/cls-$id && $JDK/bin/jar -c -M -f $W/jars/$id-$name.jar --date 2024-01-01T00:00:00Z .) ;;
  kt)  # Kotlin sources (kotlinx-coroutines-android): compiled with the kotlinc of the tree against the coroutines jar
       CJ=$(ls $W/jars/*kotlinx_coroutines.jar) AJ=$(ls $W/jars/*androidx.annotation_annotation.jar)
       run env JAVA_HOME=$JDK $X/external/kotlinc/bin/kotlinc -no-stdlib -no-reflect -nowarn -jvm-target 11 \
         -cp $S/android.jar:$CJ:$AJ:$X/external/kotlinc/lib/kotlin-stdlib.jar \
         -opt-in=kotlinx.coroutines.InternalCoroutinesApi -opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi \
         -d $W/jars/$id-$name.jar $(find $X/$path -name '*.kt' | sort)
       (cd $X/external/kotlinx.coroutines/ui/kotlinx-coroutines-android/resources && $JDK/bin/jar -u -M -f $W/jars/$id-$name.jar --date 2024-01-01T00:00:00Z META-INF/services) ;;
  esac
done < $W/libs.tsv
JARS=$(ls $W/jars/*.jar | sort | tr '\n' ':')

# 3. manifest (applicationId substituted), resources of all AARs, R classes for every AAR package
sed "s/\${applicationId}/$APP/g" $H/AndroidManifest.xml > $W/AndroidManifest.xml
run $AAPT2 link --auto-add-overlay --manifest $W/AndroidManifest.xml -I $S/android.jar $RES --java $W/gen \
  --extra-packages ${PKGS#:} --min-sdk-version 26 --target-sdk-version 36 -o $W/app.apk

# 4. Java: app + all R classes
run $JDK/bin/javac --release 11 -nowarn -cp "$S/android.jar:$JARS" -d $W/cls $(find $H/src $W/gen -name '*.java' | sort)

# 5. dex (multidex), APK, signature (AOSP test key)
run $JDK/bin/java -cp $S/r8.jar com.android.tools.r8.D8 --min-api 26 --lib $S/android.jar --output $W/dex \
  $(find $W/cls -name '*.class' | sort) $(ls $W/jars/*.jar | sort)
(cd $W/dex && $JDK/bin/jar -u -M -f $W/app.apk --date 2024-01-01T00:00:00Z *.dex)
run $JDK/bin/java -jar $APKSIGNER sign --key $TESTKEY.pk8 --cert $TESTKEY.x509.pem $W/app.apk
mv $W/app.apk "$OUT"
rm -f "$OUT.idsig"
