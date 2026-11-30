#!/bin/bash
# setup.sh (test host): platforms;android-36 + Gradle 8.13 fuer die Starter-App
set -e
. $HOME/bau/android-sdk/fr1/emu-env.sh
yes | sdkmanager --sdk_root=$ANDROID_SDK_ROOT "platforms;android-36" > $HOME/bau/starter-app-sdk.log 2>&1 || { tail -c 400 $HOME/bau/starter-app-sdk.log; exit 1; }
ls $ANDROID_SDK_ROOT/platforms
mkdir -p $HOME/bau/gradle && cd $HOME/bau/gradle
[ -d gradle-8.13 ] || { wget -q https://services.gradle.org/distributions/gradle-8.13-bin.zip && unzip -q gradle-8.13-bin.zip && echo unzipped; }
$HOME/bau/gradle/gradle-8.13/bin/gradle --version | grep -E '^Gradle|JVM'
