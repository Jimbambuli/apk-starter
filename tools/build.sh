#!/bin/bash
# build.sh (test host): Starter-App bauen (Debug-APK + splitdemo-Bundle)
. $HOME/bau/android-sdk/fr1/emu-env.sh
export GRADLE_USER_HOME=$HOME/bau/gradle-home
cd ${SA_DIR:-$HOME/bau/starter-app}
echo "sdk.dir=$ANDROID_SDK_ROOT" > local.properties
nice -n 10 $HOME/bau/gradle/gradle-8.13/bin/gradle --no-daemon -q :app:assembleDebug :splitdemo:bundleDebug "$@" > $HOME/bau/starter-app-build.log 2>&1
rc=$?
grep -E "error:|warning:|FAILURE|What went wrong" -A3 $HOME/bau/starter-app-build.log | head -40
ls -la app/build/outputs/apk/debug/*.apk splitdemo/build/outputs/bundle/debug/*.aab 2>/dev/null | awk '{print $5, $9}'
exit $rc
