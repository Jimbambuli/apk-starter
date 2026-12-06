#!/bin/bash
# test-starter.sh TREE OUTDIR APK : in a private headless KWin session the Flatpak's command line (apk-starter) starts
#   the broker and the starter app; the starter installs APK picked in DocumentsUI (LANG de_CH, as runtime S1's check);
#   a second instance of the command line starts the installed app through the running broker. OUTDIR/summary.txt
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); APK=$(readlink -f $3); F=$(cd $(dirname $0) && pwd -P)
RUN=$O/run; [ -d $RUN ] && weg $RUN > /dev/null
mkdir -p $RUN/xdg $RUN/home/.config $O/hooks; chmod 700 $RUN/xdg; rm -f $O/*.log $O/shot-*.png $O/drive*.txt
export HOME=$RUN/home XDG_RUNTIME_DIR=$RUN/xdg XDG_DATA_HOME=$RUN/home/.local/share XDG_CONFIG_HOME=$RUN/home/.config
. $F/../tests/smoke/docguard.sh; doc_guard || exit 2   # the document portal below: never the session's
export XDG_CACHE_HOME=$RUN/home/.cache LANG=de_CH.UTF-8 AHL_HOME=$RUN/ahl AHL_OUT=$O/hooks
mkdir -p $AHL_HOME/storage/Download; cp $APK $AHL_HOME/storage/Download/   # the shared storage in the Flatpak
PKG=${FP_PKG:-com.marktka.calculatorYou}
mkdir -p $O/else; cp $T/broker/mod.apk $O/else/   # outside every directory the Flatpak gets
cat > $RUN/inner.sh <<IN
KWIN_SCREENSHOT_NO_PERMISSION_CHECKS=1 kwin_wayland --virtual --no-lockscreen --socket ahl --width 1280 --height 800 > $O/kwin.log 2>&1 &
KP=\$!; for i in \$(seq 50); do [ -S $XDG_RUNTIME_DIR/ahl ] && break; sleep 0.2; done
export WAYLAND_DISPLAY=ahl
python3 -I $T/broker/notifyd.py $O/notify.log > $O/notifyd.log 2>&1 & NP=\$!
CLI="env FP_COMMAND=apk-starter FP_PORTAL=1 bash $F/fprun.sh"
APPS=$AHL_HOME/apps APPSLOG=$AHL_HOME/log ST=io.github.jimbambuli.apkstarter B=$AHL_HOME/log/broker.log
drive() { local p=\$1; shift; python3 -I $T/broker/appdrive.py $O \$APPSLOG/\$p.log $O/hooks $T/own/bin/fakein \$p "\$@"; }
waitlog() { for i in \$(seq \$(( \${3:-60} * 10 ))); do grep -qaE "\$2" "\$1" 2>/dev/null && return 0; sleep 0.1; done; echo "timeout: \$2 in \$1"; return 1; }
s=\$(date +%s%N); \$CLI > $O/cli-start.txt 2>&1
waitlog \$APPSLOG/\$ST.log 'TIME first_frame' 120; echo "starter_first_frame_ms=\$(( (\$(date +%s%N)-s)/1000000 ))" > $O/times.txt; sleep 4
# the starter's own window bar (W2b), in its main menu (the menu button below our header): its own config
drive \$ST shot:0-start tapxy:452,80 wait:2 "click:Fensterleiste…" wait:2 dump "click:Vom System" wait:2 "click:Schliessen" wait:1 > $O/drive0.txt 2>&1; \$CLI shell config get \$ST > $O/config-st.txt 2>&1
drive \$ST shot:1-leer "click:APK installieren" wait:6 app:com.android.documentsui shot:2-dateiwahl "click:Root-Verzeichnis anzeigen" wait:2 \
  "click:Interner Speicher" wait:4 "dclick:Download" wait:4 shot:3-download "dclick:${APK##*/}" > $O/drive1.txt 2>&1
