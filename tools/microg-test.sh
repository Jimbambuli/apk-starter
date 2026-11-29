#!/bin/bash
# microg-test.sh (test host): microG-Einrichtung ueber die Starter-App, jede Bestaetigung antippen, Meldungen mitschreiben
cd ~/bau/starter-app-test; . ./ui.sh
adb uninstall com.google.android.gms >/dev/null
adb install -r ~/bau/starter-app/app/build/outputs/apk/debug/app-debug.apk | tail -1
adb logcat -c
adb shell am start -S -n io.github.jimbambuli.apkstarter/.MainActivity >/dev/null; sleep 4
tap "Main menu" 2; tap "Set up microG…" 2; tap "Set up" 0.5
n=0; seen=""
for i in $(seq 1 120); do
  t=$(texts)
  case "$t" in *"Do you want to install"*) echo "$t" | head -c 100; echo; tap "INSTALL" 3; n=$((n+1));; esac
  m=$(echo "$t" | grep -oE "(Cannot [^|]*|[^|]* installed)" | head -1)
  [ -n "$m" ] && [ "$m" != "$seen" ] && { echo "MELDUNG: $m" | cut -c1-300; seen="$m"; }
  [ $n -ge 3 ] && break
  case "$(adb logcat -d | grep -c 'Marking session .* as applied\|was destroyed because')" in 3) sleep 6; t=$(texts); echo "$t" | grep -oE "(Cannot [^|]*|[^|]* installed)" | head -2; break;; esac
  sleep 1
done
adb shell pm list packages -3 | tr "\n" " "; echo
adb logcat -d | grep -E "was destroyed because|as applied" | cut -c1-230
