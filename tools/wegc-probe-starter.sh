# Weg C probe of the starter app (sourced by the runtime's broker/pkg.sh, LANG=de_CH.UTF-8; build host):
# the starter installs splitdemo.apks (base + 8 splits) picked in DocumentsUI, the list and the details update, the
# desktop entry appears and starts the app (sound socket passed on: PULSE_SERVER -> apk-starter -> broker -> app), the
# starter uninstalls it (its own dialog, PackageInstaller with DELETE_PACKAGES), list and entry update.
# env: PROBE_APKS (splitdemo.apks), WEGC_STARTER_APK. Results: $O/summary.txt, screenshots $O/shot-*.png
ST=io.github.jimbambuli.apkstarter SD=org.example.splitdemo
E=$DATA/applications/io.github.Jimbambuli.ApkStarter.$SD.desktop
DL=$WEGC_HOME/run/storage/Download; mkdir -p $DL; cp $PROBE_APKS/splitdemo.apks $DL/
# a sound socket of the "desktop" (only a socket file: the probe checks that it is passed on, not sound itself)
python3 -I -c "import socket,sys; socket.socket(socket.AF_UNIX).bind(sys.argv[1])" $O/pulse-native; export PULSE_SERVER=unix:$O/pulse-native
ok=0; R=$O/summary.txt; : > $R
chk() { if eval "$2"; then echo "ok   $1" >> $R; else echo "FAIL $1   ($2)" >> $R; ok=1; fi; }
B=$WEGC_HOME/broker.log
$CLI > $O/cli-start.txt 2>&1
waitlog $APPS/$ST.log 'TIME first_frame' 120; sleep 4
drive $ST shot:1-leer "click:APK installieren" wait:6 app:com.android.documentsui shot:2-dateiwahl "click:Root-Verzeichnis anzeigen" wait:2 \
  "click:Interner Speicher" wait:4 "dclick:Download" wait:4 shot:3-download "dclick:splitdemo.apks" > $O/drive1.txt
waitlog $B "uninstall|installed $SD uid" 60
drive $ST "see:Split-Demo installiert" shot:4-installiert wait:3 "click:Split-Demo" wait:2 shot:4b-details dump > $O/drive2.txt
cp $E $O/entry.desktop 2>/dev/null; cp $DATA/icons/hicolor/256x256/apps/io.github.Jimbambuli.ApkStarter.$SD.png $O/icon.png 2>/dev/null
desktop_exec $SD > $O/start.txt 2>&1
waitlog $APPS/$SD.log 'TIME first_frame' 90; sleep 2
spectacle -b -n -f -o $O/shot-5-gestartet.png > /dev/null 2>&1
# the app's process: its environment and mounts (sound socket only at /run/wegc/pulse/native)
for p in $(pgrep -f 'probe.D app'); do [ -e /proc/$p/root/data/app/$SD ] && { tr '\0' '\n' < /proc/$p/environ | grep PULSE > $O/app-env.txt; grep pulse /proc/$p/mountinfo > $O/app-mounts.txt; }; done
# close the app's window (Alt+F4, the desktop's way), so the starter is in front again
$(readlink -f $T/own)/bin/fakein key 56 1 key 62 1 sleep 50 key 62 0 key 56 0; sleep 3
drive $ST "click:Deinstallieren…" wait:2 shot:6-rueckfrage "click:Deinstallieren" > $O/drive3.txt
waitlog $B "uninstall $SD -> " 30
drive $ST "see:Split-Demo deinstalliert" shot:7-deinstalliert wait:3 dump > $O/drive4.txt
grep -a "session\|installed $SD\|uninstall\|force stop\|desktop entry" $B > $O/broker-pkg.txt
chk "starter: picked splitdemo.apks in DocumentsUI" "grep -q 'PASS dclick:splitdemo.apks' $O/drive1.txt"
chk "broker: installed with its splits, by the starter, no user action (INSTALL_PACKAGES)" "grep -q 'installed $SD uid .* splits \[config.de, config.hdpi.*by $ST' $B && ! grep -q 'user action required' $B"
chk "starter: message and details (list updated)" "grep -q 'PASS see:Split-Demo installiert' $O/drive2.txt && grep -q 'VIEWS.*Split-Demo' $O/drive2.txt"
chk "desktop entry with Name[de] and icon" "grep -qx 'Name=Split demo' $O/entry.desktop && grep -qx 'Name\[de\]=Split-Demo' $O/entry.desktop && head -c 8 $O/icon.png | grep -q PNG"
chk "started from the desktop entry" "grep -q 'TIME first_frame' $APPS/$SD.log"
chk "sound socket passed on (PULSE_SERVER -> app)" "grep -q 'PULSE_SERVER=unix:/run/wegc/pulse/native' $O/app-env.txt && grep -q '/run/wegc/pulse/native' $O/app-mounts.txt"
chk "starter: uninstalled after its question, list and message updated" "grep -q 'uninstall $SD -> DELETE_SUCCEEDED' $B && grep -q 'PASS see:Split-Demo deinstalliert' $O/drive4.txt && ! grep -q 'MaterialTextView:Split-Demo |' $O/drive4.txt"
chk "desktop entry removed" "[ ! -e $E ]"
cat $R
[ $ok = 0 ]