waitlog \$B "installed $PKG uid" 60
drive \$ST wait:3 shot:4-installiert dump > $O/drive2.txt 2>&1
# its details (a page of its own in the narrow window): the window bar (A3) chosen there is the app's config
drive \$ST "click:Taschenrechner" wait:2 shot:4b-details "scrollto:Vom System" wait:1 shot:4c-gescrollt dump "click:Vom System" wait:2 > $O/drive2b.txt 2>&1; \$CLI shell config get $PKG > $O/config-a.txt 2>&1
drive \$ST "scrollto:Mit Zurück-Knopf" "click:Mit Zurück-Knopf" wait:2 > $O/drive2c.txt 2>&1; \$CLI shell config get $PKG > $O/config.txt 2>&1
\$CLI list > $O/list.txt 2>&1
s=\$(date +%s%N); \$CLI start $PKG > $O/cli-start2.txt 2>&1
waitlog \$APPSLOG/$PKG.log 'TIME first_frame' 90; echo "second_instance_start_to_first_frame_ms=\$(( (\$(date +%s%N)-s)/1000000 ))" >> $O/times.txt; sleep 2
spectacle -b -n -f -o $O/shot-5-gestartet.png > /dev/null 2>&1
drive $PKG classes > $O/classes.txt 2>&1   # the starter and the app: two entries in the task bar
# close the app's window (Alt+F4, the desktop's way): the starter's questions below are answered in its window
$T/own/bin/fakein key 56 1 key 62 1 sleep 50 key 62 0 key 56 0; sleep 3
# a double click on an APK outside the Flatpak's directories: the entry's Exec (--uri %u, the file through the document
# portal) opens it with the starter app, which asks first (Install/Cancel, as Android's package
# installer), installs it and then offers to open it
/usr/libexec/xdg-permission-store > $O/permission-store.log 2>&1 & DP1=\$!; /usr/libexec/xdg-document-portal > $O/document-portal.log 2>&1 & DP2=\$!
for i in \$(seq 50); do findmnt -rn $XDG_RUNTIME_DIR/doc > /dev/null && break; sleep 0.1; done
FP_FORWARD=1 \$CLI --uri @@u file://$O/else/mod.apk @@ \$ST > $O/dclick.txt 2>&1; sleep 6
drive \$ST shot:6-doppelklick "see:Mod installieren?" "see:Version 1.0" "click:Installieren" > $O/drive3.txt 2>&1
waitlog \$B "installed io.github.jimbambuli.ahl.mod uid" 60
drive \$ST wait:3 shot:7-installiert "see:Mod installiert" "click:Öffnen" > $O/drive4.txt 2>&1
waitlog \$APPSLOG/io.github.jimbambuli.ahl.mod.log "TIME first_frame" 60
\$CLI list > $O/list2.txt 2>&1
\$CLI stop > $O/cli-stop.txt 2>&1; kill \$KP \$NP \$DP1 \$DP2; wait
findmnt -rn $XDG_RUNTIME_DIR/doc > /dev/null && fusermount3 -u $XDG_RUNTIME_DIR/doc
IN
nice -n 10 dbus-run-session --config-file=$T/data/bus.conf -- bash $RUN/inner.sh
B=$AHL_HOME/log/broker.log; R=$O/summary.txt; : > $R; ok=0
chk() { if eval "$2"; then echo "ok   $1" >> $R; else echo "FAIL $1" >> $R; ok=1; fi; }
chk "starter app up (command line in the Flatpak)" "grep -q 'TIME first_frame' $AHL_HOME/log/io.github.jimbambuli.apkstarter.log"
chk "the starter's own window bar in its menu (W2b): default with back button, chosen: its own config" "grep -q 'RadioButton,checked:Mit Zurück-Knopf' $O/drive0.txt && grep -q 'PASS click:Vom System' $O/drive0.txt && grep -qx 'bar=system' $O/config-st.txt"
chk "picked in DocumentsUI" "grep -q 'PASS dclick:' $O/drive1.txt"
FID=io.github.Jimbambuli.ApkStarter
chk "own task bar entries: the starter's window as the Flatpak, the app's as Flatpak.package (app_id, its menu entry)" "grep -qE '(CLASSES |; )$FID $FID( ;|\$)' $O/classes.txt && grep -qE '(CLASSES |; )$FID.$PKG $FID.$PKG( ;|\$)' $O/classes.txt"
chk "installed by the starter" "grep -q 'installed $PKG uid .* by io.github.jimbambuli.apkstarter' $B"
chk "its label and icon in the list, from its APK (an app installed while the starter runs)" "grep -q 'TextView:Taschenrechner' $O/drive2.txt && ! grep -q 'Failed to open APK ./data/app/$PKG/' $AHL_HOME/log/io.github.jimbambuli.apkstarter.log"
chk "window bar: none chosen shows the default, with back button (A3, as 0.9.5)" "grep -q 'RadioButton,checked:Mit Zurück-Knopf' $O/drive2b.txt"
chk "window bar chosen in its details (A3: from the system, then with back button)" "grep -qx 'bar=system' $O/config-a.txt && grep -q 'PASS click:Mit Zurück-Knopf' $O/drive2c.txt && grep -qx 'bar=back' $O/config.txt"
chk "listed by a second instance" "grep -q '^$PKG ' $O/list.txt"
chk "ended by a second instance" "grep -q '^stopped' $O/cli-stop.txt"
chk "started by a second instance" "grep -q 'TIME first_frame' $AHL_HOME/log/$PKG.log"
X=$FLATPAK_USER_DIR/exports/share/applications/io.github.Jimbambuli.ApkStarter.desktop
chk "APK entry: --uri with the document portal" "grep -q -- '--command=apk-starter --file-forwarding io.github.Jimbambuli.ApkStarter --uri @@u %u @@ io.github.jimbambuli.apkstarter$' $X"
chk "double click: the starter gets the APK (VIEW, content://)" "grep -q 'act=android.intent.action.VIEW dat=content://io.github.jimbambuli.apkstarter.desktop.documents/.* typ=application/vnd.android.package-archive' $O/dclick.txt && grep -qx 'Complete' $O/dclick.txt"
chk "... it asks first (name, version), installs it after Install" "grep -q 'PASS see:Mod installieren?' $O/drive3.txt && grep -q 'PASS see:Version 1.0' $O/drive3.txt && grep -q 'installed io.github.jimbambuli.ahl.mod uid .* by io.github.jimbambuli.apkstarter' $B && grep -q '^io.github.jimbambuli.ahl.mod ' $O/list2.txt"
chk "... then Open starts the app" "grep -q 'PASS click:Öffnen' $O/drive4.txt && grep -q 'TIME first_frame' $AHL_HOME/log/io.github.jimbambuli.ahl.mod.log"
cat $R $O/times.txt; [ $ok = 0 ]
